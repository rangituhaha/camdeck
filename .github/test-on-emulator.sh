#!/bin/bash
mkdir -p /tmp/out
adb install -r CamDeck.apk > /tmp/out/install.txt 2>&1
adb logcat -c
adb shell am start -W -n com.camdeck.app/.MainActivity > /tmp/out/start.txt 2>&1
sleep 25
adb exec-out screencap -p > /tmp/out/screen1.png
(adb shell pidof com.camdeck.app || echo "NOT RUNNING") > /tmp/out/pid.txt
adb shell am start -W -n com.camdeck.app/.MainActivity >> /tmp/out/start.txt 2>&1
sleep 12
adb exec-out screencap -p > /tmp/out/screen2.png
adb logcat -d -v time > /tmp/out/logcat.txt
grep -E "FATAL|AndroidRuntime|camdeck|DEBUG|crash|Exception" /tmp/out/logcat.txt | head -300 > /tmp/out/logcat-short.txt
true
