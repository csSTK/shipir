#!/usr/bin/env bash
# Starts the nginx image with the real templates and checks the security headers on static answers
# (SPA page, hashed asset, 404 asset) with and without SHIPIR_HTTPS=true (HSTS), and that /api and /ws forward the
# client Host (with port) and X-Forwarded-Host to a stub upstream that echoes them. Then posts 5 MB and 12 MB uploads to
# each upload endpoint through /api to a stub upstream and checks that they arrive (no 413), while the same bodies (and
# 12 MB, past the 8m default) to /api/auth/login and to look-alike paths get 413. Runs check-upload-limit.sh (no Docker) first. Needs Docker; run from anywhere.
# The image is the one the Dockerfile's last FROM names, so the checks test the image that ships. --print-image prints it and exits.
set -euo pipefail
cd "$(dirname "$0")"

DOCKERFILE=${CHECK_DOCKERFILE:-../Dockerfile}

# Prints the image of the last FROM line (flags such as --platform and an AS name are skipped; a digest stays part of it).
# Fails with a message when the file has no FROM line.
last_stage_image() {
  local line from="" word
  local -a words
  [ -r "$1" ] || { echo "cannot read $1" >&2; return 1; }
  while IFS= read -r line || [ -n "$line" ]; do
    line=${line%$'\r'}
    if [[ $line =~ ^[[:space:]]*[Ff][Rr][Oo][Mm][[:space:]]+(.*)$ ]]; then from=${BASH_REMATCH[1]}; fi
  done <"$1"
  if [ -z "$from" ]; then echo "no FROM line in $1: cannot tell which nginx image to check" >&2; return 1; fi
  read -ra words <<<"$from"
  for word in "${words[@]}"; do
    case $word in --*) continue ;; esac
    printf '%s\n' "$word"
    return 0
  done
  echo "FROM line without an image in $1" >&2
  return 1
}

IMAGE=$(last_stage_image "$DOCKERFILE") || exit 1
if [ "${1:-}" = --print-image ]; then echo "$IMAGE"; exit 0; fi
PORT=${CHECK_PORT:-18089}
UPSTREAM_PORT=${CHECK_UPSTREAM_PORT:-18090}
# The test container gets the Dockerfile's default, as the real image does
MAX_UPLOAD=$(sed -n 's/^ENV SHIPIR_MAX_UPLOAD_SIZE=//p' "$DOCKERFILE")
name=shipir-nginx-headers-$$
stub=shipir-nginx-upstream-$$
echostub=shipir-nginx-echo-$$
net=shipir-nginx-net-$$
tmp=""
echoconf=$(mktemp)
cleanup() {
  docker rm -f "$name" "$stub" "$echostub" >/dev/null 2>&1 || true
  docker network rm "$net" >/dev/null 2>&1 || true
  rm -f "$echoconf"
  if [ -n "$tmp" ]; then rm -rf "$tmp"; fi
}
trap cleanup EXIT

fail=0
check() { # description, headers, pattern
  if ! grep -qiE "$3" <<<"$2"; then echo "FAIL: $1 (missing /$3/)"; fail=1; else echo "ok:   $1"; fi
}

wait_for() { # URL, container: returns once the URL answers, else shows the container log and exits
  for _ in $(seq 40); do curl -fs -o /dev/null "$1" && return; sleep 0.25; done
  docker logs "$2"; exit 1
}

run() { # SHIPIR_HTTPS value, BACKEND_URL
  docker rm -f "$name" >/dev/null 2>&1 || true
  docker run -d --name "$name" --network "$net" -p "127.0.0.1:$PORT:8080" \
    -e BACKEND_URL="$2" -e NGINX_RESOLVER=127.0.0.11 -e SHIPIR_HTTPS="$1" -e SHIPIR_MAX_UPLOAD_SIZE="$MAX_UPLOAD" \
    -v "$PWD/default.conf.template:/etc/nginx/templates/default.conf.template:ro" \
    -v "$PWD/security-headers.inc.template:/etc/nginx/templates/security-headers.inc.template:ro" \
    -v "$PWD/api-proxy.inc.template:/etc/nginx/templates/api-proxy.inc.template:ro" \
    "$IMAGE" >/dev/null
  wait_for "http://127.0.0.1:$PORT/" "$name"
}

if ! ./check-upload-limit.sh; then fail=1; fi

docker network create "$net" >/dev/null
for path in / /assets/missing.js /some/spa/route; do
  run false http://127.0.0.1:1
  h=$(curl -si "http://127.0.0.1:$PORT$path" | tr -d '\r')
  check "$path CSP default-src" "$h" "^content-security-policy: default-src 'self'"
  check "$path CSP frame-ancestors" "$h" "frame-ancestors 'none'"
  check "$path CSP connect-src same-origin only" "$h" "connect-src 'self';"
  check "$path nosniff" "$h" "^x-content-type-options: nosniff"
  check "$path X-Frame-Options" "$h" "^x-frame-options: DENY"
  check "$path Referrer-Policy" "$h" "^referrer-policy: no-referrer"
  check "$path Permissions-Policy" "$h" "^permissions-policy: camera=\(\)"
  if grep -qi "^strict-transport-security" <<<"$h"; then echo "FAIL: $path sends HSTS without SHIPIR_HTTPS"; fail=1; fi
done

run true http://127.0.0.1:1
h=$(curl -si "http://127.0.0.1:$PORT/" | tr -d '\r')
check "HSTS when SHIPIR_HTTPS=true" "$h" "^strict-transport-security: max-age=31536000; includeSubDomains"

