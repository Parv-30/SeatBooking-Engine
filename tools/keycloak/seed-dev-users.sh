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
