// Scenario B: spike on one hot show (~500 seats). Each VU is one pre-minted user.
//
//   make loadtest                 (VUS=1000 by default for safety; VUS=10000 for the spike)
//   k6 run -e VUS=50 -e RAMP_S=10 -e HOLD_S=20 loadtest/hot-show.js
//
// Per iteration: pick 1-3 seats (skewed to a hot core), POST a hold with the user's
// admission token; on 201 call the internal Reserve with the service token (and
// Confirm when CONFIRM=1), after which the user is done. Contention and errors are
// counted separately so that 409 conflicts are never mixed with failures.
//
// Env: SEAT_URL, SHOW (default: users.json), SEATS (500), SHOW_VERSION (1),
//      VUS (peak, 1000), MID_VUS (1000 or VUS), RAMP_S (120), HOLD_S (60),
//      THINK_MS (retry pause, 300), CONFIRM (0|1), USERS_FILE.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { SEAT_URL, SHOW, meta, userForVU, intEnv, seatIds, uuid } from './lib.js';

const SEATS = intEnv('SEATS', 500);
const SHOW_VERSION = intEnv('SHOW_VERSION', 1);
const PEAK = intEnv('VUS', 1000);
const MID = Math.min(intEnv('MID_VUS', 1000), PEAK);
const RAMP_S = intEnv('RAMP_S', 120);
const HOLD_S = intEnv('HOLD_S', 60);
const THINK_MS = intEnv('THINK_MS', 300);
const CONFIRM = __ENV.CONFIRM === '1';
const SEAT_IDS = seatIds(SEATS);

const holdSuccess = new Counter('hold_success');
const holdConflict = new Counter('hold_conflict_409');
const rateLimited = new Counter('rate_limited_429');
const overloaded = new Counter('overloaded_503');
const server5xx = new Counter('server_errors_5xx');
const unexpected = new Counter('unexpected_status');
const holdLatency = new Trend('hold_latency', true);
const reserveOK = new Counter('reserve_success');
const reserveFail = new Counter('reserve_failed');
const confirmOK = new Counter('confirm_success');

export const options = {
  scenarios: {
    spike: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: `${Math.ceil(RAMP_S / 2)}s`, target: MID },
        { duration: `${RAMP_S}s`, target: PEAK },
        { duration: `${HOLD_S}s`, target: PEAK },
        { duration: '10s', target: 0 },
      ],
      gracefulRampDown: '15s',
    },
  },
  thresholds: {
    hold_latency: ['p(99)<150'],
    server_errors_5xx: ['count==0'],
    checks: ['rate==1'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

// Skew: index = floor(N * u^3) puts about half of all picks on the first ~12% of seats.
function pickSeats() {
  const n = 1 + Math.floor(Math.random() * 3);
  const chosen = new Set();
  for (let guard = 0; chosen.size < n && guard < 20; guard++) {
    chosen.add(SEAT_IDS[Math.floor(SEATS * Math.pow(Math.random(), 3))]);
  }
  return Array.from(chosen);
}

let done = false; // VU-local: this user already owns a reservation

export default function () {
  if (done) {
    sleep(5);
    return;
  }
  const u = userForVU();
  const res = http.post(`${SEAT_URL}/v1/shows/${SHOW}/holds`,
    JSON.stringify({ seatIds: pickSeats(), showVersion: SHOW_VERSION }), {
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${u.token}`,
        'X-Admission-Token': u.admission, 'Idempotency-Key': uuid() },
      tags: { op: 'hold' },
    });
  holdLatency.add(res.timings.duration);
  const s = res.status;
  if (s === 201) holdSuccess.add(1);
  else if (s === 409) holdConflict.add(1);
  else if (s === 429) rateLimited.add(1);
  else if (s === 503) overloaded.add(1);
  else if (s >= 500) server5xx.add(1);
  else unexpected.add(1);
  check(res, { 'hold status is 201/409/429/503': (r) => [201, 409, 429, 503].includes(r.status) });

  if (s !== 201) {
    sleep((THINK_MS + Math.random() * THINK_MS) / 1000);
    return;
  }
  done = true;
  const hold = res.json();
  const svcHeaders = { 'Content-Type': 'application/json', Authorization: `Bearer ${meta.service}` };
  const bookingId = `lt-${uuid()}`;
  const r = http.post(`${SEAT_URL}/internal/v1/reservations`, JSON.stringify({
    bookingId, showId: SHOW, holdId: hold.holdId, userId: u.id, showVersion: SHOW_VERSION,
    fencing: hold.fencing, deadline: new Date(Date.now() + 10 * 60 * 1000).toISOString(),
  }), { headers: svcHeaders, tags: { op: 'reserve' } });
  if (r.status !== 200) {
    reserveFail.add(1);
    if (r.status >= 500) server5xx.add(1);
    check(r, { 'reserve is 200': () => false });
    return;
  }
  reserveOK.add(1);
  check(r, { 'reserve is 200': () => true });
  if (!CONFIRM) return;
  const versions = {};
  for (const st of r.json().seats) versions[st.seatId] = st.ownershipVersion;
  const c = http.post(`${SEAT_URL}/internal/v1/reservations/${bookingId}/confirm`,
    JSON.stringify({ ownershipVersions: versions }), { headers: svcHeaders, tags: { op: 'confirm' } });
  if (c.status === 200) confirmOK.add(1);
  else if (c.status >= 500) server5xx.add(1);
  check(c, { 'confirm is 200': (x) => x.status === 200 });
}
