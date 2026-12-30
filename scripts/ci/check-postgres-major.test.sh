#!/usr/bin/env bash
# Shell test for check-postgres-major.sh against small fixture trees (no Docker, no database), plus the real repository.
# Usage: scripts/ci/check-postgres-major.test.sh
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT="$HERE/check-postgres-major.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

FAILS=0
LAST_OUT=""

# make_repo <dir> <test base tag|-> <compose tag>...
# One root compose file per compose tag, plus a backend Testcontainers base with the given tag (or none with "-").
# An unrelated test fixture that names postgres:99 must not count as the test base.
make_repo() {
  local dir="$1" base="$2"; shift 2
  local n=0 tag
  mkdir -p "$dir/backend/src/test/java/dev/bethge/shipir/host"
  if [[ "$base" != - ]]; then
    echo "new PostgreSQLContainer(\"postgres:$base\");" > "$dir/backend/src/test/java/dev/bethge/shipir/PostgresTestConfiguration.java"
  fi
  echo 'container("postgres:99", "db");' > "$dir/backend/src/test/java/dev/bethge/shipir/host/Fixture.java"
  for tag in "$@"; do
    n=$((n + 1))
    printf 'services:\n  postgres:\n    image: postgres:%s\n' "$tag" > "$dir/docker-compose.$n.yml"
  done
  printf 'services:\n  backend:\n    image: ghcr.io/example/backend:latest\n' > "$dir/docker-compose.yml"
}

# run <ok|fail> <description> <repo dir>
run() {
  local want="$1" desc="$2" dir="$3" status=0 out
  out="$(REPO_ROOT="$dir" "$SCRIPT" 2>&1)" || status=$?
  if { [[ "$want" == ok && $status -eq 0 ]] || [[ "$want" == fail && $status -eq 1 ]]; }; then
    echo "ok   $desc"
  else
    echo "FAIL $desc: exit $status, output: $out"; FAILS=$((FAILS + 1))
  fi
  LAST_OUT="$out"
}

# expect_message <description> <text the output must contain>
expect_message() {
  case "$LAST_OUT" in
    *"$2"*) echo "ok   $1" ;;
    *) echo "FAIL $1: output lacks '$2': $LAST_OUT"; FAILS=$((FAILS + 1)) ;;
  esac
}

make_repo "$TMP/same" 16-alpine 16-alpine
run ok "matching majors pass" "$TMP/same"

make_repo "$TMP/quoted" 16-alpine 16-alpine
sed -i 's/image: postgres:16-alpine/image: "postgres:16-alpine"/' "$TMP/quoted/docker-compose.1.yml"
run ok "a quoted compose image counts" "$TMP/quoted"

make_repo "$TMP/mismatch" 16-alpine 19.0-alpine
run fail "compose major differs from the test base major" "$TMP/mismatch"
expect_message "the message names both majors" "postgres 19"

make_repo "$TMP/second" 16-alpine 16-alpine 19.0-alpine
run fail "one compose file off the test major is enough to fail" "$TMP/second"
expect_message "the off-major compose file is named in the message" "docker-compose.2.yml pins postgres 19"

make_repo "$TMP/nocompose" 16-alpine
rm "$TMP/nocompose/docker-compose.yml"
run fail "no postgres image in the root compose files fails" "$TMP/nocompose"
expect_message "the missing compose image is named in the message" "no postgres image found"

make_repo "$TMP/nobase" - 16-alpine
run fail "no Testcontainers postgres base in backend/src/test fails" "$TMP/nobase"
expect_message "the missing base is named in the message" "no PostgreSQLContainer"

make_repo "$TMP/nounbase" 16-alpine
rm -r "$TMP/nounbase/backend/src/test"
run fail "missing backend/src/test fails" "$TMP/nounbase"
expect_message "the missing test directory is named in the message" "backend test directory not found"

make_repo "$TMP/latest" latest 16-alpine
run fail "an unpinned tag without a major fails" "$TMP/latest"
expect_message "the unpinned tag is named in the message" "postgres:latest"

run ok "the repository's own compose files and test base agree" ""

if (( FAILS > 0 )); then echo "$FAILS test(s) failed"; exit 1; fi
echo "all passed"
