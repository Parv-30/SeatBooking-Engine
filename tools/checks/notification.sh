#!/usr/bin/env bash
# Notification service smoke check (skeleton: auth rules, correlation ID, schema and role isolation).
. "$(dirname "$0")/../lib.sh"
echo "notification:"

check_java_service notification "$NOTIFICATION_URL" booking

finish
