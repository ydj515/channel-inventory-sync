// L2 유형 혼합 초과 (tasks/07-load-test.md).
// 2,000 one-night create requests for D, which has 50 rooms (load-test/reset.sql), spread over the
// two pre-reserve and the two notify channels in turn. Pre-reserve requests are rejected once D is
// sold out; notify requests are always confirmed and the ones beyond the total are detected.
//
// REQUESTS and DURATION_SECONDS can be overridden only for a smoke run of the script itself.

import exec from 'k6/execution';
import { FIRST_DATE, commonThresholds, plusDays, reserve, summary } from './lib/reservation.js';

const REQUESTS = Number(__ENV.REQUESTS || 2000);
const DURATION_SECONDS = Number(__ENV.DURATION_SECONDS || 20);
const CHANNELS = [
  ['DIRECT', 'PRE_RESERVE'],
  ['OTA_A', 'NOTIFY'],
  ['PARTNER', 'PRE_RESERVE'],
  ['OTA_B', 'NOTIFY'],
];

export const options = {
  scenarios: {
    l2: {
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
    'result_confirmed{channel_type:NOTIFY}': [`count==${REQUESTS / 2}`],
    'result_rejected_sold_out{channel_type:PRE_RESERVE}': ['count>0'],
    'result_rejected_sold_out{channel_type:NOTIFY}': ['count==0'],
  },
};

export default function () {
  const i = exec.scenario.iterationInTest;
  // The arrival-rate executor starts one iteration at the very end of the duration as well.
  if (i >= REQUESTS) {
    return;
  }
  const [channel, channelType] = CHANNELS[i % CHANNELS.length];
  reserve(channel, `L2-${String(i).padStart(5, '0')}`, FIRST_DATE, plusDays(FIRST_DATE, 1), {
    channel_type: channelType,
  });
}

export function handleSummary(data) {
  return summary(data);
}
