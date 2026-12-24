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
[ -d $APKS/next ] && adb push $APKS/next/site $OUT/updates | tail -1
result=0
# Only Halflight's own crashes and freezes count. Other apps on the virtual phone have theirs.
ours() { grep -hE "AndroidRuntime: Process: $P(,|\.test,)|ANR in $P" "$1"; }
# The tests come from one line of tools/tests.txt. The word release opens and films with the finished app.
TESTS=${1:-$(grep -v "^//" tools/tests.txt)}
: > phone-log.txt
mkdir -p pictures
for t in $TESTS; do
  case $t in release|update) continue;; esac
  log="test-${t/\#/-}-log.txt"
  echo "== $t"
  # Tilt the virtual phone the way each test expects.
  case $t in *sideways) tilt=9.81:0:0;; *otherSide) tilt=-9.81:0:0;; *) tilt=0:9.81:0;; esac
  adb emu sensor set acceleration $tilt; sleep 2
  timeout 800 adb shell am instrument -w -r -e class $P.$t -e additionalTestOutputDir $OUT $P.test/androidx.test.runner.AndroidJUnitRunner | tee "$log" |
    grep -E "^INSTRUMENTATION_STATUS: (test|note)=|^OK|^FAILURES|^Tests run"
  grep -q "^OK (" "$log" || { result=1; adb exec-out screencap -p > "pictures/end-of-${t/\#/-}.png"; }
  adb logcat -d >> phone-log.txt; adb logcat -c
  adb pull $OUT/. pictures/ | tail -1; rm -rf pictures/updates
  adb shell am force-stop $P
done

ours phone-log.txt && result=1

# The app updates itself to a newer version signed with a new key. Its settings must survive, and
# after that the old, public key must not be enough.
if [[ $TESTS == *update* ]]; then
  adb root; sleep 5; adb wait-for-device
  version() { adb shell dumpsys package $P | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1; }
  before=$(version); adb logcat -c
  timeout 400 adb shell am instrument -w -r -e class "$P.ScreenTest#updatesItself" -e additionalTestOutputDir $OUT $P.test/androidx.test.runner.AndroidJUnitRunner > test-update-log.txt
  sleep 5; after=$(version)
  adb pull $OUT/. pictures/ | tail -1; rm -rf pictures/updates
  {
    echo "version $before became $after"
    [ -n "$after" ] && [ "$after" -gt "$before" ] && echo "updated itself: yes" || { echo "updated itself: NO"; touch update-failed; }
    adb shell cat /data/data/$P/shared_prefs/settings.xml | grep -q introDone && echo "settings kept: yes" || { echo "settings kept: NO"; touch update-failed; }
    adb install -r $APKS/next/trial.apk 2>&1 | tail -1 | tee trial-answer.txt
    grep -qi success trial-answer.txt && { echo "old key refused: NO"; touch update-failed; } || echo "old key refused: yes"
    adb shell am start -W -n $P/.MainActivity | grep Status; sleep 8
    adb shell pidof $P > /dev/null && echo "opens afterwards: yes" || { echo "opens afterwards: NO"; touch update-failed; }
  } | tee test-update-result-log.txt
  adb exec-out screencap -p > pictures/update-4-after.png
  adb logcat -d > update-log.txt; cat update-log.txt >> phone-log.txt
  ours update-log.txt && result=1
  [ -f update-failed ] && result=1
fi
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
