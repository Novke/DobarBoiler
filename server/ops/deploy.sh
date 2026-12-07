#!/usr/bin/env bash
# Redeploy the history server (container dobarboiler-boilerd) from a git ref, with a rollback tag.
#   bash server/ops/deploy.sh --preview        # what would be deployed, changes nothing
#   bash server/ops/deploy.sh                  # build origin/master, replace the container
#   bash server/ops/deploy.sh --ref origin/feat/x   # test a branch (it stays deployed until the next deploy)
#   bash server/ops/deploy.sh --rollback       # put the newest pre-* image back
#
# Builds from `git archive` of the ref, so it never depends on which branch a checkout has out, and the running
# image is always traceable: label dobarboiler.git-sha + /data/tmp/dobarboiler-server-deploy.last.
# The first install (database, preview, Grafana, backup, MCP) is still server/ops/go-live.sh.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
IMAGE=dobarboiler-boilerd
CONTAINER=dobarboiler-boilerd
LAST=/data/tmp/dobarboiler-server-deploy.last
REF=origin/master
MODE=deploy
while [ $# -gt 0 ]; do
  case "$1" in
    --preview) MODE=preview ;;
    --rollback) MODE=rollback ;;
    --ref) REF="${2:?--ref needs a value}"; shift ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

health() {
  for _ in $(seq 1 30); do
    if curl -sf 127.0.0.1:8020/api/v1/health | grep -q '"ok":true'; then return 0; fi
    sleep 3
  done
  return 1
}

if [ "$MODE" = rollback ]; then
  # `docker images` lists newest first; the newest pre-* tag is what ran before the last deploy.
  prev="$(docker images --format '{{.Tag}}' "$IMAGE" | grep '^pre-' | head -1 || true)"
  [ -n "$prev" ] || { echo "no pre-* image to roll back to" >&2; exit 1; }
  echo "rolling back to $IMAGE:$prev"
  docker tag "$IMAGE:$prev" "$IMAGE:latest"
  docker compose -f "$REPO/server/docker-compose.yml" up -d --no-build
  health && echo "rollback ok" || { echo "health check FAILED after rollback" >&2; exit 1; }
  exit 0
fi

git -C "$REPO" fetch -q origin
SHA="$(git -C "$REPO" rev-parse --verify "$REF^{commit}")"
SHORT="${SHA:0:7}"
RUNNING="$(docker inspect -f '{{index .Config.Labels "dobarboiler.git-sha"}}' "$CONTAINER" 2>/dev/null || true)"
echo "ref $REF -> $SHORT; running: ${RUNNING:-unknown (built before this script)}"

if [ "$MODE" = deploy ] && [ "$RUNNING" = "$SHA" ]; then
  echo "already running $SHORT, nothing to do"
  exit 0
fi

if [ "$MODE" = preview ]; then
  if [ -n "$RUNNING" ] && git -C "$REPO" cat-file -e "$RUNNING^{commit}" 2>/dev/null; then
    echo "server/ changes since the running build:"
    git -C "$REPO" diff --stat "$RUNNING" "$SHA" -- server | tail -20
  fi
  exit 0
fi

SRC="$(mktemp -d /data/tmp/boilerd-build.XXXXXX)"
trap 'rm -rf "$SRC"' EXIT
git -C "$REPO" archive "$SHA" server | tar -x -C "$SRC"

# Keep the running image as the rollback point before it is replaced (docker-disk-cleanup keeps the newest 3 pre-*).
if docker image inspect "$IMAGE:latest" >/dev/null 2>&1; then
  docker tag "$IMAGE:latest" "$IMAGE:pre-$SHORT"
  echo "rollback tag $IMAGE:pre-$SHORT"
fi

docker build -q --label "dobarboiler.git-sha=$SHA" -t "$IMAGE:latest" "$SRC/server" >/dev/null
docker compose -f "$SRC/server/docker-compose.yml" up -d --no-build

if health; then
  echo "$SHA $(date -Is) $REF" > "$LAST"
  echo "deployed $SHORT"
else
  echo "health check FAILED, rolling back" >&2
  if docker image inspect "$IMAGE:pre-$SHORT" >/dev/null 2>&1; then
    docker tag "$IMAGE:pre-$SHORT" "$IMAGE:latest"
    docker compose -f "$SRC/server/docker-compose.yml" up -d --no-build
    health && echo "rolled back to the previous image" >&2
  fi
  exit 1
fi
