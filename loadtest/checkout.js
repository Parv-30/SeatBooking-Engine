// Scenario D: full card checkout on one 500-seat show. Each VU is one pre-minted user and buys once:
// hold -> create booking -> wait for the reservation -> tokenize at the simulator's public connector
// -> pay -> poll until the booking is final. See README.md "Checkout run" for the stack it needs
// (loadtest override, ledger profile, a throwaway Compose project).
//
//   make loadtest SCRIPT=checkout.js VUS=50 RAMP_S=10
//
// Env: LEDGER_PUBLISHABLE_KEY (required; the pk_test_ key of the stack's env file), SEAT_URL,
//      BOOKING_URL, SIM_URL, SHOW (default: users.json; must be in pricing-loadtest.json), SEATS (500),
//      SHOW_VERSION (1), VUS (50), RAMP_S (30; VUs start at a random moment inside it),
//      MAX_SEATS (2 per booking), HOLD_ATTEMPTS (20), THINK_MS (300), POLL_MS (500),
//      FLOW_S (180; how long one booking may take to become final), USERS_FILE.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { SEAT_URL, SHOW, userForVU, intEnv, seatIds, uuid } from './lib.js';

const BOOKING_URL = __ENV.BOOKING_URL || 'http://127.0.0.1:8092';
const SIM_URL = __ENV.SIM_URL || 'http://127.0.0.1:8095';
const PUBLISHABLE_KEY = __ENV.LEDGER_PUBLISHABLE_KEY || '';
const SEATS = intEnv('SEATS', 500);
const SHOW_VERSION = intEnv('SHOW_VERSION', 1);
const VUS = intEnv('VUS', 50);
const RAMP_S = intEnv('RAMP_S', 30);
const MAX_SEATS = Math.min(intEnv('MAX_SEATS', 2), 6);
const HOLD_ATTEMPTS = intEnv('HOLD_ATTEMPTS', 20);
const THINK_MS = intEnv('THINK_MS', 300);
const POLL_MS = intEnv('POLL_MS', 500);
const FLOW_S = intEnv('FLOW_S', 180);
const SEAT_IDS = seatIds(SEATS);
const CARD = '4111111111111111'; // the simulator's always-approved test card

// Booking, Seat and Waiting Room verify against this one file during a load test. It must hold the
// Keycloak realm keys too: Booking calls Seat and Payment with real Keycloak service tokens.
const KEYS = JSON.parse(open(__ENV.JWKS_FILE || './.generated/jwks.json')).keys.length;

// Latencies in ms. create includes Booking's one inline reserve attempt; confirm runs from sending the
// pay request to the first poll that shows CONFIRMED, so it is coarse by up to POLL_MS.
const holdLatency = new Trend('hold_latency', true);
const createLatency = new Trend('create_latency', true);
const reserveWait = new Trend('reserved_latency', true); // create sent -> AWAITING_PAYMENT seen
const confirmLatency = new Trend('confirm_latency', true);
const holdSuccess = new Counter('hold_success');
const holdConflict = new Counter('hold_conflict_409');
const rateLimited = new Counter('rate_limited_429');
const overloaded = new Counter('overloaded_503');
const server5xx = new Counter('server_errors_5xx');
const unexpected = new Counter('unexpected_status');
const networkErrors = new Counter('network_errors'); // no HTTP answer at all
// Exactly one outcome_* counter is added per VU that finishes its iteration.
const outcome = {};
for (const name of ['confirmed', 'no_seats', 'failed_seats', 'failed_payment', 'expired', 'refunded',
  'hold_error', 'create_error', 'tokenize_error', 'pay_error', 'unfinished']) {
  outcome[name] = new Counter(`outcome_${name}`);
}
const FINAL = {
  CONFIRMED: 'confirmed', FAILED_SEATS_UNAVAILABLE: 'failed_seats', FAILED_PAYMENT: 'failed_payment',
  EXPIRED: 'expired', REFUNDED: 'refunded',
};

