# Setting up a new development computer

This guide sets up Back Recorder development on a new Windows computer. It is written for
Claude to read on that computer and walk the owner through it **one step at a time**: check
each step yourself where you can (with the commands given), and ask the owner to do the
steps only they can do (installs, sign-ins, copying files from the old computer).

Nothing secret is in this file. The files that are secret travel **outside git**: by USB
stick, a password manager or another private channel. Never commit them, never upload them
to a shared drive or chat, and never paste their contents into a conversation.

Paths below assume the old layout: everything under `D:\Development`. If the new computer
uses another drive or folder, swap the paths consistently and say so to the owner.

## 1. Install the tools

| Tool | Notes | Check |
| --- | --- | --- |
| Git for Windows | Includes Git Bash, which Claude Code's Bash tool uses | `git --version` |
| GitHub CLI (`gh`) | Used by `/work`, `/self-review` and CI checks | `gh --version` |
| Android Studio | Install to `D:\Development\Android Studio`. Its bundled `jbr` folder is a full JDK 21, which is what Gradle builds with | `& 'D:\Development\Android Studio\jbr\bin\java.exe' -version` |
| Android SDK | Install from Android Studio's SDK Manager to `D:\Development\Android\Sdk`: platform 36, build tools, platform-tools (adb), emulator | `& 'D:\Development\Android\Sdk\platform-tools\adb.exe' version` |
| Claude desktop app | Sign in with the same account. Org plugins and connectors come from the account; connectors may need signing in again | — |
| Python 3 | Only for running the CI helper scripts in `.github/scripts/` locally. Optional | `python --version` |

