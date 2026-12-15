import pathlib
import sys

LIMITS = {
    "title.txt": 30,
    "short_description.txt": 80,
    "full_description.txt": 4000,
}

root = pathlib.Path(sys.argv[1])
failures = []
for locale in sorted(p for p in root.iterdir() if p.is_dir()):
    for name, limit in LIMITS.items():
        path = locale / name
        if not path.exists():
            failures.append(f"{path}: missing")
            continue
        text = path.read_bytes().decode("utf-8")
        if "\r" in text:
            failures.append(f"{path}: contains a carriage return")
        if not text.strip():
            failures.append(f"{path}: empty")
        if len(text) > limit:
            failures.append(f"{path}: {len(text)} characters, Play allows {limit}")
        print(f"{path}: {len(text)}/{limit}")

for failure in failures:
    print(f"::error::{failure}")
sys.exit(1 if failures else 0)
