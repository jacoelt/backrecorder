---
name: testing-plan
description: >-
  Build one device testing plan that covers every active session in the Code-tab sidebar's "Testing"
  section (merged work not yet checked on a real phone), then walk the user through it on their phone
  one step at a time over wireless ADB, with a background agent reading logcat for each step, and end
  with a pass/fail report per session. Reads each session's GitHub issue and merged PR, works out the
  preconditions (plan, Drive, consent, recording state, build), groups steps so each device state is
  set up once and one step can verify several sessions, and shows the plan for approval before
  anything touches the phone. Read-only: it never moves, archives or edits sessions, never edits code,
  and never files issues without asking. Use when the user says "/testing-plan", "plan the testing
  for the Testing section", "walk me through testing what's in Testing", or "/testing-plan --plan-only"
  to write the plan without running it. Do NOT use to diagnose a failure (that is /device-debug) or to
  fix one (that is /work).
argument-hint: "[--plan-only]  (e.g. /testing-plan  ·  /testing-plan --plan-only)"
---

# /testing-plan — check on the phone what the Testing section shipped

**Command**: `/testing-plan [--plan-only]`

The sidebar's **Testing** section holds sessions whose PRs are **merged** but whose change has not yet
been checked on a real device. This skill turns those sessions into one walk-through and runs it with
the user.

Repo: `jacoelt/backrecorder`. App id `com.backrecorderapp`. `CLAUDE.md` holds a bullet per shipped
issue (`(#NNN)`) stating what the change guarantees — it is the best source for what to check.

**Pipeline:** 0 guards · 1 collect the sessions · 2 build a test card per session · 3 design the plan ·
4 approval · 5 connect and arm · 6 walk through · 7 report.

`--plan-only` stops after Step 4 with the plan saved.

---

## Hard rules

- **Read-only on sessions.** Never move, archive, rename, pin or message a session. Which sessions
  leave Testing is the user's call; the report tells them which passed.
- **Read-only on code.** No edits under `app/`, no commits, no branches. The only files this skill
  writes are the plan and the report (Step 3, Step 7).
- **No fixing, no diagnosing in depth.** A failure is recorded with its evidence and handed on: offer
  `/device-debug <issue>` for the cause. Do not start investigating inside this run.
- **Nothing outward-facing without a yes.** Filing a GitHub issue for a failure is offered, never
  done unasked.
- **Never tap for the user** during the walk-through (`adb shell input` is off-limits): the gesture
  path is part of what is being tested. `adb` commands that *set up or observe* are fine and often
  needed — `setprop`, `dumpsys`, `am force-stop`, `am crash`, `screencap`, `logcat`.
- **Destructive device commands need a yes in the same message**: `pm clear com.backrecorderapp`
  wipes the user's recordings and settings on that phone; revoking a permission kills the app. Say so
  in those words before asking.

This skill always runs **directly** with the user (it needs a person holding the phone). Ask, then end
the turn with `wrap_up` carrying `blocked: true`. Keep the task list current with `update_plan`.

---

## Step 0 — Guards

1. **Sidebar tools.** Load `mcp__ccd_session_mgmt__list_sessions` (and `mcp__ccd_sidebar__list_sections`)
   with `ToolSearch` if they are deferred. If the app window is not open, they fail: stop and say so.
2. **`gh`** must be authenticated (`gh auth status`). It reads the issues and PRs.
3. **`adb`** (skip with `--plan-only`): not on `PATH` here. Resolve it as `/device-debug` Step 0 does:
   `ADB="D:/Development/Android/Sdk/platform-tools/adb.exe"`, else `$LOCALAPPDATA/Android/Sdk/platform-tools/`.
4. **Run folder.** Everything temporary (logcat, slices, screenshots) goes in the session scratchpad,
   in a folder whose absolute path you keep in `RUN`.

---

## Step 1 — Collect the sessions

```
list_sessions { group: "Testing", include_archived: false, limit: 100 }
```

**Active sessions only.** An archived session is out of scope even though the section still counts
it — the user archives a session to mark it tested.

For each session take: `sessionId`, `title`, `prNumber`, `prState`, `branch`. The issue number is the
`#NNN` at the start of the title; when there is none, read `Closes #NNN` from the PR body.

Sort them into three lists and show the counts:

- **To test** — has a PR in state `MERGED`.
- **Not merged** — PR open or closed unmerged: list them, do not plan them (nothing has shipped).
- **Nothing to test** — no PR and no issue (a scratch session such as `_`): list them by title so the
  user can confirm, and skip.

Zero sessions to test → say so and stop.

---

## Step 2 — A test card per session

Read each session's material **in parallel, one subagent per session** (`Explore` or
`general-purpose`), so the main context keeps only the cards. Brief each subagent with the issue
number, PR number and this card format, and tell it to read:

- `gh issue view <N> --json title,body,comments` — body **and** comments (repro steps often sit in a
  comment);
- `gh pr view <P> --json title,body,files,mergeCommit` — the PR's `## What`, `## Tests` and
  `## Version` sections;
- the `CLAUDE.md` bullet tagged `(#N)` (grep for `#N)`), which states the guarantee and its edge cases;
- the code only where the above leaves a precondition or an on-screen label unclear.

It returns exactly this card, nothing else:

```markdown
### #<N> <short title>  (PR #<P>, session <title>)
- **What changed for the user:** one or two sentences, no class names.
- **Ships in:** versionName from the PR's "## Version" line (the right-hand side of "a → b").
  Older PRs carry it in a "Release" line instead, or only in an issue comment naming the versionCode;
  last resort, the first `build: bump version` commit on `main` after the merge commit.
- **Build needed:** any | release (minified / Firebase present) | debug (run-as, fake servers).
- **Preconditions:** each as a device state — plan (free / premium / complimentary), Drive (connected
  / not), upload mode, consent switches, recording (running / stopped / never started), permissions
  (granted / denied), first launch (needs pm clear) or not, network (Wi-Fi / cellular / offline),
  theme (light / dark), vendor or API level if it matters.
- **Checks:** numbered. Each one: a physical action named by its on-screen label → what the user
  should see. Include the regression the issue reported (the old wrong behaviour must be gone) and
  the edge cases the CLAUDE.md bullet calls out, when a phone can reach them.
- **Log signals:** tag and the line or pattern that proves a check when the screen cannot (e.g. a
  `PlayBilling` response code, an `FA` event with its params, a `RecordingService` rotation). Say
  "none" when the screen is enough.
- **Not device-testable:** what only CI, a unit test or a console can show, and why. Empty if none.
```

What to watch in the cards before using them:

- **Labels, not code names.** "Tap **Upgrade to Premium**", not "`UpgradeButton`". Send a card back if
  it names composables.
- **Console-only checks** (Play Console, Firebase console, Drive web UI) are fine as checks, marked as
  such, since the user can open them. Firebase Analytics events are visible live with
  `"$ADB" shell setprop debug.firebase.analytics.app com.backrecorderapp` plus logcat tag `FA`/`FA-SVC`,
  which needs a build with `google-services.json` (a Play build).
- **Crashes on a release build**: there is no debug menu; `"$ADB" shell am crash com.backrecorderapp`
  (app in the foreground) forces an uncaught crash on a non-debuggable app, and
  `"$ADB" shell dumpsys dropbox --print data_app_crash` shows what the platform recorded.
- **Once-only UI** (a tip or card shown once per install) and first-launch flows need `pm clear`
  each time a different branch of them is checked. Count the clears the plan needs and fold branches
  into the fewest of them — each clear wipes the user's recordings and redoes onboarding.
- **A session whose card is empty after reading** → mark it *needs the user's input* and ask in Step 4
  what they want checked. Do not invent checks.

---

## Step 3 — Design the plan

One plan, not one per session. Its job is to cover every card with the fewest device-state changes.

1. **Build gate.** The highest *Ships in* across the cards is the minimum installed versionName. A card
   needing `release` and one needing `debug` cannot share a run: split them into two phases and say
   which build each phase needs.
2. **Group by precondition.** Collect the distinct device states the cards need and order the phases
   so each state is set up once. A sensible default order, adjusted to the cards:
   1. first-launch flows (need `pm clear` — asked for, and done before anything the user wants to keep
      is recorded);
   2. free plan, Drive not connected;
   3. recording running (waveform, notification, keep-alive, rotation);
   4. save flows;
   5. Drive connected, then premium / complimentary;
   6. anything that ends the state (stopping recording, disconnecting, offline, revoked permission) last.
3. **Merge steps that check several cards at once** — a single "start recording" can check a waveform
   card, a keep-alive card and a contrast card. Each step lists the cards it covers.
4. **Coverage matrix.** Every card's every check maps to at least one step, or appears under *Not
   device-testable* with its reason. No card may be silently dropped; a check that cannot be reached
   is listed as such.
5. **Size.** Aim for steps a person can do in a sitting. Past ~40 steps, split into named sessions of
   the plan (Part A / Part B) the user can run on different days.

Save it to `.claude/testing-plans/plan-<YYYY-MM-DD>.md` in the worktree (create the folder; add
`.claude/testing-plans/` to `.gitignore` once if it is missing — plans and reports are run artefacts):