# Echo upstream: answers every request with the Host headers it received as the body.
cat >"$echoconf" <<'CONF'
server {
    listen 8080;
    location / {
        default_type text/plain;
        return 200 "host: $http_host\nx-forwarded-host: $http_x_forwarded_host\n";
    }
}
CONF
chmod 644 "$echoconf"
docker run -d --name "$echostub" --network "$net" -v "$echoconf:/etc/nginx/conf.d/default.conf:ro" "$IMAGE" >/dev/null
run false "http://$echostub:8080"
for path in /api/ping /ws/ping; do
  seen=$(curl -s -H "Host: localhost:$PORT" "http://127.0.0.1:$PORT$path" | tr -d '\r')
  check "$path forwards Host with port" "$seen" "^host: localhost:$PORT\$"
  check "$path forwards X-Forwarded-Host with port" "$seen" "^x-forwarded-host: localhost:$PORT\$"
  # a client-supplied X-Forwarded-Host must be overwritten, never passed on
  seen=$(curl -s -H "Host: localhost:$PORT" -H "X-Forwarded-Host: evil.example" "http://127.0.0.1:$PORT$path" | tr -d '\r')
  check "$path overwrites client X-Forwarded-Host" "$seen" "^x-forwarded-host: localhost:$PORT\$"
  if grep -qi "evil.example" <<<"$seen"; then echo "FAIL: $path passes on a client X-Forwarded-Host"; fail=1; fi
  # HTTP/1.0 sends no Host header: nginx falls back to server name and port
  seen=$(curl -s -0 -H "Host:" "http://127.0.0.1:$PORT$path" | tr -d '\r')
  check "$path without Host gets server name and port" "$seen" "^host: _:8080\$"
  check "$path without Host sets X-Forwarded-Host" "$seen" "^x-forwarded-host: _:8080\$"
done

# Upload endpoints (see the UPLOAD ENDPOINTS list in default.conf.template) take the large limit: 5 MB and, past the
# 8m default of the other /api routes, 12 MB must reach the upstream; nginx's 1 MB default would answer 413 before proxying.
docker run -d --name "$stub" --network "$net" -p "127.0.0.1:$UPSTREAM_PORT:8080" \
  -v "$PWD/upload-stub.conf:/etc/nginx/conf.d/default.conf:ro" "$IMAGE" >/dev/null
wait_for "http://127.0.0.1:$UPSTREAM_PORT/" "$stub"
run false "http://$stub:8080"
tmp=$(mktemp -d)
head -c 5242880 /dev/zero >"$tmp/5mb.bin"
head -c 12582912 /dev/zero >"$tmp/12mb.bin"
HOST_ID=11111111-2222-3333-4444-555555555555

post() { # method, path, payload file -> HTTP status; the answer body is left in $tmp/answer
  curl -s -o "$tmp/answer" -w '%{http_code}' --path-as-is -X "$1" -F "file=@$3" "http://127.0.0.1:$PORT$2" || true
}
expect_upload() { # method, path, payload file, size in bytes
  local code answer
  code=$(post "$1" "$2" "$3")
  answer=$(cat "$tmp/answer")
  if [ "$code" = 200 ] && [[ $answer =~ ^upstream-ok\ length=([0-9]+) ]] && [ "${BASH_REMATCH[1]}" -ge "$4" ]; then
    echo "ok:   $4 byte $1 $2 reaches the upstream"
  else
    echo "FAIL: $4 byte $1 $2 answered $code: ${answer:0:200}"; fail=1
  fi
}
expect_413() { # method, path, payload file
  local code
  code=$(post "$1" "$2" "$3")
  if [ "$code" = 413 ]; then echo "ok:   $(stat -c %s "$3") byte $1 $2 gets 413"; else echo "FAIL: $(stat -c %s "$3") byte $1 $2 answered $code, expected 413"; fail=1; fi
}

uploads=(
  "PUT /api/hosts/$HOST_ID/containers/abc123def/files"
  "POST /api/hosts/$HOST_ID/images/build"
  "POST /api/hosts/$HOST_ID/volumes/my_volume/restore"
)
for endpoint in "${uploads[@]}"; do
  read -r method path <<<"$endpoint"
  expect_upload "$method" "$path" "$tmp/5mb.bin" 5242880
  expect_upload "$method" "$path" "$tmp/12mb.bin" 12582912
done

# Every other /api route is limited to 8m: JSON-sized bodies pass, oversized ones are refused before they are spooled.
expect_upload POST /api/hosts/$HOST_ID/deployments "$tmp/5mb.bin" 5242880
expect_413 POST /api/auth/login "$tmp/12mb.bin"
# Look-alikes of the upload paths and attempts to reach the large limit for /api/auth/login must not get it either.
for path in \
  "//api/auth/login" \
  "/api/./auth/login" \
  "/api/auth/%6cogin" \
  "/api/hosts/$HOST_ID/images/build/" \
  "/api/hosts/$HOST_ID/images/build/../../../auth/login" \
  "/api/hosts/$HOST_ID/images/build/%2e%2e/%2e%2e/%2e%2e/auth/login" \
  "/api/hosts/$HOST_ID/images/buildx" \
  "/api/hosts/not-a-uuid/images/build" \
  "/api/hosts/$HOST_ID/volumes/my_volume/stored-backups/f.tar/restore" \
  "/api/hosts/$HOST_ID/volumes/a/b/restore" \
  "/api/hosts/$HOST_ID/containers/abc/files/download"; do
  expect_413 POST "$path" "$tmp/12mb.bin"
done

exit $fail
