#!/usr/bin/env bash
# Payment provider smoke check (profile "ledger"): what is public, what is not, who can reach whom,
# and that no secret leaks into the logs. Needs core + ledger up (make up-ledger).
. "$(dirname "$0")/../lib.sh"
echo "ledger (payment provider):"

PROFILES=(--profile core --profile ledger)
CARD_OK='{"number":"4111111111111111","expiryMonth":12,"expiryYear":2030,"cvc":"123"}'
CARD_DECLINE='{"number":"4000000000000002","expiryMonth":12,"expiryYear":2030,"cvc":"123"}'

# tokenize <card-json>: the browser's call, straight to the simulator's public connector.
# Sets HTTP_CODE and HTTP_BODY.
tokenize() {
  http POST "$SIM_PUBLIC_URL/v1/card-tokens" "" "$1" -H "Authorization: Bearer $LEDGER_PUBLISHABLE_KEY"
}

# resolves <service> <name>: does the name resolve from inside the container? getent answers by exit
# status (nslookup exits 0 on "no answer"). A missing tool is not a pass either: the caller checks a
# name that must resolve first.
resolves() { compose "${PROFILES[@]}" exec -T "$1" getent hosts "$2" >/dev/null 2>&1; }

# ---- the one public route: card tokenization ----
tokenize "$CARD_OK"
assert_eq "tokenize with the publishable key is 201" "201" "$HTTP_CODE"
case "$(printf '%s' "$HTTP_BODY" | jget token)" in
  tok_*) ok "the token starts with tok_" ;;
  *) bad "the token does not start with tok_" ;;
esac

http POST "$SIM_PUBLIC_URL/v1/card-tokens" "" "$CARD_OK"
assert_eq "tokenize without a key is 401" "401" "$HTTP_CODE"

http POST "$SIM_PUBLIC_URL/v1/charges" "" '{}'
assert_eq "POST /v1/charges on the public port is 404 (internal card API not exposed)" "404" "$HTTP_CODE"

# ---- the merchant API: reachable only from inside, with the secret key ----
provider_curl GET /v1/payments/by-reference/none nokey
assert_eq "by-reference without a key is 401" "401" "$HTTP_CODE"
provider_curl GET /v1/payments/by-reference/none key
assert_eq "by-reference with the key is 404" "404" "$HTTP_CODE"

tokenize "$CARD_DECLINE"
decline_token="$(printf '%s' "$HTTP_BODY" | jget token)"
ref="$(uuid)"
captureBy="$(js 'process.stdout.write(new Date(Date.now()+10*60*1000).toISOString())')"
body="{\"reference\":\"$ref\",\"amountMinor\":45000,\"currency\":\"INR\",\"method\":{\"type\":\"CARD\",\"cardToken\":\"$decline_token\"},\"captureBy\":\"$captureBy\",\"metadata\":{\"bookingId\":\"$ref\",\"correlationId\":\"smoke-$ref\"}}"
provider_curl POST /v1/payments key "$body" "booking:$ref:charge"
assert_eq "card payment with the decline test card answers 201" "201" "$HTTP_CODE"
assert_eq "... and is failed" "failed" "$(printf '%s' "$HTTP_BODY" | jget status)"
assert_eq "... with failureCode DECLINED" "DECLINED" "$(printf '%s' "$HTTP_BODY" | jget failureCode)"

# ---- network isolation ----
for svc in ledger-service gateway-simulator; do
  if resolves "$svc" ledger-postgres; then
    ok "$svc resolves ledger-postgres (control: the lookup tool works)"
    for name in postgres kafka redis; do
      if resolves "$svc" "$name"; then bad "$svc resolves $name"; else ok "$svc does not resolve $name"; fi
    done
  else
    bad "$svc cannot resolve ledger-postgres (control failed, so the isolation checks would mean nothing)"
  fi
done

out="$(compose "${PROFILES[@]}" exec -T payment wget -qO- -T 10 http://ledger-service:8080/actuator/health 2>/dev/null)" || out=""
case "$out" in *'"UP"'*) ok "payment reaches ledger-service:8080/actuator/health" ;; *) bad "payment cannot reach ledger-service:8080/actuator/health" ;; esac
if resolves payment ledger-service; then
  if resolves payment gateway-simulator; then bad "payment resolves gateway-simulator"; else ok "payment does not resolve gateway-simulator"; fi
  if resolves payment ledger-postgres; then bad "payment resolves ledger-postgres"; else ok "payment does not resolve ledger-postgres"; fi
else
  bad "payment cannot resolve ledger-service (control failed, so the isolation checks would mean nothing)"
fi

# ---- no secret in any log ----
# Every variable of the env file that looks like a secret, except public keys. Values are matched
# as fixed strings and never printed; a leak is reported by variable name.
logs="$(mktemp)"
trap 'rm -f "$logs"' EXIT
# The logs must really be there: a failing "compose logs" would otherwise make the scan pass on nothing.
if compose "${PROFILES[@]}" logs --no-color > "$logs" 2>&1 && grep -q 'ledger-service' "$logs" && grep -q 'gateway-simulator' "$logs"; then
  ok "compose logs of the stack were read ($(wc -l < "$logs" | tr -d ' ') lines)"
else
  bad "compose logs could not be read, so the secret scan below proves nothing"
fi
checked=0
leaks=0
while IFS= read -r name; do
  value="${!name:-}"
  [ "${#value}" -ge 8 ] || continue
  checked=$((checked + 1))
  if grep -qF -- "$value" "$logs"; then bad "the value of $name occurs in the compose logs"; leaks=$((leaks + 1)); fi
done < <(sed -n 's/^\([A-Z][A-Z0-9_]*\)=.*/\1/p' "$ENV_FILE" | grep -E 'PASSWORD|SECRET|_KEY' | grep -vE 'PUBLIC|PUBLISHABLE')
if [ "$checked" -ge 10 ]; then
  [ "$leaks" -ne 0 ] || ok "none of $checked secret values occurs in the compose logs"
else
  bad "only $checked secret variables found in the env file (expected at least 10)"
fi

finish
