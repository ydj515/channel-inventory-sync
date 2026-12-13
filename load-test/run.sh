#!/usr/bin/env bash
# Runs one load test scenario of tasks/07-load-test.md and keeps its raw output.
#
#   load-test/run.sh <L1|L1B|L2|L3>      (mise run load <L1|L1B|L2|L3>)
#
# L1B is the supplementary run of tasks/07-load-test.md: the L1 script and checks with all 5,000
# requests sent within 2 seconds, so that requests really contend for the inventory rows.
#
# Needs the PostgreSQL of `mise run db:up` and the app of `mise run load:app` running. Steps:
#   1. reset the inventory and reservations (load-test/reset.sql) and keep the start counts
#   2. run the k6 script of the scenario
#   3. wait until the publisher has no PENDING or FAILED row left, at most DRAIN_TIMEOUT_SECONDS
#   4. count the deadlock retries the app logged during the run; while k6 runs, sample every 0.1 s how
#      many app connections are active and how many wait for a lock (recorded only)
#   5. run the verify queries of the scenario
#
# Raw output goes to load-test/results/<scenario>-<time>/ (RESULT_ROOT overrides the parent). The
# script exits non-zero when a k6 threshold or a verify check fails.
set -euo pipefail

SCENARIO="${1:?usage: load-test/run.sh <L1|L1B|L2|L3>}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LOAD="$ROOT/load-test"
BASE_URL="${BASE_URL:-http://localhost:8080}"
FIRST_DATE="${FIRST_DATE:-2027-06-01}"
DRAIN_TIMEOUT_SECONDS="${DRAIN_TIMEOUT_SECONDS:-120}"
APP_LOG="${APP_LOG:-$ROOT/build/load-test/app.log}"
# Fixed in tasks/07-load-test.md before measuring; see the L2 row of the criteria table.
BLOCK_P95_LIMIT_MS="${BLOCK_P95_LIMIT_MS:-5000}"

K6_ENV=()
K6_ARGS=()
case "$SCENARIO" in
  L1 | L3) DATES=2 TOTAL=100 DURATION_SECONDS=30 ;;
  L1B) DATES=2 TOTAL=100 DURATION_SECONDS=2 K6_ENV=(-e REQUESTS=5000 -e DURATION_SECONDS=2 -e PRE_ALLOCATED_VUS=1500) ;;
  L2) DATES=1 TOTAL=50 DURATION_SECONDS=20 ;;
  *) echo "unknown scenario: $SCENARIO" >&2; exit 2 ;;
esac
# L1B runs the script and the verify query of L1.
lower="$(echo "${SCENARIO%B}" | tr '[:upper:]' '[:lower:]')"

RESULT_DIR="${RESULT_ROOT:-$LOAD/results}/$SCENARIO-$(date '+%Y%m%d-%H%M%S')"
mkdir -p "$RESULT_DIR"
# The scripts log one line per response; the raw console stays out of the results, only its RESULT
# lines are kept (k6-results.txt).
CONSOLE_LOG="$(mktemp)"
trap 'rm -f "$CONSOLE_LOG"' EXIT
K6_ARGS=(--console-output="$CONSOLE_LOG")

psql_db() {
  docker compose -f "$ROOT/compose.yaml" exec -T postgres \
    psql -U "${POSTGRES_USER:-reservation}" -d "${POSTGRES_DB:-reservation}" -v ON_ERROR_STOP=1 "$@"
}
scalar() { psql_db -tA -c "$1"; }

if ! curl -s -o /dev/null --max-time 5 "$BASE_URL/"; then
  echo "the app does not answer at $BASE_URL: start it with mise run load:app" >&2
  exit 1
fi

