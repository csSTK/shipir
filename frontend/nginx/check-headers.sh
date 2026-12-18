#!/usr/bin/env bash
# Starts the nginx image with the real templates and checks the security headers on static answers
# (SPA page, hashed asset, 404 asset) with and without SHIPIR_HTTPS=true (HSTS), and that /api and /ws forward the
# client Host (with port) and X-Forwarded-Host, checked against a stub upstream that echoes them. Needs Docker; run from anywhere.
set -euo pipefail
cd "$(dirname "$0")"

IMAGE=nginxinc/nginx-unprivileged:1.30.6-alpine
PORT=${CHECK_PORT:-18089}
name=shipir-nginx-headers-$$
stub=$name-stub
net=$name-net
stubconf=$(mktemp)
trap 'docker rm -f "$name" "$stub" >/dev/null 2>&1 || true; docker network rm "$net" >/dev/null 2>&1 || true; rm -f "$stubconf"' EXIT

fail=0
check() { # description, headers, pattern
  if ! grep -qiE "$3" <<<"$2"; then echo "FAIL: $1 (missing /$3/)"; fail=1; else echo "ok:   $1"; fi
}

run() { # SHIPIR_HTTPS value, optional backend URL, optional network
  docker rm -f "$name" >/dev/null 2>&1 || true
  docker run -d --name "$name" -p "127.0.0.1:$PORT:8080" ${3:+--network "$3"} \
    -e BACKEND_URL="${2:-http://127.0.0.1:1}" -e NGINX_RESOLVER=127.0.0.11 -e SHIPIR_HTTPS="$1" \
    -v "$PWD/default.conf.template:/etc/nginx/templates/default.conf.template:ro" \
    -v "$PWD/security-headers.inc.template:/etc/nginx/templates/security-headers.inc.template:ro" \
    "$IMAGE" >/dev/null
  for _ in $(seq 40); do curl -fs -o /dev/null "http://127.0.0.1:$PORT/" && return; sleep 0.25; done
  docker logs "$name"; exit 1
}

for path in / /assets/missing.js /some/spa/route; do
  run false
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

run true
h=$(curl -si "http://127.0.0.1:$PORT/" | tr -d '\r')
check "HSTS when SHIPIR_HTTPS=true" "$h" "^strict-transport-security: max-age=31536000; includeSubDomains"

# Stub upstream: answers every request with the Host headers it received as the body.
cat >"$stubconf" <<'CONF'
server {
    listen 8080;
    location / {
        default_type text/plain;
        return 200 "host: $http_host\nx-forwarded-host: $http_x_forwarded_host\n";
    }
}
CONF
chmod 644 "$stubconf"
docker network create "$net" >/dev/null
docker run -d --name "$stub" --network "$net" -v "$stubconf:/etc/nginx/conf.d/default.conf:ro" "$IMAGE" >/dev/null
run false "http://$stub:8080" "$net"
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

exit $fail
