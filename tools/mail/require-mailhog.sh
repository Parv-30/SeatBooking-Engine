#!/usr/bin/env bash
# Stops an automated run against a stack that delivers real mail. A part that is not running cannot send.
. "$(dirname "$0")/../lib.sh"
export MSYS_NO_PATHCONV=1

refuse() { echo "this stack sends real mail ($1): run 'make up-ledger' first" >&2; exit 1; }

host="$(compose exec -T notification printenv SMTP_HOST 2>/dev/null | tr -d '\r')" || host=""
[ -z "$host" ] || [ "$host" = mailhog ] || refuse "Notification"

kcadm() { compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@"; }
if kcadm config credentials --server http://localhost:8080 --realm master \
     --user "$KEYCLOAK_ADMIN" --password "$KEYCLOAK_ADMIN_PASSWORD" >/dev/null 2>&1; then
  host="$(kcadm get realms/seatflow 2>/dev/null | jget smtpServer.host)" || host=""
  [ -z "$host" ] || [ "$host" = mailhog ] || refuse "Keycloak"
fi
