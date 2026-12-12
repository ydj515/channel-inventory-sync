-- Reservation intake, per-date inventory ledger and outbox delivery schema.
-- Rule numbers below refer to docs/implementation-rules.md.

-- Reference data -------------------------------------------------------------

CREATE TABLE property (
    id   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code VARCHAR(32)  NOT NULL,
    name VARCHAR(100) NOT NULL,
    CONSTRAINT uq_property_code UNIQUE (code)
);

CREATE TABLE room_type (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    property_id BIGINT       NOT NULL REFERENCES property (id),
    code        VARCHAR(32)  NOT NULL,
    name        VARCHAR(100) NOT NULL,
    -- A higher number is a higher tier. Reassignment candidates are the higher tiers of the same property.
    grade       INTEGER      NOT NULL,
    CONSTRAINT uq_room_type_code UNIQUE (code),
    CONSTRAINT ck_room_type_grade CHECK (grade > 0)
);

CREATE TABLE channel (
    code         VARCHAR(32)  PRIMARY KEY,
    name         VARCHAR(100) NOT NULL,
    -- PRE_RESERVE asks before selling and accepts a rejection; NOTIFY reports a sale that is already final.
    channel_type VARCHAR(16)  NOT NULL,
    CONSTRAINT ck_channel_type CHECK (channel_type IN ('PRE_RESERVE', 'NOTIFY'))
);

-- Inventory ledger -----------------------------------------------------------

CREATE TABLE room_inventory (
    room_type_id BIGINT  NOT NULL REFERENCES room_type (id),
    stay_date    DATE    NOT NULL,
    total        INTEGER NOT NULL,
    sold         INTEGER NOT NULL DEFAULT 0,
    version      BIGINT  NOT NULL DEFAULT 0,
    -- Rule 4: UPDATE ... RETURNING assumes exactly one row per (room type, stay date).
    CONSTRAINT pk_room_inventory PRIMARY KEY (room_type_id, stay_date),
    CONSTRAINT ck_room_inventory_total CHECK (total >= 0),
    -- Rule 5: the only defensive bound. CHECK (sold <= total) is intentionally absent, because
    -- NOTIFY channels must be able to record oversold rows as they are.
    CONSTRAINT ck_room_inventory_sold CHECK (sold >= 0)
);

-- Reservations ---------------------------------------------------------------

CREATE TABLE reservation (
    id                     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel                VARCHAR(32)  NOT NULL REFERENCES channel (code),
    channel_reservation_id VARCHAR(100) NOT NULL,
    status                 VARCHAR(32)  NOT NULL,
    -- Room info and hash stay NULL on a cancel that arrived before its create.
    payload_hash           VARCHAR(64),
    room_type_id           BIGINT REFERENCES room_type (id),
    check_in               DATE,
    check_out              DATE,
    -- Overbooking is a mark next to the status, not a status of its own. Internal only (rule 11).
    overbooked             BOOLEAN      NOT NULL DEFAULT FALSE,
    -- When the request entered the application: captured once, before the request waits for a
    -- connection, and passed by the entry INSERT. A retry after a deadlock passes the same value.
    -- No default on purpose: now() is the transaction start, so the time spent waiting for a
    -- connection would be missing from the detection delay.
    received_at            TIMESTAMPTZ  NOT NULL,
    -- Written with clock_timestamp() at detection. now() is the transaction start and would hide the
    -- time the request spent waiting for inventory row locks.
    detected_at            TIMESTAMPTZ,
    -- Rule 1: conflict target of the entry INSERT ... ON CONFLICT DO NOTHING.
    CONSTRAINT uq_reservation_channel_key UNIQUE (channel, channel_reservation_id),
    CONSTRAINT ck_reservation_status
        CHECK (status IN ('CONFIRMED', 'CANCELLED', 'CANCELLED_BEFORE_CREATE')),
    CONSTRAINT ck_reservation_room_info CHECK (
        status = 'CANCELLED_BEFORE_CREATE'
        OR (payload_hash IS NOT NULL
            AND room_type_id IS NOT NULL
            AND check_in IS NOT NULL
            AND check_out IS NOT NULL)
    ),
    CONSTRAINT ck_reservation_stay_range CHECK (check_in < check_out),
    CONSTRAINT ck_reservation_detection CHECK (overbooked = (detected_at IS NOT NULL))
);

