// Shared parts of the k6 scripts of task 07: the create request, the result counters and the raw
// output that load-test/run.sh reads.
//
// Measurement traps of tasks/07-load-test.md that this module guards against:
// - A threshold on a metric without samples is not evaluated, so it passes. Every request adds 0 to
//   every counter, so each counter has samples and "count>0" really fails when nothing was counted.
// - This API answers a stock-based rejection with 200. Results are counted from `result` and
//   `reason` in the body, and 4xx, 5xx and transport errors are counted apart.
//
// Every response is also logged as "RESULT <channel> <key> <send> <code>", with <send> the tag
// first or resend (- without it) and <code> one of RESULT_CODES, never text of the response.
// load-test/run.sh sends the console to a file and the verify queries compare the results with the
// database key by key.

import http from 'k6/http';
import { Counter } from 'k6/metrics';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
export const ROOM_TYPE = 'GN-DLX-DBL';
export const FIRST_DATE = __ENV.FIRST_DATE || '2027-06-01';

const confirmed = new Counter('result_confirmed');
const soldOut = new Counter('result_rejected_sold_out');
const otherRejected = new Counter('result_rejected_other');
const status4xx = new Counter('status_4xx');
const status5xx = new Counter('status_5xx');
const transportErrors = new Counter('transport_errors');
const unreadable = new Counter('body_unreadable');
const bodyMismatches = new Counter('body_mismatches');

export const RESULT_CODES = ['CONFIRMED', 'SOLD_OUT', 'OTHER_REJECTED', 'HTTP_4XX', 'HTTP_5XX', 'TRANSPORT_ERROR', 'UNREADABLE'];

const COUNTERS = [confirmed, soldOut, otherRejected, status4xx, status5xx, transportErrors, unreadable, bodyMismatches];

