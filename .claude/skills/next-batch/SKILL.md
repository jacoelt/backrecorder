---
name: next-batch
description: >-
  Read the repository's open GitHub issues and advise which ones to implement next, as a batch of up to 10
  (aim for about 5) whose file sets cannot collide — so every issue in the batch can be worked at the same
  time in its own session without two of them touching the same file. Ranks by severity, reads the
  shortlist's bodies to learn which files each issue owns, partitions them, names what it held back and why,
  and on a yes hands the chosen numbers to `/new-session-work`. Advice only: it never implements, branches,
  edits issues, or starts sessions itself. Use when the user says "/next-batch", "what should we work on
  next", "advise the next batch of issues", "which bugs can we do in parallel", or "pick the next 5 issues".
argument-hint: "[count]  (e.g. 5, \"up to 8\"; optional focus word such as drive, billing, crash)"
---

# Next Batch

**Command**: `/next-batch [count] [focus]`

Advises the next batch of issues to implement. The batch is built so that **no two issues in it touch the
same file**, because each one is handed to a separate session working in its own worktree, and two sessions
editing one file is a merge conflict waiting at the end of both.

This skill **only advises**. It never implements, branches, comments on issues, or starts sessions. The one
action it may take is invoking `/new-session-work` at the very end, after the user says yes.

Run it **inline** in the calling session — the handoff in Step 7 needs the session tools, which a subagent
cannot use. Reading issue bodies inline is fine; do not fan out subagents for it.

## Configuration

| Setting     | Value                                                                       |
| ----------- | --------------------------------------------------------------------------- |
| GitHub repo | derive from the current folder: `gh repo view --json nameWithOwner -q .nameWithOwner` |
| Batch size  | aim 5; never more than 10, and only above 6 when most of the batch is small  |

## Step 0 — Parse the arguments

Both parts of `[count] [focus]` are optional; with no arguments, aim for 5.

- A bare number, or `up to N` / `about N` → the target size. Clamp to 1–10.
- Any other word (`drive`, `billing`, `crash`, `settings`, `ui`) → a focus hint: prefer issues in that area
  when ranking, but never put two issues that share a file in the batch just to honour it, and say in the
  report if the hint left the batch thin.
- Anything you cannot read as either → ask what it means rather than guessing.

## Step 1 — Fetch the live state

**Never advise from memory or from an issue list quoted earlier in the conversation.** Issues close, labels
change, and sessions land work between runs. Fetch it now, all in one message:

```
gh issue list --state open --limit 100 --json number,title,labels
gh pr list --state open --json number,title,headRefName
git fetch origin --quiet && git log origin/main --oneline -15
```

and list the user's sessions (`mcp__ccd_session_mgmt__list_sessions`, limit 30) to see what is already being
worked.

Build an **exclusion set** from that: an issue is out of the running if a session titled `#<number> …` is
live or idle-but-unread, if an open PR or a recent branch names it, or if a commit on `main` in the last 15
already claims to fix it. Mention these in the report only if the user would otherwise expect to see them.

If `gh` is not authenticated, stop and say so — the whole skill depends on it.

If the session tools are not available (a plain terminal session rather than the desktop app), carry on
without them: build the exclusion set from open PRs and recent branches alone, say in the report that
in-flight sessions could not be checked, and in Step 7 give the user the `/new-session-work` line to run
themselves instead of invoking it.

## Step 2 — Shortlist by severity

From titles and labels alone, shortlist roughly 12–15 candidates. Rank by what the issue *does to a user*,
in this order:

1. **Crash, ANR, or data loss** — an uncaught throw on a path a user walks, a save that can be left partly
   written, a recording or backup lost with nothing to retry it.
2. **Silent failure** — a terminal `catch` that ends a flow for the life of the process, a dropped retry, a
   guard that never clears, a feature that quietly does nothing. These are worth more than they look: the
   user never learns anything is wrong, so they never report it.
3. **User-visible defect** — wrong UI state, a control that looks live while taps are discarded, stacked
   activities, contrast below WCAG AA, a label that lies about what the app is doing.
4. **Polish, tests, strings, chores.**

The `High` / `Mid` / `Low` labels inform this ranking but do not override it: this repo's labels are applied
unevenly, and an unlabelled crash outranks a labelled `Low`. A `Low` label is good evidence a *tier 3 or 4*
issue can wait.

## Step 3 — Read the shortlist's bodies

Fetch every shortlisted body in parallel — one Bash call per issue, all in the same message:

```
gh issue view <N> --json title,body --template '{{.title}}{{"\n"}}{{.body}}'
```

Cap each at ~40 lines; these issues put the important part first. From each body take:

- **The files it names.** Issues in this repo reliably name their files, and those paths are what the whole
  partition rests on. Record every path mentioned as a file the issue would touch.
- **Whether it needs a decision the issue does not settle** — a product call, a choice between two shapes, a
  "decisions needed" section. These are not batchable: a session will stop and ask, and nobody is watching.
- **Whether the fix is a redesign** — a new dependency, a WorkManager job, moving ownership of something
  between classes. Big items are fine, but at most one per batch, and never beside another issue in the
  same area.
- **Whether the issue may already be fixed** — "pre-existing", "not verified", or a fix that sounds like a
  commit you saw in Step 1.

If a body names no file at all, **say so in the report** rather than guessing the area from the title. An
unplaceable issue does not go in the batch.

## Step 4 — Partition

Build a map of file → issues. Then:

- Two issues naming the same file **cannot** share a batch. Keep the higher-ranked one; hold the other and
  name it in the report, with the file they collide on. (In this repo these clusters recur: the Drive upload
  path, `SettingsViewModel`, the billing repository, the save path.)
- An issue whose only named file is also touched by a **live session** from Step 1 is out, even if the
  session is working a different issue.
- Treat a screen's composable and its view model as **different** files — they are, and sessions have
  worked them in parallel without trouble — but say in the report when two batched issues sit that close,
  so the user can split them if they would rather.

## Step 5 — Size the batch

Aim for 5. Go above that only when the extra items are genuinely small — a line or two plus a test — and
never past 10. Go below it when the top-ranked items are large: four real fixes beat five where one is a
redesign nobody has time to review.

Do not pad a batch to hit a number. If only three issues are both high-value and conflict-free, propose
three and say why it is short.

Each session in a batch runs its own Gradle build and CI run on one machine. Five has been proven
comfortable here; past six, expect the builds to contend.

## Step 6 — Report

Keep it to what the user needs to decide. In this order:

1. **One line of context** — what landed since the last batch, and how many issues are open now.
2. **The batch**, as a table: issue number and title, why it is in (one clause, in terms of what it does to
   a user), and the files it owns.
3. **What was held back and why**, grouped by reason, not one line per issue: the file clusters (naming the
   file), the ones needing a decision, the ones too big to batch. This half is often more useful than the
   batch itself — it is the reason the user can trust the batch.
4. **Anything that looks stale** — an issue that may already be fixed. Either verify it cheaply against the
   code and say so, or label it explicitly as unverified. Never assert an issue is already fixed without
   having looked.

No speculation presented as fact anywhere. If something is a guess, say it is a guess.

## Step 7 — Offer the handoff

Ask once whether to start the batch, with the numbers listed. On a yes, invoke the `new-session-work` skill
with those numbers in batch order, and let it do the starting, detaching, grouping and reporting; add
nothing to what it reports.

On a no, or on no answer, stop. Do not start anything, and do not write the advice anywhere — it is for the
conversation, not for the issue tracker.
