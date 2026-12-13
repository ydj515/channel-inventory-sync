// L1 사전 확보형 폭주 (tasks/07-load-test.md).
// 5,000 create requests in 30 seconds on the two pre-reserve channels. D and D+1 have 100 rooms each
// (load-test/reset.sql). Half of the requests book D for one night, half D to D+1, so every request
// contains D: exactly 100 are confirmed and every other one is rejected with SOLD_OUT.
//
// REQUESTS, DURATION_SECONDS and TOTAL can be overridden only for a smoke run of the script itself,
// and by the supplementary run L1B of load-test/run.sh.

import exec from 'k6/execution';
import { FIRST_DATE, commonThresholds, plusDays, reserve, summary } from './lib/reservation.js';

const REQUESTS = Number(__ENV.REQUESTS || 5000);
const DURATION_SECONDS = Number(__ENV.DURATION_SECONDS || 30);
const TOTAL = Number(__ENV.TOTAL || 100);
// L1B sends 2,500 requests a second: VUs created during the run come too late and iterations drop.
const PRE_ALLOCATED_VUS = Number(__ENV.PRE_ALLOCATED_VUS || 300);
const CHANNELS = ['DIRECT', 'PARTNER'];

export const options = {
  scenarios: {
    l1: {
      executor: 'constant-arrival-rate',
      rate: REQUESTS,
      timeUnit: `${DURATION_SECONDS}s`,
      duration: `${DURATION_SECONDS}s`,
      preAllocatedVUs: PRE_ALLOCATED_VUS,
      maxVUs: Math.max(2000, PRE_ALLOCATED_VUS),
    },
  },
  thresholds: {
    ...commonThresholds(REQUESTS),
    result_confirmed: ['count>0', `count==${TOTAL}`],
    result_rejected_sold_out: ['count>0', `count==${REQUESTS - TOTAL}`],
  },
};

export default function () {
  const i = exec.scenario.iterationInTest;
  // The arrival-rate executor starts one iteration at the very end of the duration as well.
  if (i >= REQUESTS) {
    return;
  }
  const nights = Math.floor(i / 2) % 2 === 0 ? 1 : 2;
  reserve(CHANNELS[i % 2], `L1-${String(i).padStart(5, '0')}`, FIRST_DATE, plusDays(FIRST_DATE, nights), {
    nights: String(nights),
  });
}

export function handleSummary(data) {
  return summary(data);
}