/** The stay date [days] after [date], both as yyyy-MM-dd. */
export function plusDays(date, days) {
  const d = new Date(`${date}T00:00:00Z`);
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

/**
 * Sends one create request and counts its result under [tags]. A CONFIRMED body is compared with
 * the one body every CONFIRMED response of the key must have, and a SOLD_OUT body with the fields
 * docs/api-contract.md gives a rejection: no `status`, and `failedStayDate` the first stay date. Every
 * request of task 07 contains D = checkIn and every date opens with the same total, so D always sells
 * out first and the first failed date is checkIn. Any other field, such as an internal mark (rule 11)
 * or a null, counts as a mismatch.
 */
export function reserve(channel, key, checkIn, checkOut, tags) {
  const res = http.post(
    `${BASE_URL}/api/v1/channels/${channel}/reservations`,
    JSON.stringify({ channelReservationId: key, roomTypeCode: ROOM_TYPE, checkIn, checkOut }),
    { headers: { 'Content-Type': 'application/json' }, tags, timeout: '60s' },
  );
  COUNTERS.forEach((counter) => counter.add(0, tags));
  const code = classify(res, channel, key, checkIn, checkOut, tags);
  console.log(`RESULT ${channel} ${key} ${(tags && tags.send) || '-'} ${code}`);
  return res;
}

/** Counts the result of [res] and returns its code from RESULT_CODES. */
function classify(res, channel, key, checkIn, checkOut, tags) {
  if (res.status === 0) {
    transportErrors.add(1, tags);
    return 'TRANSPORT_ERROR';
  }
  if (res.status >= 500) {
    status5xx.add(1, tags);
    return 'HTTP_5XX';
  }
  if (res.status >= 400) {
    status4xx.add(1, tags);
    return 'HTTP_4XX';
  }
  let body;
  try {
    body = res.json();
  } catch (e) {
    unreadable.add(1, tags);
    return 'UNREADABLE';
  }
  if (body.result === 'CONFIRMED') {
    confirmed.add(1, tags);
    const expected = {
      channelCode: channel,
      channelReservationId: key,
      result: 'CONFIRMED',
      status: 'CONFIRMED',
      roomTypeCode: ROOM_TYPE,
      checkIn,
      checkOut,
    };
    if (canonical(body) !== canonical(expected)) {
      bodyMismatches.add(1, tags);
    }
    return 'CONFIRMED';
  }
  if (body.result === 'REJECTED' && body.reason === 'SOLD_OUT') {
    soldOut.add(1, tags);
    const expected = {
      channelCode: channel,
      channelReservationId: key,
      result: 'REJECTED',
      reason: 'SOLD_OUT',
      failedStayDate: checkIn,
    };
    if (canonical(body) !== canonical(expected)) {
      bodyMismatches.add(1, tags);
    }
    return 'SOLD_OUT';
  }
  if (body.result === 'REJECTED') {
    otherRejected.add(1, tags);
    return 'OTHER_REJECTED';
  }
  unreadable.add(1, tags);
  return 'UNREADABLE';
}

function canonical(value) {
  return JSON.stringify(Object.keys(value).sort().map((k) => [k, value[k]]));
}

/** Thresholds every scenario shares: no error response and every counter really counted. */
export function commonThresholds(requests) {
  return {
    http_reqs: [`count==${requests}`],
    result_confirmed: ['count>0'],
    result_rejected_other: ['count==0'],
    status_4xx: ['count==0'],
    status_5xx: ['count==0'],
    transport_errors: ['count==0'],
    body_unreadable: ['count==0'],
    body_mismatches: ['count==0'],
  };
}

function count(data, name) {
  const metric = data.metrics[name];
  return metric ? metric.values.count : 0;
}

/**
 * Writes the raw output into RESULT_DIR: the full k6 summary as JSON, the counts that the verify
 * queries take as a shell file, and a short text report on stdout.
 */
export function summary(data, extraCounts) {
  const counts = {
    K6_REQUESTS: count(data, 'http_reqs'),
    K6_CONFIRMED: count(data, 'result_confirmed'),
    K6_SOLD_OUT: count(data, 'result_rejected_sold_out'),
    K6_OTHER_REJECTED: count(data, 'result_rejected_other'),
    K6_4XX: count(data, 'status_4xx'),
    K6_5XX: count(data, 'status_5xx'),
    K6_TRANSPORT_ERRORS: count(data, 'transport_errors'),
    K6_BODY_MISMATCHES: count(data, 'body_mismatches'),
    K6_DROPPED_ITERATIONS: count(data, 'dropped_iterations'),
    ...Object.fromEntries(Object.entries(extraCounts || {}).map(([k, name]) => [k, count(data, name)])),
  };
  const duration = data.metrics.http_req_duration.values;
  const lines = [
    ...Object.entries(counts).map(([k, v]) => `${k}=${v}`),
    `K6_HTTP_REQ_DURATION_P95_MS=${duration['p(95)'].toFixed(1)}`,
    // Recorded only: the most VUs busy at once, a sign of how many requests overlapped.
    `K6_VUS_MAX_BUSY=${data.metrics.vus ? data.metrics.vus.values.max : 0}`,
  ];
  const thresholds = Object.entries(data.metrics)
    .filter(([, m]) => m.thresholds)
    .flatMap(([name, m]) => Object.entries(m.thresholds).map(([expr, t]) => `${t.ok ? 'PASS' : 'FAIL'} ${name} ${expr}`));
  const report = [
    ...lines,
    `http_req_duration avg=${duration.avg.toFixed(1)}ms p(90)=${duration['p(90)'].toFixed(1)}ms ` +
      `p(95)=${duration['p(95)'].toFixed(1)}ms max=${duration.max.toFixed(1)}ms`,
    ...thresholds,
  ].join('\n');

  const dir = __ENV.RESULT_DIR;
  const out = { stdout: `${report}\n` };
  if (dir) {
    out[`${dir}/k6-summary.json`] = JSON.stringify(data, null, 2);
    out[`${dir}/k6-counts.env`] = `${lines.join('\n')}\n`;
  }
  return out;
}
