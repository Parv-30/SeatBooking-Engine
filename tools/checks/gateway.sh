#!/usr/bin/env bash
# Gateway smoke check: readiness, open browsing, the token rule, one route per service, hidden paths, CORS,
# the live feed's WebSocket upgrade and the rate limit.
. "$(dirname "$0")/../lib.sh"
echo "gateway:"

SITE=http://localhost:5173

http GET "$GATEWAY_URL/actuator/health/readiness"
assert_eq "readiness is 200" "200" "$HTTP_CODE"
http GET "$GATEWAY_URL/v1/cities"
assert_eq "browsing needs no token" "200" "$HTTP_CODE"
http GET "$GATEWAY_URL/v1/bookings"
assert_eq "bookings need a token" "401" "$HTTP_CODE"
c1="$(kc_user_token customer1)"
http GET "$GATEWAY_URL/v1/bookings" "$c1"
assert_eq "Booking answers through the gateway" "200" "$HTTP_CODE"
SHOW="$(catalog_show)" || SHOW=""
[ -n "$SHOW" ] || bad "Seat knows no seeded show (run make seed)"
http GET "$GATEWAY_URL/v1/shows/$SHOW" "$c1"
assert_eq "Catalog answers through the gateway" "200" "$HTTP_CODE"
http GET "$GATEWAY_URL/v1/shows/$SHOW/seats" "$c1"
assert_eq "Seat answers through the gateway" "200" "$HTTP_CODE"
http GET "$GATEWAY_URL/v1/shows/$SHOW/queue/me" "$c1"
assert_eq "the Waiting Room answers through the gateway" "NOT_IN_QUEUE" "$(printf '%s' "$HTTP_BODY" | jget code)"
http GET "$GATEWAY_URL/internal/v1/reservations" "$c1"
assert_eq "internal paths are not routed" "404" "$HTTP_CODE"

# preflight <origin>: the Access-Control-Allow-Origin answered, empty when refused
preflight() {
  curl -sS -m 10 -o /dev/null -D - -X OPTIONS -H "Origin: $1" -H 'Access-Control-Request-Method: POST' \
    -H 'Access-Control-Request-Headers: authorization,idempotency-key,content-type' "$GATEWAY_URL/v1/bookings" \
    | tr -d '\r' | sed -n 's/^[Aa]ccess-[Cc]ontrol-[Aa]llow-[Oo]rigin: *//p'
}
assert_eq "preflight allows the site" "$SITE" "$(preflight "$SITE")"
assert_eq "preflight refuses another origin" "" "$(preflight http://evil.test)"

# The live seat feed as a browser opens it: the token in a subprotocol, the site as Origin. Holds a seat over HTTP
# while connected and waits for Seat's message about it, so both directions are exercised; then releases the hold.
# feed <origin>: prints "<protocol> <seat state>", or "refused". The token is passed in the environment, never echoed.
feed() {
  TOKEN="$c1" ORIGIN="$1" GATEWAY_URL="$GATEWAY_URL" SHOW="$SHOW" js '
    const http = require("http"), crypto = require("crypto");
    const { TOKEN, ORIGIN, GATEWAY_URL, SHOW } = process.env;
    const api = GATEWAY_URL + "/v1/shows/" + SHOW, auth = { Authorization: "Bearer " + TOKEN };
    let hold, state;
    const done = async (out) => {
      if (hold) await fetch(api + "/holds/" + hold, { method: "DELETE", headers: auth }).catch(() => {});
      console.log(out); process.exit(0);
    };
    setTimeout(() => done("timeout"), 20000);
    const req = http.request(api + "/feed", { headers: {
      Connection: "Upgrade", Upgrade: "websocket", Origin: ORIGIN, "Sec-WebSocket-Version": "13",
      "Sec-WebSocket-Key": crypto.randomBytes(16).toString("base64"),
      "Sec-WebSocket-Protocol": "seatflow.feed.v1, bearer." + TOKEN } });
    req.on("response", () => done("refused"));
    req.on("error", () => done("refused"));
    req.on("upgrade", async (res, socket, head) => {
      let data = head;
      const look = () => {
        state = (data.toString("latin1").match(/"state":"([A-Z]+)"/) || [])[1];
        if (state && hold) done(res.headers["sec-websocket-protocol"] + " " + state);
      };
      socket.on("data", (d) => { data = Buffer.concat([data, d]); look(); });
      socket.on("close", () => done("closed"));
      // Seat subscribes to the show after the upgrade
      await new Promise((r) => setTimeout(r, 1000));
      for (const row of "ABCDEFGHIJ") for (let n = 1; n <= 10; n++) {
        const r = await fetch(api + "/holds", { method: "POST",
          headers: { ...auth, "Content-Type": "application/json", "Idempotency-Key": crypto.randomUUID() },
          body: JSON.stringify({ seatIds: [row + n], showVersion: 1 }) });
        if (r.status === 201) { hold = (await r.json()).holdId; return look(); }
        // taken or not in this layout: try the next one
        if (r.status !== 409 && r.status !== 400 && r.status !== 422) return done("hold answered " + r.status);
      }
      done("no free seat");
    });
    req.end();'
}
assert_eq "the live feed upgrades and delivers a seat change" "seatflow.feed.v1 HELD" "$(feed "$SITE")"
assert_eq "the live feed refuses another origin" "refused" "$(feed http://evil.test)"

# last, so that it cannot disturb the checks above: customer2 floods the hold route (5 a second, burst 10)
c2="$(kc_user_token customer2)"
codes="$(for _ in $(seq 1 40); do
  curl -sS -m 10 -o /dev/null -w '%{http_code}\n' -X DELETE -H "Authorization: Bearer $c2" \
    "$GATEWAY_URL/v1/shows/$SHOW/holds/00000000-0000-0000-0000-000000000000" &
done; wait)"
assert_eq "a flood of holds is limited (429)" "yes" "$(case "$codes" in *429*) echo yes ;; *) echo no ;; esac)"
http GET "$GATEWAY_URL/v1/shows/$SHOW/seats" "$c2"
assert_eq "... without limiting the seat map of the same caller" "200" "$HTTP_CODE"

finish
