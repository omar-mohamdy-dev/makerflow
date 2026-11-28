package buzz;

import io.javalin.http.HttpResponseException;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Reservations {
    private final DataSource pool;

    Reservations(DataSource pool) { this.pool = pool; }

    Map<String, Object> dashboard(String member, boolean staff) throws SQLException {
        try (var db = pool.getConnection()) {
            var equipment = rows(db, "SELECT id, name, kind, online FROM equipment ORDER BY kind, name");
            var reservations = rows(db, """
                SELECT r.id, e.name, e.kind, lower(r.slot) AS start, upper(r.slot) AS end, r.state
                FROM reservations r JOIN equipment e ON e.id=r.equipment_id
                WHERE r.member=? AND r.state='confirmed' AND upper(r.slot)>now() ORDER BY lower(r.slot)
                """, member);
            var waitlist = rows(db, """
                SELECT w.id, w.kind, lower(w.slot) AS start, upper(w.slot) AS end, w.state, w.expires_at, e.name
                FROM waitlist w LEFT JOIN reservations r ON r.id=w.hold_id LEFT JOIN equipment e ON e.id=r.equipment_id
                WHERE w.member=? AND w.state IN ('waiting','offered') AND upper(w.slot)>now() ORDER BY w.id
                """, member);
            var notifications = rows(db, """
                SELECT id, message, created_at FROM notifications WHERE member=? ORDER BY id DESC LIMIT 20
                """, member);
            var schedule = rows(db, """
                SELECT r.id,e.name,e.kind,lower(r.slot) AS start,upper(r.slot) AS end,r.state,
                    CASE WHEN ? THEN r.member ELSE NULL END AS member
                FROM reservations r JOIN equipment e ON e.id=r.equipment_id
                WHERE r.state IN ('confirmed','held') AND upper(r.slot)>now()
                ORDER BY lower(r.slot), e.name LIMIT 100
                """, staff);
            return Map.of("equipment", equipment, "reservations", reservations, "waitlist", waitlist,
                "notifications", notifications, "schedule", schedule);
        }
    }

    Map<String, Object> book(String member, String kind, OffsetDateTime start, OffsetDateTime end) throws SQLException {
        return write(db -> {
            if (rows(db, "SELECT id FROM equipment WHERE kind=? LIMIT 1", kind).isEmpty()) {
                throw new IllegalArgumentException("This equipment type does not exist.");
            }
            String slot = "[" + start + "," + end + ")";
            sweep(db);
            offerWaiting(db);
            var existing = rows(db, """
                SELECT r.id FROM reservations r JOIN equipment e ON e.id=r.equipment_id
                WHERE r.member=? AND e.kind=? AND r.slot=?::tstzrange AND r.state IN ('confirmed','held')
                """, member, kind, slot);
            if (!existing.isEmpty()) throw new HttpResponseException(409, "You already have a reservation or offer for this time.");
            var machine = available(db, kind, slot);
            if (machine != null) {
                long id = reserve(db, machine, member, slot, "confirmed");
                return Map.of("state", "confirmed", "id", id, "equipment", machine.get("name"));
            }
            queue(db, member, kind, slot, false);
            return Map.of("state", "waiting");
        });
    }

    void cancel(String member, long id) throws SQLException {
        write(db -> {
            var canceled = rows(db, """
                UPDATE reservations SET state='canceled' WHERE id=? AND member=? AND state='confirmed' AND lower(slot)>now()
                RETURNING id
                """, id, member);
            if (canceled.isEmpty()) throw new HttpResponseException(409, "This reservation can no longer be canceled.");
            sweep(db);
            offerWaiting(db);
            return null;
        });
    }

    void withdraw(String member, long id) throws SQLException {
        write(db -> {
            var entries = rows(db, """
                DELETE FROM waitlist WHERE id=? AND member=? AND state IN ('waiting','offered')
                RETURNING hold_id
                """, id, member);
            if (entries.isEmpty()) throw new HttpResponseException(409, "This waitlist entry is no longer active.");
            Object hold = entries.getFirst().get("hold_id");
            if (hold != null) {
                change(db, "UPDATE reservations SET state='canceled' WHERE id=?", hold);
            }
            sweep(db);
            offerWaiting(db);
            return null;
        });
    }

    void accept(String member, long id) throws SQLException {
        write(db -> {
            var holds = rows(db, """
                UPDATE waitlist SET state='accepted'
                WHERE id=? AND member=? AND state='offered' AND expires_at>clock_timestamp()
                RETURNING hold_id
                """, id, member);
            if (holds.isEmpty()) throw new HttpResponseException(409, "This offer is no longer available.");
            change(db, "UPDATE reservations SET state='confirmed' WHERE id=?", holds.getFirst().get("hold_id"));
            notify(db, member, "Waitlist offer accepted. Your reservation is confirmed.");
            return null;
        });
    }

    Map<String, Integer> setOnline(long id, boolean online) throws SQLException {
        return write(db -> {
            var machines = rows(db, "UPDATE equipment SET online=? WHERE id=? RETURNING name,kind", online, id);
            if (machines.isEmpty()) throw new HttpResponseException(404, "Equipment not found.");
            var machine = machines.getFirst();
            String kind = (String) machine.get("kind");
            int moved = 0;
            int waitlisted = 0;
            int interrupted = 0;
            if (!online) {
                var affected = rows(db, """
                    SELECT id, member, slot::text AS slot, state, lower(slot)<=now() AS started
                    FROM reservations WHERE equipment_id=? AND state IN ('confirmed','held') AND upper(slot)>now()
                    ORDER BY lower(slot), id
                    """, id);
                for (var reservation : affected) {
                    String member = (String) reservation.get("member");
                    String slot = (String) reservation.get("slot");
                    long reservationId = (Long) reservation.get("id");
                    if (reservation.get("state").equals("held")) {
                        change(db, "UPDATE reservations SET state='canceled' WHERE id=?", reservationId);
                        change(db, "UPDATE waitlist SET state='waiting',hold_id=NULL,expires_at=NULL WHERE hold_id=?", reservationId);
                        notify(db, member, "Your offered equipment went offline. Your place on the waitlist was restored.");
                        continue;
                    }
                    var replacement = available(db, kind, slot);
                    if (replacement != null && !(Boolean) reservation.get("started")) {
                        change(db, "UPDATE reservations SET equipment_id=? WHERE id=?", replacement.get("id"), reservationId);
                        notify(db, member, machine.get("name") + " went offline. Your reservation moved to " + replacement.get("name") + ".");
                        moved++;
                    } else {
                        change(db, "UPDATE reservations SET state='canceled' WHERE id=?", reservationId);
                        if ((Boolean) reservation.get("started")) {
                            notify(db, member, machine.get("name") + " went offline during your session. Contact makerspace staff.");
                            interrupted++;
                        } else {
                            queue(db, member, kind, slot, true);
                            notify(db, member, machine.get("name") + " went offline. You have priority on the waitlist.");
                            waitlisted++;
                        }
                    }
                }
            }
            sweep(db);
            offerWaiting(db);
            return Map.of("reassigned", moved, "waitlisted", waitlisted, "interrupted", interrupted);
        });
    }

    void expireOffers() throws SQLException {
        write(db -> {
            sweep(db);
            offerWaiting(db);
            return null;
        });
    }

    private void sweep(Connection db) throws SQLException {
        for (var offer : rows(db, """
            UPDATE waitlist SET state='expired' WHERE state='offered' AND expires_at<=clock_timestamp()
            RETURNING hold_id,member
            """)) {
            change(db, "UPDATE reservations SET state='canceled' WHERE id=?", offer.get("hold_id"));
            notify(db, (String) offer.get("member"), "Your waitlist offer expired.");
        }
        change(db, "UPDATE waitlist SET state='expired' WHERE state='waiting' AND lower(slot)<=now()");
    }

    private void offerWaiting(Connection db) throws SQLException {
        for (var entry : rows(db, """
            SELECT id,member,kind,slot::text AS slot FROM waitlist WHERE state='waiting' AND lower(slot)>now()
            ORDER BY recovery DESC,id
            """)) {
            String slot = (String) entry.get("slot");
            var machine = available(db, (String) entry.get("kind"), slot);
            if (machine == null) continue;
            String member = (String) entry.get("member");
            long hold = reserve(db, machine, member, slot, "held");
            change(db, """
                UPDATE waitlist SET state='offered',hold_id=?,expires_at=least(clock_timestamp()+interval '10 minutes',lower(slot))
                WHERE id=?
                """, hold, entry.get("id"));
            notify(db, member, "A slot opened on " + machine.get("name") + ". Check your waitlist to claim it.");
        }
    }

    private Map<String,Object> available(Connection db, String kind, String slot) throws SQLException {
        var result = rows(db, """
            SELECT e.id,e.name FROM equipment e WHERE e.kind=? AND e.online AND NOT EXISTS (
                SELECT 1 FROM reservations r WHERE r.equipment_id=e.id
                AND r.state IN ('confirmed','held') AND r.slot && ?::tstzrange
            ) ORDER BY e.id LIMIT 1
            """, kind, slot);
        return result.isEmpty() ? null : result.getFirst();
    }

    private long reserve(Connection db, Map<String,Object> machine, String member, String slot, String state) throws SQLException {
        return (Long) rows(db, """
            INSERT INTO reservations (equipment_id,member,slot,state) VALUES (?,?,?::tstzrange,?) RETURNING id
            """, machine.get("id"), member, slot, state).getFirst().get("id");
    }

    private void queue(Connection db, String member, String kind, String slot, boolean recovery) throws SQLException {
        change(db, """
            INSERT INTO waitlist (member,kind,slot,recovery) VALUES (?,?,?::tstzrange,?)
            ON CONFLICT (member,kind,slot) WHERE state IN ('waiting','offered')
            DO UPDATE SET recovery=waitlist.recovery OR excluded.recovery
            """, member, kind, slot, recovery);
    }

    private void notify(Connection db, String member, String message) throws SQLException {
        change(db, "INSERT INTO notifications (member,message) VALUES (?,?)", member, message);
    }

    @FunctionalInterface
    private interface Mutation<T> { T apply(Connection db) throws SQLException; }

    private <T> T write(Mutation<T> mutation) throws SQLException {
        try (var db = pool.getConnection()) {
            db.setAutoCommit(false);
            try {
                // One database-wide scheduler lock keeps booking, recovery and FIFO decisions atomic.
                try (var statement = db.createStatement()) { statement.execute("SELECT pg_advisory_xact_lock(916727173)"); }
                T result = mutation.apply(db);
                db.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                db.rollback();
                if (error instanceof SQLException sql && "23P01".equals(sql.getSQLState())) {
                    throw new HttpResponseException(409, "This machine already has a reservation in that time window.");
                }
                throw error;
            }
        }
    }

    private static List<Map<String,Object>> rows(Connection db, String sql, Object... args) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setObject(i+1, args[i]);
            try (var result = statement.executeQuery()) {
                var rows = new ArrayList<Map<String,Object>>();
                var fields = result.getMetaData();
                while (result.next()) {
                    Map<String,Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= fields.getColumnCount(); i++) {
                        Object value = result.getObject(i);
                        row.put(fields.getColumnLabel(i), value instanceof java.sql.Timestamp timestamp
                            ? timestamp.toInstant().toString() : value);
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    private static void change(Connection db, String sql, Object... args) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setObject(i+1, args[i]);
            statement.executeUpdate();
        }
    }
}
