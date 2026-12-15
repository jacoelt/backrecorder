# Play listing screenshots

The listing images live in `metadata/android/en-US/images/` and are published only by a
non-draft **production** release (`release.yml`) or a manual `store-listing.yml` dispatch with `images`
ticked, from `main`. A merge alone never changes the public listing. See CLAUDE.md, "Listing images
are tracked too, but publish with production (#221)".

## Reference device

Every screenshot in the set is captured on the same profile, so the set looks like one device:

- **1080 x 1920, 420 dpi**: an emulator created from the `Nexus 5X` hardware profile, e.g.
  `avdmanager create avd -n listing -d "Nexus 5X" -k "system-images;android-36;google_apis;x86_64"`.
  1080 x 1920 is inside Play's documented 2:1 limit. `capture-screenshot.ps1` refuses another
  resolution unless given `-AllowAnyResolution`.
- Dark system theme, English (United States) locale, gesture or three-button navigation left
  at the emulator default.

The set was recaptured at this size after #221 replaced the seeded 1080 x 2400 phone shots.
Recapture all three together whenever one changes, so the set never mixes sizes or app versions.

## The screens

| File | Screen | State to show |
| ---- | ------ | ------------- |
| `1_main_idle` | Main screen | Not recording, with a few hours of audio already in the buffer, so the waveform spans hours; default selection |
| `2_main_recording` | Main screen | Recording, with the same buffer showing and the background-recording tip card dismissed |
| `3_save_range` | Main screen, range selection | Recording, with the `1 h` preset selected at the live edge |

Use sample data only: no real recording names, accounts or notifications in frame. Demo mode
hides the status bar's notification icons, not in-app snackbars or dialogs.

## Sample audio

An emulator has no hours of audio to show, so the buffer is seeded on a debug build: with the
app force-stopped, pull `databases/backrecorder.db` with `run-as`, insert complete one-minute
`segments` rows ending at the current time, and push it back together with one waveform file per
row in `cache/waveforms/` (300 little-endian floats in 0..1, one per 200 ms) and an empty
placeholder in `cache/segments/` for each `filePath`. Nothing is ever saved from it, so the audio
files can stay empty. Set the emulator's time zone so the app's clock reads close to the demo-mode
12:00 in the status bar (`adb shell cmd alarm set-timezone <zone>`).

## Capturing

With the app on the screen to capture:

```powershell
./fastlane/capture-screenshot.ps1 -Screen 2_main_recording
```

It switches System UI to demo mode (12:00, full battery and signal, no notification icons),
writes `images/phoneScreenshots/<Screen>.png`, deletes any other file in that numbered slot,
and leaves demo mode. Pass `-Serial` when more than one device is connected.

Screenshots go in **their own PR**, after the feature they show has been tried on the internal
track. Within a screenshot type that still has files, a screenshot deleted in git is deleted
from the listing at the next image publish. An emptied type, a deleted icon or a deleted feature
graphic is left as it is on Play and has to be removed in the Console.
