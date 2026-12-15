#!/usr/bin/env bash
# Idempotently creates the SeatFlow event topics. Runs in the kafka-init one-shot service.
set -euo pipefail

BIN=/opt/kafka/bin
BS="${KAFKA_BOOTSTRAP:-kafka:19092}"

create() { # name partitions
  "$BIN/kafka-topics.sh" --bootstrap-server "$BS" --create --if-not-exists \
    --topic "$1" --partitions "$2" --replication-factor 1
}

create booking.events 6
create seat.events 6
create payment.events 6
create catalog.events 3
create admin.actions 3
# dead-letter topics, one per consumer group (<group>.dlq)
create seat-service-catalog.dlq 1
create seat-service-booking.dlq 1
create booking-service-payment.dlq 1
create booking-service-seat.dlq 1
create booking-service-catalog.dlq 1
create payment-service-booking.dlq 1
create notification-service.dlq 1
create audit-service.dlq 1
echo "topics ready"
