CREATE EXTENSION IF NOT EXISTS btree_gist;
CREATE TABLE IF NOT EXISTS equipment (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name text NOT NULL UNIQUE,
    kind text NOT NULL,
    online boolean NOT NULL DEFAULT true
);
CREATE TABLE IF NOT EXISTS reservations (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    equipment_id bigint NOT NULL REFERENCES equipment(id),
    member text NOT NULL,
    slot tstzrange NOT NULL,
    state text NOT NULL CHECK (state IN ('confirmed','held','canceled')),
    CHECK (NOT isempty(slot)),
    EXCLUDE USING gist (equipment_id WITH =, slot WITH &&) WHERE (state IN ('confirmed','held'))
);
CREATE TABLE IF NOT EXISTS waitlist (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member text NOT NULL,
    kind text NOT NULL,
    slot tstzrange NOT NULL CHECK (NOT isempty(slot)),
    recovery boolean NOT NULL DEFAULT false,
    state text NOT NULL DEFAULT 'waiting' CHECK (state IN ('waiting','offered','accepted','expired','withdrawn')),
    hold_id bigint UNIQUE REFERENCES reservations(id),
    expires_at timestamptz
);
CREATE UNIQUE INDEX IF NOT EXISTS one_active_waitlist_entry
ON waitlist (member,kind,slot) WHERE state IN ('waiting','offered');
CREATE TABLE IF NOT EXISTS notifications (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member text NOT NULL,
    message text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE equipment ADD COLUMN IF NOT EXISTS details text NOT NULL DEFAULT '';
ALTER TABLE equipment ADD COLUMN IF NOT EXISTS outage_reason text;
ALTER TABLE reservations ADD COLUMN IF NOT EXISTS outcome text;
CREATE TABLE IF NOT EXISTS reservation_changes (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reservation_id bigint NOT NULL REFERENCES reservations(id),
    from_equipment text NOT NULL,
    to_equipment text,
    outcome text NOT NULL,
    reason text NOT NULL,
    actor text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS accounts (
    username text PRIMARY KEY,
    role text NOT NULL CHECK (role IN ('member','staff')),
    salt bytea NOT NULL,
    password_hash bytea NOT NULL
);
ALTER TABLE accounts ADD COLUMN IF NOT EXISTS demo boolean NOT NULL DEFAULT false;
CREATE TABLE IF NOT EXISTS sessions (
    token_hash bytea PRIMARY KEY,
    username text NOT NULL REFERENCES accounts(username) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);
CREATE TABLE IF NOT EXISTS login_attempts (
    username text PRIMARY KEY,
    window_start timestamptz NOT NULL,
    attempts integer NOT NULL
);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='waitlist'::regclass
               AND conname='waitlist_state_check' AND pg_get_constraintdef(oid) NOT LIKE '%withdrawn%') THEN
        ALTER TABLE waitlist DROP CONSTRAINT waitlist_state_check;
        ALTER TABLE waitlist ADD CONSTRAINT waitlist_state_check
            CHECK (state IN ('waiting','offered','accepted','expired','withdrawn'));
    END IF;
END
$$;
