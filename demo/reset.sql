-- Start state of the demo (demo/notify-overbooking.sh) on the database of compose.yaml.
--
-- TRUNCATE is a demo-only shortcut on the local database. Application code never deletes reservation
-- rows (rule 6).
--
-- The demo opens 14 days from today of the property, the days the ops screen's grid shows:
--   GN-STD-DBL 10 rooms, GN-DLX-DBL 2 rooms, GN-JNR-STE 3 rooms, GN-PRS-STE 0 rooms.
-- The notices of the demo book GN-DLX-DBL for tomorrow, so the upper types give one candidate with
-- rooms (GN-JNR-STE) and one without (GN-PRS-STE).

-- One transaction: a request that arrives meanwhile waits on the lock of TRUNCATE and then sees the
-- whole start state, never a half-seeded one (e.g. channels without inventory, which would confirm a
-- notice as not open). A failure rolls back to the data before the reset (ON_ERROR_STOP).
BEGIN;

-- Every id goes on from where it was (CONTINUE IDENTITY): a publisher batch still in flight must not
-- mark a new outbox row of a reused id delivered. The seed below refers to rows by code, not by id.
TRUNCATE TABLE outbox_delivery, reservation_stay_date, reservation, room_inventory,
               channel, room_type, property
CONTINUE IDENTITY;

-- The same reference data as the integration tests (DatabaseFixture.reset) and the load test.
INSERT INTO property (code, name) VALUES ('GN', 'Gangnam');

INSERT INTO room_type (property_id, code, name, grade)
SELECT p.id, rt.code, rt.name, rt.grade
  FROM property p
 CROSS JOIN (VALUES ('GN-STD-DBL', 'Standard Double', 1),
                    ('GN-DLX-DBL', 'Deluxe Double', 2),
                    ('GN-JNR-STE', 'Junior Suite', 3),
                    ('GN-PRS-STE', 'Presidential Suite', 4)) AS rt (code, name, grade)
 WHERE p.code = 'GN';

INSERT INTO channel (code, name, channel_type)
VALUES ('DIRECT', 'Direct booking', 'PRE_RESERVE'),
       ('PARTNER', 'Partner direct connect', 'PRE_RESERVE'),
       ('OTA_A', 'OTA A', 'NOTIFY'),
       ('OTA_B', 'OTA B', 'NOTIFY');

INSERT INTO room_inventory (room_type_id, stay_date, total)
SELECT rt.id, d::date, t.total
  FROM room_type rt
  JOIN (VALUES ('GN-STD-DBL', 10), ('GN-DLX-DBL', 2), ('GN-JNR-STE', 3), ('GN-PRS-STE', 0)) AS t (code, total)
    ON t.code = rt.code
 CROSS JOIN generate_series(:'today'::date, :'today'::date + 13, INTERVAL '1 day') AS d;

COMMIT;

SELECT (SELECT count(*) FROM room_inventory) AS inventory_rows,
       (SELECT count(*) FROM reservation)    AS reservation_rows,
       (SELECT count(*) FROM outbox_delivery) AS outbox_rows;
