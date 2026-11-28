package buzz;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpResponseException;
import io.javalin.http.staticfiles.Location;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class App {
    private static final Set<String> PROFILES = Set.of("sam", "alex", "jordan", "staff");

    public record Booking(String kind, String start, String end) {}
    public record Outage(Boolean online) {}

    public static void main(String[] args) throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(System.getenv().getOrDefault("BUZZ_JDBC_URL", "jdbc:postgresql://localhost:5432/buzz"));
        config.setUsername(System.getenv().getOrDefault("BUZZ_DB_USER", "buzz"));
        config.setPassword(System.getenv().getOrDefault("BUZZ_DB_PASSWORD", "buzz"));
        config.setMaximumPoolSize(10);
        HikariDataSource pool = new HikariDataSource(config);
        try (var file = App.class.getResourceAsStream("/schema.sql");
             var connection = pool.getConnection(); var statement = connection.createStatement()) {
            statement.execute(new String(file.readAllBytes(), StandardCharsets.UTF_8));
        }
        var service = new Reservations(pool);
        boolean demo = Boolean.parseBoolean(System.getenv("BUZZ_DEMO_MODE"));
        boolean secureCookies = Boolean.parseBoolean(System.getenv("BUZZ_SECURE_COOKIES"));
        var accounts = new Accounts(pool, secureCookies);
        accounts.bootstrapStaff(System.getenv("BUZZ_STAFF_USER"), System.getenv("BUZZ_STAFF_PASSWORD"));
        var timer = Executors.newSingleThreadScheduledExecutor();
        timer.scheduleWithFixedDelay(() -> {
            try { service.expireOffers(); }
            catch (Exception error) { System.getLogger("buzz").log(System.Logger.Level.ERROR, "Offer sweep failed", error); }
        }, 5, 5, TimeUnit.SECONDS);

        Javalin app = Javalin.create(c -> {
            c.http.maxRequestSize = 8192;
            c.staticFiles.add("/public", Location.CLASSPATH);
        });
        app.exception(com.fasterxml.jackson.core.JsonProcessingException.class, (error, ctx) ->
            ctx.status(400).json(Map.of("error", "Enter a valid request.")));
        app.exception(IllegalArgumentException.class, (error, ctx) ->
            ctx.status(400).json(Map.of("error", error.getMessage())));
        app.exception(HttpResponseException.class, (error, ctx) ->
            ctx.status(error.getStatus()).json(Map.of("error", error.getMessage())));
        app.before("/api/*", ctx -> {
            ctx.header("Cache-Control", "no-store");
            ctx.header("X-Content-Type-Options", "nosniff");
            if ("cross-site".equals(ctx.header("Sec-Fetch-Site"))) {
                throw new HttpResponseException(403, "Use The Buzz directly to make requests.");
            }
        });
        app.get("/api/health", ctx -> ctx.json(Map.of("status", "ok")));
        app.get("/api/config", ctx -> ctx.json(Map.of("demo", demo)));
        app.get("/api/session", ctx -> ctx.json(viewer(ctx, accounts, demo)));
        app.post("/api/register", ctx -> {
            accounts.register(ctx.bodyAsClass(Accounts.Credentials.class));
            ctx.status(201);
        });
        app.post("/api/login", ctx -> ctx.json(accounts.login(ctx, ctx.bodyAsClass(Accounts.Credentials.class))));
        app.post("/api/logout", ctx -> {
            accounts.logout(ctx);
            ctx.status(204);
        });
        app.get("/api/dashboard", ctx -> {
            var viewer = viewer(ctx, accounts, demo);
            ctx.json(service.dashboard(viewer.username(), viewer.staff()));
        });
        app.post("/api/reservations", ctx -> {
            String profile = viewer(ctx, accounts, demo).username();
            var request = ctx.bodyAsClass(Booking.class);
            if (request.kind() == null || request.kind().isBlank()) throw new IllegalArgumentException("Choose an equipment type.");
            OffsetDateTime start;
            OffsetDateTime end;
            try {
                start = OffsetDateTime.parse(request.start());
                end = OffsetDateTime.parse(request.end());
            } catch (RuntimeException error) {
                throw new IllegalArgumentException("Enter a valid start and end time.");
            }
            if (!start.isAfter(OffsetDateTime.now()) || !end.isAfter(start)
                || end.isAfter(start.plusHours(8)) || start.isAfter(OffsetDateTime.now().plusDays(30))) {
                throw new IllegalArgumentException("Book up to 30 days ahead for a session of 8 hours or less.");
            }
            ctx.status(201).json(service.book(profile, request.kind(), start, end));
        });
        app.post("/api/reservations/{id}/cancel", ctx -> {
            service.cancel(viewer(ctx, accounts, demo).username(), id(ctx));
            ctx.status(204);
        });
        app.post("/api/waitlist/{id}/withdraw", ctx -> {
            service.withdraw(viewer(ctx, accounts, demo).username(), id(ctx));
            ctx.status(204);
        });
        app.post("/api/waitlist/{id}/accept", ctx -> {
            service.accept(viewer(ctx, accounts, demo).username(), id(ctx));
            ctx.status(204);
        });
        app.post("/api/equipment/{id}/status", ctx -> {
            if (!viewer(ctx, accounts, demo).staff()) throw new HttpResponseException(403, "Staff access is required.");
            var online = ctx.bodyAsClass(Outage.class).online();
            if (online == null) throw new IllegalArgumentException("Supply the equipment status.");
            ctx.json(service.setOnline(id(ctx), online));
        });
        app.start("0.0.0.0", Integer.parseInt(System.getenv().getOrDefault("PORT", "8080")));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            timer.shutdownNow();
            app.stop();
            pool.close();
        }));
    }

    private static Accounts.Viewer viewer(Context context, Accounts accounts, boolean demo) throws java.sql.SQLException {
        String value = context.header("X-Demo-Profile");
        if (demo && value != null && PROFILES.contains(value)) {
            return new Accounts.Viewer("demo:" + value, value.equals("staff"));
        }
        return accounts.viewer(context);
    }

    private static long id(Context context) {
        return Long.parseLong(context.pathParam("id"));
    }
}
