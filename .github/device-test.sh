#!/usr/bin/env bash
# 仮想端末にAPKを入れてテストし、画面画像とログを results/ に集める
set -u
mkdir -p results
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
adb shell am instrument -w com.example.localagent.test/androidx.test.runner.AndroidJUnitRunner | tee results/instrument.txt
adb logcat -d -s AgentTest:V LocalAgent:V AndroidRuntime:E > results/logcat.txt
adb pull /sdcard/Android/data/com.example.localagent/files/. results/ || true
adb shell am start -n com.example.localagent/.MainActivity
sleep 4
adb exec-out screencap -p > results/9_main.png
cat results/logcat.txt
grep -q "^OK (" results/instrument.txt
