// L3 중복 재전송 혼합 (tasks/07-load-test.md).
// The L1 load (5,000 requests in 30 seconds, 100 rooms on D and D+1) where every fifth request is a
// resend: it repeats the key, channel and stay of the first send two requests earlier, with the same
// body. A resend may reach the server while its first send is still running.
//
// Resends are tagged send:resend and counted apart: a resend of a confirmed key is CONFIRMED too, so
// the unique confirmed keys are the CONFIRMED responses to first sends.
//
// REQUESTS and DURATION_SECONDS can be overridden only for a smoke run of the script itself.

import exec from 'k6/execution';
import { FIRST_DATE, commonThresholds, plusDays, reserve, summary } from './lib/reservation.js';

const REQUESTS = Number(__ENV.REQUESTS || 5000);
const DURATION_SECONDS = Number(__ENV.DURATION_SECONDS || 30);
const CHANNELS = ['DIRECT', 'PARTNER'];

export const options = {
  scenarios: {
    l3: {
      executor: 'constant-arrival-rate',
      rate: REQUESTS,
      timeUnit: `${DURATION_SECONDS}s`,
      duration: `${DURATION_SECONDS}s`,
      preAllocatedVUs: 300,
      maxVUs: 2000,
    },
  },
  thresholds: {
    ...commonThresholds(REQUESTS),
    'result_confirmed{send:first}': ['count>0'],
    'result_confirmed{send:resend}': ['count>0'],
    'http_reqs{send:resend}': [`count==${Math.floor(REQUESTS / 5)}`],
    // Defined so that the summary carries the resend sold-out count for the verify query.
    'result_rejected_sold_out{send:resend}': ['count>=0'],
  },
};

export default function () {
  const i = exec.scenario.iterationInTest;
  // The arrival-rate executor starts one iteration at the very end of the duration as well.
  if (i >= REQUESTS) {
    return;
  }
  const resend = i % 5 === 4;
  const key = resend ? i - 2 : i;
  const nights = Math.floor(key / 2) % 2 === 0 ? 1 : 2;
  reserve(CHANNELS[key % 2], `L3-${String(key).padStart(5, '0')}`, FIRST_DATE, plusDays(FIRST_DATE, nights), {
    send: resend ? 'resend' : 'first',
  });
}

export function handleSummary(data) {
  return summary(data, {
    K6_FIRST_CONFIRMED: 'result_confirmed{send:first}',
    K6_RESEND_CONFIRMED: 'result_confirmed{send:resend}',
    K6_RESEND_SOLD_OUT: 'result_rejected_sold_out{send:resend}',
    K6_RESENDS: 'http_reqs{send:resend}',
  });
}
