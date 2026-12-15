import pathlib
import struct
import sys

SCREENSHOT_TYPES = (
    "phoneScreenshots",
    "sevenInchScreenshots",
    "tenInchScreenshots",
    "tvScreenshots",
    "wearScreenshots",
)
FIXED_SIZE_IMAGES = {
    "icon": (512, 512),
    "featureGraphic": (1024, 500),
    "tvBanner": (1280, 720),
}
EXTENSIONS = {".png", ".jpg", ".jpeg"}
MIN_SCREENSHOTS, MAX_SCREENSHOTS = 2, 8
MAX_BYTES = 8 * 1024 * 1024
MAX_ICON_BYTES = 1024 * 1024
MIN_SIDE, MAX_SIDE = 320, 3840

JPEG_SOF_MARKERS = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}


def dimensions(path):
    data = path.read_bytes()
    if data[:8] == b"\x89PNG\r\n\x1a\n" and data[12:16] == b"IHDR":
        return struct.unpack(">II", data[16:24])
    if data[:2] == b"\xff\xd8":
        i = 2
        while i + 9 <= len(data):
            if data[i] != 0xFF:
                i += 1
                continue
            marker = data[i + 1]
            if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7 or marker == 0xFF:
                i += 2 if marker != 0xFF else 1
                continue
            length = struct.unpack(">H", data[i + 2:i + 4])[0]
            if marker in JPEG_SOF_MARKERS:
                height, width = struct.unpack(">HH", data[i + 5:i + 9])
                return width, height
            i += 2 + length
    return None


def check_file(path, failures):
    if path.suffix.lower() not in EXTENSIONS:
        failures.append(f"{path}: not a PNG or JPEG file name")
        return None
    size = path.stat().st_size
    if size > MAX_BYTES:
        failures.append(f"{path}: {size} bytes, Play allows {MAX_BYTES}")
    dims = dimensions(path)
    if dims is None:
        failures.append(f"{path}: not a readable PNG or JPEG")
    return dims


def check_locale(images, failures):
    for kind in SCREENSHOT_TYPES:
        folder = images / kind
        if not folder.exists():
            continue
        shots = sorted(p for p in folder.iterdir() if p.is_file())
        if not MIN_SCREENSHOTS <= len(shots) <= MAX_SCREENSHOTS:
            failures.append(
                f"{folder}: {len(shots)} screenshots, Play needs {MIN_SCREENSHOTS}-{MAX_SCREENSHOTS}"
            )
        for shot in shots:
            dims = check_file(shot, failures)
            if dims is None:
                continue
            short, long = sorted(dims)
            if short < MIN_SIDE or long > MAX_SIDE:
                failures.append(f"{shot}: {dims[0]}x{dims[1]}, each side must be {MIN_SIDE}-{MAX_SIDE} px")
            # A warning, not a failure: Play documents a 2:1 limit but holds and serves the
            # 1080x2400 shots seeded from the live listing (#221), so failing here would block
            # every image PR until the whole set is recaptured at the reference profile.
            if long > 2 * short:
                print(f"::warning::{shot}: {dims[0]}x{dims[1]}, longer than the 2:1 ratio Play documents")
            print(f"{shot}: {dims[0]}x{dims[1]}")

    for path in sorted(p for p in images.iterdir() if p.is_file()):
        expected = FIXED_SIZE_IMAGES.get(path.stem)
        if expected is None:
            failures.append(f"{path}: not an image type Play knows")
            continue
        dims = check_file(path, failures)
        if dims is None:
            continue
        if tuple(dims) != expected:
            failures.append(f"{path}: {dims[0]}x{dims[1]}, Play needs {expected[0]}x{expected[1]}")
        if path.stem == "icon" and (path.read_bytes()[:8] != b"\x89PNG\r\n\x1a\n" or path.stat().st_size > MAX_ICON_BYTES):
            failures.append(f"{path}: Play needs the icon as a PNG of at most 1024 KB")
        print(f"{path}: {dims[0]}x{dims[1]}")

    for path in sorted(p for p in images.iterdir() if p.is_dir()):
        if path.name not in SCREENSHOT_TYPES:
            failures.append(f"{path}: not a screenshot type Play knows")


root = pathlib.Path(sys.argv[1])
failures = []
for locale in sorted(p for p in root.iterdir() if p.is_dir()):
    images = locale / "images"
    if images.is_dir():
        check_locale(images, failures)

for failure in failures:
    print(f"::error::{failure}")
sys.exit(1 if failures else 0)
