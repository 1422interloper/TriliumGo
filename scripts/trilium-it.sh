#!/usr/bin/env bash
# Runs the sync, database and app tests against a throwaway Trilium server in Podman (or Docker).
#
#   scripts/trilium-it.sh            # Trilium v0.108.0
#   IT_ONLY=1 scripts/trilium-it.sh  # only the real-server tests (what CI runs)
#   TRILIUM_VERSION=v0.107.0 scripts/trilium-it.sh
#   KEEP=1 scripts/trilium-it.sh     # leave the server running afterwards
set -euo pipefail

VERSION="${TRILIUM_VERSION:-v0.108.0}"
IMAGE="docker.io/triliumnext/trilium:${VERSION}"
NAME="trilium-go-it-$$"
PASSWORD="it-password"
ENGINE="$(command -v podman || command -v docker)"
cd "$(dirname "$0")/.."

cleanup() { [[ "${KEEP:-}" == 1 ]] || "$ENGINE" rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT

echo "Starting $IMAGE as $NAME"
"$ENGINE" run -d --rm --name "$NAME" -p 127.0.0.1::8080 "$IMAGE" >/dev/null
PORT="$("$ENGINE" port "$NAME" 8080 | head -1 | sed 's/.*://')"
URL="http://127.0.0.1:${PORT}"

for _ in $(seq 1 90); do
  curl -sf "$URL/api/setup/status" >/dev/null && break
  sleep 1
done
curl -sf "$URL/api/setup/status" >/dev/null || { echo "Server did not start"; "$ENGINE" logs "$NAME" | tail -30; exit 1; }

# First-run setup: an empty document (no demo notes), then the password.
curl -sf -X POST "$URL/api/setup/new-document?skipDemoDb" -H 'Content-Type: application/json' -d '{}'
curl -s -o /dev/null -X POST "$URL/set-password" --data-urlencode "password1=$PASSWORD" --data-urlencode "password2=$PASSWORD"
echo "Trilium $VERSION ready at $URL"

ARGS=(-PtriliumItUrl="$URL" -PtriliumItPassword="$PASSWORD")
[[ "${IT_ONLY:-}" == 1 ]] && ARGS+=(-PtriliumItOnly)
# --rerun reruns just the test tasks (not code generation) even if nothing else changed.
./gradlew :core:sync:test --rerun :core:data:testDebugUnitTest --rerun :app:testDebugUnitTest --rerun --console=plain "${ARGS[@]}" "$@"

# The server tests skip themselves without a server; here every one of them must have run.
for RESULT in \
  core/sync/build/test-results/test/TEST-interloper.io.triliumgo.sync.testing.ReferenceStoreServerTest.xml \
  core/data/build/test-results/testDebugUnitTest/TEST-interloper.io.triliumgo.data.RoomStoreServerTest.xml \
  core/data/build/test-results/testDebugUnitTest/TEST-interloper.io.triliumgo.data.edit.NoteWriterServerTest.xml \
  app/build/test-results/testDebugUnitTest/TEST-interloper.io.triliumgo.sync.AppServerTest.xml; do
  if [[ ! -f "$RESULT" ]] || ! grep -q 'skipped="0"' "$RESULT"; then
    echo "$(basename "$RESULT") did not run against the server"; exit 1
  fi
done

if [[ "${KEEP:-}" == 1 ]]; then
  echo "Server left running: $URL (password $PASSWORD); stop with: $ENGINE rm -f $NAME"
fi
