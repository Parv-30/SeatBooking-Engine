#!/usr/bin/env bash
# Compares libs/events/schema against a git ref (default origin/main).
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

BASE_REF="${1:-origin/main}"
SCHEMA_PATH="libs/events/schema"

if ! git rev-parse --verify --quiet "${BASE_REF}^{commit}" >/dev/null; then
  echo "schema-compat: base ref '${BASE_REF}' is not a valid commit; refusing to skip the check" >&2
  exit 2
fi

if ! git cat-file -e "${BASE_REF}:${SCHEMA_PATH}" 2>/dev/null; then
  echo "schema-compat: no baseline at ${BASE_REF}:${SCHEMA_PATH}; nothing to compare"
  exit 0
fi

# Relative paths on purpose: avoids Git Bash -> Windows path translation problems.
trap 'rm -rf .tmp/schema-base' EXIT
rm -rf .tmp/schema-base
mkdir -p .tmp/schema-base
git archive "$BASE_REF" "$SCHEMA_PATH" | tar -x -C .tmp/schema-base
(cd libs/events && go run ./cmd/schemacheck -base "../../.tmp/schema-base/${SCHEMA_PATH}" -new schema -fixtures fixtures/payloads/valid)
