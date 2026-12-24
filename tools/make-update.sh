#!/bin/bash
# make-update.sh SIGNED.apk FOLDER "What's new" : lays out what goes on a releases page.
set -e
A=$(ls -d "${ANDROID_HOME:-$ANDROID_SDK_ROOT}"/build-tools/*/ | sort -V | tail -1)aapt2
B=$("$A" dump badging "$1")
code=$(sed -n "s/^package:.* versionCode='\([0-9]*\)'.*/\1/p" <<< "$B")
name=$(sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p" <<< "$B")
min=$(sed -nE "s/^(minSdkVersion|sdkVersion):'([0-9]*)'.*/\2/p" <<< "$B" | head -1)
mkdir -p "$2"
cp "$1" "$2/Halflight-$name.apk"
cat > "$2/update.txt" <<T
code=$code
name=$name
file=Halflight-$name.apk
size=$(stat -c %s "$1")
sha256=$(sha256sum "$1" | cut -d' ' -f1)
min=$min
notes=$(tr '\n' ' ' <<< "$3")
T
cat "$2/update.txt"
