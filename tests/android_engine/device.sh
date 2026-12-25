#!/usr/bin/env bash
# Führt die von run.sh gebaute Test-APK auf einem Emulator aus und entfernt sie wieder. Aufruf: device.sh APK
set -euo pipefail
PKG=de.evp.helfer.enginetest; I="$PKG/de.evp.helfer.net.EngineProbe"
[ "$(adb shell getprop ro.boot.qemu | tr -d '\r')" = 1 ] || [ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] || { echo "refusing: not an emulator" >&2; exit 2; }
adb install -r "$1" > /dev/null
trap 'adb shell settings put global http_proxy :0; adb uninstall $PKG > /dev/null' EXIT
adb logcat -c
adb shell am instrument -w "$I" | tr -d '\r'
adb shell settings put global http_proxy 127.0.0.1:9
adb shell am instrument -w -e proxy 1 "$I" | tr -d '\r'
adb logcat -d -v raw -s ENGINE_TEST:I | tr -d '\r'
[ "$(adb logcat -d -v raw -s ENGINE_TEST:I | grep -c '^RESULT engine PASS')" = 2 ]
