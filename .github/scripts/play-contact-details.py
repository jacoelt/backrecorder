"""Check, read and publish the Play listing's contact details (#230).

fastlane supply does not upload contact details (its metadata fields are only title,
descriptions and video), so they go through the Play Developer API's edits.details.

  check   <dir>              validate the files, no network
  read                       print the live values (PLAY_SERVICE_ACCOUNT_JSON)
  publish <dir> [--dry-run]  make the live values match the files; --dry-run writes and
                             validates the edit, then discards it instead of committing

A missing file means the field is empty on Play: git is the source of truth, so deleting a
file clears the field at the next publish. Only email is required, because Play requires it.
"""

import json
import os
import pathlib
import re
import sys
import urllib.parse

PACKAGE = "com.backrecorderapp"
API = f"https://androidpublisher.googleapis.com/androidpublisher/v3/applications/{PACKAGE}/edits"
FIELDS = {
    "email.txt": "contactEmail",
    "website.txt": "contactWebsite",
    "phone.txt": "contactPhone",
}
EMAIL = re.compile(r"[^@\s]+@[^@\s.]+(\.[^@\s.]+)+")
PHONE = re.compile(r"\+[0-9][0-9 ().-]{5,}")


def load(directory):
    values = {}
    failures = []
    for name, field in FIELDS.items():
        path = directory / name
        if not path.exists():
            values[field] = ""
            continue
        try:
            raw = path.read_bytes().decode("utf-8")
        except UnicodeDecodeError:
            values[field] = ""
            failures.append(f"{path}: not UTF-8")
            continue
        value = raw.strip()
        if "\ufeff" in raw:
            failures.append(f"{path}: contains a byte-order mark")
        if "\r" in raw:
            failures.append(f"{path}: contains a carriage return")
        if "\n" in value:
            failures.append(f"{path}: more than one line")
        if not value:
            failures.append(f"{path}: empty; delete the file to leave the field empty")
        values[field] = value

    email, website, phone = (values[f] for f in FIELDS.values())
    if not (directory / "email.txt").exists():
        failures.append(f"{directory / 'email.txt'}: missing; Play requires a contact email")
    elif email and not EMAIL.fullmatch(email):
        failures.append(f"{directory / 'email.txt'}: {email!r} is not an email address")
    if website:
        try:
            url = urllib.parse.urlsplit(website)
        except ValueError:
            url = None
        if url is None or url.scheme != "https" or not url.hostname or " " in website:
            failures.append(f"{directory / 'website.txt'}: {website!r} is not an https:// URL")
    if phone and (not PHONE.fullmatch(phone) or sum(c.isdigit() for c in phone) < 6):
        failures.append(
            f"{directory / 'phone.txt'}: {phone!r} is not an international number (+…)"
        )
    return values, failures


def session():
    from google.auth.transport.requests import AuthorizedSession
    from google.oauth2 import service_account

    info = json.loads(os.environ["PLAY_SERVICE_ACCOUNT_JSON"])
    credentials = service_account.Credentials.from_service_account_info(
        info, scopes=["https://www.googleapis.com/auth/androidpublisher"]
    )
    return AuthorizedSession(credentials)


def call(http, method, url, **kwargs):
    response = http.request(method, url, timeout=60, **kwargs)
    if not response.ok:
        sys.exit(f"::error::{method} {url}: {response.status_code} {response.text}")
    return response.json() if response.content else {}


def live_details(http):
    edit = call(http, "POST", API)["id"]
    details = call(http, "GET", f"{API}/{edit}/details")
    return edit, details


def read():
    http = session()
    edit, details = live_details(http)
    call(http, "DELETE", f"{API}/{edit}")
    print(json.dumps({f: details.get(f, "") for f in FIELDS.values()}, indent=2))


def publish(directory, dry_run):
    values, failures = load(directory)
    if failures:
        report(failures)
    http = session()
    edit, details = live_details(http)
    live = {f: details.get(f, "") for f in FIELDS.values()}
    # PUT replaces the resource, so an empty field is cleared rather than read as "unset";
    # the re-read catches a value Play ignored or normalized before anything is committed.
    call(http, "PUT", f"{API}/{edit}/details", json={**details, **values})
    written = call(http, "GET", f"{API}/{edit}/details")
    stored = {f: written.get(f, "") for f in FIELDS.values()}
    if stored != values:
        call(http, "DELETE", f"{API}/{edit}")
        sys.exit(f"::error::Play stored {stored} instead of {values}")
    call(http, "POST", f"{API}/{edit}:validate")
    if dry_run or live == values:
        call(http, "DELETE", f"{API}/{edit}")
        print("dry run: edit validated and discarded" if dry_run else "contact details unchanged")
        return
    call(http, "POST", f"{API}/{edit}:commit")
    changed = sorted(f for f in values if values[f] != live[f])
    print(f"contact details published: {', '.join(changed)}")


def report(failures):
    for failure in failures:
        print(f"::error::{failure}")
    sys.exit(1)


def main(argv):
    command = argv[1] if len(argv) > 1 else ""
    if command == "check" and len(argv) == 3:
        values, failures = load(pathlib.Path(argv[2]))
        if failures:
            report(failures)
        for field, value in values.items():
            print(f"{field}: {value or '(empty)'}")
    elif command == "read" and len(argv) == 2:
        read()
    elif command == "publish" and len(argv) in (3, 4) and argv[3:] in ([], ["--dry-run"]):
        publish(pathlib.Path(argv[2]), dry_run=len(argv) == 4)
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv)
