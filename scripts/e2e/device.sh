#!/usr/bin/env bash
# Device-side E2E helper for the DSH Android notifier.
# Requires: ANDROID_HOME SDK with platform-tools/emulator; APK built.
set -euo pipefail

SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
ADB="$SDK/platform-tools/adb"
AVD="${AVD:-pixel7_api36}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
APK="$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"
PKG="app.dsh.notify"

boot() {
  pgrep -f "emulator -avd $AVD" >/dev/null && { echo "emulator already running"; return; }
  "$SDK/emulator/emulator" -avd "$AVD" -no-window -no-audio -no-snapshot -gpu swiftshader_indirect &
  "$ADB" wait-for-device
  until [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do sleep 3; done
  echo booted
}

install() {
  (cd "$ROOT/android" && mise exec -- gradle :app:assembleDebug --console=plain)
  "$ADB" install -r "$APK"
  "$ADB" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
}

# launch <full-startup-url> [session-id]
launch() {
  "$ADB" shell am force-stop "$PKG"
  "$ADB" logcat -c
  local extras="--es dsh_url '$1'"
  [ $# -ge 2 ] && extras="$extras --es dsh_session '$2'"
  "$ADB" shell "am start -n $PKG/.MainActivity $extras"
}

log()  { "$ADB" logcat -d -s DshNotify:*; }
notif() { "$ADB" shell dumpsys notification --noredact | grep -E "app.dsh.notify|android.title=|android.text="; }
shot() { "$ADB" shell screencap -p /sdcard/e2e.png && "$ADB" pull /sdcard/e2e.png "${1:-$ROOT/android/test-artifacts/e2e.png}" >/dev/null; }
bg()   { "$ADB" shell input keyevent KEYCODE_HOME; }
cleanup() {
  "$ADB" shell am force-stop "$PKG" || true
  "$ADB" shell cmd statusbar collapse || true
  "$ADB" emu kill || true
}

cmd="${1:-}"
shift || true
case "$cmd" in
  boot) boot ;;
  install) install ;;
  launch) launch "$@" ;;
  log) log ;;
  notif) notif ;;
  shot) shot "$@" ;;
  bg) bg ;;
  cleanup) cleanup ;;
  *) echo "usage: $0 {boot|install|launch <url> [session]|log|notif|shot|bg|cleanup}"; exit 1 ;;
esac
