#!/usr/bin/env bash
# Creates dev users customer1/customer2/admin1/support1 in realm seatflow. Dev only.
. "$(dirname "$0")/../lib.sh"

export MSYS_NO_PATHCONV=1  # Git Bash on Windows would rewrite /opt/... into a host path

# kcadm runs inside the container, where Keycloak always listens on 8080
kcadm() { compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@"; }

kcadm config credentials --server http://localhost:8080 --realm master \
  --user "$KEYCLOAK_ADMIN" --password "$KEYCLOAK_ADMIN_PASSWORD" >/dev/null

seed_user() { # username role
  local u="$1" role="$2"
  # create fails harmlessly if the user already exists
  kcadm create users -r seatflow -s "username=$u" -s enabled=true -s emailVerified=true \
    -s "email=$u@seatflow.local" -s "firstName=Dev" -s "lastName=$u" >/dev/null 2>&1 || true
  kcadm set-password -r seatflow --username "$u" --new-password "$DEV_USER_PASSWORD"
  kcadm add-roles -r seatflow --uusername "$u" --rolename "$role"
  echo "seeded $u ($role)"
}

seed_user customer1 customer
seed_user customer2 customer
seed_user admin1 admin
seed_user support1 support

# Sign-up for the customer site uses Keycloak's own pages; new accounts join "customers" (role customer).
# A default group, not a default role: the service accounts imported with the realm must not become customers.
# Keycloak also puts every user created from now on into it, admin-created ones and the service account of a
# client added later included: add service clients to the realm JSON (imported before this runs), not with kcadm.
kcadm update realms/seatflow -s registrationAllowed=true -s bruteForceProtected=true -s loginTheme=seatflow >/dev/null
kcadm create groups -r seatflow -s name=customers >/dev/null 2>&1 || true
group_id="$(kcadm get groups -r seatflow -q search=customers --fields id --format csv --noquotes | tr -d '\r' | head -n 1)"
kcadm add-roles -r seatflow --gname customers --rolename customer >/dev/null
kcadm update "default-groups/$group_id" -r seatflow -n >/dev/null
site_id="$(kcadm get clients -r seatflow -q clientId=seatflow-site --fields id --format csv --noquotes | tr -d '\r')"
kcadm update "clients/$site_id" -r seatflow -s 'attributes."post.logout.redirect.uris"=+' >/dev/null
echo "sign-up enabled (new accounts get role customer)"
