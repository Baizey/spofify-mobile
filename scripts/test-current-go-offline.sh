#!/usr/bin/env bash
# Paired Android/Go test; no provider or production network access.
set -euo pipefail
# The sole source pin; the JVM test checks the fixture's reported revision against it.
revision=e2dc51479d3d123bbf59928db86a9e10508d21ee
repo=${1:?Usage: bash scripts/test-current-go-offline.sh /path/to/spofify-go [Gradle options]}
shift
root=$(mktemp -d "${TMPDIR:-/tmp}/spofify-android-go.XXXXXXXX")
trap 'rm -rf -- "$root"' EXIT
mkdir "$root/src"
git -C "$repo" archive "$revision" | tar -x -C "$root/src"
(cd "$root/src" && GOPROXY=off GOSUMDB=off go build -trimpath -ldflags "-X main.sourceRevision=$revision" -o "$root/fixture" ./cmd/offline-fixture)
cd -- "$(dirname -- "$0")/.."
: "${GRADLE_USER_HOME:=$root/gradle}"
if [[ $(realpath -m "$GRADLE_USER_HOME") == $(realpath -m "$HOME/.gradle") ]]; then
    echo 'Use an isolated GRADLE_USER_HOME, not the shared Gradle cache.' >&2
    exit 1
fi
export GRADLE_USER_HOME
SPOFIFY_GO_FIXTURE_BIN="$root/fixture" SPOFIFY_GO_FIXTURE_REVISION="$revision" \
SPOFIFY_GO_HISTORY_ROW_PLAY_FIXTURE_BIN="$root/fixture" SPOFIFY_GO_HISTORY_ROW_PLAY_FIXTURE_REVISION="$revision" \
    ./gradlew --no-daemon "$@" :app:testDebugUnitTest --rerun --tests '*AccountPersonalGoFixtureTest' \
    --tests '*HistoryRowPlayGoFixtureTest.orderedPlayUsesAuthoritativeQueueForBothReadersAndFencesLateNext'