**Java:** do not rely on whatever `java` is on `PATH`. The old computer had a 32-bit Java 8
there, which breaks Gradle in two confusing ways (cannot reserve the 2 GB heap, "No Java
compiler found"). Always point `JAVA_HOME` at Android Studio's JDK:

```powershell
[Environment]::SetEnvironmentVariable('JAVA_HOME', 'D:\Development\Android Studio\jbr', 'User')
```

In Claude's Bash tool, export it per command and quote it, because the path has a space:
`export JAVA_HOME="/d/Development/Android Studio/jbr"`.

## 2. GitHub access and the clone

1. `gh auth login`: choose GitHub.com, the **SSH** protocol, and let it upload a new SSH
   key (or create one with `ssh-keygen -t ed25519` first). Check with `gh auth status`.
2. Set the commit identity, using the same name and email as on the old computer:
   `git config --global user.name "…"` and `git config --global user.email "…"`.
3. Clone into the same place as before:

   ```powershell
   git clone git@github.com:jacoelt/backrecorder.git D:\Development\BackRecorder
   ```

The clone brings the code, CI workflows, CLAUDE.md and the project skills
(`.claude/skills/`: `/work`, `/self-review`, `/device-debug`, `/testing-plan`, …). Keep this
main checkout on `main` and fast-forward it after any skill change merges: Code-tab sessions
running in a worktree load their skills from this checkout, not from the worktree.

## 3. Files to bring from the old computer

Do each file below in order. "Old" paths are on the old computer.

### 3.1 Debug signing key (required for Drive on debug builds)

- **Old:** `C:\Users\<user>\.android\debug.keystore`
- **New:** `C:\Users\<user>\.android\debug.keystore`. Create the `.android` folder if it is
  missing, and copy the file **before the first build**, or Android Studio generates a
  different key.
- **Why:** debug builds are signed with this key, and Google's OAuth setup for Drive only
  trusts the app when its signing fingerprint is registered in the Cloud console. A new key
  means "Connect Drive" fails on every debug build.
- **Check** that the fingerprint matches the registered one:

  ```powershell
  & 'D:\Development\Android Studio\jbr\bin\keytool.exe' -list -v -keystore "$env:USERPROFILE\.android\debug.keystore" -storepass android -alias androiddebugkey
  ```

  Expected SHA-1: `F0:45:00:A6:66:E0:14:6C:77:23:24:0E:AF:37:F5:17:3A:E1:17:33`
  (SHA-256 starts `53:18:C7:48`). The `android` password is the standard public password for
  every debug keystore, not a secret.
- **If the file is lost:** register the new key's SHA-1 as another Android OAuth client for
  package `com.backrecorderapp` in the Google Cloud console. Do not delete the old one.

### 3.2 Google Cloud OAuth client files (keep, but the build does not use them)

- **Old:** `D:\Development\BackRecorder\.config\` (three JSON files: `oauth_client_debug.json`,
  `oauth_client_prod.json` and a `client_secret_….apps.googleusercontent.com.json`)
- **New:** the same folder in the new clone. `.config/` is gitignored on purpose.
- **Why:** these are copies downloaded from the Cloud console. No code, Gradle file or CI
  workflow reads them (the Android app is recognised by package name plus signing
  fingerprint), so the app builds and runs without them. They are worth keeping as a record
  and for any one-off script that needs a desktop OAuth client. They contain a client
  secret: treat them as secrets.

### 3.3 Claude memory (recommended)

- **Old:** `C:\Users\<user>\.claude\projects\D--Development-BackRecorder\memory\` (`MEMORY.md`
  plus about a dozen notes: merge permission, archiving sessions, phone is read-only, JDK
  location, and others)
- **New:** `C:\Users\<user>\.claude\projects\<folder>\memory\`, where `<folder>` is the
  checkout path with `:` and `\` turned into `-`. For `D:\Development\BackRecorder` that is
  `D--Development-BackRecorder`, the same as before. If the path changed, open one Claude
  session in the new checkout first so the folder exists, then copy the files into it.
- **Why:** these are the standing instructions and project knowledge Claude has built up.
  Without them, Claude asks again about things already decided.
- **After copying:** read `MEMORY.md` and check any note that names a path (the JDK note
  names `D:\Development\Android Studio\jbr` and `D:\Development\Android\Sdk`). Update the
  note if the new layout differs.

### 3.4 Permission allow-list (optional)

- **Old:** `D:\Development\BackRecorder\.claude\settings.local.json`
- **New:** the same path in the new clone.
- **Why:** saved "always allow" answers for gradle, git commit and `gh issue` commands. It
  only saves permission prompts. Skipping it is fine.

### 3.5 User Claude settings (optional)

- **Old:** `C:\Users\<user>\.claude\settings.json`
- **New:** the same path. On the old computer it only set the auto-compact window for Opus.
  Merge it by hand if the new file already has content, do not overwrite it.

### 3.6 Do not bring

| Old file | Why not |
| --- | --- |
| `.claude/.creds` | Jira credentials. Jira has not been used since November 2026 |
| `local.properties` | Android Studio writes it (see step 4). A copied one may point at a wrong drive |
| `app/debug/*.aab`, `app/release/*.aab` | Old build outputs |
| `data_safety_export.csv`, `store-screenshots/` (untracked, main checkout) | The Data safety export is committed as `distribution/data-safety.csv`; listing images live in `fastlane/metadata/android/en-US/images/` |
| `.claude/worktrees/` | Session worktrees. Every merged branch is on GitHub |
| `C:\Users\<user>\.android\adbkey*`, `avd\` | The phone and emulators are paired and created again on the new computer |

**Not on any computer at all:** the release signing key and `google-services.json`. Both
live only in the repository's GitHub Actions secrets, and release builds happen in CI. Do
not ask for them.

## 4. First build

1. Open `D:\Development\BackRecorder` in Android Studio once. It writes `local.properties`
   with `sdk.dir`. Check it points at the SDK from step 1 (a stale drive letter here is the
   usual cause of "SDK location not found").
2. Build and run the unit tests. The first run takes several minutes, so run it in the
   background:

   ```bash
   export JAVA_HOME="/d/Development/Android Studio/jbr"; export PATH="$JAVA_HOME/bin:$PATH"
   ./gradlew --no-daemon :app:compileDebugKotlin :app:testDebugUnitTest :app:assembleDebug
   ```

3. Optional: `:app:assembleRelease` checks R8 and the ProGuard keep rules (it builds an
   unsigned APK, so no release key is needed).

## 5. Devices

- **Emulator** (for `./gradlew :app:connectedDebugAndroidTest`): create an AVD in Android
  Studio's Device Manager. CI runs these tests anyway, so this is optional. The tests erase
  the app's data, so the Gradle task refuses to start when it would reach a real phone:
  disconnect the phone (wireless debugging included), or set `ANDROID_SERIAL` to the
  emulator's serial from `adb devices`. For a deliberate run on a spare device, add
  `-PallowInstrumentedTestsOn=<serial>` to the command. **Two routes are not checked:**
  `adb shell am instrument`, and Android Studio's own test runner. Studio is covered only
  while its "Run Android instrumented tests using Gradle" testing setting is on.
- **Phone** (for `/device-debug` and `/testing-plan`): pair again over wireless ADB. Those
  skills ask for the IP and pairing code when they run. Over ADB Claude only reads from the
  phone; the owner makes every change on the phone by hand.

## 6. Final check

Tell the owner which steps are done, which were skipped and why, and anything that did not
match this guide (a different fingerprint, a different path). Then delete nothing: this
file stays in the repository for the next computer.
