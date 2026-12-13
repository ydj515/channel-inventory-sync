-- L2 유형 혼합 초과: checks the database after the run against the criteria of tasks/07-load-test.md.
--
-- Variables (psql -v), set by load-test/run.sh:
--   first_date          stay date D (L2 books D only)
--   block_p95_limit_ms  p95 limit of the blocking delay, fixed in tasks/07-load-test.md before measuring
--   k6_requests, k6_confirmed, k6_4xx, k6_5xx, k6_transport_errors
--
-- Table k6_result (load-test/run.sh, from the RESULT lines of the k6 script): one row per response
-- with the channel, the key, - for the send, and the result code.
--
-- L2 has no cancel, so every deduction of a date takes the next version: the version a deduction
-- returned is the number of rooms sold right after it. A deduction beyond the total is an oversale.

\set QUIET on

CREATE TEMP VIEW deduction AS
SELECT s.reservation_id, r.room_type_id, s.stay_date, s.inventory_version AS version,
       c.channel_type, i.total
  FROM reservation_stay_date s
  JOIN reservation r ON r.id = s.reservation_id
  JOIN channel c ON c.code = r.channel
  JOIN room_inventory i ON i.room_type_id = r.room_type_id AND i.stay_date = s.stay_date
 WHERE s.deducted;

CREATE TEMP VIEW oversold AS
SELECT * FROM deduction WHERE version > total;

CREATE TEMP VIEW expected_detection AS
SELECT DISTINCT reservation_id FROM oversold WHERE channel_type = 'NOTIFY';

-- "대체된 전달 행": one sample per detected reservation and oversold date. For each target channel,
-- the first delivered snapshot with remainder 0 at or above the version of the oversale. The sample
-- ends at the latest of those, and stays open when any channel has none.
CREATE TEMP VIEW block_sample AS
SELECT o.reservation_id, o.stay_date, r.detected_at,
       max(z.delivered_at) AS all_blocked_at,
       count(z.delivered_at) AS channels_blocked,
       count(*) AS channels
  FROM oversold o
  JOIN reservation r ON r.id = o.reservation_id AND r.overbooked
 CROSS JOIN channel c
  LEFT JOIN LATERAL (
        SELECT min(d.delivered_at) AS delivered_at
          FROM outbox_delivery d
         WHERE d.event_type = 'INVENTORY_SNAPSHOT'
           AND d.target_channel = c.code
           AND d.room_type_id = o.room_type_id
           AND d.stay_date = o.stay_date
           AND d.version >= o.version
           AND d.available = 0
           AND d.status = 'DELIVERED'
       ) AS z ON TRUE
 GROUP BY o.reservation_id, o.stay_date, r.detected_at;

CREATE TEMP VIEW block_delay AS
SELECT extract(EPOCH FROM all_blocked_at - detected_at) * 1000 AS delay_ms
  FROM block_sample
 WHERE channels_blocked = channels;

-- The highest snapshot of every channel for D: what the channel holds at the end.
CREATE TEMP VIEW latest_snapshot AS
SELECT DISTINCT ON (o.target_channel)
       o.target_channel, o.room_type_id, o.stay_date, o.version, o.available, o.status
  FROM outbox_delivery o
 WHERE o.event_type = 'INVENTORY_SNAPSHOT' AND o.stay_date = :'first_date'::date
 ORDER BY o.target_channel, o.version DESC;

\set QUIET off

