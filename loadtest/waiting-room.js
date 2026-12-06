// Scenario C: N users (default 10,000) join one show's queue and poll until admitted.
//
//   k6 run -e VUS=10000 -e WR_SHOW=<uuid> loadtest/waiting-room.js
//
// Asserts (a) FIFO position monotonicity: for every user the reported position never
// increases between polls (people ahead only leave), counted in position_regressions;
// (b) the admission rate, measured from the first to the last admission, is within
// +-10% of ADMIT_PER_SEC (the Waiting Room's configured value; default 50). (b) is
// evaluated in handleSummary and printed as ADMISSION RATE: PASS|FAIL (k6 cannot fail
// a run from handleSummary); set SUMMARY_OUT=<file> to also write the JSON summary.
//
// Use a show that no other run has used recently: the queue is per show.
// Env: WR_URL, WR_SHOW (default: users.json show), VUS (10000), ADMIT_PER_SEC (50),
//      POLL_MS (1000; the heartbeat TTL is 15 s, so keep it well under), MAX_WAIT_S, USERS_FILE.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { WR_URL, meta, userForVU, intEnv } from './lib.js';

const SHOW = __ENV.WR_SHOW || __ENV.SHOW || meta.show;
const VUS = intEnv('VUS', 10000);
const ADMIT_PER_SEC = intEnv('ADMIT_PER_SEC', 50);
const POLL_MS = intEnv('POLL_MS', 1000);
const MAX_WAIT_S = intEnv('MAX_WAIT_S', Math.ceil(VUS / ADMIT_PER_SEC) + 120);

const joined = new Counter('queue_joined');
const admitted = new Counter('queue_admitted');
const regressions = new Counter('position_regressions');
const joinErrors = new Counter('join_errors');
const server5xx = new Counter('server_errors_5xx');
const admittedAt = new Trend('admitted_at_ms'); // epoch ms of each admission
const waitS = new Trend('admission_wait_s');

export const options = {
  scenarios: {
    queue: {
      executor: 'per-vu-iterations',
      vus: VUS,
      iterations: 1,
      maxDuration: `${MAX_WAIT_S + 60}s`,
    },
  },
  thresholds: {
    position_regressions: ['count==0'],
    server_errors_5xx: ['count==0'],
    join_errors: ['count==0'],
    queue_admitted: [`count==${VUS}`],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export default function () {
  const u = userForVU();
  const headers = { 'Content-Type': 'application/json', Authorization: `Bearer ${u.token}` };
  const url = `${WR_URL}/v1/shows/${SHOW}/queue`;
  // spread the join burst a little so one user-side rate limit window is not the test
  sleep(Math.random() * 5);
  const t0 = Date.now();
  let r = http.post(url, null, { headers, tags: { op: 'join' } });
  if (r.status >= 500) server5xx.add(1);
  if (!check(r, { 'join is 200': (x) => x.status === 200 })) {
    joinErrors.add(1);
    return;
  }
  joined.add(1);
  let last = Infinity;
  while (true) {
    const b = r.json();
    if (b.admitted) {
      admitted.add(1);
      admittedAt.add(Date.now());
      waitS.add((Date.now() - t0) / 1000);
      check(r, { 'admission token present': () => typeof b.admissionToken === 'string' && b.admissionToken.length > 0 });
      return;
    }
    if (b.position > last) regressions.add(1);
    last = b.position;
    if ((Date.now() - t0) / 1000 > MAX_WAIT_S) return;
    sleep(POLL_MS / 1000);
    r = http.get(`${url}/me`, { headers, tags: { op: 'poll' } });
    if (r.status >= 500) server5xx.add(1);
    if (r.status !== 200) {
      joinErrors.add(1);
      return;
    }
  }
}

export function handleSummary(data) {
  const m = data.metrics;
  const n = m.queue_admitted ? m.queue_admitted.values.count : 0;
  const at = m.admitted_at_ms ? m.admitted_at_ms.values : null;
  let verdict = 'ADMISSION RATE: FAIL (no admissions)';
  if (at && n > 1 && at.max > at.min) {
    const rate = (n - 1) / ((at.max - at.min) / 1000);
    const lo = ADMIT_PER_SEC * 0.9, hi = ADMIT_PER_SEC * 1.1;
    verdict = `ADMISSION RATE: ${rate >= lo && rate <= hi ? 'PASS' : 'FAIL'} measured ${rate.toFixed(1)}/s, configured ${ADMIT_PER_SEC}/s (allowed ${lo.toFixed(1)}-${hi.toFixed(1)})`;
  }
  const out = { stdout: `\n${verdict}\n` };
  if (__ENV.SUMMARY_OUT) out[__ENV.SUMMARY_OUT] = JSON.stringify(data, null, 2);
  return out;
}
