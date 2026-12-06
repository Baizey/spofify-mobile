#!/usr/bin/env bash
set -euo pipefail

# Hosted CI only. Never discover or connect to a workstation device or ADB server.
: "${RUNNER_TEMP:?}" "${ANDROID_HOME:?}"
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]
state=$(mktemp -d "$RUNNER_TEMP/mobile-credit-avd.XXXXXX")
export ANDROID_AVD_HOME="$state/avd" ANDROID_EMULATOR_HOME="$state/emulator"
export ANDROID_ADB_SERVER_PORT=5038
unset ADB_SERVER_SOCKET ANDROID_SERIAL
adb="$ANDROID_HOME/platform-tools/adb"
serial=emulator-5564
emu_pid=''
cleanup() {
    if [[ -n "$emu_pid" ]]; then kill "$emu_pid" 2>/dev/null || true; wait "$emu_pid" 2>/dev/null || true; fi
    "$adb" kill-server || true
    rm -rf -- "$state"
}
trap cleanup EXIT

image='system-images;android-35;google_apis;x86_64'
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install 'emulator' 'platform-tools' "$image"
mkdir -p "$ANDROID_AVD_HOME" "$ANDROID_EMULATOR_HOME"
printf 'no\n' | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd --name mobile-credit --package "$image" --device pixel_6
sudo chmod a+rw /dev/kvm
"$adb" start-server
"$ANDROID_HOME/emulator/emulator" -avd mobile-credit -port 5564 -accel on -gpu swiftshader_indirect \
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

export ANDROID_SERIAL="$serial"
./gradlew --no-daemon :app:connectedDebugAndroidTest
mkdir -p "$RUNNER_TEMP/mobile-credit-render"
for name in track-credit-rows.png track-credit-rows-large-text.png; do
    "$adb" -s "$serial" exec-out run-as dev.spofify.mobile cat "cache/$name" > "$RUNNER_TEMP/mobile-credit-render/$name"
    test -s "$RUNNER_TEMP/mobile-credit-render/$name"
done