-- Rule 4: one row per stay date of a reservation. A NOTIFY reservation skips dates that are not
-- open, so a cancel restores only the dates marked as deducted.
CREATE TABLE reservation_stay_date (
    reservation_id    BIGINT  NOT NULL REFERENCES reservation (id),
    stay_date         DATE    NOT NULL,
    deducted          BOOLEAN NOT NULL,
    -- Inventory version returned by the deducting UPDATE; NULL when the date was not deducted.
    inventory_version BIGINT,
    CONSTRAINT pk_reservation_stay_date PRIMARY KEY (reservation_id, stay_date),
    CONSTRAINT ck_reservation_stay_date_version CHECK (deducted = (inventory_version IS NOT NULL))
);

-- Outbox ---------------------------------------------------------------------

-- Rule 9: one delivery row per inventory change and target channel. Ops alerts use the same table.
CREATE TABLE outbox_delivery (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_type     VARCHAR(32) NOT NULL,
    -- INVENTORY_SNAPSHOT: the channel that receives the snapshot. NULL for ops alerts.
    target_channel VARCHAR(32) REFERENCES channel (code),
    room_type_id   BIGINT REFERENCES room_type (id),
    stay_date      DATE,
    -- Values returned by the same UPDATE that changed the inventory row (rule 4).
    available      INTEGER,
    version        BIGINT,
    -- OVERBOOKING_DETECTED: the detected reservation and the fields fixed at detection time.
    reservation_id BIGINT REFERENCES reservation (id),
    payload        JSONB,
    status         VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt_count  INTEGER     NOT NULL DEFAULT 0,
    next_retry_at  TIMESTAMPTZ,
    -- clock_timestamp(), not now(): the row is written after the inventory lock wait of its
    -- transaction, and now() would stamp it with the transaction start instead.
    created_at     TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    delivered_at   TIMESTAMPTZ,
    CONSTRAINT ck_outbox_delivery_event_type
        CHECK (event_type IN ('INVENTORY_SNAPSHOT', 'OVERBOOKING_DETECTED')),
    CONSTRAINT ck_outbox_delivery_status
        CHECK (status IN ('PENDING', 'FAILED', 'DELIVERED', 'SUPERSEDED')),
    CONSTRAINT ck_outbox_delivery_snapshot CHECK (
        event_type <> 'INVENTORY_SNAPSHOT'
        OR (target_channel IS NOT NULL
            AND room_type_id IS NOT NULL
            AND stay_date IS NOT NULL
            AND available IS NOT NULL
            AND available >= 0
            AND version IS NOT NULL)
    ),
    CONSTRAINT ck_outbox_delivery_alert CHECK (
        event_type <> 'OVERBOOKING_DETECTED'
        OR (reservation_id IS NOT NULL AND payload IS NOT NULL)
    ),
    CONSTRAINT ck_outbox_delivery_attempt_count CHECK (attempt_count >= 0),
    -- The publisher polls FAILED rows whose next_retry_at has passed. Without a retry time a FAILED
    -- row would never be polled again.
    CONSTRAINT ck_outbox_delivery_failed_retry_at CHECK (status <> 'FAILED' OR next_retry_at IS NOT NULL),
    CONSTRAINT ck_outbox_delivery_delivered_at CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL))
);

-- The publisher polls PENDING rows and due FAILED rows in id order (rule 9).
CREATE INDEX ix_outbox_delivery_unpublished
    ON outbox_delivery (id)
    WHERE status IN ('PENDING', 'FAILED');

-- SUPERSEDED is decided per (target channel, room type, stay date) by a higher version (rule 9).
-- Unique because every inventory change returns a new version (rule 4): two snapshot rows with the
-- same version for one channel mean the version was not taken from the UPDATE that changed the row.
CREATE UNIQUE INDEX uq_outbox_delivery_snapshot_key
    ON outbox_delivery (target_channel, room_type_id, stay_date, version)
    WHERE event_type = 'INVENTORY_SNAPSHOT';
