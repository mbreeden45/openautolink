#!/usr/bin/env bash
# Store the Google Play service-account key as the PLAY_SERVICE_ACCOUNT_JSON repo secret.
# Run on YOUR computer:  ./scripts/cpc200/set-play-secret.sh ~/Downloads/<key-file>.json
set -euo pipefail
REPO="${REPO:-mbreeden45/openautolink}"
KEY="${1:-}"
[ -f "$KEY" ] || { echo "usage: $0 path/to/service-account-key.json"; exit 1; }
command -v gh >/dev/null || { echo "Install the GitHub CLI first: brew install gh"; exit 1; }
python3 - "$KEY" <<'PY' || { echo "That file is not a service-account JSON key - nothing uploaded."; exit 1; }
import json, sys
d = json.load(open(sys.argv[1]))
assert d.get("type") == "service_account" and d.get("client_email") and d.get("private_key")
print("Service account:", d["client_email"])
PY
gh secret set PLAY_SERVICE_ACCOUNT_JSON -R "$REPO" < "$KEY"
echo "Stored PLAY_SERVICE_ACCOUNT_JSON in $REPO."
read -r -p "Delete the local key file now (recommended; GitHub has it)? [Y/n] " D
if [ "${D:-Y}" != "n" ] && [ "${D:-Y}" != "N" ]; then rm -P "$KEY" 2>/dev/null || rm -f "$KEY"; echo "Deleted $KEY"; fi
