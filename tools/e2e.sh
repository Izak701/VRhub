#!/bin/bash
PKG=com.vrvideo.app; OUT=e2e-out; mkdir -p $OUT; R=$OUT/result.txt; : > $R
ok() { if [ "$1" = 1 ]; then echo "OK $2"; else echo "FAIL $2"; fi | tee -a $R; }
shot() { sleep "${2:-0}"; adb exec-out screencap -p > "$OUT/$1.png"; }
key() { for k in "$@"; do adb shell input keyevent "$k"; sleep 0.8; done; }
top() { adb shell dumpsys activity activities | grep -m1 -E "topResumedActivity" | grep -oE "$PKG/[.A-Za-z]+"; }
alive() { ok $(adb shell pidof $PKG >/dev/null && echo 1 || echo 0) "$1: приложение живо ($(top))"; }
ff() { ffmpeg -loglevel error -y "$@"; }
ff -f lavfi -i testsrc2=s=640x360:r=24:d=12 -f lavfi -i sine=d=12 -c:v libx264 -pix_fmt yuv420p -c:a aac /tmp/plain.mp4
ff -f lavfi -i testsrc2=s=640x360:r=24:d=12 -f lavfi -i sine=d=12 -filter_complex "[0]scale=320:360,setsar=1,split[a][b];[a][b]hstack[v]" -map "[v]" -map 1 -c:v libx264 -pix_fmt yuv420p -c:a aac /tmp/film_3D_HSBS.mp4
ff -f lavfi -i testsrc2=s=640x360:r=24:d=240 -c:v libx264 -preset ultrafast -pix_fmt yuv420p /tmp/long.mp4
ff -f lavfi -i testsrc2=s=640x360:r=24:d=12 -f lavfi -i sine=d=12 -c:v libx264 -pix_fmt yuv420p -c:a libmp3lame /tmp/mp3sound.mkv
head -c 300000 /dev/urandom > /tmp/broken.mp4
adb root >/dev/null; sleep 3; adb wait-for-device
adb install -r -g app/build/outputs/apk/debug/app-debug.apk || { ok 0 "установка"; exit 0; }
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell mkdir -p /sdcard/Movies; for f in broken.mp4 mp3sound.mkv film_3D_HSBS.mp4 long.mp4 plain.mp4; do adb push /tmp/$f /sdcard/Movies/ >/dev/null; done
adb shell content call --uri content://media --method scan_volume --arg external_primary >/dev/null; sleep 5
adb shell content query --uri content://media/external/video/media --projection _id:_display_name | tee $OUT/media.txt
id() { grep "$1" $OUT/media.txt | grep -oE "_id=[0-9]+" | head -1 | cut -d= -f2; }
adb logcat -c