WITH checks (check_name, expected, actual) AS (
    SELECT 'k6 CONFIRMED 수 = DB 확정 예약 수',
           (SELECT count(*) FROM reservation WHERE status = 'CONFIRMED'), :k6_confirmed::bigint
    UNION ALL
    SELECT '확정 외 상태의 예약 행 수(거절은 롤백)', 0,
           (SELECT count(*) FROM reservation WHERE status <> 'CONFIRMED')
    UNION ALL
    SELECT '차감 버전이 1..n으로 이어지지 않는 날짜 수', 0,
           (SELECT count(*)
              FROM room_inventory i
             WHERE i.version <> i.sold
                OR i.sold <> (SELECT count(DISTINCT d.version) FROM deduction d WHERE d.stay_date = i.stay_date)
                OR i.sold <> (SELECT coalesce(max(d.version), 0) FROM deduction d WHERE d.stay_date = i.stay_date))
    UNION ALL
    SELECT 'D의 sold와 버전 = 차감 기록 수',
           (SELECT count(*) FROM reservation_stay_date WHERE deducted AND stay_date = :'first_date'::date),
           (SELECT sold FROM room_inventory WHERE stay_date = :'first_date'::date
               AND sold = version)
    UNION ALL
    SELECT 'D의 sold = DB 확정 예약 수', (SELECT count(*) FROM reservation WHERE status = 'CONFIRMED'),
           (SELECT sold FROM room_inventory WHERE stay_date = :'first_date'::date)
    UNION ALL
    SELECT '숙박일 행과 차감이 정확히 하나가 아닌 확정 예약 수', 0,
           (SELECT count(*)
              FROM reservation r
             WHERE r.status = 'CONFIRMED'
               AND ((SELECT count(*) FILTER (WHERE s.deducted AND s.stay_date = :'first_date'::date)
                       FROM reservation_stay_date s WHERE s.reservation_id = r.id) <> 1
                    OR (SELECT count(*) FROM reservation_stay_date s WHERE s.reservation_id = r.id) <> 1))
    UNION ALL
    SELECT '스냅샷 행이 없는 (차감 버전, 대상 채널) 조합 수', 0,
           (SELECT count(*)
              FROM room_inventory i
             CROSS JOIN generate_series(1, i.version) AS v (version)
             CROSS JOIN channel c
             WHERE NOT EXISTS (SELECT 1 FROM outbox_delivery o
                                WHERE o.event_type = 'INVENTORY_SNAPSHOT' AND o.target_channel = c.code
                                  AND o.room_type_id = i.room_type_id AND o.stay_date = i.stay_date
                                  AND o.version = v.version))
    UNION ALL
    SELECT '잔여가 GREATEST(total - 버전, 0)과 다른 스냅샷 행 수', 0,
           (SELECT count(*)
              FROM outbox_delivery o
              JOIN room_inventory i ON i.room_type_id = o.room_type_id AND i.stay_date = o.stay_date
             WHERE o.event_type = 'INVENTORY_SNAPSHOT' AND o.available <> greatest(i.total - o.version, 0))
    UNION ALL
    SELECT '사전 확보형 초과 건수', 0,
           (SELECT count(*) FROM oversold WHERE channel_type = 'PRE_RESERVE')
    UNION ALL
    SELECT '통보형 초과가 일어났는지(1이면 일어남)', 1,
           (SELECT least(count(*), 1) FROM expected_detection)
    UNION ALL
    SELECT 'OVERBOOKING_DETECTED 수 = 통보형 초과 건수',
           (SELECT count(*) FROM expected_detection),
           (SELECT count(*) FROM outbox_delivery WHERE event_type = 'OVERBOOKING_DETECTED')
    UNION ALL
    SELECT '초과했는데 표시가 없거나 초과 없이 표시된 예약 수', 0,
           (SELECT count(*)
              FROM ((SELECT reservation_id FROM expected_detection
                     EXCEPT SELECT id FROM reservation WHERE overbooked)
                    UNION ALL
                    (SELECT id FROM reservation WHERE overbooked
                     EXCEPT SELECT reservation_id FROM expected_detection)) AS diff)
    UNION ALL
    SELECT '오버부킹 표시가 있는데 감지 이벤트가 없는 예약 수', 0,
           (SELECT count(*)
              FROM reservation r
             WHERE r.overbooked
               AND NOT EXISTS (SELECT 1 FROM outbox_delivery a
                                WHERE a.event_type = 'OVERBOOKING_DETECTED' AND a.reservation_id = r.id))
    UNION ALL
    SELECT '최종 스냅샷의 잔여가 0이 아니거나 최신 버전으로 전달되지 않은 채널 수', 0,
           (SELECT count(*)
              FROM channel c
              LEFT JOIN latest_snapshot s ON s.target_channel = c.code
              LEFT JOIN room_inventory i ON i.room_type_id = s.room_type_id AND i.stay_date = s.stay_date
             WHERE s.version IS NULL OR s.available <> 0 OR s.version <> i.version OR s.status <> 'DELIVERED')
    UNION ALL
    SELECT '측정 종료 시 PENDING 또는 FAILED 전달 행 수', 0,
           (SELECT count(*) FROM outbox_delivery WHERE status IN ('PENDING', 'FAILED'))
    UNION ALL
    SELECT '차단 지연 표본 수 = 통보형 초과 건수 x 초과 날짜',
           (SELECT count(*) FROM oversold WHERE channel_type = 'NOTIFY'), (SELECT count(*) FROM block_sample)
    UNION ALL
    SELECT '전달되지 않은 차단 지연 표본 수', 0,
           (SELECT count(*) FROM block_sample WHERE channels_blocked < channels)
    UNION ALL
    SELECT '차단 지연 p95(ms)가 기준값 이하인지(1이면 이하)', 1,
           (SELECT CASE WHEN percentile_cont(0.95) WITHIN GROUP (ORDER BY delay_ms) <= :block_p95_limit_ms
                        THEN 1 ELSE 0 END
              FROM block_delay)
    UNION ALL
    SELECT 'k6 결과 기록 수 = 요청 수', :k6_requests::bigint, (SELECT count(*) FROM k6_result)
    UNION ALL
    SELECT '확정 응답을 받았는데 DB 확정 예약이 없는 키 수', 0,
           (SELECT count(*) FROM (SELECT DISTINCT channel, channel_reservation_id FROM k6_result
                                   WHERE result = 'CONFIRMED') AS k
             WHERE NOT EXISTS (SELECT 1 FROM reservation r
                                WHERE r.status = 'CONFIRMED' AND r.channel = k.channel
                                  AND r.channel_reservation_id = k.channel_reservation_id))
    UNION ALL
    SELECT 'DB 확정 예약인데 확정 응답을 받지 못한 키 수', 0,
           (SELECT count(*) FROM reservation r
             WHERE r.status = 'CONFIRMED'
               AND NOT EXISTS (SELECT 1 FROM k6_result k
                                WHERE k.result = 'CONFIRMED' AND k.channel = r.channel
                                  AND k.channel_reservation_id = r.channel_reservation_id))
    UNION ALL
    SELECT 'SOLD_OUT 응답을 받았는데 예약 행이 남은 키 수', 0,
           (SELECT count(DISTINCT (k.channel, k.channel_reservation_id)) FROM k6_result k
             WHERE k.result = 'SOLD_OUT'
               AND EXISTS (SELECT 1 FROM reservation r
                            WHERE r.channel = k.channel AND r.channel_reservation_id = k.channel_reservation_id))
    UNION ALL
    SELECT '4xx 응답 수', 0, :k6_4xx::bigint
    UNION ALL
    SELECT '5xx 응답 수', 0, :k6_5xx::bigint
    UNION ALL
    SELECT '전송 오류 수', 0, :k6_transport_errors::bigint
)
SELECT check_name, expected, actual,
       CASE WHEN expected = actual THEN 'PASS' ELSE 'FAIL' END AS result
  FROM checks;

