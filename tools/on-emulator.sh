#!/bin/bash
# Gives the attached virtual phone the Poco F6's screen, runs the tests, then opens the finished app.
P=io.github.wheezyturbo.halflight
OUT=/sdcard/Android/media/$P/tests
APKS=app/build/outputs/apk
./gradlew --stop > /dev/null 2>&1
adb shell wm size 1220x2712
adb shell wm density 440
adb logcat -G 8M
adb install -r $APKS/debug/app-debug.apk || exit 1
adb install -r $APKS/androidTest/debug/app-debug-androidTest.apk || exit 1
adb shell mkdir -p $OUT
result=0
for t in PictureTest FilmTest ScreenTest; do
  echo "== $t"
  timeout 600 adb shell am instrument -w -r -e class $P.$t -e additionalTestOutputDir $OUT $P.test/androidx.test.runner.AndroidJUnitRunner | tee "test-$t-log.txt" |
    grep -E "^INSTRUMENTATION_STATUS: (test|note)=|^OK|^FAILURES|^Tests run"
  grep -q "^OK (" "test-$t-log.txt" || result=1
done
adb logcat -d > phone-log.txt
mkdir -p pictures; adb pull $OUT/. pictures/ | tail -1

adb logcat -c
adb uninstall $P.test > /dev/null; adb uninstall $P > /dev/null
adb install $APKS/release/app-release.apk || result=1
adb shell pm grant $P android.permission.CAMERA
adb shell pm grant $P android.permission.RECORD_AUDIO
adb shell am start -W -n $P/.MainActivity
sleep 6
adb exec-out screencap -p > release-1.png
adb shell pidof $P > /dev/null || { echo "The release app closed itself"; result=1; }
adb logcat -d > release-log.txt
grep -hE "FATAL EXCEPTION|ANR in $P" phone-log.txt release-log.txt && result=1
exit $result
