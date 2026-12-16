#!/bin/bash
# Runs the real app on an emulator and drives it through the real receiver (adb route).
set -x
mkdir -p out
adb install -r -g F1Controller.apk
adb logcat -c
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell settings put system accelerometer_rotation 0
adb shell am start -W -n com.aswin.f1controller/.MainActivity
sleep 6
adb exec-out screencap -p > out/1_waiting.png
python3 -u tests/emulator_client.py 2>&1 | tee out/emulator.txt
adb logcat -d -b crash > out/crash.txt
adb shell pidof com.aswin.f1controller >> out/emulator.txt || echo "FAIL app is not running" >> out/emulator.txt
! grep -q FAIL out/emulator.txt
