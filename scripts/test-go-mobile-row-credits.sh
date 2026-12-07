#!/usr/bin/env bash
# Paired Android/Go credit identity test using only a disposable local Go fixture.
set -euo pipefail
repo=${1:?Usage: bash scripts/test-go-mobile-row-credits.sh /path/to/spofify-go <40-character Go commit> [Gradle options]}
revision=${2:?Supply the exact Go commit containing the manual credit projection and fixture}
[[ "$revision" =~ ^[0-9a-f]{40}$ && $(git -C "$repo" rev-parse --verify "$revision^{commit}") == "$revision" ]]
shift 2
root=$(mktemp -d "${TMPDIR:-/tmp}/spofify-android-credits.XXXXXXXX")
trap 'rm -rf -- "$root"' EXIT
mkdir "$root/src"
git -C "$repo" archive "$revision" | tar -x -C "$root/src"
(cd "$root/src" && GOCACHE="$root/go-build" GOPROXY=off GOSUMDB=off go build -trimpath \
    -ldflags "-X main.sourceRevision=$revision" -o "$root/fixture" ./cmd/offline-fixture)
cd -- "$(dirname -- "$0")/.."
: "${GRADLE_USER_HOME:=$root/gradle}"
if [[ $(realpath -m "$GRADLE_USER_HOME") == $(realpath -m "$HOME/.gradle") ]]; then
    echo 'Use an isolated GRADLE_USER_HOME, not the shared Gradle cache.' >&2
    exit 1
fi
export GRADLE_USER_HOME
SPOFIFY_GO_ROW_CREDITS_FIXTURE_BIN="$root/fixture" SPOFIFY_GO_ROW_CREDITS_FIXTURE_REVISION="$revision" \
    ./gradlew --no-daemon "$@" :app:testDebugUnitTest --tests '*MobileRowCreditsGoFixtureTest'
