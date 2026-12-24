#!/bin/bash
# Makes the private key that signs Halflight's public releases. Run it once, on your own computer.
# This one is for Linux and Mac. On Windows use make-key.ps1, which needs nothing installed.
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
cd "$D"
# Git Bash on Windows would otherwise take the name below for a file path.
export MSYS_NO_PATHCONV=1
openssl rand -hex 24 | tr -d '\r' > password.txt
openssl req -x509 -newkey rsa:4096 -sha256 -nodes -days 14600 -subj "/CN=Halflight" -keyout tmp.pem -out certificate.pem 2> /dev/null
openssl pkcs12 -export -name halflight -inkey tmp.pem -in certificate.pem -out halflight.p12 -passout file:password.txt
rm -f tmp.pem
base64 < halflight.p12 | tr -d '\r\n' > for-github.txt
echo "Made the key in $D"
[ -n "$NO_UPLOAD" ] && exit 0
if command -v gh > /dev/null && gh auth status > /dev/null 2>&1 &&
  gh secret set HALFLIGHT_KEY --repo "$REPO" < for-github.txt &&
  tr -d '\n' < password.txt | gh secret set HALFLIGHT_KEY_PASS --repo "$REPO"; then
  echo "GitHub has it too, as two secrets of $REPO. Now copy $D somewhere safe."
else
  echo "Now add two secrets at https://github.com/$REPO/settings/secrets/actions"
  echo "  HALFLIGHT_KEY       everything in $D/for-github.txt"
  echo "  HALFLIGHT_KEY_PASS  the line in $D/password.txt"
  echo "Then copy $D somewhere safe."
fi
