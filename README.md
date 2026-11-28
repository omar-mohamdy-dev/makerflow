<div align="center">

# MakerFlow

**Makerspace reservations and equipment outage recovery**

Vue 3 · Java 21 · Javalin · PostgreSQL · Docker Compose

[Quick start](#try-it-locally) · [Outage walkthrough](#outage-walkthrough) · [Architecture](#architecture-and-reservation-consistency) · [Tests](#verification)

</div>

MakerFlow is an independent full-stack project. Members reserve shared equipment by time and type. When a machine goes offline, MakerFlow tries to preserve each affected reservation by moving it to a compatible machine at the original time. If there’s no free replacement, the member gets priority on the waitlist.

![Member dashboard showing the equipment catalog, reservations, and waitlist](docs/screenshots/member-dashboard.png)

[Mobile catalog](docs/screenshots/mobile-catalog.png) · [Staff outage review](docs/screenshots/staff-outage-review.png)

## Try it locally

1. Install Docker with the Compose plugin.
2. Copy `.env.example` to `.env`. Set a local database password and a separate throwaway `MAKERFLOW_DEMO_PASSWORD` of at least 12 characters.
3. Run `docker compose up --build` and open [localhost:8080](http://localhost:8080).
4. Sign in as `sam`, `alex`, or `jordan` for the member view, or `staff` for the operations view. These demo accounts share the demo password you chose. The app labels the seeded workspace.

For a native build, install Java 21, Maven, Node.js 24, and PostgreSQL 16 or 17. Create a database and a role that can own the app schema and enable `btree_gist`. Export `MAKERFLOW_JDBC_URL`, `MAKERFLOW_DB_USER`, and `MAKERFLOW_DB_PASSWORD`. Set `MAKERFLOW_DEMO_PASSWORD` only for a separate demo database. For native local HTTP, set `MAKERFLOW_SECURE_COOKIES=false`. Keep the secure default on HTTPS.

```sh
npm ci --prefix web
npm run build --prefix web
mvn -B verify
java -jar target/makerflow-1.0.0.jar
```

The default HTTP port is 8080. Set `PORT` to override it. Javalin serves the Vue build and `/api` from the same origin.

## Workflows and permissions

| Member | Staff |
| --- | --- |
| Search equipment and inspect machine details and slot availability | Add and edit equipment, take machines offline, and restore service |
| Request a session by compatibility type, cancel an upcoming reservation, and view reservation history | Review upcoming reservations across members, cancel future reservations, and move them to free compatible machines |
| View, accept, or withdraw their own waitlist entries | Review the queue and withdraw entries, including active holds |
| Read their own in-app notifications | Preview outage impact and review recorded reservation changes |

The Java API checks the authenticated role and resource ownership. Equipment compatibility is the exact type assigned at creation. A slot search is a snapshot. The booking transaction makes the final assignment. The availability control is immediate online or offline status. The app does not schedule future maintenance windows.

## Outage walkthrough

1. As Sam, reserve an **FDM printer** in two future time windows. As Alex, reserve the same type in the second window. The two printers should now both be booked in that second window.
2. As staff, choose **Report outage** on Sam’s original machine. Review the affected reservations, enter a reason, and confirm.
3. Sam’s first booking moves to the other FDM printer at the original time. The second becomes a priority waitlist entry because Alex already holds the only compatible slot. Staff can see both outcomes and the outage reason in **Reservation changes**.
4. Cancel Alex’s second booking or restore the original printer. Sam receives an in-app offer and can claim the original time before the hold expires. A session already underway is marked interrupted and the affected member is directed to contact staff.

## Architecture and reservation consistency

- `web/` contains the Vue 3 interface and Vite build. `src/main/java/makerflow/` contains the Java 21 REST API, authentication, and reservation scheduler. The Maven package embeds the frontend.
- PostgreSQL stores equipment, accounts, session digests, reservations, waitlist entries, notifications, and reservation changes. [Schema](src/main/resources/schema.sql) and [optional demo seed](src/main/resources/demo.sql) run separately at startup under a transaction lock.
- Reservations use half-open `tstzrange` intervals. The database’s partial GiST exclusion constraint rejects overlapping confirmed reservations and held offers on the same machine. Back-to-back sessions are allowed.
- At PostgreSQL’s default read-committed isolation, each scheduling write takes the same transaction-scoped advisory lock before reading or changing availability. Booking, cancellation, outage recovery, manual reassignment, and offer allocation serialize across app instances. Changes, audit rows, and notifications commit together. This deliberately trades write throughput for simpler scheduling at makerspace scale.
- The scheduler validates future slots up to 30 days ahead and a maximum duration of eight hours. Active offers occupy capacity. Compatible openings go to outage recovery entries first, then in entry order among requests that fit. Offers expire after ten minutes or at slot start, whichever is earlier. A background sweep and scheduling actions release stale holds. Members must accept a hold to confirm it.

## Accounts and hosting

Passwords use PBKDF2-HMAC-SHA256 with 600,000 iterations and unique salts. The browser receives a random session token in an HttpOnly, SameSite=Strict cookie. Cookies are Secure by default, and PostgreSQL stores only token digests and an eight-hour expiry. The API rejects cross-origin browser writes. Logout revokes it, and API responses use `Cache-Control: no-store`. Login attempts are throttled per username. Notifications are in-app only.

With demo mode disabled, an operator provisions staff or member accounts using the same JAR and database configuration. Inject the account variables through the runtime environment and clear them after provisioning.

```sh
# Set MAKERFLOW_ACCOUNT_USERNAME and MAKERFLOW_ACCOUNT_PASSWORD in the environment.
java -jar target/makerflow-1.0.0.jar provision staff
```

Use `provision member` for member accounts. Account provisioning is operator-run. A hosted instance needs a Java 21 or Docker web service, PostgreSQL with `btree_gist`, HTTPS, and the database settings from `.env.example` provided as host secrets. Use `/api/health` as the health check. Published demo data should live in a separate disposable database. The legacy hosted prototype is separate from the Java-backed application in this repository.

The [Render Blueprint](render.yaml) packages the UI and API as one Docker service and wires it to an internal PostgreSQL database. It creates a disposable demo workspace with a generated sign-in password. The free database expires after 30 days, so keep real data on a separate deployment with durable PostgreSQL and demo mode disabled.

## Verification

With a fresh demo database and the packaged app running, run:

```sh
node --test tests/integration.mjs
psql -v ON_ERROR_STOP=1 -d makerflow -f tests/exclusion.sql
```

The Node runner reads `MAKERFLOW_DEMO_PASSWORD` from its environment. Set `MAKERFLOW_TEST_URL` if the API runs on a port other than 8080. Tests create reservations and change demo equipment, so give each run a fresh database. The SQL check rolls back its fixtures.

The local suite covers login and revocation, unauthorized staff actions, cross-account ownership, concurrent booking, cancellation and promotion, outage recovery, waitlist removal, notification persistence, and manual reassignment. The [GitHub Actions workflow](.github/workflows/ci.yml) builds both layers, runs the checks against a disposable PostgreSQL service, and smoke-tests the Docker Compose stack.