export const options = {
  scenarios: {
    checkout: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: `${RAMP_S + 2 * FLOW_S + 60}s` },
  },
  thresholds: {
    hold_latency: ['p(99)<150'],
    server_errors_5xx: ['count==0'],
    outcome_unfinished: ['count==0'],
    outcome_confirmed: ['count>0'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  if (!PUBLISHABLE_KEY) throw new Error('set LEDGER_PUBLISHABLE_KEY (from the env file of the stack under test)');
  if (KEYS < 2) throw new Error('jwks.json has no Keycloak keys: mint again with the stack\'s Keycloak running');
}

// Counts the statuses that are not the caller's fault or plan.
function note(res) {
  if (res.status === 0) networkErrors.add(1);
  else if (res.status === 429) rateLimited.add(1);
  else if (res.status === 503) overloaded.add(1);
  else if (res.status >= 500) server5xx.add(1);
}

function retryable(status) {
  return status === 0 || status === 429 || status >= 500;
}

function think() {
  sleep((THINK_MS + Math.random() * THINK_MS) / 1000);
}

function pickSeats() {
  const n = 1 + Math.floor(Math.random() * MAX_SEATS);
  const chosen = new Set();
  while (chosen.size < n) chosen.add(SEAT_IDS[Math.floor(Math.random() * SEATS)]);
  return Array.from(chosen);
}

// Returns {hold, seats}, or the outcome name that ends the iteration.
function takeHold(u) {
  for (let attempt = 0; attempt < HOLD_ATTEMPTS; attempt++) {
    const seats = pickSeats();
    const res = http.post(`${SEAT_URL}/v1/shows/${SHOW}/holds`,
      JSON.stringify({ seatIds: seats, showVersion: SHOW_VERSION }), {
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${u.token}`,
          'X-Admission-Token': u.admission, 'Idempotency-Key': uuid() },
        tags: { name: 'hold' },
      });
    if (res.status !== 0) holdLatency.add(res.timings.duration);
    if (res.status === 201) {
      holdSuccess.add(1);
      return { hold: res.json(), seats };
    }
    note(res);
    if (res.status === 409) holdConflict.add(1);
    else if (!retryable(res.status)) {
      unexpected.add(1);
      return 'hold_error';
    }
    think();
  }
  return 'no_seats';
}

// One POST with its Idempotency-Key, sent again with the same key while the answer is in doubt.
function post(url, body, headers, name, ok) {
  let res;
  for (let attempt = 0; attempt < 5; attempt++) {
    res = http.post(url, body, { headers, tags: { name } });
    if (ok.includes(res.status)) return res;
    note(res);
    if (!retryable(res.status)) break;
    think();
  }
  unexpected.add(1);
  return res;
}

// Polls until the status satisfies done() or is final; null when neither happens before deadline.
function poll(u, id, done, deadline) {
  while (Date.now() < deadline) {
    const res = http.get(`${BOOKING_URL}/v1/bookings/${id}`,
      { headers: { Authorization: `Bearer ${u.token}` }, tags: { name: 'booking_get' } });
    if (res.status === 200) {
      const status = res.json('status');
      if (done(status) || FINAL[status]) return status;
    } else {
      note(res);
    }
    sleep(POLL_MS / 1000);
  }
  return null;
}

function end(name) {
  outcome[name].add(1);
}

export default function () {
  const u = userForVU();
  sleep(Math.random() * RAMP_S);

  const held = takeHold(u);
  if (typeof held === 'string') return end(held);
  const auth = { 'Content-Type': 'application/json', Authorization: `Bearer ${u.token}` };

  const createdAt = Date.now();
  const created = post(`${BOOKING_URL}/v1/bookings`, JSON.stringify({
    showId: SHOW, showVersion: SHOW_VERSION, holdId: held.hold.holdId, fencing: held.hold.fencing,
    seatIds: held.seats,
  }), Object.assign({ 'Idempotency-Key': uuid() }, auth), 'booking_create', [201, 200]);
  if (!check(created, { 'booking created': (r) => r.status === 201 || r.status === 200 })) return end('create_error');
  createLatency.add(created.timings.duration);
  const id = created.json('bookingId');

  let status = poll(u, id, (s) => s === 'AWAITING_PAYMENT', createdAt + FLOW_S * 1000);
  if (status === null) return end('unfinished');
  if (status !== 'AWAITING_PAYMENT') return end(FINAL[status]);
  reserveWait.add(Date.now() - createdAt);

  const token = post(`${SIM_URL}/v1/card-tokens`,
    JSON.stringify({ number: CARD, expiryMonth: 12, expiryYear: 2030, cvc: '123' }),
    { 'Content-Type': 'application/json', Authorization: `Bearer ${PUBLISHABLE_KEY}` }, 'tokenize', [201]);
  if (!check(token, { 'card tokenized': (r) => r.status === 201 })) return end('tokenize_error');

  const paidAt = Date.now();
  const paid = post(`${BOOKING_URL}/v1/bookings/${id}/pay`, JSON.stringify({ cardToken: token.json('token') }),
    Object.assign({ 'Idempotency-Key': uuid() }, auth), 'booking_pay', [202]);
  if (!check(paid, { 'pay accepted': (r) => r.status === 202 })) return end('pay_error');

  status = poll(u, id, () => false, paidAt + FLOW_S * 1000);
  if (status === null) return end('unfinished');
  if (status === 'CONFIRMED') confirmLatency.add(Date.now() - paidAt);
  end(FINAL[status]);
}
