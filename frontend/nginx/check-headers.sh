#!/usr/bin/env bash
# Starts the nginx image with the real templates and checks the security headers on static answers
# (SPA page, hashed asset, 404 asset) with and without SHIPIR_HTTPS=true (HSTS), and that /api and /ws forward the
# client Host (with port) and X-Forwarded-Host to a stub upstream that echoes them. Then posts a 5 MB upload through /api
# to a stub upstream and checks that it arrives (no 413). Runs check-upload-limit.sh (no Docker) first. Needs Docker; run from anywhere.
set -euo pipefail
cd "$(dirname "$0")"

IMAGE=nginxinc/nginx-unprivileged:1.30.6-alpine
PORT=${CHECK_PORT:-18089}
UPSTREAM_PORT=${CHECK_UPSTREAM_PORT:-18090}
# The test container gets the Dockerfile's default, as the real image does
MAX_UPLOAD=$(sed -n 's/^ENV SHIPIR_MAX_UPLOAD_SIZE=//p' ../Dockerfile)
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

# A 5 MB multipart upload to /api must reach the upstream; nginx's 1 MB default would answer 413 before proxying.
docker run -d --name "$stub" --network "$net" -p "127.0.0.1:$UPSTREAM_PORT:8080" \
  -v "$PWD/upload-stub.conf:/etc/nginx/conf.d/default.conf:ro" "$IMAGE" >/dev/null
wait_for "http://127.0.0.1:$UPSTREAM_PORT/" "$stub"
run false "http://$stub:8080"
tmp=$(mktemp -d)
head -c 5242880 /dev/zero >"$tmp/payload.bin"
code=$(curl -s -o "$tmp/answer" -w '%{http_code}' -F "file=@$tmp/payload.bin" "http://127.0.0.1:$PORT/api/upload-check")
answer=$(cat "$tmp/answer")
if [ "$code" = 200 ] && [[ $answer =~ ^upstream-ok\ length=([0-9]+) ]] && [ "${BASH_REMATCH[1]}" -ge 5242880 ]; then
  echo "ok:   5 MB upload to /api reaches the upstream"
else
  echo "FAIL: 5 MB upload to /api answered $code: ${answer:0:200}"; fail=1
fi

exit $fail
