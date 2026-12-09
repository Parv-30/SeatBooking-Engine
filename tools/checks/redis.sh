#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "redis:"

rcli() { compose exec -T redis redis-cli --no-auth-warning -a "$REDIS_PASSWORD" "$@" | tr -d '\r'; }

assert_eq "authenticated PING" "PONG" "$(rcli ping)"

noauth="$(compose exec -T redis redis-cli ping 2>&1 | tr -d '\r' || true)"
case "$noauth" in
  *NOAUTH*) ok "unauthenticated access is rejected" ;;
  *) bad "unauthenticated access was allowed ($noauth)" ;;
esac

assert_eq "AOF persistence enabled" "yes" "$(rcli config get appendonly | tail -1)"
assert_eq "AOF fsync every second" "everysec" "$(rcli config get appendfsync | tail -1)"
assert_eq "no key eviction (holds must never be evicted)" "noeviction" "$(rcli config get maxmemory-policy | tail -1)"

# A function, so it goes through the same compose helper (override, project, env file) as every check.
no_password_config() { REDIS_PASSWORD= compose --profile core config -q; }
assert_fails_with "compose refuses to start Redis without REDIS_PASSWORD" "REDIS_PASSWORD" \
  no_password_config

rcli set smoke:key value >/dev/null
assert_eq "SET/GET round trip" "value" "$(rcli get smoke:key)"
rcli del smoke:key >/dev/null

finish
