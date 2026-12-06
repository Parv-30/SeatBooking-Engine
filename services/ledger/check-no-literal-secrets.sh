#!/usr/bin/env bash
# Fails if a credential is written into the repository.
#
# usage: check-no-literal-secrets.sh [--require-literals] [--rev <commit>]
#
# Layer 1 looks for credential-shaped assignments and fallbacks under services/ledger. Test
# sources, Markdown and .env.example are exempt.
# Layer 2 looks for the exact strings listed in a local, ignored file (one per line) in every
# tracked file. SECRET_LITERALS_FILE overrides the path.
#
# Only file names and line numbers are printed, never the matched text.
set -uo pipefail

require_literals=0
rev=""
while [ $# -gt 0 ]; do
  case "$1" in
    --require-literals) require_literals=1 ;;
    --rev)
      [ $# -ge 2 ] || { echo "--rev needs a commit" >&2; exit 2; }
      rev="$2"
      shift
      ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

root=$(git -C "$(dirname "$0")" rev-parse --show-toplevel) || exit 2
cd "$root" || exit 2

if [ -n "$rev" ]; then
  git rev-parse -q --verify "$rev^{commit}" >/dev/null || { echo "not a commit: $rev" >&2; exit 2; }
  target=("$rev")
  mode=()
  location_fields=1-3 # rev:path:line
else
  target=()
  mode=(--untracked) # new files count before they are staged; ignored files do not
  location_fields=1-2 # path:line
fi

# search <git grep options...> -- <pathspecs...>; no match is success with no output.
search() {
  local options=()
  while [ "$1" != "--" ]; do
    options+=("$1")
    shift
  done
  shift
  local status=0
  git -c core.quotePath=false grep ${mode[@]+"${mode[@]}"} -I -n "${options[@]}" \
    ${target[@]+"${target[@]}"} -- "$@" || status=$?
  [ "$status" -le 1 ] || { echo "git grep failed with status $status" >&2; return "$status"; }
}

exempt=(
  ':(exclude,glob)services/ledger/**/src/test/**'
  ':(exclude,glob)services/ledger/**/*.md'
  ':(exclude,glob)services/ledger/**/.env.example'
  ':(exclude)services/ledger/check-no-literal-secrets.sh'
)
config_files=()
for glob in '*.yml' '*.yaml' '*.properties' '*.env' '.env*' '*.sh' '*.json' 'Makefile' 'Dockerfile'; do
  config_files+=(":(glob)services/ledger/**/$glob")
done

# A key naming a password or secret, and a value that does not start with a variable reference.
key='([A-Za-z0-9_.-]*(password|passwd|secret)[A-Za-z0-9_.-]*|([A-Za-z0-9_.-]*[_.-])?pass)'
assignment="(^|[^A-Za-z0-9_.-])${key}[\"']?[[:space:]]*[:=][[:space:]]*[\"']?[^~\"'[:space:]#]"
# ${VAR} and ${VAR:?message} are the only references allowed as such a value.
reference='\$?\$\{[A-Za-z_][A-Za-z0-9_]*(:\?[^}]*)?\}'

assignments=$(search -i -E -e '(pass|secret)' -- "${config_files[@]}" "${exempt[@]}") || exit 2
assignments=$(printf '%s\n' "$assignments" | sed -E "s/${reference}/~/g" |
  awk -v skip="${location_fields#1-}" -v re="$assignment" '
    NF {
      content = $0
      for (i = 0; i < skip; i++) content = substr(content, index(content, ":") + 1)
      if (tolower(content) ~ re) print
    }' | cut -d: -f"$location_fields")

# Any fallback after a password or secret placeholder, and SQL PASSWORD '...'.
fallbacks=$(search -i -E \
  -e '\$\{[^}:]*(pass|secret)[^}:]*(:[^?]|:$)' \
  -e "(^|[^A-Za-z0-9_])password[[:space:]]+'[^']*'" \
  -- services/ledger "${exempt[@]}") || exit 2
fallbacks=$(printf '%s' "$fallbacks" | cut -d: -f"$location_fields")

# Keycloak writes a user's password as "value" under "credentials", so no key names it.
credential_values=""
realm_files=$(search -l -F -e '"credentials"' -- ':(glob)services/ledger/**/*.json' "${exempt[@]}") || exit 2
if [ -n "$realm_files" ]; then
  realm_paths=()
  while IFS= read -r file; do
    realm_paths+=(":(literal)${file#"$rev:"}")
  done <<<"$realm_files"
  value='"value"[[:space:]]*:[[:space:]]*"'
  credential_values=$(search -E -e "$value" -- "${realm_paths[@]}") || exit 2
  credential_values=$(printf '%s\n' "$credential_values" | sed -E "s/${reference}/~/g" |
    grep -E "${value}[^~\"]" | cut -d: -f"$location_fields")
fi

status=0
pattern_hits=$(printf '%s\n%s\n%s\n' "$assignments" "$fallbacks" "$credential_values" | sed '/^$/d' | sort -u)
if [ -n "$pattern_hits" ]; then
  echo "layer 1 (patterns): literal credentials at"
  printf '%s\n' "$pattern_hits" | sed 's/^/  /'
  status=1
else
  echo "layer 1 (patterns): clean"
fi

literals=${SECRET_LITERALS_FILE:-.superpowers/sdd/sp3/ledger-secret-literals.txt}
if [ ! -f "$literals" ]; then
  echo "layer 2 (literals): did NOT run, no file $literals"
  [ "$require_literals" -eq 0 ] || status=1
elif [ ! -s "$literals" ] || [ "$(tr -cd '\r' <"$literals" | wc -c)" -ne 0 ] || grep -q '^$' "$literals"; then
  # A blank line would match everything and a CR would match nothing.
  echo "layer 2 (literals): $literals must be non-empty, with LF endings and no blank lines"
  status=1
else
  literal_hits=$(search -F -f "$literals" -- .) || exit 2
  if [ -n "$literal_hits" ]; then
    echo "layer 2 (literals): listed strings at"
    printf '%s\n' "$literal_hits" | cut -d: -f"$location_fields" | sed 's/^/  /'
    status=1
  else
    echo "layer 2 (literals): clean"
  fi
fi

exit "$status"
