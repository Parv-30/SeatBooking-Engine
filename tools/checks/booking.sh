#!/usr/bin/env bash
# Booking service smoke check (skeleton: auth rules, correlation ID, schema and role isolation).
. "$(dirname "$0")/../lib.sh"
echo "booking:"

check_java_service booking "$BOOKING_URL" payment

finish
