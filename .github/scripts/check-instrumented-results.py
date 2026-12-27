"""Fails unless every instrumented test in the source ran and passed in some shard.

A green shard proves only that the tests it was given passed. JUnit drops a whole class whose
runner cannot be built, and the orchestrator reports that run as a success: four recording tests
went unrun for weeks that way, over one method that was not void.

Usage: check-instrumented-results.py <androidTest source dir> <results dir>
"""

import pathlib
import re
import sys
import xml.etree.ElementTree as ET

ANNOTATION = re.compile(r"^[ \t]*@Test\b", re.MULTILINE)
TEST = re.compile(
    r"^[ \t]*@Test\b(?:\([^)]*\))?[ \t]*\n(?:[ \t]*@.*\n)*[ \t]*fun[ \t]+(`[^`]+`|\w+)",
    re.MULTILINE,
)
PACKAGE = re.compile(r"^package[ \t]+([\w.]+)", re.MULTILINE)

source_dir, results_dir = map(pathlib.Path, sys.argv[1:3])
failures = []

expected = set()
for path in sorted(source_dir.rglob("*.kt")):
    text = path.read_text(encoding="utf-8")
    names = TEST.findall(text)
    if len(names) != len(ANNOTATION.findall(text)):
        failures.append(f"{path}: this check cannot read one of its @Test functions")
    if names:
        # One test class per file, named after it.
        class_name = f"{PACKAGE.search(text).group(1)}.{path.stem}"
        expected |= {(class_name, name.strip("`")) for name in names}

ran, skipped = set(), set()
reports = sorted(results_dir.rglob("TEST-*.xml"))
for report in reports:
    for case in ET.parse(report).getroot().iter("testcase"):
        test = (case.get("classname"), case.get("name"))
        ran.add(test)
        if case.find("failure") is not None or case.find("error") is not None:
            failures.append(f"{test[0]}.{test[1]} failed")
        if case.find("skipped") is not None:
            skipped.add(test)

if not expected:
    failures.append(f"{source_dir}: no tests found")
if not reports:
    failures.append(f"{results_dir}: no result files found")
for class_name, name in sorted(expected - ran):
    failures.append(f"{class_name}.{name} never ran")

print(f"{len(expected)} tests in the source, {len(ran)} ran in {len(reports)} shard(s)")
for class_name, name in sorted(skipped):
    print(f"::warning::{class_name}.{name} was skipped")
for failure in failures:
    print(f"::error::{failure}")

sys.exit(1 if failures else 0)
