#!/usr/bin/env bash
# Fails when the Docker Compose version of the backend image, of CI and the one the Compose file checks were verified
# against (DockerSupport.VERIFIED_COMPOSE_VERSION) differ. Reads files only.
#
# Usage:
#   scripts/ci/check-compose-version.sh               # backend/Dockerfile, tests.yml and DockerSupport agree
#   scripts/ci/check-compose-version.sh --installed   # the `docker compose` on PATH is the verified version
# REPO_ROOT overrides the checked tree (used by the test).
set -euo pipefail

ROOT="${REPO_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
SUPPORT="$ROOT/backend/src/test/java/dev/bethge/shipir/DockerSupport.java"
DOCKERFILE="$ROOT/backend/Dockerfile"
WORKFLOW="$ROOT/.github/workflows/tests.yml"

fail() { echo "error: $*" >&2; exit 1; }

for file in "$SUPPORT" "$DOCKERFILE" "$WORKFLOW"; do
  [[ -f "$file" ]] || fail "file not found: $file"
done

verified="$(sed -nE 's/.*VERIFIED_COMPOSE_VERSION = "([0-9]+\.[0-9]+\.[0-9]+)";.*/\1/p' "$SUPPORT")"
[[ "$verified" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "no single VERIFIED_COMPOSE_VERSION found in $SUPPORT"

if [[ "${1:-}" == --installed ]]; then
  installed="$(docker compose version --short)" || fail "docker compose does not run"
  [[ "${installed#v}" == "$verified" ]] || fail "docker compose ${installed#v} is installed, verified is $verified"
  echo "ok: the installed docker compose is $verified"
  exit 0
fi

instructions="$(grep -vE '^[[:space:]]*#' "$DOCKERFILE")"
images="$(grep -E '^FROM[[:space:]]+docker/compose-bin:' <<< "$instructions" || true)"
pattern='^FROM[[:space:]]+docker/compose-bin:v([0-9]+\.[0-9]+\.[0-9]+)@sha256:[0-9a-f]{64}[[:space:]]+AS[[:space:]]+compose$'
[[ "$images" =~ $pattern ]] \
  || fail "backend/Dockerfile needs exactly one 'FROM docker/compose-bin:v<version>@sha256:<digest> AS compose'"
image="${BASH_REMATCH[1]}"
[[ "$image" == "$verified" ]] \
  || fail "backend/Dockerfile ships docker compose $image, the Compose file checks are verified against $verified"
grep -qE '^COPY --from=compose /docker-compose /usr/local/lib/docker/cli-plugins/docker-compose$' <<< "$instructions" \
  || fail "backend/Dockerfile does not copy the plugin from the compose stage"
if grep -q 'docker-cli-compose' <<< "$instructions"; then
  fail "backend/Dockerfile installs the unpinned docker-cli-compose package"
fi

steps="$(grep -vE '^[[:space:]]*#' "$WORKFLOW")"
grep -qE -- 'docker build --target compose ' <<< "$steps" \
  || fail "tests.yml does not take docker compose from the compose stage of backend/Dockerfile"
grep -qE -- 'check-compose-version\.sh --installed' <<< "$steps" \
  || fail "tests.yml does not check the installed docker compose version"
# A step starts at "- name:", "- run:" and so on. Neither the build nor the check step may have an "if:": a change of
# the Dockerfile alone selects no tests, and only these steps see which version the pinned digest really holds.
conditional="$(awk '
  function flush() { if (cond && pinned) print "yes"; cond = 0; pinned = 0 }
  /^[[:space:]]*- (name|id|if|uses|run|env|shell|working-directory):/ { flush() }
  /^[[:space:]]*(- )?if:/ { cond = 1 }
  /docker build --target compose |check-compose-version\.sh --installed/ { pinned = 1 }
  END { flush() }
' <<< "$steps")"
[[ -z "$conditional" ]] || fail "tests.yml puts a condition on installing or checking docker compose; it must always run"

echo "ok: the backend image, CI and the Compose file checks use docker compose $verified"
