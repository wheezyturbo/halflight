#!/bin/bash
# Runs on a build machine with a virtual phone attached.
# Gives the virtual phone the Poco F6's screen, runs the tests, then opens the finished app.
adb shell wm size 1220x2712
adb shell wm density 440
adb logcat -G 8M
./gradlew --no-daemon connectedDebugAndroidTest
result=$?
adb logcat -d > phone-log.txt

P=io.github.wheezyturbo.halflight
adb logcat -c
adb uninstall $P > /dev/null
adb install app/build/outputs/apk/release/app-release.apk || result=1
adb shell pm grant $P android.permission.CAMERA
adb shell pm grant $P android.permission.RECORD_AUDIO
adb shell am start -W -n $P/.MainActivity
sleep 6
adb exec-out screencap -p > release-1.png
if ! adb shell pidof $P > /dev/null; then echo "The release app closed itself"; result=1; fi
adb logcat -d >> phone-log.txt
grep -E "FATAL EXCEPTION|ANR in $P" phone-log.txt && result=1
exit $result
