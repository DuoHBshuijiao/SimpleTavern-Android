#!/bin/sh
# Launch the stage at a frozen scene time on the connected device/emulator and save a full-screen capture.
# Usage: sh tools/stage-shots/shot.sh <name> [am start extras...]
#   e.g. sh tools/stage-shots/shot.sh t6 --ef time 6 --ef energy 1
# Env: ADB (path to adb), PKG (default com.simpletavern.app.debug), OUT (default build/stage-shots), WAIT (seconds).
ADB=${ADB:-adb}
PKG=${PKG:-com.simpletavern.app.debug}
OUT=${OUT:-build/stage-shots}
name=$1; shift
mkdir -p "$OUT"
$ADB shell am force-stop $PKG
$ADB logcat -c
$ADB shell am start -W -n $PKG/com.simpletavern.app.stage.StageActivity --ez hud false "$@" >/dev/null
for i in $(seq 1 40); do $ADB logcat -d -s Stage:I | grep -q "built" && break; sleep 0.5; done
sleep ${WAIT:-2.5}
$ADB exec-out screencap -p > "$OUT/$name.png"
