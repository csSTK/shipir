#!/usr/bin/env bash
# Shell test for the image check-headers.sh takes from the Dockerfile's last FROM line: small fixture Dockerfiles, no Docker.
# Usage: frontend/nginx/check-headers.test.sh
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT="$HERE/check-headers.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

FAILS=0
DIGEST="sha256:$(printf 'a%.0s' {1..64})"

# dockerfile <name> <content>: writes a fixture Dockerfile and prints its path
dockerfile() {
  local path="$TMP/$1"
  printf '%s\n' "$2" >"$path"
  echo "$path"
}

# expect_image <description> <expected image> <Dockerfile>
expect_image() {
  local out status=0
  out="$(CHECK_DOCKERFILE="$3" "$SCRIPT" --print-image 2>&1)" || status=$?
  if [[ $status -eq 0 && "$out" == "$2" ]]; then
    echo "ok   $1"
  else
    echo "FAIL $1: exit $status, output: $out"; FAILS=$((FAILS + 1))
  fi
}

# expect_failure <description> <message the output must contain> <Dockerfile>
expect_failure() {
  local out status=0
  out="$(CHECK_DOCKERFILE="$3" "$SCRIPT" --print-image 2>&1)" || status=$?
  if [[ $status -ne 0 && "$out" == *"$2"* ]]; then
    echo "ok   $1"
  else
    echo "FAIL $1: exit $status, output: $out"; FAILS=$((FAILS + 1))
  fi
}

shipped=$(dockerfile shipped 'FROM node:26.15.1-alpine AS build
RUN pnpm build

FROM nginxinc/nginx-unprivileged:1.31.7-alpine
EXPOSE 8080')
bumped=$(dockerfile bumped 'FROM node:26.15.1-alpine AS build
FROM nginxinc/nginx-unprivileged:1.32.0-alpine')

expect_image "the last FROM names the served image" "nginxinc/nginx-unprivileged:1.31.7-alpine" "$shipped"
expect_image "a changed FROM tag changes the image" "nginxinc/nginx-unprivileged:1.32.0-alpine" "$bumped"

flags=$(dockerfile flags 'FROM --platform=$BUILDPLATFORM node:26 AS build
FROM --platform=linux/amd64 nginxinc/nginx-unprivileged:1.31.7-alpine AS served   ')
expect_image "a --platform flag and an AS name are skipped, trailing spaces ignored" "nginxinc/nginx-unprivileged:1.31.7-alpine" "$flags"

digest=$(dockerfile digest "FROM nginxinc/nginx-unprivileged:1.31.7-alpine@$DIGEST")
expect_image "a digest stays part of the image" "nginxinc/nginx-unprivileged:1.31.7-alpine@$DIGEST" "$digest"

commented=$(dockerfile commented 'FROM nginx:1.0
# FROM nginxinc/nginx-unprivileged:1.29.0-alpine
   # FROM nginx:0.1
from nginxinc/nginx-unprivileged:1.31.7-alpine')
expect_image "comment lines and a lower-case FROM are handled" "nginxinc/nginx-unprivileged:1.31.7-alpine" "$commented"

none=$(dockerfile none 'RUN echo built
EXPOSE 8080')
expect_failure "a Dockerfile without FROM fails" "no FROM line" "$none"

comments_only=$(dockerfile comments-only '# FROM nginx:1.31.7-alpine')
expect_failure "a FROM that only sits in a comment fails" "no FROM line" "$comments_only"

no_image=$(dockerfile no-image 'FROM --platform=linux/amd64')
expect_failure "a FROM line without an image fails" "FROM line without an image" "$no_image"

expect_failure "a missing Dockerfile fails" "cannot read" "$TMP/absent"

# the repository's own Dockerfile is the default
out="$("$SCRIPT" --print-image)"
if [[ "$out" == nginxinc/nginx-unprivileged:* ]]; then echo "ok   the repository Dockerfile yields an nginx-unprivileged image"; else echo "FAIL repository Dockerfile yields: $out"; FAILS=$((FAILS + 1)); fi

if [[ $FAILS -gt 0 ]]; then echo "$FAILS check(s) failed"; exit 1; fi
echo "all checks passed"
