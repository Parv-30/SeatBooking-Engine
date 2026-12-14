#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "kafka:"

export MSYS_NO_PATHCONV=1  # Git Bash on Windows would rewrite /opt/... into a host path
BIN=/opt/kafka/bin
BS=localhost:19092
kt() { compose exec -T kafka "$BIN/kafka-topics.sh" --bootstrap-server "$BS" "$@" | tr -d '\r'; }

cleanup() { kt --delete --topic smoke.test >/dev/null 2>&1 || true; }
trap cleanup EXIT

topics="$(kt --list)"
for t in booking.events seat.events payment.events catalog.events admin.actions; do
  if echo "$topics" | grep -qx "$t"; then ok "topic $t exists"; else bad "topic $t is missing"; fi
done

for t in booking-service-payment.dlq booking-service-seat.dlq booking-service-catalog.dlq payment-service-booking.dlq notification-service.dlq audit-service.dlq; do
  if echo "$topics" | grep -qx "$t"; then
    assert_eq "$t has 1 partition" "1" "$(kt --describe --topic "$t" | grep -o 'PartitionCount: [0-9]*' | grep -o '[0-9]*')"
  else bad "topic $t is missing"; fi
done

parts="$(kt --describe --topic seat.events | grep -o 'PartitionCount: [0-9]*' | grep -o '[0-9]*')"
assert_eq "seat.events has 6 partitions" "6" "$parts"

kt --create --if-not-exists --topic smoke.test --partitions 1 --replication-factor 1 >/dev/null
msg="hello-$$"
echo "$msg" | compose exec -T kafka "$BIN/kafka-console-producer.sh" --bootstrap-server "$BS" --topic smoke.test >/dev/null
got="$(compose exec -T kafka "$BIN/kafka-console-consumer.sh" --bootstrap-server "$BS" \
  --topic smoke.test --from-beginning --max-messages 1 --timeout-ms 20000 2>/dev/null | tr -d '\r')"
assert_eq "produce/consume round trip" "$msg" "$got"

HOST_PORT="${KAFKA_HOST_PORT:-9092}"  # a second stack (SEATFLOW_ENV_FILE) publishes its own
if (echo > "/dev/tcp/127.0.0.1/$HOST_PORT") 2>/dev/null; then ok "host listener localhost:$HOST_PORT reachable"; else bad "host listener localhost:$HOST_PORT unreachable"; fi

finish
