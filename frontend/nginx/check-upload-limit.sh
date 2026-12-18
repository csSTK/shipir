#!/usr/bin/env bash
# Checks, without Docker, that nginx accepts every upload the backend accepts: the /api location of
# default.conf.template gets client_max_body_size from SHIPIR_MAX_UPLOAD_SIZE, and the Dockerfile default is at least
# spring.servlet.multipart.max-request-size. Renders the template with envsubst, or sed where envsubst is missing.
# check-headers.sh runs this first and then posts a real upload through the image.
set -euo pipefail
cd "$(dirname "$0")"

TEMPLATE=default.conf.template
DOCKERFILE=../Dockerfile
APP_YML=../../backend/src/main/resources/application.yml

fail=0
ok() { echo "ok:   $1"; }
bad() { echo "FAIL: $1"; fail=1; }

to_bytes() { # nginx size (201m, 1g, 512k, plain bytes) or Spring size (201MB, 1GB, 10KB, 5B) -> bytes
  local value=$1 number unit
  number=${value%%[!0-9]*}
  unit=$(tr '[:upper:]' '[:lower:]' <<<"${value#"$number"}")
  case $unit in
    ""|b) echo $((number)) ;;
    k|kb) echo $((number * 1024)) ;;
    m|mb) echo $((number * 1024 * 1024)) ;;
    g|gb) echo $((number * 1024 * 1024 * 1024)) ;;
    *) echo "unparsable size: $value" >&2; exit 1 ;;
  esac
}

render() { # template, value of SHIPIR_MAX_UPLOAD_SIZE -> rendered config on stdout
  if command -v envsubst >/dev/null; then
    SHIPIR_MAX_UPLOAD_SIZE=$2 envsubst '${SHIPIR_MAX_UPLOAD_SIZE}' <"$1"
  else
    sed "s|\${SHIPIR_MAX_UPLOAD_SIZE}|$2|g" "$1"
  fi
}

api_location() { # rendered config on stdin -> the /api location block only
  awk -v pattern='location ~ ^/api' 'index($0, pattern) {inside = 1} inside {print} inside && /^    }/ {exit}'
}

default=$(sed -n 's/^ENV SHIPIR_MAX_UPLOAD_SIZE=//p' "$DOCKERFILE")
backend=$(awk '/^    multipart:/ {inside = 1; next} inside && /^    [^ ]/ {inside = 0} inside && /^      max-request-size:/ {print $2; exit}' "$APP_YML" | tr -d "\"'")

if [ -z "$default" ]; then
  bad "Dockerfile sets no default for SHIPIR_MAX_UPLOAD_SIZE"
elif [ -z "$backend" ]; then
  bad "application.yml sets no spring.servlet.multipart.max-request-size"
elif [ "$(to_bytes "$default")" -lt "$(to_bytes "$backend")" ]; then
  bad "nginx default $default is smaller than backend max-request-size $backend"
else
  ok "nginx default $default is at least backend max-request-size $backend"
fi

rendered=$(render "$TEMPLATE" "$default")
if [ "$(grep -c 'client_max_body_size' <<<"$rendered")" -ne 1 ]; then
  bad "client_max_body_size must appear exactly once, inside the /api location"
elif ! grep -q "^ *client_max_body_size $default;$" < <(api_location <<<"$rendered"); then
  bad "client_max_body_size $default is not inside the /api location"
else
  ok "/api location sets client_max_body_size $default"
fi

override=$(render "$TEMPLATE" 5m)
if grep -q "^ *client_max_body_size 5m;$" < <(api_location <<<"$override"); then
  ok "overriding SHIPIR_MAX_UPLOAD_SIZE changes the rendered /api limit"
else
  bad "overriding SHIPIR_MAX_UPLOAD_SIZE to 5m does not change the rendered /api limit"
fi

exit $fail
