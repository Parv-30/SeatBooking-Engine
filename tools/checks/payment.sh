#!/usr/bin/env bash
# Payment service smoke check (skeleton: auth rules, correlation ID, schema and role isolation).
. "$(dirname "$0")/../lib.sh"
echo "payment:"

check_java_service payment "$PAYMENT_URL" booking

finish
