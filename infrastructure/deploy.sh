#!/usr/bin/env bash
# Runs on the server, in /srv/team-chat. Deploys (or rolls back to) one image tag:
#   ./deploy.sh <git-commit-sha>
# The app instances are replaced one at a time, and the second only once the first is healthy, so one
# is always serving. If the first doesn't become healthy, the script stops there and the old version
# keeps running on the second.
#
# During a deploy the old and new versions run side by side against one database, so every migration
# must work with the previous version's code (add first, remove in a later release).
set -euo pipefail
cd "$(dirname "$0")"

tag="${1:?usage: deploy.sh <image-tag>}"
export IMAGE_TAG="$tag"

compose() { docker compose --env-file .env "$@"; }

compose pull --quiet
compose up -d --wait postgres redis
# Not waited for: a problem with the file store must not block a release.
compose up -d files
compose up -d --wait --no-deps app-1
compose up -d --wait --no-deps app-2
compose up -d --remove-orphans
# Saved only now, so after a failed deploy it still names the last version that worked. Commands run by
# hand later use it: docker compose --env-file .env --env-file release.env ...
echo "IMAGE_TAG=${tag}" > release.env
docker image prune -f > /dev/null
compose ps
