#!/bin/bash
# Makes the private key that signs Halflight's public releases. Run it once, on your own computer:
#
#   bash tools/make-key.sh
#
# It leaves a folder called halflight-key in your home folder. Copy that folder somewhere safe.
# Without it nobody can ever make another update, and anyone who has it can make one in your name.
set -e
umask 077
D=${1:-$HOME/halflight-key}
REPO=${REPO:-wheezyturbo/halflight}
[ -e "$D" ] && { echo "$D is already there. Nothing was changed."; exit 1; }
command -v openssl > /dev/null || { echo "Install openssl first."; exit 1; }
mkdir -p "$D"
openssl rand -hex 24 > "$D/password.txt"
openssl req -x509 -newkey rsa:4096 -sha256 -nodes -days 14600 -subj "/CN=Halflight" -keyout "$D/tmp.pem" -out "$D/certificate.pem" 2> /dev/null
openssl pkcs12 -export -name halflight -inkey "$D/tmp.pem" -in "$D/certificate.pem" -out "$D/halflight.p12" -passout "file:$D/password.txt"
rm -f "$D/tmp.pem"
echo "Made the key in $D"
[ -n "$NO_UPLOAD" ] && exit 0
if command -v gh > /dev/null && gh auth status > /dev/null 2>&1; then
  base64 < "$D/halflight.p12" | tr -d '\n' | gh secret set HALFLIGHT_KEY --repo "$REPO"
  tr -d '\n' < "$D/password.txt" | gh secret set HALFLIGHT_KEY_PASS --repo "$REPO"
  echo "GitHub has it too, as two secrets of $REPO. Now copy $D somewhere safe."
else
  base64 < "$D/halflight.p12" | tr -d '\n' > "$D/for-github.txt"
  echo "Now add two secrets at https://github.com/$REPO/settings/secrets/actions"
  echo "  HALFLIGHT_KEY       everything in $D/for-github.txt"
  echo "  HALFLIGHT_KEY_PASS  the line in $D/password.txt"
  echo "Then copy $D somewhere safe."
fi
