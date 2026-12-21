#!/usr/bin/env bash
set -euo pipefail

# Hosted CI only. Never discover or connect to a workstation device or ADB server.
: "${RUNNER_TEMP:?}" "${ANDROID_HOME:?}"
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]
suite=${1:-all}
case "$suite" in
    all|compose|playback) ;;
    *) echo "Unknown emulator suite: $suite" >&2; exit 2 ;;
esac
state=$(mktemp -d "$RUNNER_TEMP/mobile-credit-avd.XXXXXX")
export ANDROID_AVD_HOME="$state/avd" ANDROID_EMULATOR_HOME="$state/emulator"
export ANDROID_ADB_SERVER_PORT=5038
unset ADB_SERVER_SOCKET ANDROID_SERIAL
adb="$ANDROID_HOME/platform-tools/adb"
serial=emulator-5564
emu_pid=''
stop_avd() {
    if [[ -n "$emu_pid" ]]; then
        kill "$emu_pid" 2>/dev/null || true
        wait "$emu_pid" 2>/dev/null || true
        emu_pid=''
    fi
}
cleanup() {
    stop_avd
    "$adb" kill-server || true
    rm -rf -- "$state"
}
trap cleanup EXIT

image='system-images;android-35;google_apis;x86_64'
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install 'emulator' 'platform-tools' "$image"
mkdir -p "$ANDROID_AVD_HOME" "$ANDROID_EMULATOR_HOME"
sudo chmod a+rw /dev/kvm
"$adb" start-server
start_avd() {
    local avd=$1 gpu=$2 i
    printf 'no\n' | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd --name "$avd" --package "$image" --device pixel_6
    "$ANDROID_HOME/emulator/emulator" -avd "$avd" -port 5564 -accel on -gpu "$gpu" \
        -no-window -no-audio -no-snapshot -no-boot-anim > "$state/emulator.log" 2>&1 &
    emu_pid=$!
    for ((i = 0; i < 90; i++)); do
        if [[ $(timeout 3 "$adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true) == 1 ]]; then break; fi
        if ! kill -0 "$emu_pid" 2>/dev/null; then break; fi
        sleep 2
    done
    if [[ $(timeout 3 "$adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true) != 1 ]]; then
        tail -100 "$state/emulator.log" >&2
        exit 1
    fi
    "$adb" -s "$serial" install -t app/build/outputs/apk/debug/app-debug.apk
    "$adb" -s "$serial" install -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
}

outputs="$RUNNER_TEMP/mobile-credit-render"
mkdir -p "$outputs"
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging app/build/outputs/apk/debug/app-debug.apk \
    | grep '^package:' > "$outputs/settings-version-debug-apk.txt"
# Invoke the already-built APKs directly so the debug package remains available for screenshot extraction.
runner=dev.spofify.mobile.test/androidx.test.runner.AndroidJUnitRunner
background_test=dev.spofify.mobile.playback.BackgroundPlaybackAdmissionTest
lyrics_test=dev.spofify.mobile.playback.LyricsTimelineTest
picker_test=dev.spofify.mobile.playback.DevicePickerTest
seekbar_test=dev.spofify.mobile.playback.SeekbarStyleTest
skip_test=dev.spofify.mobile.playback.OfflineSkipTest
horizon_test=dev.spofify.mobile.feature.personal.PlaylistHorizonTest

# A disconnected emulator otherwise leaves the next adb call waiting until job timeout.
check_device() {
    if ! timeout 5 "$adb" -s "$serial" get-state 2>/dev/null | grep -x device >/dev/null; then
        echo "Hosted emulator disconnected" >&2
        ps -p "$emu_pid" -o pid,stat,rss,etime,comm >&2 || true
        free -h >&2
        grep -Ei 'fatal|error|warning|panic|crash' "$state/emulator.log" | tail -30 >&2 || true
        exit 1
    fi
}

# Pair the short Horizon run with playback to balance the two independent runners.
if [[ $suite != compose ]]; then
    # Emulator 37.3.10 crashes on Horizon captures under SwiftShader. Use a disposable
    # Lavapipe AVD here; keep the existing renderer for timing-sensitive player tests.
    start_avd mobile-horizon lavapipe
    status=0
    timeout 180 "$adb" -s "$serial" shell am instrument -w -r -e class "$horizon_test" "$runner" \
        | tee "$outputs/horizon-instrumentation.txt" || status=$?
    check_device
    if [[ "$status" != 0 ]] || ! grep -Eq '^OK \(3 tests\)' "$outputs/horizon-instrumentation.txt"; then
        "$adb" -s "$serial" logcat -d -t 200 > "$outputs/horizon-logcat.txt"
        exit 1
    fi

    for state_name in expanded compact large; do
        name="playlist-horizon-$state_name.png"
        "$adb" -s "$serial" exec-out run-as dev.spofify.mobile cat "cache/$name" > "$outputs/$name"
        test -s "$outputs/$name"
    done
    stop_avd
fi

start_avd mobile-credit swiftshader_indirect
if [[ $suite != playback ]]; then
    status=0
    "$adb" -s "$serial" shell am instrument -w -r -e hostedTokenCopy true \
        -e notClass "$background_test,$lyrics_test,$picker_test,$seekbar_test,$skip_test,$horizon_test" "$runner" \
        | tee "$outputs/instrumentation.txt" || status=$?
    check_device
    renders=(browse-controls.png quick-add.png quick-add-picker.png track-credit-rows.png track-credit-rows-large-text.png
        playlist-credit-sheet.png track-credit-dropdown-large-text.png
        settings-storage-calculating.png settings-storage-estimate.png music-storage-estimate.png
        music-storage-ready.png music-storage-unavailable.png playlist-storage-rows.png playlist-counts.png
        playlist-overview.png playlist-banner.png
        library-sync-notice.png library-sync-unavailable.png library-sync-restored.png library-sync-draft.png
        playlist-availability-pending.png playlist-availability-confirmed.png playlist-availability-offline.png
        settings-version-normal.png settings-version-large-text.png
        api-token-create.png api-token-lifetime.png api-token-setup-preview.png api-token-list.png api-token-revoke.png
        api-token-date.png api-token-limit.png api-token-duplicate.png api-token-offline.png
        recent-short.png recent-100-top.png recent-100-bottom.png
        history-top-full.png history-top-playing.png history-top-past-artists.png history-top-all.png history-top-short-large-text.png
        history-rank-sheet.png history-rank-sheet-large-text.png history-top-large-text-facts.png rule-filters.png rule-song-options.png
        history-recent-ordered-play.png history-top-ordered-play.png
        artist-loading-normal-identity.png artist-loading-normal-releases.png
        artist-loading-compact-large-text-identity.png artist-loading-compact-large-text-releases.png
        artist-loading-sparse-guests.png artist-loading-sparse-single.png artist-loading-sparse-complete.png)
    "$adb" -s "$serial" logcat -d -s ArtistLoadingTest:I > "$outputs/artist-loading-measurements.txt"
    for name in "${renders[@]}"; do
        if "$adb" -s "$serial" shell run-as dev.spofify.mobile test -s "cache/$name"; then
            "$adb" -s "$serial" exec-out run-as dev.spofify.mobile cat "cache/$name" > "$outputs/$name"
        fi
    done
    if [[ "$status" != 0 ]] || ! grep -Eq '^OK \([1-9][0-9]* tests?\)' "$outputs/instrumentation.txt"; then
        "$adb" -s "$serial" logcat -d -t 200 > "$outputs/logcat.txt"
        exit 1
    fi
    for name in "${renders[@]}"; do
        test -s "$outputs/$name"
    done

    # Verify the real picker on the stock emulator configuration before resizing for lyrics.
    status=0
    "$adb" -s "$serial" shell am instrument -w -r -e class "$picker_test" "$runner" \
        | tee "$outputs/device-picker-instrumentation.txt" || status=$?
    picker_renders=(device-picker-trigger.png device-picker-swapped-labels.png device-picker-rename.png
        device-picker-trigger-unknown.png device-picker-trigger-offline.png device-picker-unselected.png
        resume.tsv resume-{00..15}.png)
    for name in "${picker_renders[@]}"; do
        if "$adb" -s "$serial" shell run-as dev.spofify.mobile test -s "cache/$name"; then
            "$adb" -s "$serial" exec-out run-as dev.spofify.mobile cat "cache/$name" > "$outputs/$name"
        fi
    done
    if [[ "$status" != 0 ]] || ! grep -Eq '^OK \(2 tests\)' "$outputs/device-picker-instrumentation.txt"; then
        "$adb" -s "$serial" logcat -d -t 200 > "$outputs/device-picker-logcat.txt"
        exit 1
    fi
    for name in "${picker_renders[@]}"; do test -s "$outputs/$name"; done
fi

if [[ $suite == compose ]]; then exit 0; fi

# Render the real horizontal seek control and appearance picker at two Android screen widths.
"$adb" -s "$serial" shell wm density 320
for width in 320 600; do
    "$adb" -s "$serial" shell wm size "$((width * 2))x1440"
    status=0
    "$adb" -s "$serial" shell am instrument -w -r -e seekbarWidth "$width" -e class "$seekbar_test" "$runner" \
        > "$state/seekbar-${width}dp.txt" || status=$?
    renders=()
    for key in picker 0 1 2 3 4 5 loading-{0..5} local missing focus; do
        renders+=("seekbar-$key-${width}dp.png")
    done
    if [[ "$width" == 320 ]]; then renders+=(wave.tsv wave-{00..15}.png); fi
    for name in "${renders[@]}"; do
        if "$adb" -s "$serial" shell run-as dev.spofify.mobile test -s "cache/$name"; then
            "$adb" -s "$serial" exec-out run-as dev.spofify.mobile cat "cache/$name" > "$outputs/$name"
        fi
    done
    if [[ "$status" != 0 ]] || ! grep -Eq '^OK \(1 test\)' "$state/seekbar-${width}dp.txt"; then
        tail -80 "$state/seekbar-${width}dp.txt" >&2
        exit 1
    fi
    for name in "${renders[@]}"; do test -s "$outputs/$name"; done
done

# Use the actual Android configuration on this disposable emulator, not a local-density override.
"$adb" -s "$serial" shell wm size 640x1140
"$adb" -s "$serial" shell wm density 320
run_lyrics_case() {
    local scale=$1 method=$2 prefix=${3%.png} render status=0
    shift 2
    "$adb" -s "$serial" shell settings put system font_scale "$scale" || return 1
    "$adb" -s "$serial" shell am instrument -w -r -e lyricsHosted true -e class "$lyrics_test#$method" "$runner" \
        | tee "$state/$prefix-instrumentation.txt" || status=$?
    # Keep any frames rendered before a failed assertion; passing cases still require every frame.
    for render in "$@"; do
        if "$adb" -s "$serial" shell run-as dev.spofify.mobile test -s "cache/$render"; then
            "$adb" -s "$serial" exec-out run-as dev.spofify.mobile cat "cache/$render" > "$outputs/$render" || return 1
        fi
    done
    if [[ "$status" != 0 ]] || ! grep -Eq '^OK \(1 test\)' "$state/$prefix-instrumentation.txt"; then
        return 1
    fi
    for render in "$@"; do
        test -s "$outputs/$render" || return 1
    done
}
lyrics_status=0
run_lyrics_case 1.0 defaultAt320dpGuardsNativeGesturesAndPreservesPause \
    lyrics-compact-320dp.png lyrics-plain-320dp.png lyrics-missing-320dp.png || lyrics_status=1
run_lyrics_case 1.0 keyboardFocusColorsThePlaybackThumbAndTrackWithoutMovingPlayback \
    lyrics-compact-320dp-keyboard.png || lyrics_status=1
run_lyrics_case 1.0 artistAndSystemBackRestoreOnlyTheExactFullPlayerOccurrence lyrics-credit-return.png || lyrics_status=1
run_lyrics_case 1.0 measuredWaveformAt320dpKeepsControlsAlignedWithoutReadout \
    full-player-measured-waveform-320dp.png full-player-waiting-320dp.png || lyrics_status=1
"$adb" -s "$serial" shell wm size 640x1480
run_lyrics_case 1.0 newSelectionShowsItsTitleBeforeTheDeviceResponds pending-track-title.png || lyrics_status=1
# Capture the transition too. Some virtual devices have no video encoder, so require the PNGs independently.
"$adb" -s "$serial" shell screenrecord --time-limit 17 --bit-rate 4000000 /sdcard/transport.mp4 > "$state/record.log" 2>&1 &
recorder=$!
run_lyrics_case 1.0 transportKeepsTheCurrentLineAndWaveformWhileWaitingForTheDevice \
    transport-paused.png transport-pending.png transport-playing.png transport-seek.png || lyrics_status=1
if wait "$recorder"; then "$adb" -s "$serial" pull /sdcard/transport.mp4 "$outputs/transport.mp4" || true; fi
"$adb" -s "$serial" shell wm size 640x1140
run_lyrics_case 1.65 largeAt320dpKeepsHeaderAndRailFixedAndRecoversWrappedFirstAndLast \
    lyrics-compact-320dp-large.png lyrics-compact-320dp-large-first.png lyrics-compact-320dp-large-last.png || lyrics_status=1
"$adb" -s "$serial" shell wm size 1200x1440
run_lyrics_case 1.0 wideRailUsesCueCentersAndGuardsDragCommit \
    lyrics-wide-600dp.png lyrics-wide-600dp-read-only.png lyrics-wide-600dp-drag-preview.png || lyrics_status=1
if [[ "$lyrics_status" != 0 ]]; then exit "$lyrics_status"; fi
"$adb" -s "$serial" shell settings put system font_scale 1.0
"$adb" -s "$serial" shell wm density reset
"$adb" -s "$serial" shell wm size reset

# Fresh debug-app data, exact test selector, and an explicit result marker; a skipped test is not a pass.
"$adb" -s "$serial" shell pm clear dev.spofify.mobile | grep -Fx Success
expect_early=${SPOFIFY_EXPECT_EARLY_MEDIA_FOREGROUND:-true}
case "$expect_early" in
    true) marker=held-fgs-and-advanced ;;
    false) marker=baseline-held-no-fgs ;; # Build only the fixture/script on the unpatched revision for this control.
    *) exit 2 ;;
esac
status=0
"$adb" -s "$serial" shell am instrument -w -r -e class "$background_test#serviceProtectsRealBufferingBeforeTheActivityStops" \
    -e expectEarlyMediaForeground "$expect_early" "$runner" \
    | tee "$outputs/background-playback-instrumentation.txt" || status=$?
if [[ "$status" != 0 ]] || ! grep -Eq '^OK \(1 test\)' "$outputs/background-playback-instrumentation.txt" ||
    ! grep -q "^INSTRUMENTATION_STATUS: background_playback_admission=$marker" "$outputs/background-playback-instrumentation.txt"; then
    "$adb" -s "$serial" logcat -d -t 200 > "$outputs/background-playback-logcat.txt"
    exit 1
fi

if [[ "$expect_early" == true ]]; then
    "$adb" -s "$serial" shell pm clear dev.spofify.mobile | grep -Fx Success
    status=0
    "$adb" -s "$serial" shell am instrument -w -r \
        -e class "$background_test#verifiedPlaylistHintStartsRealAudioBeforeQueueAndDoesNotSeekOnCommit" "$runner" \
        | tee "$outputs/playlist-fast-start-instrumentation.txt" || status=$?
    if [[ "$status" != 0 ]] || ! grep -Eq '^OK \(1 test\)' "$outputs/playlist-fast-start-instrumentation.txt" ||
        ! grep -q '^INSTRUMENTATION_STATUS: playlist_fast_start=advanced-before-queue' "$outputs/playlist-fast-start-instrumentation.txt"; then
        "$adb" -s "$serial" logcat -d -t 200 > "$outputs/playlist-fast-start-logcat.txt"
        exit 1
    fi
fi

# Last on the disposable emulator. Only loopback is needed to install the test downloads.
"$adb" -s "$serial" shell pm clear dev.spofify.mobile | grep -Fx Success
"$adb" -s "$serial" shell wm density 320
"$adb" -s "$serial" shell wm size 640x1480
"$adb" -s "$serial" shell cmd connectivity airplane-mode enable
"$adb" -s "$serial" shell svc wifi disable
"$adb" -s "$serial" shell svc data disable
sleep 2
"$adb" -s "$serial" shell screenrecord --time-limit 35 --bit-rate 8000000 /sdcard/offline-skips.mp4 > "$state/skips.log" 2>&1 &
recorder=$!
status=0
"$adb" -s "$serial" shell am instrument -w -r -e class "$skip_test" "$runner" \
    | tee "$outputs/offline-skips.txt" || status=$?
if wait "$recorder"; then "$adb" -s "$serial" pull /sdcard/offline-skips.mp4 "$outputs/offline-skips.mp4" || true; fi
for index in {0..6} missing; do
    "$adb" -s "$serial" exec-out run-as dev.spofify.mobile cat "cache/skip-$index.png" > "$outputs/skip-$index.png"
done
if [[ "$status" != 0 ]] || ! grep -Eq '^OK \(1 test\)' "$outputs/offline-skips.txt"; then
    "$adb" -s "$serial" logcat -d -t 200 > "$outputs/offline-skips-logcat.txt"
    exit 1
fi
