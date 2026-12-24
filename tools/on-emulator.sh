#!/bin/bash
# Gives the attached virtual phone the Poco F6's screen, runs the tests, then opens the finished app.
P=io.github.wheezyturbo.halflight
OUT=/sdcard/Android/media/$P/tests
APKS=app/build/outputs/apk
./gradlew --stop > /dev/null 2>&1
# Half the F6's pixels at the same size on screen, because this machine draws without a graphics chip.
adb shell wm size 610x1356
adb shell wm density 220
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell settings put global hide_error_dialogs 1
adb logcat -G 8M
# Google's own background apps take most of this slow phone's time and aren't needed here.
for a in com.google.android.gms com.google.android.googlequicksearchbox com.google.android.as com.google.android.partnersetup com.android.vending; do
  adb shell pm disable-user --user 0 $a 2>&1 | tail -1
done
sleep 10
adb install -r $APKS/debug/app-debug.apk || exit 1
adb install -r $APKS/androidTest/debug/app-debug-androidTest.apk || exit 1
adb shell mkdir -p $OUT
result=0
# Only Halflight's own crashes and freezes count. Other apps on the virtual phone have theirs.
ours() { grep -hE "AndroidRuntime: Process: $P(,|\.test,)|ANR in $P" "$1"; }
# The tests come from one line of tools/tests.txt. The word release opens and films with the finished app.
TESTS=${1:-$(grep -v "^//" tools/tests.txt)}
: > phone-log.txt
mkdir -p pictures
for t in ${TESTS//release/}; do
  log="test-${t/\#/-}-log.txt"
  echo "== $t"
  # Tilt the virtual phone the way each test expects.
  case $t in *sideways) tilt=9.81:0:0;; *otherSide) tilt=-9.81:0:0;; *) tilt=0:9.81:0;; esac
  adb emu sensor set acceleration $tilt; sleep 2
  timeout 800 adb shell am instrument -w -r -e class $P.$t -e additionalTestOutputDir $OUT $P.test/androidx.test.runner.AndroidJUnitRunner | tee "$log" |
    grep -E "^INSTRUMENTATION_STATUS: (test|note)=|^OK|^FAILURES|^Tests run"
  grep -q "^OK (" "$log" || { result=1; adb exec-out screencap -p > "pictures/end-of-${t/\#/-}.png"; }
  adb logcat -d >> phone-log.txt; adb logcat -c
  adb pull $OUT/. pictures/ | tail -1
  adb shell am force-stop $P
done

ours phone-log.txt && result=1
case $TESTS in *release*) ;; *) exit $result;; esac

adb emu sensor set acceleration 0:9.81:0
adb logcat -c
adb uninstall $P.test > /dev/null; adb uninstall $P > /dev/null
adb install $APKS/release/app-release.apk || result=1
adb shell pm grant $P android.permission.CAMERA
adb shell pm grant $P android.permission.RECORD_AUDIO
adb shell am start -W -n $P/.MainActivity
sleep 6
adb exec-out screencap -p > release-1.png
# Press "Ready to post", then record and stop, the way a person would.
adb shell input tap 305 669; sleep 10
adb exec-out screencap -p > release-2.png
adb shell input tap 305 1127; sleep 5
adb exec-out screencap -p > release-3.png
adb shell input tap 305 1127; sleep 25
adb exec-out screencap -p > release-4.png
adb shell ls -l /sdcard/DCIM/Halflight | tee release-clips-log.txt
adb shell pidof $P > /dev/null || { echo "The release app closed itself"; result=1; }
adb logcat -d > release-log.txt
ours release-log.txt && result=1
exit $result