echo "== главный экран"; adb shell am start -W -n $PKG/.MainActivity >/dev/null; shot 01_main 5; alive "главный экран"
echo "== выбор в очках"; adb shell am start -W -n $PKG/.LibraryActivity >/dev/null; shot 02_library 6; alive "библиотека"
key DPAD_CENTER; shot 03_open 10; alive "открыли первое видео"
echo "== просмотр"
play() { # $1 id, $2 доп. ключи, $3 имя
  adb shell am start -W -n $PKG/.PlayerActivity -d content://media/external/video/media/$1 --ei w 640 --ei h 360 --es name "$3" $2 >/dev/null; shot "$3" 9; ok $([ "$(top)" = "$PKG/.PlayerActivity" ] && echo 1 || echo 0) "просмотр $3"; }
A=$(id plain.mp4); B=$(id film_3D); C=$(id mp3sound)
play $A "--es layout MONO --es proj FLAT" 04_flat
play $A "--es layout MONO --es proj FLAT --ez live true --ez glasses true --ez ai false" 05_live_fast; key KEYCODE_HOME; sleep 1
adb shell am force-stop $PKG
play $A "--es layout MONO --es proj FLAT --ez live true --ez glasses true --ez ai true" 06_live_net; sleep 15; shot 06b_live_net; alive "3D на лету с нейросетью"
key DPAD_CENTER; shot 07_menu 1; for i in 1 2 3 4 5 6 7 8 9 10; do key DPAD_RIGHT DPAD_DOWN; done; shot 08_menu_after 1; alive "все строки меню"
adb shell am force-stop $PKG; play $(id long.mp4) "--es layout MONO --es proj FLAT --ez live true --ez glasses true --ez ai true" 09_long
key KEYCODE_SLEEP; sleep 6; key KEYCODE_WAKEUP; adb shell wm dismiss-keyguard; shot 09_after_sleep 5; sleep 2; shot 09b_after_sleep; alive "после сна"
ok $(cmp -s $OUT/09_after_sleep.png $OUT/09b_after_sleep.png && echo 0 || echo 1) "после сна картинка идёт"
adb shell am force-stop $PKG
play $B "--es layout SBS --es proj FLAT --ez half true --ez glasses true" 10_sbs; adb shell am force-stop $PKG
for p in P180 P360 FISH EAC; do play $A "--es layout MONO --es proj $p --ef lens 190" 11_$p; key KEYCODE_BUTTON_Y DPAD_LEFT; adb shell am force-stop $PKG; done
adb shell am start -n $PKG/.PlayerActivity -d content://media/external/video/media/$(id broken) --es layout MONO --es proj FLAT --es name bad >/dev/null 2>&1; sleep 5
ok $(adb logcat -d -b crash | grep -q "Process: $PKG" && echo 0 || echo 1) "битый файл не роняет просмотр"

echo "== конвертация"
job() { # $1 id $2 имя $3 json
  adb shell am force-stop $PKG; adb shell am start -W -n $PKG/.MainActivity >/dev/null; sleep 2
  echo "{\"uri\":\"content://media/external/video/media/$1\",\"name\":\"$2.mp4\",\"enhance\":false,\"strength\":50,\"yaw\":0,\"pitch\":0,\"fov\":90,\"lens\":0,\"startUs\":0,\"endUs\":0,\"sample\":false,\"proj\":\"FLAT\",\"layout\":\"SBS\",\"srcHalf\":true,\"full\":false,\"ai\":false,$3}" > /tmp/job.json
  adb push /tmp/job.json /data/local/tmp/job.json >/dev/null; adb shell chmod 644 /data/local/tmp/job.json
  adb shell "run-as $PKG sh -c 'rm -rf files/job; mkdir -p files/job; cp /data/local/tmp/job.json files/job/job.json'"
  adb shell am start-foreground-service -n $PKG/.ConvertService -a run >/dev/null; }
wait_done() { for i in $(seq 1 ${2:-80}); do sleep 3; adb shell "run-as $PKG ls files/job/job.json" >/dev/null 2>&1 || break; adb shell run-as $PKG cat files/job/job.json | grep -q '"error":"[^"]' && break; done
  adb shell run-as $PKG cat files/job/job.json 2>/dev/null | grep -oE '"error":"[^"]*"|"percent":[0-9]+'
  f=$(adb shell "ls '/sdcard/Movies/VR Видео/'" | tr -d '\r' | grep "^$1" | head -1); rm -f /tmp/out.mp4; adb pull "/sdcard/Movies/VR Видео/$f" /tmp/out.mp4 >/dev/null 2>&1
  I=$(ffprobe -v error -show_entries stream=codec_type,width,height,nb_frames:format=duration -of compact=p=0:nk=1 /tmp/out.mp4 2>&1 | tr '\n' ' '); E=$(ffmpeg -v error -i /tmp/out.mp4 -f null - 2>&1 | wc -l); D=$(ffprobe -v error -show_entries format=duration -of csv=p=0 /tmp/out.mp4 2>/dev/null | cut -d. -f1); echo "$f: $I ошибок чтения $E"; }
good() { echo "$I" | grep -q "$1" && echo "$I" | grep -q audio && [ "${D:-0}" -ge 11 ] && [ "$E" = 0 ] && echo 1 || echo 0; }
job $A fast '"toVr":true'; wait_done fast; ok $(good "640|360") "2D → 3D быстро: $I"
job $A full '"toVr":true,"full":true'; wait_done full; ok $(good "1280|360") "2D → 3D Full: $I"
job $B back '"toVr":false'; wait_done back; ok $(good "640|360") "3D → 2D: $I"
job $C sound '"toVr":true'; wait_done sound; ok $(good "640|360") "MKV со звуком MP3: $I"
job $A pano '"toVr":false,"proj":"P360","layout":"MONO"'; wait_done pano; ok $(echo "$I" | grep -q video && [ "$E" = 0 ] && echo 1 || echo 0) "панорама → обычное: $I"
job $A better '"toVr":false,"srcHalf":true,"enhance":true'; wait_done better 160; ok $(echo "$I" | grep -q video && [ "$E" = 0 ] && echo 1 || echo 0) "улучшение картинки: $I"
job $A net '"toVr":true,"ai":true'; sleep 14; adb shell am startservice -n $PKG/.ConvertService -a pause >/dev/null; sleep 5
P=$(adb shell run-as $PKG cat files/job/job.json | grep -oE '"percent":[0-9]+'); ok $([ -n "$P" ] && echo 1 || echo 0) "пауза сохранила задание ($P)"; shot 20_paused
adb shell am force-stop $PKG; adb shell am start -W -n $PKG/.MainActivity >/dev/null; sleep 2; adb shell am start-foreground-service -n $PKG/.ConvertService -a run >/dev/null
wait_done net 160; ok $(good "640|360") "нейросеть, пауза, закрытие, продолжение: $I"
job $(id broken) broken '"toVr":true'; wait_done broken 8; ok $(adb logcat -d -b crash | grep -q "Process: $PKG" && echo 0 || echo 1) "битый файл не роняет конвертацию"
adb shell "run-as $PKG rm -rf files/job"

echo "== видео из Kino"
adb shell am force-stop $PKG; adb shell am start -W -n $PKG/.MainActivity -a android.intent.action.VIEW -d content://media/external/video/media/$A -t video/mp4 --ez watch true >/dev/null; shot 25_from_kino 14
ok $([ "$(top)" = "$PKG/.PlayerActivity" ] && echo 1 || echo 0) "«Смотреть в VR» открыло просмотр ($(top))"
nohup python3 tools/range-server.py /tmp/plain.mp4 >/dev/null 2>&1 & sleep 2; adb shell am force-stop $PKG
adb shell am start -W -n $PKG/.MainActivity -a android.intent.action.VIEW -d http://10.0.2.2:8123/plain.mp4 -t video/mp4 --ez watch true --es name net --es ua Kino >/dev/null; shot 26_from_net 20
ok $([ "$(top)" = "$PKG/.PlayerActivity" ] && echo 1 || echo 0) "видео по ссылке открыло просмотр ($(top))"

echo "== перегрев и зарядка"
pct() { adb shell run-as $PKG cat files/job/job.json | grep -oE '"percent":[0-9]+' | cut -d: -f2; }
job $(id long.mp4) heat '"toVr":true'; sleep 8; adb shell cmd thermalservice override-status 3; sleep 6; P1=$(pct); sleep 10; P2=$(pct); shot 27_hot
ok $([ -n "$P1" ] && [ "$P1" = "$P2" ] && echo 1 || echo 0) "перегрев: конвертация ждёт ($P1 → $P2)"
adb shell cmd thermalservice override-status 0; sleep 12; P3=$(pct); ok $([ "${P3:-100}" -gt "${P2:-0}" ] && echo 1 || echo 0) "остыл: продолжает ($P2 → ${P3:-готово})"
adb shell cmd thermalservice reset; adb shell am force-stop $PKG; adb shell "run-as $PKG rm -rf files/job"

echo "== случайные нажатия"; adb shell am force-stop $PKG
adb shell monkey -p $PKG --pct-syskeys 0 --pct-appswitch 5 --throttle 150 -s 11 -v 2500 > $OUT/monkey.txt 2>&1; shot 30_monkey 2
ok $(grep -qE "CRASH|NOT RESPONDING" $OUT/monkey.txt && echo 0 || echo 1) "2500 случайных нажатий"
adb logcat -d > $OUT/logcat.txt; adb logcat -d -b crash > $OUT/crash.txt; cat $R
exit 0
