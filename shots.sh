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
# the entrance, seven times slower, to be sped up again into a smooth film
adb shell am force-stop com.ozan.lyricstv
(sleep 1; adb shell am start -n com.ozan.lyricstv/.MainActivity --ez demo true --ei slow 7) &
adb shell screenrecord --size 1280x720 --bit-rate 8000000 --time-limit 125 /sdcard/in.mp4
adb pull /sdcard/in.mp4 shots/entrance.mp4
# the real app without music: the service, the settings and the search for lights
adb shell am force-stop com.ozan.lyricstv
adb logcat -c
adb shell appops set com.ozan.lyricstv SYSTEM_ALERT_WINDOW allow
adb shell am start -W -n com.ozan.lyricstv/.MainActivity
sleep 8
adb shell input keyevent KEYCODE_DPAD_CENTER
sleep 2
for i in 1 2 3 4 5 6 7; do adb shell input keyevent KEYCODE_DPAD_DOWN; sleep 0.3; done
adb exec-out screencap -p > shots/12-settings.png
adb shell input keyevent KEYCODE_DPAD_CENTER
sleep 3
adb exec-out screencap -p > shots/13-search.png
sleep 40
adb exec-out screencap -p > shots/14-result.png
adb logcat -d -s AndroidRuntime:E LyricsTV:* > shots/log2.txt
