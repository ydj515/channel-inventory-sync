-- Puts the database of mise run db:up back to the start state of one load test scenario.
-- Run by load-test/run.sh before every measurement, so that no row of an earlier run is counted.
--
-- Variables (psql -v):
--   first_date  first stay date D, e.g. 2027-06-01
--   dates       number of consecutive stay dates opened from D
--   total       rooms per stay date
--
-- TRUNCATE is a load-test-only shortcut on the local database. Application code never deletes
-- reservation rows (rule 6).

-- The delivery ids go on from the last run: a publisher batch still in flight from an earlier run must
-- not mark a new row of the same id delivered. The other ids start again at 1.
SELECT nextval(pg_get_serial_sequence('outbox_delivery', 'id')) AS next_delivery_id \gset

TRUNCATE TABLE outbox_delivery, reservation_stay_date, reservation, room_inventory,
               channel, room_type, property
RESTART IDENTITY;

SELECT setval(pg_get_serial_sequence('outbox_delivery', 'id'), :next_delivery_id, false) AS next_delivery_id;

-- The same reference data as the integration tests (DatabaseFixture.reset).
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

-- Every scenario books the one room type GN-DLX-DBL.
INSERT INTO room_inventory (room_type_id, stay_date, total)
SELECT rt.id, d::date, :total
  FROM room_type rt
 CROSS JOIN generate_series(:'first_date'::date, :'first_date'::date + (:dates - 1), INTERVAL '1 day') AS d
 WHERE rt.code = 'GN-DLX-DBL';

-- Start state, kept in the raw output of the run.
SELECT (SELECT count(*) FROM room_inventory)                    AS inventory_rows,
       (SELECT coalesce(sum(total), 0) FROM room_inventory)     AS inventory_total,
       (SELECT coalesce(sum(sold), 0) FROM room_inventory)      AS inventory_sold,
       (SELECT count(*) FROM reservation)                       AS reservation_rows,
       (SELECT count(*) FROM reservation_stay_date)             AS stay_date_rows,
       (SELECT count(*) FROM outbox_delivery)                   AS outbox_rows;
