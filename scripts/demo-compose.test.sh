#!/usr/bin/env bash
# Shell test: every port docker-compose.demo.yml publishes is bound to loopback by default, and the documented
# opt-in variable SHIPIR_BIND is what changes that. The demo has public credentials and Docker socket access.
# Path used: `docker compose config` (rendered, interpolated) when docker compose works here; otherwise the
# fallback, which parses the file itself and expands ${VAR:-default} the way compose does. The path is printed.
# Touches no container, no socket and no .env (rendered mode uses a neutral project directory).
# Usage: scripts/demo-compose.test.sh [compose-file]
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FILE="${1:-$HERE/../docker-compose.demo.yml}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

# Compose-style interpolation of ${VAR:-default}: the environment value when set and non-empty, else the default.
expand() {
  local s="$1" name def val
  while [[ "$s" =~ \$\{([A-Za-z_][A-Za-z0-9_]*):-([^}]*)\} ]]; do
    name="${BASH_REMATCH[1]}"
    def="${BASH_REMATCH[2]}"
    val="${!name:-}"
    [[ -n "$val" ]] || val="$def"
    s="${s/"${BASH_REMATCH[0]}"/$val}"
  done
  printf '%s\n' "$s"
}

# Fallback: the list items under every 'ports:' key of the file, quotes removed, not expanded.
published_entries() {
  awk '
    /^[[:space:]]*ports:[[:space:]]*$/ { inlist = 1; indent = match($0, /[^ ]/) - 1; next }
    inlist && /^[[:space:]]*#/ { next }
    inlist && /^[[:space:]]*- / && match($0, /[^ ]/) - 1 >= indent {
      sub(/^[[:space:]]*- /, ""); gsub(/"/, ""); print; next
    }
    inlist && /[^[:space:]]/ { inlist = 0 }
  ' "$1"
}

# Host IP of an expanded 'host:published:target' entry. Empty when there is no host part (all interfaces).
host_of() {
  local v
  v="$(expand "$1")"
  if [[ "$v" =~ ^(.+):[^:]+:[^:]+$ ]]; then
    printf '%s' "${BASH_REMATCH[1]}"
  fi
  return 0
}

# Fallback check (docker compose not available). Runs in a subshell with SHIPIR_BIND set or unset by the caller.
check_file() { # $1 expected host IP
  local entries entry host n=0
  entries="$(published_entries "$FILE")"
  [[ -n "$entries" ]] || fail "no published ports found in $FILE"
  while IFS= read -r entry; do
    n=$((n + 1))
    host="$(host_of "$entry")"
    [[ "$host" == "$1" ]] || fail "port '$entry' binds to '${host:-all interfaces}', expected $1"
  done <<<"$entries"
  echo "demo-compose: $n published port(s) bind to $1"
}

# Rendered check (docker compose config). $1 expected host IP, $2 SHIPIR_BIND for this run (empty: default).
check_rendered() {
  local out published on_expected
  if [[ -n "$2" ]]; then
    out="$(SHIPIR_BIND="$2" env -u SHIPIR_PORT DOCKER_GID=0 docker compose --project-directory "$TMP" -f "$FILE" config)" \
      || fail "docker compose config failed for $FILE"
  else
    out="$(env -u SHIPIR_BIND -u SHIPIR_PORT DOCKER_GID=0 docker compose --project-directory "$TMP" -f "$FILE" config)" \
      || fail "docker compose config failed for $FILE"
  fi
  published="$(awk '$1 == "published:" { n++ } END { print n + 0 }' <<<"$out")"
  on_expected="$(awk -v ip="$1" '$1 == "host_ip:" && $2 == ip { n++ } END { print n + 0 }' <<<"$out")"
  [[ "$published" -ge 1 ]] || fail "no published ports in the rendered config of $FILE"
  [[ "$on_expected" == "$published" ]] \
    || fail "$published published port(s) rendered, only $on_expected with host_ip $1"
  echo "demo-compose: $published published port(s) rendered with host_ip $1 (SHIPIR_BIND=${2:-unset})"
}

if docker compose version >/dev/null 2>&1; then
  echo "demo-compose: path: docker compose config (rendered)"
  check_rendered 127.0.0.1 ""
  check_rendered 0.0.0.0 0.0.0.0
else
  echo "demo-compose: path: file parse (docker compose not available)"
  (
    unset SHIPIR_BIND SHIPIR_PORT
    check_file 127.0.0.1
  )
  (
    unset SHIPIR_PORT
    SHIPIR_BIND=0.0.0.0
    check_file 0.0.0.0
  )
fi

echo "demo-compose: ok"
