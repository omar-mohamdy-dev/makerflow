package makerflow;

import io.javalin.http.Context;
import io.javalin.http.HttpResponseException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.sql.DataSource;

final class Accounts {
    record Viewer(String username, String role) {}
    record Login(String username, String password) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String COOKIE = "makerflow_session";
    private static final int SESSION_SECONDS = 8 * 60 * 60;
    private static final int ITERATIONS = 600_000;
    private final DataSource pool;
    private final byte[] fallbackSalt = randomBytes(16);
    private final boolean demo;
    private final boolean secureCookies;

    Accounts(DataSource pool, String demoPassword, boolean secureCookies) throws SQLException {
        this.pool = pool;
        this.secureCookies = secureCookies;
        demo = demoPassword != null;
        if (demo) {
            for (String name : new String[]{"sam", "alex", "jordan", "staff"}) {
                provision(name, name.equals("staff") ? "staff" : "member", demoPassword, true);
            }
        }
    }

    void provision(String username, String role, String password, boolean sample) throws SQLException {
        if (!validUsername(username) || password == null || password.length() < 12 || password.length() > 256
            || !("staff".equals(role) || "member".equals(role))) {
            throw new IllegalArgumentException("Account setup requires a lowercase username, role and 12–256 character password.");
        }
        var salt = randomBytes(16);
        try (var db = pool.getConnection(); var stmt = db.prepareStatement("""
            INSERT INTO accounts (username,role,salt,password_hash,demo) VALUES (?,?,?,?,?)
            ON CONFLICT (username) DO UPDATE SET salt=excluded.salt,password_hash=excluded.password_hash
            WHERE accounts.demo AND excluded.demo

            """)) {
            stmt.setString(1, username);
            stmt.setString(2, role);
            stmt.setBytes(3, salt);
            stmt.setBytes(4, derive(password, salt));
            stmt.setBoolean(5, sample);
            if (stmt.executeUpdate() == 0 && !sample) throw new IllegalArgumentException("Username already exists.");
        }
    }

    Viewer login(Context ctx, Login login) throws SQLException {
        if (!validUsername(login.username()) || login.password() == null || login.password().length() > 256) {
            throw unauthorized();
        }
        try (var db = pool.getConnection()) {
            // Limit password verification attempts per account across application instances.
            try (var limit = db.prepareStatement("""
                INSERT INTO login_attempts (username, window_start, attempts) VALUES (?, now(), 1)
                ON CONFLICT (username) DO UPDATE SET
                    attempts=CASE WHEN login_attempts.window_start < now()-interval '1 minute' THEN 1
                                  ELSE login_attempts.attempts+1 END,
                    window_start=CASE WHEN login_attempts.window_start < now()-interval '1 minute' THEN now()
                                      ELSE login_attempts.window_start END
                WHERE login_attempts.attempts < 10 OR login_attempts.window_start < now()-interval '1 minute'
                """)) {
                limit.setString(1, login.username());
                if (limit.executeUpdate() == 0) throw new HttpResponseException(429, "Too many attempts. Try again in a minute.");
            }
            String role = null;
            byte[] salt = fallbackSalt;
            byte[] hash = new byte[32];
            try (var lookup = db.prepareStatement("SELECT role,salt,password_hash FROM accounts WHERE username=? AND (NOT demo OR ?)")) {
                lookup.setString(1, login.username());
                lookup.setBoolean(2, demo);
                try (var result = lookup.executeQuery()) {
                    if (result.next()) {
                        role = result.getString(1);
                        salt = result.getBytes(2);
                        hash = result.getBytes(3);
                    }
                }
            }
            if (!MessageDigest.isEqual(derive(login.password(), salt), hash) || role == null) throw unauthorized();
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
            try (var stmt = db.prepareStatement("""
                INSERT INTO sessions (token_hash,username,expires_at) VALUES (?,?,now()+interval '8 hours')
                """)) {
                stmt.setBytes(1, digest(token));
                stmt.setString(2, login.username());
                stmt.executeUpdate();
            }
            byte[] previous = tokenHash(ctx);
            if (previous != null) {
                try (var revoke = db.prepareStatement("DELETE FROM sessions WHERE token_hash=?")) {
                    revoke.setBytes(1, previous);
                    revoke.executeUpdate();
                }
            }
            cookie(ctx, token, SESSION_SECONDS);
            return new Viewer(login.username(), role);
        }
    }

    Viewer viewer(Context ctx) throws SQLException {
        try (var db = pool.getConnection(); var stmt = db.prepareStatement("""
            SELECT a.username,a.role FROM sessions s JOIN accounts a USING (username)
            WHERE s.token_hash=? AND s.expires_at>now() AND (NOT a.demo OR ?)
            """)) {
            byte[] hash = tokenHash(ctx);
            if (hash == null) throw unauthorized();
            stmt.setBytes(1, hash);
            stmt.setBoolean(2, demo);
            try (var result = stmt.executeQuery()) {
                if (result.next()) return new Viewer(result.getString(1), result.getString(2));
            }
        }
        throw unauthorized();
    }

    Viewer staff(Context ctx) throws SQLException {
        var viewer = viewer(ctx);
        if (!viewer.role().equals("staff")) throw new HttpResponseException(403, "Staff access required.");
        return viewer;
    }

    void logout(Context ctx) throws SQLException {
        byte[] hash = tokenHash(ctx);
        if (hash != null) revoke(hash);
        cookie(ctx, "", 0);
    }

    private void revoke(byte[] hash) throws SQLException {
        try (var db = pool.getConnection(); var stmt = db.prepareStatement("DELETE FROM sessions WHERE token_hash=?")) {
            stmt.setBytes(1, hash);
            stmt.executeUpdate();
        }
    }

    private void cookie(Context ctx, String token, int age) {
        ctx.header("Set-Cookie", COOKIE + "=" + token + "; Max-Age=" + age
            + "; Path=/; HttpOnly; SameSite=Strict" + (secureCookies ? "; Secure" : ""));
    }

    void clean() throws SQLException {
        try (var db = pool.getConnection(); var stmt = db.createStatement()) {
            stmt.executeUpdate("DELETE FROM sessions WHERE expires_at<=now()");
            stmt.executeUpdate("DELETE FROM login_attempts WHERE window_start < now()-interval '1 day'");
        }
    }

    boolean demo() { return demo; }

    private static boolean validUsername(String value) {
        return value != null && value.matches("[a-z0-9][a-z0-9_-]{1,39}");
    }

    private static byte[] tokenHash(Context ctx) {
        String token = ctx.cookie(COOKIE);
        return token != null && token.matches("[A-Za-z0-9_-]{43}") ? digest(token) : null;
    }

    private static HttpResponseException unauthorized() {
        return new HttpResponseException(401, "Sign in with a valid username and password.");
    }

    private static byte[] derive(String password, byte[] salt) {
        var spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch (java.security.GeneralSecurityException error) { throw new IllegalStateException(error); }
        finally { spec.clearPassword(); }
    }

    private static byte[] digest(String token) {
        try { return MessageDigest.getInstance("SHA-256").digest(token.getBytes(java.nio.charset.StandardCharsets.US_ASCII)); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
