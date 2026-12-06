#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "keycloak:"

KC="http://localhost:${KEYCLOAK_HOST_PORT:-8080}"
REALM_URL="$KC/realms/seatflow"
TOKEN_URL="$REALM_URL/protocol/openid-connect/token"

js() { node -e "$@"; }   # node is used for JSON/JWT decoding so the check needs no jq

issuer="$(curl -fsS "$REALM_URL/.well-known/openid-configuration" | js 'process.stdout.write(JSON.parse(require("fs").readFileSync(0,"utf8")).issuer)')"
assert_eq "realm issuer is pinned" "$REALM_URL" "$issuer"

# access_token_for <username>: password grant on the dev-only client
access_token_for() {
  curl -fsS -X POST "$TOKEN_URL" \
    -d grant_type=password -d client_id=seatflow-dev-cli \
    -d username="$1" -d password="$DEV_USER_PASSWORD" \
    | js 'process.stdout.write(JSON.parse(require("fs").readFileSync(0,"utf8")).access_token)'
}
# claim <jwt> <dot.path>: prints a claim value (arrays joined by commas)
claim() {
  echo "$1" | js '
    const t = require("fs").readFileSync(0,"utf8").trim().split(".")[1];
    const c = JSON.parse(Buffer.from(t,"base64url").toString());
    let v = process.argv[1].split(".").reduce((o,k)=>o==null?o:o[k], c);
    process.stdout.write(Array.isArray(v) ? v.join(",") : String(v));' "$2"
}

customer_token="$(access_token_for customer1)"
admin_token="$(access_token_for admin1)"
support_token="$(access_token_for support1)"

case ",$(claim "$customer_token" realm_access.roles)," in *,customer,*) ok "customer1 has role customer" ;; *) bad "customer1 lacks role customer" ;; esac
case ",$(claim "$customer_token" realm_access.roles)," in *,admin,*) bad "customer1 must not have role admin" ;; *) ok "customer1 does not have role admin" ;; esac
case ",$(claim "$admin_token" realm_access.roles)," in *,admin,*) ok "admin1 has role admin" ;; *) bad "admin1 lacks role admin" ;; esac
case ",$(claim "$support_token" realm_access.roles)," in *,support,*) ok "support1 has role support" ;; *) bad "support1 lacks role support" ;; esac

case ",$(claim "$customer_token" aud)," in *,seatflow-api,*) ok "access token audience includes seatflow-api" ;; *) bad "audience seatflow-api missing" ;; esac
assert_eq "token issuer matches realm" "$REALM_URL" "$(claim "$customer_token" iss)"

# service client: client-credentials token carries role service and audience seatflow-api
svc_token="$(curl -fsS -X POST "$TOKEN_URL" -d grant_type=client_credentials -d client_id=seatflow-svc \
  --data-urlencode "client_secret=$SVC_CLIENT_SECRET" \
  | js 'process.stdout.write(JSON.parse(require("fs").readFileSync(0,"utf8")).access_token)')"
case ",$(claim "$svc_token" realm_access.roles)," in *,service,*) ok "seatflow-svc token has role service" ;; *) bad "seatflow-svc token lacks role service" ;; esac
case ",$(claim "$svc_token" aud)," in *,seatflow-api,*) ok "seatflow-svc token audience includes seatflow-api" ;; *) bad "seatflow-svc audience seatflow-api missing" ;; esac
case ",$(claim "$customer_token" realm_access.roles)," in *,service,*) bad "customer1 must not have role service" ;; *) ok "customer1 does not have role service" ;; esac

AUTH_URL="$REALM_URL/protocol/openid-connect/auth"
base="client_id=seatflow-site&response_type=code&scope=openid&redirect_uri=http%3A%2F%2Flocalhost%3A5173%2Fcallback"
no_pkce="$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' "$AUTH_URL?$base")"
case "$no_pkce" in *invalid_request*) ok "authorization without PKCE is rejected" ;; *) bad "PKCE not enforced ($no_pkce)" ;; esac
with_pkce="$(curl -s -o /dev/null -w '%{http_code}' "$AUTH_URL?$base&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256")"
assert_eq "authorization with PKCE S256 is accepted" "200" "$with_pkce"

finish
