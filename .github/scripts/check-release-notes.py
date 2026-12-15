import os
import pathlib
import sys

LIMIT = 500

root = pathlib.Path(sys.argv[1])
files = sorted(root.glob("whatsnew-*"))
failures = []
if not files:
    failures.append(f"{root}: no whatsnew-<locale> file")

blank = []
for path in files:
    text = path.read_bytes().decode("utf-8")
    if "\r" in text:
        failures.append(f"{path}: contains a carriage return")
    if len(text) > LIMIT:
        failures.append(f"{path}: {len(text)} characters, Play allows {LIMIT}")
    if not text.strip():
        blank.append(path)
    print(f"{path}: {len(text)}/{LIMIT}")

# The upload action sends every whatsnew file it finds, so a blank locale beside a written
# one would reach Play as an empty note for that language.
if blank and len(blank) != len(files):
    failures.append("some locales are blank and others are not: " + ", ".join(map(str, blank)))

for failure in failures:
    print(f"::error::{failure}")

output = os.environ.get("GITHUB_OUTPUT")
if output and not failures:
    with open(output, "a", encoding="utf-8") as f:
        f.write(f"dir={'' if blank else root.as_posix()}\n")

sys.exit(1 if failures else 0)
