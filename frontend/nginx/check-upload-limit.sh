#!/usr/bin/env bash
# Checks, without Docker, that nginx accepts every upload the backend accepts and nothing else gets the large limit: only
# the upload locations of default.conf.template (the UPLOAD ENDPOINTS list) get client_max_body_size from
# SHIPIR_MAX_UPLOAD_SIZE, the Dockerfile default is at least spring.servlet.multipart.max-request-size, the general /api
# location keeps a small fixed limit, and every multipart endpoint found in the backend controllers is matched by one of
# the upload locations (a new upload endpoint missing from the list fails here). Renders the template with envsubst, or sed
# where envsubst is missing. check-headers.sh runs this first and then posts real uploads through the image.
set -euo pipefail
cd "$(dirname "$0")"

TEMPLATE=default.conf.template
DOCKERFILE=../Dockerfile
APP_YML=../../backend/src/main/resources/application.yml
BACKEND_SRC=../../backend/src/main/java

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

locations() { # rendered config on stdin -> one "<regex><TAB><client_max_body_size>" line per /api location, in file order
  awk '/^    location ~ "?\^\/api/ {regex = $3; gsub(/"/, "", regex); limit = ""; inside = 1}
       inside && $1 == "client_max_body_size" {limit = $2; sub(/;$/, "", limit)}
       inside && /^    }/ {print regex "\t" limit; inside = 0}'
}

sample_path() { # path template of a backend endpoint -> a concrete path (ids as UUIDs, other variables as plain names)
  sed -E 's/\{(id|hostId)\}/11111111-2222-3333-4444-555555555555/g; s/\{[^}]+\}/sample/g' <<<"$1"
}

backend_upload_paths() { # "<METHOD> <path template>" of every multipart endpoint in the backend controllers
  local file base line path
  while IFS= read -r file; do
    base=$(grep -m1 -oP '@RequestMapping\("\K[^"]*' "$file" || true)
    while IFS= read -r line; do
      path=$(grep -oP 'Mapping\((value = )?"\K[^"]*' <<<"$line" || true)
      echo "$(sed -E 's/^ *@([A-Za-z]+)Mapping.*/\1/' <<<"$line" | tr '[:lower:]' '[:upper:]') $base$path"
    done < <(grep -E 'consumes *= *MediaType\.MULTIPART_FORM_DATA_VALUE' "$file")
  done < <(grep -rlE 'consumes *= *MediaType\.MULTIPART_FORM_DATA_VALUE' "$BACKEND_SRC")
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
table=$(locations <<<"$rendered")
upload_regexes=$(awk -F'\t' -v big="$default" '$2 == big {print $1}' <<<"$table")
general=$(awk -F'\t' '$1 == "^/api(/|$)" {print $2}' <<<"$table")

if [ "$(grep -c 'client_max_body_size' <<<"$rendered")" -ne "$(wc -l <<<"$table")" ]; then
  bad "client_max_body_size must appear exactly once per /api location"
elif [ -z "$upload_regexes" ]; then
  bad "no /api location gets client_max_body_size $default"
else
  ok "$(wc -l <<<"$upload_regexes") /api upload locations get client_max_body_size $default"
fi

if [ -z "$general" ]; then
  bad "the general /api location (^/api(/|\$)) sets no client_max_body_size"
elif [ "$general" = "$default" ] || [ "$(to_bytes "$general")" -ge "$(to_bytes "$default")" ]; then
  bad "the general /api location limit $general is not smaller than the upload limit $default"
elif [ "$(tail -1 <<<"$table" | cut -f1)" != '^/api(/|$)' ]; then
  bad "the general /api location must come last, regex locations match in file order"
else
  ok "general /api location is limited to $general, after the upload locations"
fi

# No upload location may be loose: each regex is anchored at both ends and the login route never matches one
while IFS= read -r regex; do
  [ -n "$regex" ] || continue
  case $regex in
    '^/api/'*'$') ;;
    *) bad "upload location $regex is not anchored with ^/api/ ... \$" ;;
  esac
  for path in /api/auth/login /api/auth/login/ /api/hosts /api/ping; do
    if grep -qP "$regex" <<<"$path"; then bad "upload location $regex matches $path"; fi
  done
done <<<"$upload_regexes"

# Every backend multipart endpoint is matched by an upload location, and (the other way round) every upload location
# matches at least one backend multipart endpoint, so the list neither lags behind nor keeps removed endpoints.
endpoints=$(backend_upload_paths)
if [ -z "$endpoints" ]; then
  bad "found no multipart endpoint in the backend controllers ($BACKEND_SRC): has the check gone stale?"
fi
while IFS= read -r endpoint; do
  [ -n "$endpoint" ] || continue
  path=$(sample_path "${endpoint#* }")
  covered=0
  while IFS= read -r regex; do
    if [ -n "$regex" ] && grep -qP "$regex" <<<"$path"; then covered=1; fi
  done <<<"$upload_regexes"
  if [ "$covered" -eq 1 ]; then
    ok "upload endpoint $endpoint is covered by an upload location"
  else
    bad "backend upload endpoint $endpoint (e.g. $path) matches no upload location in $TEMPLATE; add it to the UPLOAD ENDPOINTS list"
  fi
done <<<"$endpoints"
while IFS= read -r regex; do
  [ -n "$regex" ] || continue
  matched=0
  while IFS= read -r endpoint; do
    [ -n "$endpoint" ] || continue
    if grep -qP "$regex" <<<"$(sample_path "${endpoint#* }")"; then matched=1; fi
  done <<<"$endpoints"
  if [ "$matched" -eq 0 ]; then bad "upload location $regex matches no backend multipart endpoint"; fi
done <<<"$upload_regexes"

override=$(render "$TEMPLATE" 5m)
if [ "$(locations <<<"$override" | awk -F'\t' '$2 == "5m"' | wc -l)" -eq "$(wc -l <<<"$upload_regexes")" ]; then
  ok "overriding SHIPIR_MAX_UPLOAD_SIZE changes the limit of every upload location"
else
  bad "overriding SHIPIR_MAX_UPLOAD_SIZE to 5m does not change every upload location"
fi

exit $fail
