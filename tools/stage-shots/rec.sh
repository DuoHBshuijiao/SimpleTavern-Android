#!/bin/sh
# Record the stage on the emulator/device while it runs, then cut frames for frame-by-frame review.
# Usage: sh tools/stage-shots/rec.sh <name> <seconds> <fps> [am start extras...]
#   Starts the stage with the extras, records <seconds>, pulls the video and writes <name>_NNN.png at <fps>.
# Env: ADB, PKG, OUT (default build/stage-rec), FFMPEG (default ffmpeg), WAIT (seconds before recording starts),
#      TAP ("x y": tap there once recording runs, e.g. to open a deck), TAP_AT (seconds after start, default 1).
ADB=${ADB:-adb}
PKG=${PKG:-com.simpletavern.app.debug}
OUT=${OUT:-build/stage-rec}
FFMPEG=${FFMPEG:-ffmpeg}
name=$1; secs=$2; fps=$3; shift 3
mkdir -p "$OUT"
$ADB shell am force-stop $PKG
$ADB logcat -c
$ADB shell am start -n $PKG/com.simpletavern.app.stage.StageActivity --ez hud false "$@" >/dev/null
sleep ${WAIT:-0}
$ADB shell rm -f /sdcard/stage-rec.mp4
$ADB shell screenrecord --time-limit $secs --bit-rate 16000000 /sdcard/stage-rec.mp4 &
rec=$!
if [ -n "$TAP" ]; then sleep ${TAP_AT:-1}; $ADB shell input tap $TAP; fi
wait $rec
sleep 1
$ADB pull /sdcard/stage-rec.mp4 "$OUT/$name.mp4" >/dev/null
rm -f "$OUT/${name}"_*.png
$FFMPEG -loglevel error -i "$OUT/$name.mp4" -vf "fps=$fps,scale=360:-1" "$OUT/${name}_%03d.png"
ls "$OUT" | grep -c "^${name}_"
