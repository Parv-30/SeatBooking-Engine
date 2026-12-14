#!/usr/bin/env bash
# Observability smoke check: Prometheus scrapes every service, and one request's log line and trace are found in
# Grafana by its ids. Needs make up-obs.
. "$(dirname "$0")/../lib.sh"
echo "obs:"

# The password goes to curl on stdin, not on a command line.
gq() { printf 'user = "admin:%s"\n' "$GRAFANA_ADMIN_PASSWORD" | curl -K - -fsS -m 15 "$@"; }
LOKI="$GRAFANA_URL/api/datasources/proxy/uid/loki/loki/api/v1/query_range"
TEMPO="$GRAFANA_URL/api/datasources/proxy/uid/tempo/api"

cid="obs-$(uuid)"
tid="$(js 'process.stdout.write(require("crypto").randomBytes(16).toString("hex"))')"
curl -sS -m 15 -o /dev/null -H "X-Correlation-Id: $cid" -H "traceparent: 00-$tid-0000000000000001-01" "$BOOKING_URL/v1/bookings"

scraped() {
  [ "$(curl -fsS -m 10 "$PROMETHEUS_URL/api/v1/query?query=up%7Bjob%3D%22$1%22%7D" | jget data.result.0.value.1)" = "1" ]
}
for job in seat waiting-room booking payment notification audit catalog gateway; do
  assert_succeeds "prometheus scrapes $job" wait_for 30 scraped "$job"
done
loki_has() {
  gq -G "$LOKI" --data-urlencode "query={service_name=~\".+\"} |= \"$1\"" | grep -q "$2"
}
assert_succeeds "loki has the request log" wait_for 30 loki_has "$cid" "$cid"
assert_succeeds "loki finds the log by trace id" wait_for 30 loki_has "$tid" "$cid"
assert_succeeds "tempo has the trace" wait_for 30 gq -o /dev/null "$TEMPO/traces/$tid"

dashboard_listed() { gq "$GRAFANA_URL/api/search?query=Seat%20contention" | grep -q '"title":"Seat contention"'; }
assert_succeeds "grafana has the Seat contention dashboard" wait_for 30 dashboard_listed
rules="$(curl -fsS -m 10 "$PROMETHEUS_URL/api/v1/rules" | js '
  const d = JSON.parse(require("fs").readFileSync(0,"utf8"));
  process.stdout.write(d.data.groups.flatMap(g => g.rules.map(r => r.name)).sort().join(","));')"
assert_eq "prometheus has exactly the three alert rules" "AuditChainBroken,DoubleBookingAttempt,StuckBookings" "$rules"

finish
