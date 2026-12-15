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

The seeded set (#221) came from a 1080 x 2400 phone, and `check-listing-images.py` warns
about its ratio. Replacing one shot at the reference size would leave a mixed set, so the
first recapture should redo all three.

## The screens

| File | Screen | State to show |
| ---- | ------ | ------------- |
| `1_main_idle` | Main screen | Not recording, with a few hours of audio already in the buffer, so the "available for save" line shows hours |
| `2_main_recording` | Main screen | Recording, with the same buffer length showing |
| `3_save_range` | Save range selection | Recording, the waveform visible with a short range selected at the live edge |

Use sample data only: no real recording names, accounts or notifications in frame. Demo mode
hides the status bar's notification icons, not in-app snackbars or dialogs.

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
