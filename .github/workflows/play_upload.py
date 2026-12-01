#!/usr/bin/env python3
"""Upload an AAB to a Google Play track with the Play Developer API (edits flow).

Credentials come from the PLAY_SERVICE_ACCOUNT_JSON environment variable (a repository
secret); they are never written to disk or printed.

usage: play_upload.py PACKAGE AAB TRACK STATUS RELEASE_NAME [NOTES]
  TRACK   automotive:internal (this app requires android.hardware.type.automotive, so Play only
          accepts it on the Android Automotive OS form-factor tracks: automotive:internal,
          automotive:alpha, automotive:beta, automotive:production)
  STATUS  completed | draft   (an app that has never been reviewed only accepts draft)
"""
import json
import os
import sys

from google.auth.transport.requests import AuthorizedSession
from google.oauth2 import service_account

API = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications"
UPLOAD = "https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications"
SCOPE = "https://www.googleapis.com/auth/androidpublisher"


def die(step, resp):
    try:
        detail = resp.json().get("error", {}).get("message", resp.text)
    except ValueError:
        detail = resp.text
    print(f"::error::Play API {step} failed (HTTP {resp.status_code}): {detail[:600]}")
    sys.exit(1)


def main():
    pkg, aab, track, status, name = sys.argv[1:6]
    notes = sys.argv[6] if len(sys.argv) > 6 else ""
    raw = os.environ.get("PLAY_SERVICE_ACCOUNT_JSON", "")
    if not raw:
        print("::error::PLAY_SERVICE_ACCOUNT_JSON secret is not set")
        sys.exit(1)
    creds = service_account.Credentials.from_service_account_info(json.loads(raw), scopes=[SCOPE])
    s = AuthorizedSession(creds)
    print(f"Service account: {creds.service_account_email}")

    r = s.post(f"{API}/{pkg}/edits", json={})
    if not r.ok:
        die("create edit", r)
    edit = r.json()["id"]

    with open(aab, "rb") as f:
        r = s.post(
            f"{UPLOAD}/{pkg}/edits/{edit}/bundles?uploadType=media",
            data=f,
            headers={"Content-Type": "application/octet-stream"},
            timeout=600,
        )
    if not r.ok:
        die("upload bundle", r)
    vc = r.json()["versionCode"]
    print(f"Uploaded bundle versionCode={vc}")

    release = {"name": name, "versionCodes": [str(vc)], "status": status}
    if notes:
        release["releaseNotes"] = [{"language": "en-US", "text": notes[:500]}]
    r = s.put(f"{API}/{pkg}/edits/{edit}/tracks/{track}", json={"track": track, "releases": [release]})
    if not r.ok:
        die("assign track", r)

    r = s.post(f"{API}/{pkg}/edits/{edit}:commit")
    if not r.ok:
        die("commit", r)
    print(f"Released versionCode {vc} to '{track}' as {status}: {name}")


if __name__ == "__main__":
    main()