```markdown
# Testing plan — <date>

**Sessions covered:** <n> · **Minimum build:** <versionName> (<release|debug>) · **Phases:** <n>
**Skipped:** <not merged / nothing to test, by title>

## Setup
What the phone needs before step 1: build, account, Wi-Fi, permissions state, data that may be wiped.

## Phase 1 — <device state>
| # | Do | Expect | Covers | Log signal |
|---|----|--------|--------|------------|
| 1 | Tap **Start Recording** | Notification appears; waveform draws the current minute | #173, #161 | `RecordingService` segment start |

## Coverage
| Session | Steps | Not device-testable |
|---------|-------|---------------------|

## Test cards
<every card from Step 2, verbatim>
```

---

## Step 4 — Approval

Show the user, in chat: the counts from Step 1, the phases with their step counts, the coverage table,
anything marked *needs the user's input*, and the plan's path. Ask one question — run it now, or
change something first. Any destructive step (`pm clear`, a revoked permission) is named in this
message.

`--plan-only` → stop here: the plan path and the summary are the result.

---

## Step 5 — Connect the phone and arm the capture

Follow `/device-debug` **Step 3** (connect over wireless ADB: try `adb connect` with the Wireless
debugging screen's *IP address & Port* first, ask for a pairing code only if that fails) and **Step 4**
(clear the buffer, run `"$ADB" logcat -b all -v threadtime` in the background into `$RUN/logcat.txt`,
check it is growing). Read that file for the details rather than re-deriving them; it is the
maintained source.

Then check the build before step 1:

```bash
"$ADB" shell dumpsys package com.backrecorderapp | grep -E "versionName|versionCode"
```

Installed versionName lower than the plan's minimum → stop the phases that need it and say which
sessions cannot be tested on this build. Do not run checks against a build that does not contain the
change: a "pass" there is meaningless and a "fail" is wrong.

---

## Step 6 — Walk through

One step per message, then wait. Each message has this shape:

> **Phase 2 · Step 5 of 18** — covers #173, #169
> Tap **Start Recording**.
> Watch for: the button turns into **Stop Recording** and its label is readable; within a few seconds
> the waveform draws the minute being recorded.
> Tell me what you saw (nothing happening is an answer).

- **Markers around every step**: before sending, `"$ADB" shell log -p i -t TESTPLAN "=== STEP 5 BEGIN ==="`;
  after the answer, the matching `END`.
- **One physical action per step.** Name controls by their on-screen label.
- **Read the slice in the background.** Cut it (`sed -n '/STEP 5 BEGIN/,/STEP 5 END/p'`) to its own file
  and hand it to a background subagent with the step's *Expect* and *Log signal*. It returns, in ≤10
  lines: the signal found (quoted) or not, any crash / ANR / `ActivityManager` kill, anything
  unexpected. No fixes. Run it while the user does the next step; never paste logcat into your own
  context.
- **Record a verdict per card per step**: `pass` (user saw the expectation and the log agrees),
  `fail` (either disagrees — quote both), `blocked` (a precondition could not be reached). A screenshot
  (`"$ADB" exec-out screencap -p > "$RUN/step5.png"`) is worth taking on any `fail`.
- **A failure does not stop the run.** Note it, tell the user in one line, and carry on with steps that
  do not depend on it. Re-plan aloud when a failure blocks later steps.
- **Phase transitions are their own step**: "Now open **Settings → Connect Google Drive** and finish
  the consent" is a setup step with its own markers and verdict.
- If the user stops part-way, go to Step 7 with what was run and mark the rest `not run`.

---

## Step 7 — Report

Stop the background logcat. `git status --porcelain` must show only the plan/report files and the
`.gitignore` line, if added.

Save `.claude/testing-plans/report-<YYYY-MM-DD>.md`, and copy `logcat.txt`, the slices that matter and
the screenshots beside it (the scratchpad can be cleared at any time):

```markdown
# Testing report — <date>

**Device:** <model>, Android <release> · **Build:** <versionName> (<versionCode>), <release|debug>
**Plan:** <path>

## Result by session
| Session | Verdict | Steps | Note |
|---------|---------|-------|------|
| #173 Live waveform for open minute | pass | 5, 6, 9 | |
| #169 Stop button contrast | fail | 5 | label unreadable in dark theme — screenshot step5.png |

## Failures
For each: what the user saw, what was expected, the quoted log line, the screenshot path, the step
sequence that produced it.

## Blocked and not run
What could not be reached and why.

## Not device-testable
Carried over from the plan.
```

A session is `pass` only when every one of its device-testable checks passed. One `fail` makes it
`fail`; otherwise any `blocked` or `not run` makes it `incomplete`.

Then, in chat: the report path, the table, and for failures two offers — `/device-debug <issue>` to
find the cause, and filing a GitHub issue (asked, never done). Which sessions to archive or move out
of Testing stays with the user: say which ones passed, and do nothing to them.
