#!/usr/bin/env bash
# 仮想端末にAPKを入れてテストし、画面画像とログを results/ に集める
set -u
mkdir -p results
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
# テストの合図で、エミュレーターの音量ボタンを外から押す
(
  adb logcat -s AgentTest:I | grep -m1 --line-buffered PRESS_VOLUME_DOWN
  adb emu event send EV_KEY:KEY_VOLUMEDOWN:1 EV_SYN:0:0
  sleep 0.1
  adb emu event send EV_KEY:KEY_VOLUMEDOWN:0 EV_SYN:0:0
) > results/volume.txt 2>&1 &
adb shell am instrument -w com.example.localagent.test/androidx.test.runner.AndroidJUnitRunner | tee results/instrument.txt
adb logcat -d -s AgentTest:V LocalAgent:V AndroidRuntime:E > results/logcat.txt
adb pull /sdcard/Android/data/com.example.localagent/files/. results/ || true
adb shell am start -n com.example.localagent/.MainActivity
sleep 8
adb exec-out screencap -p > results/9_main.png
cat results/logcat.txt results/volume.txt
grep -q "^OK (" results/instrument.txt
