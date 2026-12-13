#!/usr/bin/env bash
# Creates the situation of "통보형 초과 감지와 알림" for the ops screen (task 06):
#
#   demo/notify-overbooking.sh
#
# 1. resets the database of compose.yaml to the demo start state (demo/reset.sql). This deletes every
#    reservation, inventory and outbox row of that database.
# 2. sends 5 notices of OTA_A and OTA_B at once for tomorrow's GN-DLX-DBL, which has 2 rooms left.
#    All 5 are confirmed and the last 3 are detected as overbooked.
# 3. waits until the publisher has delivered every outbox row, then prints the metrics.
#
# Afterwards http://localhost:28080/ops shows 3 alerts. Needs `docker compose up` (the postgres and app
# services) running. BASE_URL overrides the app address.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE_URL="${BASE_URL:-http://localhost:28080}"
TIME_ZONE="${TZ:-Asia/Seoul}"
DRAIN_TIMEOUT_SECONDS="${DRAIN_TIMEOUT_SECONDS:-30}"

psql_db() {
  docker compose -f "$ROOT/compose.yaml" exec -T postgres \
    psql -U "${POSTGRES_USER:-reservation}" -d "${POSTGRES_DB:-reservation}" -v ON_ERROR_STOP=1 "$@"
}

if ! curl -s -o /dev/null --max-time 5 "$BASE_URL/api/v1/ops/metrics"; then
  echo "the app does not answer at $BASE_URL: start it with docker compose up" >&2
  exit 1
fi

today="$(psql_db -tA -c "SELECT (now() AT TIME ZONE '$TIME_ZONE')::date")"
night="$(psql_db -tA -c "SELECT '$today'::date + 1")"
check_out="$(psql_db -tA -c "SELECT '$today'::date + 2")"

echo "== reset (today $today, notices for $night)"
psql_db -v today="$today" -f - < "$ROOT/demo/reset.sql"

echo "== 5 notices at once for GN-DLX-DBL $night (2 rooms left)"
responses="$(mktemp -d)"
trap 'rm -rf "$responses"' EXIT
pids=()
for n in 1 2 3 4 5; do
  channel=OTA_A
  (( n % 2 == 0 )) && channel=OTA_B
  key="N-000$n"
  curl -sS -o "$responses/$n.json" -w '%{http_code}' --max-time 30 \
    -H 'Content-Type: application/json' \
    -d "{\"channelReservationId\":\"$key\",\"roomTypeCode\":\"GN-DLX-DBL\",\"checkIn\":\"$night\",\"checkOut\":\"$check_out\"}" \
    "$BASE_URL/api/v1/channels/$channel/reservations" > "$responses/$n.status" &
  pids+=("$!")
done
# A notice is always received (channel type NOTIFY): every one must be a confirmed 200.
failed=0
for n in 1 2 3 4 5; do
  wait "${pids[$((n - 1))]}" || { echo "notice $n: request failed" >&2; failed=1; continue; }
  status="$(cat "$responses/$n.status")"
  body="$(cat "$responses/$n.json")"
  echo "$status $body"
  if [[ "$status" != 200 || "$body" != *'"result":"CONFIRMED"'* ]]; then
    echo "notice $n: expected 200 CONFIRMED" >&2
    failed=1
  fi
done
(( failed == 0 )) || exit 1

echo "== waiting for the publisher"
deadline=$((SECONDS + DRAIN_TIMEOUT_SECONDS))
while :; do
  left="$(psql_db -tA -c "SELECT count(*) FROM outbox_delivery WHERE status IN ('PENDING', 'FAILED')")"
  [[ "$left" == 0 ]] && break
  if (( SECONDS >= deadline )); then
    echo "$left outbox rows are still not delivered after ${DRAIN_TIMEOUT_SECONDS}s" >&2
    exit 1
  fi
  sleep 1
done

psql_db -c "SELECT channel, channel_reservation_id, status, overbooked FROM reservation ORDER BY id"

# The situation of the scenario: 5 confirmed, 3 overbooked with one alert each, 5 rooms sold of 2.
actual="$(psql_db -tA -F ' ' -c "
  SELECT (SELECT count(*) FROM reservation WHERE status = 'CONFIRMED'),
         (SELECT count(*) FROM reservation WHERE overbooked),
         (SELECT count(*) FROM outbox_delivery WHERE event_type = 'OVERBOOKING_DETECTED'),
         (SELECT i.sold FROM room_inventory i JOIN room_type rt ON rt.id = i.room_type_id
           WHERE rt.code = 'GN-DLX-DBL' AND i.stay_date = '$night')")"
if [[ "$actual" != "5 3 3 5" ]]; then
  echo "expected confirmed overbooked alerts sold = 5 3 3 5, got $actual" >&2
  exit 1
fi
echo "== metrics"
curl -s "$BASE_URL/api/v1/ops/metrics"
echo
echo "open $BASE_URL/ops"
