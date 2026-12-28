#!/usr/bin/env bash
# 仮想端末にAPKを入れてテストし、画面画像とログを results/ に集める
set -u
mkdir -p results
PART=${1:-tests}
P=com.example.localagent
adb install -r -g app/build/outputs/apk/debug/app-debug.apk

if [ "$PART" = tests ]; then
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# 本物のボタンと同じ入り口へ書き込むには root が要る
adb root; adb wait-for-device
adb logcat -c
# テストの合図で、入力装置に直接、音量ボタンの信号を流す
(
  grep -m1 PRESS_VOLUME_DOWN <(adb logcat -s AgentTest:I)
  adb shell getevent -lp
  key=$(adb shell getevent -lp | awk '/add device/{d=$4} /KEY_VOLUMEDOWN/{print d; exit}')
  echo "音量ボタンの入力装置: $key"
  adb shell "sendevent $key 1 114 1; sendevent $key 0 0 0; sleep 0.1; sendevent $key 1 114 0; sendevent $key 0 0 0"
) > results/volume.txt 2>&1 &
adb shell am instrument -w com.example.localagent.test/androidx.test.runner.AndroidJUnitRunner | tee results/instrument.txt
adb logcat -d -s AgentTest:V LocalAgent:V AndroidRuntime:E > results/logcat.txt
adb pull /sdcard/Android/data/com.example.localagent/files/. results/ || true
cat results/logcat.txt results/volume.txt
grep -q "^OK (" results/instrument.txt
exit
fi

# 呼び出しパネルの開閉を、OSのアニメーションを有効にして録画する
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $scale 1; done
adb shell input keyevent KEYCODE_HOME
# テストの終了でサービスが切れているので、いったんオフにしてからつなぎ直す
adb shell settings delete secure enabled_accessibility_services
sleep 2
adb shell settings put secure enabled_accessibility_services $P/$P.AgentAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb shell cmd role add-role-holder android.app.role.ASSISTANT $P
adb shell am start -S -a android.settings.SETTINGS
sleep 6
adb shell dumpsys accessibility | grep -i 'bound services\|enabled services' > results/services.txt
# 起動直後の仮想端末は遅いので、録画の前に一度開閉して温めておく
adb shell input keyevent KEYCODE_ASSIST; sleep 12
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell am start -a android.settings.SETTINGS; sleep 3
adb shell screenrecord --time-limit 18 --bit-rate 12000000 /sdcard/panel.mp4 &
sleep 2
adb shell input keyevent KEYCODE_ASSIST; sleep 5
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell input keyevent KEYCODE_ASSIST; sleep 2
adb exec-out screencap -p > results/8_panel_second.png
wait $!
adb pull /sdcard/panel.mp4 results/ || true

# 同じ開閉を8倍ゆっくり動かして撮り、キーボードと入力欄がそろって動くかを見る
adb shell input keyevent KEYCODE_BACK; sleep 1; adb shell input keyevent KEYCODE_BACK; sleep 2
for scale in window_animation_scale animator_duration_scale; do adb shell settings put global $scale 8; done
adb shell screenrecord --time-limit 34 --bit-rate 12000000 /sdcard/slow.mp4 &
sleep 2
adb shell input keyevent KEYCODE_ASSIST; sleep 17
adb shell input keyevent KEYCODE_BACK; sleep 5
adb shell input keyevent KEYCODE_BACK
wait $!
adb pull /sdcard/slow.mp4 results/ || true
for scale in window_animation_scale animator_duration_scale; do adb shell settings put global $scale 1; done

# 会話から設定を開き、戻るジェスチャーで閉じるまでを録画する
adb shell screenrecord --time-limit 16 --bit-rate 12000000 /sdcard/app.mp4 &
sleep 1
adb shell am start -n $P/.MainActivity
sleep 5
adb shell input tap 700 2116; sleep 2
adb shell input text light; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input tap 96 190; sleep 2
adb shell input keyevent KEYCODE_BACK
wait $!
adb pull /sdcard/app.mp4 results/ || true

adb shell am start -n com.example.localagent/.MainActivity
sleep 8
adb exec-out screencap -p > results/9_main.png
test -s results/app.mp4 && test -s results/slow.mp4
