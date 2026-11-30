#!/usr/bin/env bash
# Store the Play upload-key secrets for .github/workflows/cpc200.yml in one go.
# Run this on YOUR computer (needs the GitHub CLI: https://cli.github.com, then `gh auth login`).
#
#   ./scripts/cpc200/set-signing-secrets.sh path/to/upload-key.jks   # use your existing upload key
#   ./scripts/cpc200/set-signing-secrets.sh --new                    # create a new upload key first
#
# Nothing is printed or written to the repo; values go straight from your machine to GitHub.
set -euo pipefail
REPO="${REPO:-mbreeden45/openautolink}"
BRANCH="${BRANCH:-claude/carlinkit-cpc200-backend-dsd2tw}"

command -v gh >/dev/null || { echo "Install the GitHub CLI first: https://cli.github.com"; exit 1; }
gh auth status >/dev/null 2>&1 || gh auth login

[ $# -ge 1 ] || { sed -n '2,8p' "$0"; exit 1; }

read -r -s -p "Keystore password (typing is hidden; press Enter when done): " PW; echo
[ -n "$PW" ] || { echo "Empty password"; exit 1; }

ALIAS=""
if [ "$1" != "--new" ] && [ -f "$1" ] && command -v keytool >/dev/null; then
  # Find the alias automatically when the keystore holds exactly one key.
  ALIASES=$(keytool -list -v -keystore "$1" -storepass "$PW" 2>/dev/null | sed -n 's/^Alias name: //p' || true)
  if [ -z "$ALIASES" ]; then
    echo "That password does not open $1 - nothing was uploaded. Run the script again."; exit 1
  fi
  if [ "$(printf '%s\n' "$ALIASES" | wc -l | tr -d ' ')" = "1" ]; then
    ALIAS="$ALIASES"; echo "Found key alias: $ALIAS"
  else
    echo "This keystore has several keys:"; printf '  %s\n' $ALIASES
  fi
fi
if [ -z "$ALIAS" ]; then read -r -p "Key alias [upload]: " ALIAS; ALIAS="${ALIAS:-upload}"; fi

if [ "$1" = "--new" ]; then
  command -v keytool >/dev/null || { echo "keytool not found (install a JDK)"; exit 1; }
  JKS="./oalcarplay-upload-key.jks"
  [ -e "$JKS" ] && { echo "$JKS already exists; refusing to overwrite"; exit 1; }
  keytool -genkeypair -v -keystore "$JKS" -alias "$ALIAS" -keyalg RSA -keysize 4096 -validity 10000 \
    -storepass "$PW" -keypass "$PW" -dname "CN=OAL CarPlay"
  echo "Created $JKS. BACK IT UP somewhere safe (not in git): Play needs this key for every future update."
else
  JKS="$1"
  [ -f "$JKS" ] || { echo "No such file: $JKS"; exit 1; }
fi

# Check the password and alias before uploading anything.
if command -v keytool >/dev/null; then
  keytool -list -keystore "$JKS" -storepass "$PW" -alias "$ALIAS" >/dev/null \
    || { echo "Password or alias is wrong for $JKS - nothing was uploaded."; exit 1; }
  echo "Keystore, alias and password check out."
else
  echo "(keytool not found: skipping the local password check)"
fi

base64 < "$JKS" | tr -d '\n' | gh secret set UPLOAD_KEYSTORE_BASE64 -R "$REPO"
printf '%s' "$PW"    | gh secret set UPLOAD_KEY_PASSWORD -R "$REPO"
printf '%s' "$ALIAS" | gh secret set UPLOAD_KEY_ALIAS   -R "$REPO"
unset PW
echo "Secrets stored in $REPO:"
gh secret list -R "$REPO"

read -r -p "Start a signed CPC200 build now? [Y/n] " GO
if [ "${GO:-Y}" != "n" ] && [ "${GO:-Y}" != "N" ]; then
  gh workflow run cpc200.yml -R "$REPO" --ref "$BRANCH"
  echo "Started. Watch it at https://github.com/$REPO/actions/workflows/cpc200.yml"
fi
