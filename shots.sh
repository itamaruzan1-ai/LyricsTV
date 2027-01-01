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
shot 4 01-waiting
shot 6 02-first-line
shot 9 03-backing
shot 13 04-long-line
shot 17 05-long-note
shot 23 06-solo
shot 29 07-after-solo
shot 41 08-change
shot 46 09-line-sync
shot 55 10-no-lyrics
shot 69 11-paused
adb logcat -d -s AndroidRuntime:E LyricsTV:* > shots/log.txt
adb shell dumpsys gfxinfo com.ozan.lyricstv | head -40 >> shots/log.txt
