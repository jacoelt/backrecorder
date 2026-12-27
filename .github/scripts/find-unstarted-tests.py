"""Prints the tests whose process never started, as a runner `class` argument.

Exits 1 when the run failed for any other reason, so that nothing else is ever run again.

The orchestrator first lists the tests, which logs each one as started and finished within
milliseconds, and a real run then replaces that log. A test that never started is therefore one
with no result whose log still holds only the listing.

Usage: find-unstarted-tests.py <connected test output dir>
"""

import datetime
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

LOG_NAME = re.compile(r"logcat-(?P<class>[\w.]+)-(?P<name>\w+)\.txt")
EVENT = re.compile(r"^\d\d-\d\d (\d\d:\d\d:\d\d\.\d{3}) .* TestRunner: (started|finished): ")
LISTING = datetime.timedelta(milliseconds=500)

output = pathlib.Path(sys.argv[1])
reports = list(output.rglob("TEST-*.xml"))
reported = set()
for report in reports:
    for case in ET.parse(report).getroot().iter("testcase"):
        reported.add((case.get("classname"), case.get("name")))
        if case.find("failure") is not None or case.find("error") is not None:
            sys.exit(1)

unstarted = []
for log in sorted(output.rglob("logcat-*.txt")):
    match = LOG_NAME.fullmatch(log.name)
    if not match or (match["class"], match["name"]) in reported:
        continue
    lines = log.read_text(encoding="utf-8", errors="replace").splitlines()
    # A class JUnit rejected is only ever listed; it is broken, not unstarted.
    if match["name"] == "initializationError":
        sys.exit(1)
    events = [event.groups() for event in map(EVENT.match, lines) if event]
    if [kind for _, kind in events] != ["started", "finished"]:
        sys.exit(1)
    start, end = (datetime.datetime.strptime(time, "%H:%M:%S.%f") for time, _ in events)
    if end - start > LISTING:
        sys.exit(1)
    unstarted.append(f"{match['class']}#{match['name']}")

if not reports or not unstarted:
    sys.exit(1)
print(",".join(unstarted))
