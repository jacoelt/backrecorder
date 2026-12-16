import json
import os
import pathlib
import sys

from google.auth.transport.requests import AuthorizedSession
from google.oauth2 import service_account

PACKAGE = "com.backrecorderapp"
ENDPOINT = f"https://androidpublisher.googleapis.com/androidpublisher/v3/applications/{PACKAGE}/dataSafety"
SCOPE = "https://www.googleapis.com/auth/androidpublisher"

csv_text = pathlib.Path(sys.argv[1]).read_bytes().decode("utf-8-sig")
credentials = service_account.Credentials.from_service_account_info(
    json.loads(os.environ["PLAY_SERVICE_ACCOUNT_JSON"]), scopes=[SCOPE]
)

# Write-only: the API has no read and no validate-only mode, so this call submits the
# declaration for Play's review. A successful response has an empty body.
response = AuthorizedSession(credentials).post(ENDPOINT, json={"safetyLabels": csv_text}, timeout=60)
if not response.ok:
    print(f"::error::dataSafety returned HTTP {response.status_code}: {' '.join(response.text.split())}")
    sys.exit(1)
print(f"dataSafety accepted the declaration (HTTP {response.status_code})")