{
  echo "scenario=$SCENARIO"
  echo "started_at=$(date '+%Y-%m-%dT%H:%M:%S%z')"
  echo "commit=$(git -C "$ROOT" rev-parse --short HEAD)$(git -C "$ROOT" diff --quiet HEAD -- || echo '-dirty')"
  echo "k6=$(k6 version | head -1)"
  echo "cpu=$(sysctl -n machdep.cpu.brand_string 2>/dev/null || uname -m), cores=$(sysctl -n hw.ncpu 2>/dev/null || nproc)"
  echo "memory_bytes=$(sysctl -n hw.memsize 2>/dev/null || free -b | awk '/Mem:/ {print $2}')"
  echo "postgres=$(scalar 'SHOW server_version')"
  # Hikari keeps the whole pool open, so the open JDBC connections are the pool size.
  echo "app_db_connections=$(scalar "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND application_name = 'PostgreSQL JDBC Driver'")"
  echo "publisher_poll_interval=1s (mise run load:app)"
  echo "first_date=$FIRST_DATE dates=$DATES total=$TOTAL"
} > "$RESULT_DIR/env.txt"

echo "== reset"
psql_db -v first_date="$FIRST_DATE" -v dates="$DATES" -v total="$TOTAL" -f - < "$LOAD/reset.sql" \
  | tee "$RESULT_DIR/reset.txt"

log_offset=0
[[ -f "$APP_LOG" ]] && log_offset=$(wc -c < "$APP_LOG")

# One line "<lock waits> <active>" per sample of the app's connections, for the k6 run and 3 s more.
# Recorded only: a sign of how many requests really overlapped and contended for a row lock.
printf '%s\n' "SELECT count(*) FILTER (WHERE wait_event_type = 'Lock') || ' ' || count(*) FILTER (WHERE state = 'active')
  FROM pg_stat_activity
 WHERE datname = current_database() AND application_name = 'PostgreSQL JDBC Driver'
\\watch i=0.1 c=$(( (DURATION_SECONDS + 3) * 10 ))" \
  | psql_db -tA -P pager=off -f - > "$RESULT_DIR/db-activity.txt" 2>&1 &
sampler=$!

echo "== k6 $SCENARIO"
set +e
k6 run --quiet ${K6_ARGS[@]+"${K6_ARGS[@]}"} -e BASE_URL="$BASE_URL" -e FIRST_DATE="$FIRST_DATE" -e RESULT_DIR="$RESULT_DIR" \
  ${K6_ENV[@]+"${K6_ENV[@]}"} "$LOAD/$lower.js" 2>&1 | tee "$RESULT_DIR/k6-output.txt"
k6_status=${PIPESTATUS[0]}
set -e
echo "k6_exit=$k6_status" >> "$RESULT_DIR/env.txt"
set +e
wait "$sampler"
awk 'NF == 2 { n++; if ($1 > l) l = $1; if ($2 > a) a = $2 }
     END { printf "db_samples=%d db_lock_waits_max=%d db_active_max=%d\n", n, l, a }' \
  "$RESULT_DIR/db-activity.txt" | tee -a "$RESULT_DIR/env.txt"
set -e

echo "== drain"
drain_started=$(date +%s)
while :; do
  left=$(scalar "SELECT count(*) FROM outbox_delivery WHERE status IN ('PENDING', 'FAILED')")
  waited=$(( $(date +%s) - drain_started ))
  if [[ "$left" == 0 || $waited -ge $DRAIN_TIMEOUT_SECONDS ]]; then break; fi
  sleep 1
done
echo "drain_left=$left drain_waited_seconds=$waited" | tee -a "$RESULT_DIR/env.txt"

# Counted only from the part of the log written during the run. A missing, truncated or silent log
# (the app logs every delivered snapshot) leaves the count unknown instead of 0.
log_size=0
[[ -f "$APP_LOG" ]] && log_size=$(wc -c < "$APP_LOG")
if [[ ! -f "$APP_LOG" || $log_size -le $log_offset ]]; then
  deadlock_retries="unavailable (log $APP_LOG missing or not written during the run)"
