#!/bin/bash
# Makes a virtual phone on a build machine, starts it, and runs on-emulator.sh against it.
export ANDROID_HOME=${ANDROID_HOME:-$ANDROID_SDK_ROOT}
PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH
# The tool that makes the phone and the one that runs it look in different places unless told.
export ANDROID_AVD_HOME=$HOME/.android/avd; mkdir -p "$ANDROID_AVD_HOME"
IMAGE="system-images;android-34;google_apis;x86_64"
{
  ls -l /dev/kvm; nproc; free -m; df -h .
  yes | sdkmanager --licenses > /dev/null
  sdkmanager --install emulator platform-tools "$IMAGE" | grep -v '%'
  emulator -accel-check
  echo no | avdmanager create avd -n phone -k "$IMAGE" -d pixel_6 --force
  avdmanager list avd
} > setup-log.txt 2>&1
cat setup-log.txt
D=$ANDROID_AVD_HOME/phone.avd
[ -d "$D" ] || { echo 'no virtual phone was made'; exit 1; }
printf 'hw.ramSize=3072\nhw.cpu.ncore=2\ndisk.dataPartition.size=4G\nhw.camera.back=virtualscene\nhw.camera.front=emulated\nhw.gpu.enabled=yes\nhw.keyboard=yes\n' >> "$D/config.ini"

boot() {
  nohup emulator -avd phone -no-window -no-snapshot -no-boot-anim -gpu swiftshader_indirect -camera-back "$1" -camera-front emulated >> emulator-log.txt 2>&1 &
  local pid=$!
  for _ in $(seq 60); do
    sleep 4
    [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && { echo "started with $1 camera" | tee -a emulator-log.txt; return 0; }
    kill -0 $pid 2>/dev/null || break
  done
  echo "didn't start with $1 camera" | tee -a emulator-log.txt
  adb devices >> emulator-log.txt; adb emu kill; sleep 3; pkill -f qemu-system; sleep 2
  return 1
}
boot emulated || boot virtualscene || { tail -50 emulator-log.txt; exit 1; }
for a in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $a 0; done
timeout 1500 bash tools/on-emulator.sh "$1" 2>&1 | tee run-log.txt
result=${PIPESTATUS[0]}
adb emu kill
exit "$result"
