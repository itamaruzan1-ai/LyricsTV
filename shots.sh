# Runs on the CI emulator: installs a demo copy and photographs each state.
# The emulator is x86 and the APK holds ARM code only, so the native folder is removed.
B=$(ls -d $ANDROID_HOME/build-tools/* | sort -V | tail -1)
cp LyricsTV.apk /tmp/demo.apk
zip -qd /tmp/demo.apk 'lib/*' 'META-INF/*.SF' 'META-INF/*.RSA' 'META-INF/*.MF'
$B/zipalign -f 4 /tmp/demo.apk /tmp/demo2.apk
$B/apksigner sign --ks app/lyricstv.jks --ks-pass pass:lyricstv /tmp/demo2.apk
adb install -r /tmp/demo2.apk
adb logcat -c
adb shell am start -W -n com.ozan.lyricstv/.MainActivity --ez demo true
S=$(date +%s%N)
shot() { # seconds after start, name
  while [ $(( ($(date +%s%N) - S) / 100000000 )) -lt $(( $1 * 10 )) ]; do sleep 0.1; done
  adb exec-out screencap -p > shots/$2.png
}
shot 3 00-opening
shot 9 01-waiting
shot 13 02-first-line
shot 16 03-backing
shot 20 04-long-line
shot 24 05-long-note
shot 30 06-solo
shot 36 07-after-solo
shot 48 08-change
shot 52 09-line-sync
shot 54 09b-same-album
shot 62 10-no-lyrics
shot 76 11-paused
adb logcat -d -s AndroidRuntime:E LyricsTV:* > shots/log.txt
adb shell dumpsys gfxinfo com.ozan.lyricstv | head -40 >> shots/log.txt
# held words, slowly
adb shell am force-stop com.ozan.lyricstv
(sleep 92; adb shell screenrecord --size 1280x720 --bit-rate 8000000 --time-limit 80 /sdcard/held.mp4) &
adb shell am start -n com.ozan.lyricstv/.MainActivity --ez demo true --ei slow 4
wait
adb pull /sdcard/held.mp4 shots/held.mp4
# the entrance, seven times slower, to be sped up again into a smooth film
adb shell am force-stop com.ozan.lyricstv
(sleep 1; adb shell am start -n com.ozan.lyricstv/.MainActivity --ez demo true --ei slow 7) &
adb shell screenrecord --size 1280x720 --bit-rate 8000000 --time-limit 125 /sdcard/in.mp4
adb pull /sdcard/in.mp4 shots/entrance.mp4
# the buttons, the bubble and the settings, over the demo and over the waiting screen
K() { adb shell input keyevent "$@"; }
adb shell am force-stop com.ozan.lyricstv
adb logcat -c
adb shell appops set com.ozan.lyricstv SYSTEM_ALERT_WINDOW allow
(adb shell screenrecord --size 1280x720 --bit-rate 8000000 --time-limit 75 /sdcard/ui.mp4) &
sleep 1
adb shell am start -W -n com.ozan.lyricstv/.MainActivity --ez demo true --ei slow 2
sleep 9
K 23; sleep 3; adb exec-out screencap -p > shots/12-settings-idle.png
K 4; sleep 20
K 20; sleep 1.5; adb exec-out screencap -p > shots/13-controls.png
K 21; K 21; sleep 1; K 23; sleep 2; adb exec-out screencap -p > shots/14-party-button.png
sleep 8
K --longpress 23; sleep 1.5; adb exec-out screencap -p > shots/15-bubble.png
K --longpress 23; sleep 5
K 82; sleep 2.5; adb exec-out screencap -p > shots/16-settings-song.png
K 20; sleep 2; adb exec-out screencap -p > shots/17-cards.png
K 21; sleep 0.7; K 23; sleep 2; adb exec-out screencap -p > shots/18-wild.png
K 19; sleep 0.5; K 23; sleep 2; K 23; sleep 1; for i in 1 2 3 4 5; do K 20; done; sleep 1.5; adb exec-out screencap -p > shots/18b-down.png
wait
adb pull /sdcard/ui.mp4 shots/ui.mp4
adb logcat -d -s AndroidRuntime:E LyricsTV:* > shots/log2.txt
# the real app: service and screen start together
adb shell pm clear com.ozan.lyricstv
adb shell appops set com.ozan.lyricstv SYSTEM_ALERT_WINDOW allow
adb logcat -c
adb shell am start -W -n com.ozan.lyricstv/.MainActivity
sleep 8
K 23; sleep 2; K 23; sleep 3; adb exec-out screencap -p > shots/19-search.png
sleep 45; adb exec-out screencap -p > shots/20-result.png
adb logcat -d -s AndroidRuntime:E > shots/log3.txt
# a real moving cover: does it arrive and play? only very small pictures are kept
adb shell am force-stop com.ozan.lyricstv
adb logcat -c
adb shell am start -W -n com.ozan.lyricstv/.MainActivity --ez demo true --es film "'Taylor Swift|Anti-Hero|Midnights'"
sleep 32
adb shell screenrecord --size 320x180 --bit-rate 1000000 --time-limit 8 /sdcard/film.mp4
adb pull /sdcard/film.mp4 shots/film.mp4
adb logcat -d | grep -iE "AndroidRuntime|LyricsTV|MediaPlayer|MediaCodec.*rror|NuPlayer.*rror" | tail -60 > shots/log4.txt
U=$(curl -sS "https://artwork.boidu.dev/?s=Anti-Hero&a=Taylor%20Swift&al=Midnights" | python3 -c "import json,sys; print(json.load(sys.stdin)['animated'])")
curl -sS "$U" | grep STREAM-INF > shots/playlist.txt