else
  deadlock_retries=$(tail -c +"$((log_offset + 1))" "$APP_LOG" | grep -c 'Deadlock in attempt' || true)
fi
echo "deadlock_retries=$deadlock_retries app_log_bytes_read=$((log_size - log_offset))" | tee -a "$RESULT_DIR/env.txt"
echo "finished_at=$(date '+%Y-%m-%dT%H:%M:%S%z')" >> "$RESULT_DIR/env.txt"

# shellcheck disable=SC1091
source "$RESULT_DIR/k6-counts.env"

# Per response results as a temporary table k6_result for the verify queries: "<channel> <key> <send>
# <code>". Only lines of exactly that form become rows, so no text of a response reaches the SQL; any
# other RESULT line is counted as invalid and fails the run (the row count check fails as well).
RESULT_LINE='^(DIRECT|PARTNER|OTA_A|OTA_B) L[0-9]-[0-9]{5} (first|resend|-) (CONFIRMED|SOLD_OUT|OTHER_REJECTED|HTTP_4XX|HTTP_5XX|TRANSPORT_ERROR|UNREADABLE)$'
grep -o 'msg="RESULT [^"]*"' "$CONSOLE_LOG" | sed -e 's/^msg="RESULT //' -e 's/"$//' > "$RESULT_DIR/k6-results.txt" || true
invalid_results=$(grep -cvE "$RESULT_LINE" "$RESULT_DIR/k6-results.txt" || true)
echo "k6_result_lines=$(wc -l < "$RESULT_DIR/k6-results.txt" | tr -d ' ') invalid_result_lines=$invalid_results" \
  | tee -a "$RESULT_DIR/env.txt"
PRELUDE="$RESULT_DIR/.prelude.sql"
{
  echo '\set QUIET on'
  echo 'CREATE TEMP TABLE k6_result (channel text, channel_reservation_id text, send text, result text);'
  grep -E "$RESULT_LINE" "$RESULT_DIR/k6-results.txt" \
    | awk '{ printf "INSERT INTO k6_result VALUES (\x27%s\x27, \x27%s\x27, \x27%s\x27, \x27%s\x27);\n", $1, $2, $3, $4 }'
  echo '\set QUIET off'
} > "$PRELUDE"

echo "== verify"
cat "$PRELUDE" "$LOAD/verify/$lower.sql" | psql_db -v first_date="$FIRST_DATE" -v total="$TOTAL" -v block_p95_limit_ms="$BLOCK_P95_LIMIT_MS" \
  -v k6_requests="$K6_REQUESTS" -v k6_confirmed="$K6_CONFIRMED" -v k6_sold_out="$K6_SOLD_OUT" \
  -v k6_first_confirmed="${K6_FIRST_CONFIRMED:-0}" -v k6_body_mismatches="$K6_BODY_MISMATCHES" \
  -v k6_resends="${K6_RESENDS:-0}" -v k6_resend_confirmed="${K6_RESEND_CONFIRMED:-0}" \
  -v k6_resend_sold_out="${K6_RESEND_SOLD_OUT:-0}" \
  -v k6_4xx="$K6_4XX" -v k6_5xx="$K6_5XX" -v k6_transport_errors="$K6_TRANSPORT_ERRORS" \
  -f - | tee "$RESULT_DIR/verify.txt"
rm -f "$PRELUDE"

# Every check row of a verify query ends with PASS or FAIL.
failed_checks=$(grep -cE '\| FAIL$' "$RESULT_DIR/verify.txt" || true)
echo "verify_failed_checks=$failed_checks" | tee -a "$RESULT_DIR/env.txt"
echo "raw output: $RESULT_DIR"

# A delivery row still PENDING or FAILED after the drain wait fails the run in every scenario.
if [[ "$k6_status" != 0 || "$failed_checks" != 0 || "$left" != 0 || "$invalid_results" != 0 ]]; then
  exit 1
fi
