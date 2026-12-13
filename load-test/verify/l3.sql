-- L3 중복 재전송 혼합: checks the database after the run against the criteria of tasks/07-load-test.md.
--
-- Variables (psql -v), set by load-test/run.sh:
--   k6_first_confirmed       CONFIRMED responses to first sends: the confirmed unique keys. L3 has no
--                            cancel, so a key rejected once is never confirmed later.
--   k6_body_mismatches       CONFIRMED responses whose body differs from the one body of their key
--   k6_resends, k6_resend_confirmed, k6_resend_sold_out
--                            resends and their results. l3.js resends every key whose index is 2
--                            modulo 5 exactly once (request i % 5 == 4 repeats key i - 2), so a resend
--                            must be CONFIRMED exactly when its key is confirmed in the database.
--   total                    rooms per stay date
--   k6_requests              requests k6 sent
--
-- Table k6_result (load-test/run.sh, from the RESULT lines of the k6 script): one row per response
-- with the channel, the key, first or resend, and the result code.
--   k6_4xx, k6_5xx, k6_transport_errors

WITH nights AS (
    SELECT r.id, r.check_out - r.check_in AS nights,
           count(s.stay_date) FILTER (WHERE s.deducted) AS deducted_dates,
           count(s.stay_date) AS stay_dates
      FROM reservation r
      LEFT JOIN reservation_stay_date s ON s.reservation_id = r.id
     WHERE r.status = 'CONFIRMED'
     GROUP BY r.id
),
per_date AS (
    SELECT i.stay_date, i.total, i.sold, i.version,
           (SELECT count(*) FROM reservation_stay_date s
             WHERE s.stay_date = i.stay_date AND s.deducted) AS deductions,
           (SELECT count(*) FROM reservation r
             WHERE r.status = 'CONFIRMED'
               AND i.stay_date >= r.check_in AND i.stay_date < r.check_out) AS confirmed_covering
      FROM room_inventory i
),
checks (check_name, expected, actual) AS (
    SELECT 'DB 확정 예약 수 = 재고', :total::bigint,
           (SELECT count(*) FROM reservation WHERE status = 'CONFIRMED')
    UNION ALL
    SELECT 'sold > total인 날짜 수', 0, (SELECT count(*) FROM per_date WHERE sold > total)
    UNION ALL
    SELECT '확정 응답을 받은 고유 키 수 = DB 확정 예약 수',
           (SELECT count(*) FROM reservation WHERE status = 'CONFIRMED'), :k6_first_confirmed::bigint
    UNION ALL
    SELECT '숙박일마다 한 번씩 차감되지 않은 확정 예약 수', 0,
           (SELECT count(*) FROM nights WHERE deducted_dates <> nights OR stay_dates <> nights)
    UNION ALL
    SELECT 'sold가 확정 예약의 차감 수와 다른 날짜 수', 0,
           (SELECT count(*) FROM per_date
             WHERE sold <> confirmed_covering OR sold <> deductions OR version <> deductions)
    UNION ALL
    SELECT '확정 외 상태의 예약 행 수(확정 응답을 받지 못한 키는 행 없음)', 0,
           (SELECT count(*) FROM reservation WHERE status <> 'CONFIRMED')
    UNION ALL
    SELECT '확정 예약이 아닌 행의 차감 기록 수', 0,
           (SELECT count(*)
              FROM reservation_stay_date s JOIN reservation r ON r.id = s.reservation_id
             WHERE r.status <> 'CONFIRMED')
    UNION ALL
    SELECT '같은 키의 확정 응답 중 본문이 다른 응답 수', 0, :k6_body_mismatches::bigint
    UNION ALL
    SELECT '재전송 확정 응답 수 = 재전송한 키 중 DB 확정 예약 수',
           (SELECT count(*) FROM reservation
             WHERE status = 'CONFIRMED' AND substring(channel_reservation_id FROM 4)::int % 5 = 2),
           :k6_resend_confirmed::bigint
    UNION ALL
    SELECT '재전송 SOLD_OUT 수 = 재전송 수 - 재전송 확정 수', :k6_resends::bigint - :k6_resend_confirmed::bigint,
           :k6_resend_sold_out::bigint
    UNION ALL
    SELECT '스냅샷 행이 없는 (날짜, 차감 버전, 대상 채널) 조합 수', 0,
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
    SELECT '첫 전송과 재전송의 결과가 다른 키 수', 0,
           (SELECT count(*) FROM (SELECT 1 FROM k6_result
                                   GROUP BY channel, channel_reservation_id HAVING count(DISTINCT result) > 1) AS k)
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

-- Recorded only, not judged.
SELECT stay_date, total, sold, version, deductions, confirmed_covering
  FROM (SELECT i.stay_date, i.total, i.sold, i.version,
               (SELECT count(*) FROM reservation_stay_date s
                 WHERE s.stay_date = i.stay_date AND s.deducted) AS deductions,
               (SELECT count(*) FROM reservation r
                 WHERE r.status = 'CONFIRMED'
                   AND i.stay_date >= r.check_in AND i.stay_date < r.check_out) AS confirmed_covering
          FROM room_inventory i) AS d
 ORDER BY stay_date;
