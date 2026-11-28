package buzz;

import io.javalin.http.Context;
import io.javalin.http.HttpResponseException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.sql.DataSource;

final class Accounts {
    record Credentials(String username, String password) {}
    record Viewer(String username, boolean staff) {}
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String COOKIE = "buzz_session";
    private static final int ITERATIONS = 600_000;
    private final DataSource pool;
    private final boolean secure;
    private final String dummyHash = hash("unused login comparison");

    Accounts(DataSource pool, boolean secure) {
        this.pool = pool;
        this.secure = secure;
    }

    void bootstrapStaff(String username, String password) throws SQLException {
        if (username == null && password == null) return;
        create(new Credentials(username, password), true);
    }

    void register(Credentials credentials) throws SQLException {
        create(credentials, false);
    }

    private void create(Credentials credentials, boolean staff) throws SQLException {
        String username = normalized(credentials.username());
        String password = credentials.password();
        if (!username.matches("[a-z0-9][a-z0-9._-]{2,31}") || password == null
                || password.length() < 12 || password.length() > 128) {
            throw new IllegalArgumentException("Use a 3–32 character username and a 12–128 character password.");
        }
        try (var db = pool.getConnection(); var insert = db.prepareStatement("""
            INSERT INTO accounts (username,password_hash,staff) VALUES (?,?,?) ON CONFLICT DO NOTHING
            """)) {
            insert.setString(1, username);
            insert.setString(2, hash(password));
            insert.setBoolean(3, staff);
            if (insert.executeUpdate() == 0) {
                if (!staff) throw new HttpResponseException(409, "That username is already in use.");
                try (var check = db.prepareStatement("SELECT staff FROM accounts WHERE username=?")) {
                    check.setString(1, username);
                    try (var row = check.executeQuery()) {
                        if (!row.next() || !row.getBoolean(1)) {
                            throw new IllegalStateException("The staff username already belongs to a student.");
                        }
                    }
                }
            }
        }
    }

    Viewer login(Context ctx, Credentials credentials) throws SQLException {
        String username = normalized(credentials.username());
        String password = credentials.password();
        if (username.length() > 32 || password == null || password.length() > 128) throw invalidLogin();
        String hash = dummyHash;
        Viewer viewer = null;
        try (var db = pool.getConnection(); var lookup = db.prepareStatement("""
            SELECT password_hash,staff FROM accounts WHERE username=?
            """)) {
            lookup.setString(1, username);
            try (var row = lookup.executeQuery()) {
                if (row.next()) {
                    hash = row.getString(1);
                    viewer = new Viewer(username, row.getBoolean(2));
                }
            }
            if (!matches(password, hash) || viewer == null) throw invalidLogin();
            String token = random(32);
            try (var purge = db.prepareStatement("DELETE FROM sessions WHERE expires_at<=now() OR token_hash=?");
                 var insert = db.prepareStatement("""
                    INSERT INTO sessions (token_hash,username,expires_at) VALUES (?,?,now()+interval '12 hours')
                    """)) {
                purge.setString(1, digest(ctx.cookie(COOKIE)));
                purge.executeUpdate();
                insert.setString(1, digest(token));
                insert.setString(2, username);
                insert.executeUpdate();
            }
            cookie(ctx, token, 43200);
            return viewer;
        }
    }

    Viewer viewer(Context ctx) throws SQLException {
        String token = ctx.cookie(COOKIE);
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw signInRequired();
        try (var db = pool.getConnection(); var lookup = db.prepareStatement("""
            SELECT a.username,a.staff FROM sessions s JOIN accounts a ON a.username=s.username
            WHERE s.token_hash=? AND s.expires_at>now()
            """)) {
            lookup.setString(1, digest(token));
            try (var row = lookup.executeQuery()) {
                if (!row.next()) throw signInRequired();
                return new Viewer(row.getString(1), row.getBoolean(2));
            }
        }
    }

    void logout(Context ctx) throws SQLException {
        try (var db = pool.getConnection(); var remove = db.prepareStatement("DELETE FROM sessions WHERE token_hash=?")) {
            remove.setString(1, digest(ctx.cookie(COOKIE)));
            remove.executeUpdate();
        }
        cookie(ctx, "", 0);
    }

    private void cookie(Context ctx, String token, int age) {
        ctx.header("Set-Cookie", COOKIE + "=" + token + "; Max-Age=" + age
            + "; Path=/; HttpOnly; SameSite=Strict" + (secure ? "; Secure" : ""));
    }

    private static String normalized(String name) {
        return name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
    }

    private static HttpResponseException signInRequired() {
        return new HttpResponseException(401, "Sign in to continue.");
    }

    private static HttpResponseException invalidLogin() {
        return new HttpResponseException(401, "The username or password is incorrect.");
    }

    private static String random(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String password) {
        String salt = random(16);
        return salt + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(derive(password, salt));
    }

    private static boolean matches(String password, String stored) {
        String[] parts = stored.split(":", 2);
        return MessageDigest.isEqual(derive(password, parts[0]), Base64.getUrlDecoder().decode(parts[1]));
    }

    private static byte[] derive(String password, String salt) {
        var key = new PBEKeySpec(password.toCharArray(), Base64.getUrlDecoder().decode(salt), ITERATIONS, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).getEncoded();
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException(error);
        } finally {
            key.clearPassword();
        }
    }

    private static String digest(String token) {
        if (token == null) return "";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
