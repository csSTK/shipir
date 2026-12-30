#!/usr/bin/env bash
# Checks that every PostgreSQL image in the root docker-compose*.yml files has the same major version as the image the
# backend's Testcontainers base uses (backend/src/test: PostgreSQLContainer("postgres:<tag>")). Fails (exit 1) when they
# differ, or when either side has no postgres image. Reads files only; starts no container.
# REPO_ROOT overrides the repository root (the shell test uses fixture trees).
set -euo pipefail

ROOT="${REPO_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"

fail() { echo "FAIL: $*" >&2; exit 1; }

# Reads lines that contain a postgres image reference on stdin, prints the major of each (or the raw reference when it
# has no leading major number, so a mismatch is reported instead of silently dropped).
majors() {
  grep -oE 'postgres:[^"[:space:]]*' | sed -E 's/^postgres:([0-9]+).*/\1/' || true
}

TEST_DIR="$ROOT/backend/src/test"
[[ -d "$TEST_DIR" ]] || fail "backend test directory not found: $TEST_DIR"

test_refs="$(grep -rhE 'PostgreSQLContainer\("postgres:' "$TEST_DIR" | majors || true)"
[[ -n "$test_refs" ]] || fail "no PostgreSQLContainer(\"postgres:<tag>\") base found under backend/src/test"
test_count="$(sort -u <<< "$test_refs" | wc -l)"
[[ "$test_count" -eq 1 ]] || fail "backend tests use several postgres majors: $(sort -u <<< "$test_refs" | tr '\n' ' ')"
test_major="$(head -n 1 <<< "$test_refs")"

compose_found=0
for file in "$ROOT"/docker-compose*.yml; do
  [[ -e "$file" ]] || continue
  refs="$(grep -E '^[[:space:]]*image:.*postgres:' "$file" | majors || true)"
  while IFS= read -r major; do
    [[ -n "$major" ]] || continue
    compose_found=$((compose_found + 1))
    [[ "$major" == "$test_major" ]] || fail "$(basename "$file") pins postgres $major, the backend tests use postgres $test_major"
  done <<< "$refs"
done

[[ "$compose_found" -gt 0 ]] || fail "no postgres image found in the root docker-compose*.yml files"

echo "ok: every compose postgres image and the backend test base use postgres $test_major"
