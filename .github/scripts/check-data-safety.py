import csv
import io
import os
import pathlib
import sys

path = pathlib.Path(sys.argv[1])
failures = []


def write_output(present):
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with open(output, "a", encoding="utf-8") as f:
            f.write(f"present={'true' if present else 'false'}\n")


# The form can only be seeded from the Console's own export (the API has no read), so until
# the owner commits one there is nothing to check and nothing to publish.
if not path.exists():
    print(f"::notice::{path} is not in the repository yet: nothing to check or publish")
    write_output(False)
    sys.exit(0)

text = path.read_bytes().decode("utf-8-sig")
rows = list(csv.reader(io.StringIO(text, newline="")))
if not rows:
    failures.append(f"{path}: empty")
else:
    header = [cell.strip() for cell in rows[0]]
    # Play's help page and its sample CSV disagree on the second column's name, so only the
    # columns whose names agree are pinned.
    if len(header) != 5 or not header[0].startswith("Question ID") \
            or header[2] != "Response value" or header[3] != "Answer requirement":
        failures.append(f"{path}: header is not the Console export's: {rows[0]}")

    seen = set()
    data_rows = 0
    for number, row in enumerate(rows[1:], start=2):
        if not any(cell.strip() for cell in row):
            continue
        if len(row) != 5:
            failures.append(f"{path}:{number}: {len(row)} columns, expected 5")
            continue
        question, response, value, requirement, _label = row
        data_rows += 1
        # Only what a truncated or hand-mangled file breaks is checked: the values and ids are
        # Play's to judge, and a real export has never been run through this script.
        if not question.strip():
            failures.append(f"{path}:{number}: no question id")
        if requirement == "REQUIRED" and not response.strip() and not value:
            failures.append(f"{path}:{number}: {question} is REQUIRED but has no response value")
        key = (question, response)
        if key in seen:
            failures.append(f"{path}:{number}: {question} {response} appears twice")
        seen.add(key)
    # Submitting a header alone would wipe every answer in the live form.
    if data_rows == 0:
        failures.append(f"{path}: no data rows after the header")
    print(f"{path}: {data_rows} rows")

for failure in failures:
    print(f"::error::{failure}")

if not failures:
    write_output(True)
sys.exit(1 if failures else 0)
