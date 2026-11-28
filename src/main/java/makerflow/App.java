package makerflow;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpResponseException;
import io.javalin.http.staticfiles.Location;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class App {

    public record Booking(String kind, String start, String end) {}
    public record Outage(Boolean online, String reason) {}
    public record Reassignment(long equipmentId, String reason) {}
    public record Equipment(String name, String kind, String details) {}

    public static void main(String[] args) throws Exception {
        HikariConfig config = new HikariConfig();
        configureDatabase(config);
        config.setMaximumPoolSize(10);
        HikariDataSource pool = new HikariDataSource(config);
        String demoPassword = System.getenv("MAKERFLOW_DEMO_PASSWORD");
        if (demoPassword != null && demoPassword.isBlank()) demoPassword = null;
        try (var db = pool.getConnection(); var statement = db.createStatement()) {
            db.setAutoCommit(false);
            statement.execute("SELECT pg_advisory_xact_lock(916727173)");
            statement.execute(resource("/schema.sql"));
            if (demoPassword != null) statement.execute(resource("/demo.sql"));
            db.commit();
        }
        var accounts = new Accounts(pool, demoPassword,
            Boolean.parseBoolean(System.getenv().getOrDefault("MAKERFLOW_SECURE_COOKIES", "true")));
        if (args.length == 2 && args[0].equals("provision")) {
            accounts.provision(required("MAKERFLOW_ACCOUNT_USERNAME"), args[1], required("MAKERFLOW_ACCOUNT_PASSWORD"), false);
            pool.close();
            return;
        }
        var service = new Reservations(pool);
        var timer = Executors.newSingleThreadScheduledExecutor();
        timer.scheduleWithFixedDelay(() -> {
            try { service.expireOffers(); accounts.clean(); }
            catch (Exception error) { System.getLogger("makerflow").log(System.Logger.Level.ERROR, "Offer sweep failed", error); }
        }, 5, 5, TimeUnit.SECONDS);

        Javalin app = Javalin.create(c -> {
            c.http.maxRequestSize = 16_384;
            c.staticFiles.add("/public", Location.CLASSPATH);
        });
        app.exception(IllegalArgumentException.class, (error, ctx) ->
            ctx.status(400).json(Map.of("error", error.getMessage())));
        app.exception(HttpResponseException.class, (error, ctx) ->
            ctx.status(error.getStatus()).json(Map.of("error", error.getMessage())));
        app.before(ctx -> {
            ctx.header("X-Content-Type-Options", "nosniff");
            ctx.header("Referrer-Policy", "no-referrer");
            ctx.header("Content-Security-Policy", "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'");
        });
        app.before("/api/*", ctx -> {
            ctx.header("Cache-Control", "no-store");
            String site = ctx.header("Sec-Fetch-Site");
            if (ctx.method() == io.javalin.http.HandlerType.POST && site != null && !site.equals("same-origin")
                && !site.equals("none")) {
                throw new HttpResponseException(403, "Open MakerFlow directly to make changes.");
            }
        });
        app.get("/api/health", ctx -> {
            try (var db = pool.getConnection()) {
                if (!db.isValid(2)) throw new HttpResponseException(503, "Database unavailable.");
            }
            ctx.json(Map.of("status", "ok"));
        });
        app.get("/api/config", ctx -> ctx.json(Map.of("demo", accounts.demo())));
        app.post("/api/login", ctx -> ctx.json(accounts.login(ctx, ctx.bodyAsClass(Accounts.Login.class))));
        app.post("/api/logout", ctx -> { accounts.logout(ctx); ctx.status(204); });
        app.get("/api/me", ctx -> ctx.json(accounts.viewer(ctx)));
        app.get("/api/dashboard", ctx -> ctx.json(service.dashboard(accounts.viewer(ctx).username())));
        app.get("/api/availability", ctx -> {
            accounts.viewer(ctx);
            var start = time(ctx.queryParam("start"));
            var end = time(ctx.queryParam("end"));
            validateSlot(start, end);
            ctx.json(service.availability(start, end));
        });
        app.get("/api/staff", ctx -> { accounts.staff(ctx); ctx.json(service.operations()); });
        app.get("/api/equipment/{id}/affected", ctx -> {
            accounts.staff(ctx);
            ctx.json(service.affected(id(ctx)));
        });
        app.post("/api/equipment", ctx -> {
            accounts.staff(ctx);
            var input = ctx.bodyAsClass(Equipment.class);
            ctx.status(201).json(service.saveEquipment(null, text(input.name(), 100), text(input.kind(), 80),
                details(input.details())));
        });
        app.post("/api/equipment/{id}", ctx -> {
            accounts.staff(ctx);
            var input = ctx.bodyAsClass(Equipment.class);
            ctx.json(service.saveEquipment(id(ctx), text(input.name(), 100), text(input.kind(), 80),
                details(input.details())));
        });
        app.post("/api/staff/reservations/{id}/reassign", ctx -> {
            var actor = accounts.staff(ctx);
            var input = ctx.bodyAsClass(Reassignment.class);
            service.reassign(id(ctx), input.equipmentId(), text(input.reason(), 300), actor.username());
            ctx.status(204);
        });
        app.post("/api/staff/reservations/{id}/cancel", ctx -> {
            var actor = accounts.staff(ctx);
            service.cancel(null, id(ctx), actor.username());
            ctx.status(204);
        });
        app.post("/api/staff/waitlist/{id}/remove", ctx -> {
            accounts.staff(ctx);
            service.removeWaitlist(null, id(ctx));
            ctx.status(204);
        });
        app.post("/api/waitlist/{id}/remove", ctx -> {
            service.removeWaitlist(accounts.viewer(ctx).username(), id(ctx));
            ctx.status(204);
        });
        app.post("/api/reservations", ctx -> {
            String member = accounts.viewer(ctx).username();
            var request = ctx.bodyAsClass(Booking.class);
            var start = time(request.start());
            var end = time(request.end());
            validateSlot(start, end);
            ctx.status(201).json(service.book(member, text(request.kind(), 80), start, end));
        });
        app.post("/api/reservations/{id}/cancel", ctx -> {
            var viewer = accounts.viewer(ctx);
            service.cancel(viewer.username(), id(ctx), viewer.username());
            ctx.status(204);
        });
        app.post("/api/waitlist/{id}/accept", ctx -> {
            service.accept(accounts.viewer(ctx).username(), id(ctx));
            ctx.status(204);
        });
        app.post("/api/equipment/{id}/status", ctx -> {
            var actor = accounts.staff(ctx);
            var input = ctx.bodyAsClass(Outage.class);
            if (input.online() == null) throw new IllegalArgumentException("Choose an equipment status.");
            ctx.json(service.setOnline(id(ctx), input.online(), input.online() ? null : text(input.reason(), 300),
                actor.username()));
        });
        app.start("0.0.0.0", Integer.parseInt(System.getenv().getOrDefault("PORT", "8080")));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            timer.shutdownNow();
            app.stop();
            pool.close();
        }));
    }

    private static void configureDatabase(HikariConfig config) {
        String managedUrl = System.getenv("MAKERFLOW_DATABASE_URL");
        if (managedUrl == null || managedUrl.isBlank()) {
            config.setJdbcUrl(required("MAKERFLOW_JDBC_URL"));
            config.setUsername(required("MAKERFLOW_DB_USER"));
            config.setPassword(required("MAKERFLOW_DB_PASSWORD"));
            return;
        }
        URI uri;
        try { uri = URI.create(managedUrl); }
        catch (IllegalArgumentException error) { throw invalidDatabaseUrl(); }
        String credentials = uri.getUserInfo();
        if (!"postgresql".equals(uri.getScheme()) || uri.getHost() == null || uri.getPath().length() <= 1
            || credentials == null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalidDatabaseUrl();
        }
        int separator = credentials.indexOf(':');
        if (separator <= 0 || separator == credentials.length() - 1) throw invalidDatabaseUrl();
        config.setUsername(credentials.substring(0, separator));
        config.setPassword(credentials.substring(separator + 1));
        String port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
        config.setJdbcUrl("jdbc:postgresql://" + uri.getHost() + port + uri.getRawPath());
    }

    private static IllegalArgumentException invalidDatabaseUrl() {
        return new IllegalArgumentException("Set MAKERFLOW_DATABASE_URL to an internal PostgreSQL URL with credentials.");
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + key);
        return value;
    }

    private static String resource(String path) throws java.io.IOException {
        try (var file = App.class.getResourceAsStream(path)) {
            return new String(file.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String text(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new IllegalArgumentException("Enter a value between 1 and " + max + " characters.");
        }
        return value.strip();
    }

    private static String details(String value) {
        return value == null || value.isBlank() ? "" : text(value, 400);
    }

    private static OffsetDateTime time(String value) {
        try { return OffsetDateTime.parse(value).truncatedTo(java.time.temporal.ChronoUnit.MICROS); }
        catch (RuntimeException error) { throw new IllegalArgumentException("Enter a valid start and end time."); }
    }

    private static void validateSlot(OffsetDateTime start, OffsetDateTime end) {
        var now = OffsetDateTime.now();
        if (!start.isAfter(now) || !end.isAfter(start) || end.isAfter(start.plusHours(8))
            || start.isAfter(now.plusDays(30))) {
            throw new IllegalArgumentException("Book up to 30 days ahead for a session of 8 hours or less.");
        }
    }

    private static long id(Context context) {
        return Long.parseLong(context.pathParam("id"));
    }
}
