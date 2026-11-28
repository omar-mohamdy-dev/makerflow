-- Exercise the database guard directly, independently of the Java scheduler.
BEGIN;
DO $$
DECLARE
    machine bigint;
    starts timestamptz := '2035-01-01 10:00:00+00';
BEGIN
    INSERT INTO equipment (name, kind) VALUES ('Constraint test machine', 'Test')
    RETURNING id INTO machine;

    INSERT INTO reservations (equipment_id, member, slot, state)
    VALUES (machine, 'fixture', tstzrange(starts, starts + interval '1 hour', '[)'), 'confirmed');

    BEGIN
        INSERT INTO reservations (equipment_id, member, slot, state)
        VALUES (machine, 'another-fixture', tstzrange(starts, starts + interval '30 minutes', '[)'), 'held');
        RAISE EXCEPTION 'PostgreSQL accepted an overlapping hold';
    EXCEPTION WHEN exclusion_violation THEN
        NULL;
    END;

    INSERT INTO reservations (equipment_id, member, slot, state)
    VALUES (machine, 'another-fixture',
            tstzrange(starts + interval '1 hour', starts + interval '2 hours', '[)'), 'confirmed');
END
$$;
ROLLBACK;
