#!/usr/bin/env bash
# Starts freshly built images with the PRODUCTION compose file (same settings and memory limits): both
# app instances against an empty database, behind the web container. CI runs this before pushing images.
#
# Why: tests run on the full JDK and without Caddy; production runs the image's JRE behind it. An image
# that can't start, or a proxy that can't reach it, must never reach the registry or the server.
#
# Usage: infrastructure/startup-check.sh <image-tag>   (both images must already be built locally)
set -euo pipefail

tag="${1:?usage: startup-check.sh <image-tag>}"
dir="$(cd "$(dirname "$0")" && pwd)"
override="$(mktemp)"

# Only additions to the production file: a local port, no restart loop (a crash must show up as a
# stopped container), and a private network in place of the server's shared "edge".
cat > "$override" <<'YAML'
services:
  app-1: { restart: "no" }
  app-2: { restart: "no" }
  web:
    ports: ["127.0.0.1:18081:80"]
networks:
  edge: !override {}
YAML

compose() {
  IMAGE_TAG="$tag" DB_PASSWORD="startup-check-only" \
  FILES_ACCESS_KEY="GK111111111111111111111111" \
  FILES_SECRET_KEY="$(printf '1%.0s' {1..64})" FILES_RPC_SECRET="$(printf '2%.0s' {1..64})" \
    docker compose -p chat-startup-check -f "$dir/compose.prod.yaml" -f "$override" "$@"
}
cleanup() {
  compose down --volumes --remove-orphans > /dev/null 2>&1 || true
  rm -f "$override"
}
trap cleanup EXIT

expect() { # status, path
  local got
  got="$(curl -s -o /dev/null -w '%{http_code}' --retry 5 --retry-all-errors "http://127.0.0.1:18081$2")"
  [ "$got" = "$1" ] || { echo "GET $2: expected $1, got $got"; return 1; }
  echo "GET $2: $got"
}

if compose up -d --wait --wait-timeout 150 --pull missing \
  && expect 200 /actuator/health/readiness \
  && expect 200 / \
  && expect 401 /api/auth/me \
  && expect 404 /actuator/prometheus \
  && expect 403 /files/unsigned; then
  echo "Images $tag start and answer"
  exit 0
fi
echo "Images $tag failed the start-up check. Last log lines:"
compose ps -a
compose logs --no-color --tail 60 app-1 app-2 web files
exit 1