-- Recorded only: the blocking delay of the delivered samples, and the detection delay (receipt to
-- detection) of the overbooked reservations.
SELECT 'blocking_delay_ms' AS metric, count(*) AS samples,
       round(percentile_cont(0.50) WITHIN GROUP (ORDER BY delay_ms)::numeric, 1) AS p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY delay_ms)::numeric, 1) AS p95,
       round(max(delay_ms)::numeric, 1) AS max
  FROM block_delay
UNION ALL
SELECT 'detection_delay_ms', count(*),
       round(percentile_cont(0.50) WITHIN GROUP (ORDER BY ms)::numeric, 1),
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY ms)::numeric, 1),
       round(max(ms)::numeric, 1)
  FROM (SELECT extract(EPOCH FROM detected_at - received_at) * 1000 AS ms
          FROM reservation WHERE overbooked) AS d;

SELECT c.channel_type, r.status, r.overbooked, count(*) AS reservations
  FROM reservation r JOIN channel c ON c.code = r.channel
 GROUP BY c.channel_type, r.status, r.overbooked
 ORDER BY 1, 2, 3;

SELECT event_type, status, count(*) AS rows FROM outbox_delivery GROUP BY 1, 2 ORDER BY 1, 2;

SELECT stay_date, total, sold, version FROM room_inventory ORDER BY stay_date;
