#!/bin/bash
# sign.sh IN.apk OUT.apk KEY.p12 : signs a release with the private key.
# The password comes from HALFLIGHT_KEY_PASS.
#
# The first builds were signed with trial.jks, which is public. The trial key hands over to the
# private one inside the signature, so the app installs over those builds and keeps its settings.
# After that a phone takes nothing signed with the trial key alone.
set -e
S=$(ls -d "${ANDROID_HOME:-$ANDROID_SDK_ROOT}"/build-tools/*/ | sort -V | tail -1)apksigner
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
OLD=(--ks app/trial.jks --ks-key-alias trial --ks-pass pass:halflight)
# The file holds one key, whatever name the computer that made it gave it.
NEW=(--ks "$3" --ks-type PKCS12 --ks-pass env:HALFLIGHT_KEY_PASS)
"$S" rotate --out "$T/handover" --old-signer "${OLD[@]}" --new-signer "${NEW[@]}"
# 28 puts the handover where every Android this app runs on can read it.
"$S" sign --lineage "$T/handover" --rotation-min-sdk-version 28 --out "$2" "${OLD[@]}" --next-signer "${NEW[@]}" "$1"
rm -f "$2.idsig"
"$S" verify --min-sdk-version 29 --print-certs "$2" | grep "SHA-256"
