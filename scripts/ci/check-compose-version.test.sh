#!/usr/bin/env bash
# Shell test for check-compose-version.sh against small fixture trees and a stubbed docker CLI, plus the real repository.
# Usage: scripts/ci/check-compose-version.test.sh
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT="$HERE/check-compose-version.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

FAILS=0
LAST_OUT=""
DIGEST="sha256:$(printf 'a%.0s' {1..64})"

# make_repo <dir>: a tree where the Dockerfile, the workflow and DockerSupport agree on compose 5.8.1.
make_repo() {
  local dir="$1"
  mkdir -p "$dir/backend/src/test/java/dev/bethge/shipir" "$dir/.github/workflows"
  cat > "$dir/backend/src/test/java/dev/bethge/shipir/DockerSupport.java" <<JAVA
    public static final String VERIFIED_COMPOSE_VERSION = "5.8.1";
JAVA
  cat > "$dir/backend/Dockerfile" <<DOCKER
# the compose plugin, not the docker-cli-compose package
FROM docker/compose-bin:v5.8.1@$DIGEST AS compose
FROM alpine AS runtime
RUN apk add --no-cache docker-cli
COPY --from=compose /docker-compose /usr/local/lib/docker/cli-plugins/docker-compose
DOCKER
  cat > "$dir/.github/workflows/tests.yml" <<'YAML'
      - run: docker build --target compose --output "$out" backend
      - run: scripts/ci/check-compose-version.sh --installed
YAML
}

# run <ok|fail> <description> <repo dir> [script argument...]
run() {
  local want="$1" desc="$2" dir="$3" status=0 out
  shift 3
  out="$(REPO_ROOT="$dir" "$SCRIPT" "$@" 2>&1)" || status=$?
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

make_repo "$TMP/same"
run ok "matching versions pass" "$TMP/same"

make_repo "$TMP/image"
sed -i 's/compose-bin:v5\.8\.1/compose-bin:v5.9.0/' "$TMP/image/backend/Dockerfile"
run fail "an image version other than the verified one fails" "$TMP/image"
expect_message "the message names both versions" "5.9.0"
expect_message "the message names the verified version" "5.8.1"

make_repo "$TMP/verified"
sed -i 's/"5\.8\.1"/"5.9.0"/' "$TMP/verified/backend/src/test/java/dev/bethge/shipir/DockerSupport.java"
run fail "a verified version other than the image's fails" "$TMP/verified"

make_repo "$TMP/noconstant"
: > "$TMP/noconstant/backend/src/test/java/dev/bethge/shipir/DockerSupport.java"
run fail "a missing verified version fails" "$TMP/noconstant"
expect_message "the missing constant is named" "VERIFIED_COMPOSE_VERSION"

make_repo "$TMP/nodigest"
sed -i "s/@$DIGEST//" "$TMP/nodigest/backend/Dockerfile"
run fail "a compose image without a digest fails" "$TMP/nodigest"
expect_message "the missing digest is named" "digest"

make_repo "$TMP/package"
sed -i 's/apk add --no-cache docker-cli$/apk add --no-cache docker-cli docker-cli-compose/' "$TMP/package/backend/Dockerfile"
run fail "installing the distribution compose package fails" "$TMP/package"
expect_message "the package is named" "docker-cli-compose"

make_repo "$TMP/nocopy"
sed -i '/^COPY --from=compose/d' "$TMP/nocopy/backend/Dockerfile"
run fail "a runtime image without the pinned plugin fails" "$TMP/nocopy"

make_repo "$TMP/ci-other"
sed -i '/--target compose/d' "$TMP/ci-other/.github/workflows/tests.yml"
run fail "CI not taking compose from the Dockerfile stage fails" "$TMP/ci-other"

make_repo "$TMP/ci-unchecked"
sed -i '/--installed/d' "$TMP/ci-unchecked/.github/workflows/tests.yml"
run fail "CI not checking the installed version fails" "$TMP/ci-unchecked"

# The install and check steps run for every test selection: a Dockerfile-only change selects no tests.
make_repo "$TMP/ci-conditional"
sed -i 's/^      - run: \(.*--installed\)$/      - name: Install\n        if: ${{ steps.select.outputs.selection != '"'"'NONE'"'"' }}\n        run: \1/' \
  "$TMP/ci-conditional/.github/workflows/tests.yml"
run fail "a condition on the installed-version step fails" "$TMP/ci-conditional"
expect_message "the condition is named" "condition"

make_repo "$TMP/ci-conditional-first"
sed -i 's/^      - run: \(docker build .*\)$/      - if: false\n        run: \1/' "$TMP/ci-conditional-first/.github/workflows/tests.yml"
run fail "a condition as the first key of the build step fails" "$TMP/ci-conditional-first"

make_repo "$TMP/ci-neighbour"
printf '      - name: Maven verify\n        if: true\n        run: mvn verify\n' >> "$TMP/ci-neighbour/.github/workflows/tests.yml"
run ok "a condition on a following step passes" "$TMP/ci-neighbour"

# --installed: the docker CLI on PATH, stubbed.
mkdir -p "$TMP/bin"
stub_docker() { printf '#!/bin/sh\n%s\n' "$1" > "$TMP/bin/docker"; chmod +x "$TMP/bin/docker"; }
ORIG_PATH="$PATH"
PATH="$TMP/bin:$PATH"

stub_docker 'echo "a warning" >&2; echo v5.8.1'
run ok "the verified installed version passes despite a warning on stderr" "$TMP/same" --installed

stub_docker 'echo 5.1.3'
run fail "another installed version fails" "$TMP/same" --installed
expect_message "the installed version is named" "5.1.3"

stub_docker 'exit 1'
run fail "no working compose CLI fails" "$TMP/same" --installed

PATH="$ORIG_PATH"
run ok "the repository's own Dockerfile, workflow and verified version agree" ""

if (( FAILS > 0 )); then echo "$FAILS test(s) failed"; exit 1; fi
echo "all passed"
