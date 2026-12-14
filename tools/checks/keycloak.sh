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

# has_role <name> <token> <role> / lacks_role <name> <token> <role>
has_role()   { case ",$(claim "$2" realm_access.roles)," in *",$3,"*) ok "$1 has role $3" ;; *) bad "$1 lacks role $3" ;; esac; }
lacks_role() { case ",$(claim "$2" realm_access.roles)," in *",$3,"*) bad "$1 must not have role $3" ;; *) ok "$1 does not have role $3" ;; esac; }

# customer tokens identify the buyer (Booking and Notification need these claims)
assert_eq "customer1 token has email" "customer1@seatflow.local" "$(claim "$customer_token" email)"
assert_eq "customer1 token has name" "Dev customer1" "$(claim "$customer_token" name)"
case "$(claim "$customer_token" sub)" in ""|undefined) bad "customer1 token has no sub" ;; *) ok "customer1 token has sub" ;; esac
lacks_role customer1 "$customer_token" support
lacks_role support1 "$support_token" admin

# one confidential client per calling service: service account only, role service, own azp
kcadm() { compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@"; }
kcadm config credentials --server http://localhost:8080 --realm master \
  --user "$KEYCLOAK_ADMIN" --password "$KEYCLOAK_ADMIN_PASSWORD" >/dev/null 2>&1

# Keycloak's own mails (set up by tools/keycloak/seed-dev-users.sh). The smoke run is refused on a real-mail stack
# (make mail-guard), so MailHog is the only server expected here.
realm="$(kcadm get realms/seatflow)"
assert_eq "sign-up addresses are verified" "true" "$(printf '%s' "$realm" | jget verifyEmail)"
assert_eq "password reset is offered" "true" "$(printf '%s' "$realm" | jget resetPasswordAllowed)"
assert_eq "Keycloak mails go to MailHog" "mailhog" "$(printf '%s' "$realm" | jget smtpServer.host)"
assert_eq "Keycloak mails use the SeatFlow theme" "seatflow" "$(printf '%s' "$realm" | jget emailTheme)"

for svc in booking payment notification; do
  client="seatflow-$svc"
  secret_var="$(echo "$svc" | tr '[:lower:]' '[:upper:]')_CLIENT_SECRET"
  secret="${!secret_var:-}"

  http POST "$TOKEN_URL" "" "" -d grant_type=client_credentials -d client_id="$client" \
    --data-urlencode "client_secret=$secret"
  assert_eq "$client gets a client-credentials token" "200" "$HTTP_CODE"
  if [ "$HTTP_CODE" = "200" ]; then
    token="$(printf '%s' "$HTTP_BODY" | jget access_token)"
    has_role "$client" "$token" service
    for role in customer admin support; do lacks_role "$client" "$token" "$role"; done
    case ",$(claim "$token" aud)," in *,seatflow-api,*) ok "$client audience includes seatflow-api" ;; *) bad "$client audience seatflow-api missing" ;; esac
    assert_eq "$client token azp is its own client id" "$client" "$(claim "$token" azp)"
  fi

  # valid client and user credentials, so only the disabled grant can refuse this
  http POST "$TOKEN_URL" "" "" -d grant_type=password -d client_id="$client" \
    --data-urlencode "client_secret=$secret" -d username=customer1 --data-urlencode "password=$DEV_USER_PASSWORD"
  assert_eq "password grant on $client is refused" "400 Client not allowed for direct access grants" \
    "$HTTP_CODE $(printf '%s' "$HTTP_BODY" | jget error_description)"

  flows="$(kcadm get clients -r seatflow -q clientId="$client" \
    --fields publicClient,standardFlowEnabled,implicitFlowEnabled,directAccessGrantsEnabled,serviceAccountsEnabled)"
  got=""
  for f in publicClient standardFlowEnabled implicitFlowEnabled directAccessGrantsEnabled serviceAccountsEnabled; do
    got="$got $f=$(printf '%s' "$flows" | jget "0.$f")"
  done
  assert_eq "$client is confidential and allows the service account only" \
    " publicClient=false standardFlowEnabled=false implicitFlowEnabled=false directAccessGrantsEnabled=false serviceAccountsEnabled=true" "$got"
done

AUTH_URL="$REALM_URL/protocol/openid-connect/auth"
base="client_id=seatflow-site&response_type=code&scope=openid&redirect_uri=http%3A%2F%2Flocalhost%3A5173%2Fcallback"
no_pkce="$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' "$AUTH_URL?$base")"
case "$no_pkce" in *invalid_request*) ok "authorization without PKCE is rejected" ;; *) bad "PKCE not enforced ($no_pkce)" ;; esac
with_pkce="$(curl -s -o /dev/null -w '%{http_code}' "$AUTH_URL?$base&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256")"
assert_eq "authorization with PKCE S256 is accepted" "200" "$with_pkce"

# Sign-up (set up by tools/keycloak/seed-dev-users.sh). A self-registered account is a customer; a throwaway
# user created through the admin API joins the default group the same way and stands in for the form.
registration="$(curl -s -o /dev/null -w '%{http_code}' "$REALM_URL/protocol/openid-connect/registrations?$base&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256")"
assert_eq "the registration page is served" "200" "$registration"
newbie="smoke-$(uuid)"
kcadm create users -r seatflow -s "username=$newbie" -s enabled=true -s emailVerified=true \
  -s "email=$newbie@seatflow.local" -s firstName=New -s lastName=User >/dev/null 2>&1
kcadm set-password -r seatflow --username "$newbie" --new-password "$DEV_USER_PASSWORD" >/dev/null 2>&1
has_role "a new account" "$(access_token_for "$newbie")" customer
newbie_id="$(kcadm get users -r seatflow -q username="$newbie" --fields id --format csv --noquotes | tr -d '\r')"
kcadm delete "users/$newbie_id" -r seatflow >/dev/null 2>&1

finish
