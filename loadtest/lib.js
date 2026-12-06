// Shared helpers for the k6 scripts. Everything is configured through -e / environment variables.
import { SharedArray } from 'k6/data';

export const SEAT_URL = __ENV.SEAT_URL || 'http://127.0.0.1:8090';
export const WR_URL = __ENV.WR_URL || 'http://127.0.0.1:8091';
const USERS_FILE = __ENV.USERS_FILE || './.generated/users.json'; // relative to the script file

// users.json is parsed once per run and shared by all VUs (it is several MB at 10k users).
export const users = new SharedArray('users', () => JSON.parse(open(USERS_FILE)).users);
export const meta = new SharedArray('meta', () => {
  const d = JSON.parse(open(USERS_FILE));
  return [{ show: d.show, service: d.service }];
})[0];

export const SHOW = __ENV.SHOW || meta.show;

export function userForVU() {
  if (__VU > users.length) {
    throw new Error(`VU ${__VU} has no user: users.json has ${users.length}; run the minter with -users >= peak VUs`);
  }
  return users[__VU - 1];
}

export function intEnv(name, def) {
  const v = parseInt(__ENV[name] || '', 10);
  return Number.isFinite(v) && v > 0 ? v : def;
}

// Same ids as Seat's layout.GenerateSeatIDs(n, 20): A1..A20, B1.. (spreadsheet-style rows).
export function seatIds(n) {
  const rowLabel = (r) => {
    let s = '';
    for (r++; r > 0; r = Math.floor((r - 1) / 26)) s = String.fromCharCode(65 + ((r - 1) % 26)) + s;
    return s;
  };
  const out = [];
  for (let i = 0; i < n; i++) out.push(rowLabel(Math.floor(i / 20)) + ((i % 20) + 1));
  return out;
}

export function uuid() {
  const h = '0123456789abcdef';
  let s = '';
  for (let i = 0; i < 36; i++) {
    if (i === 8 || i === 13 || i === 18 || i === 23) s += '-';
    else if (i === 14) s += '4';
    else if (i === 19) s += h[8 + Math.floor(Math.random() * 4)];
    else s += h[Math.floor(Math.random() * 16)];
  }
  return s;
}
