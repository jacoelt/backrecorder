---
name: new-session-work
description: >-
  Start one new top-level Claude Code session per GitHub issue, each running `/work #<number>` as its whole
  prompt, in its own git worktree of the project repository, titled "#<number> <issue short description>" and
  filed under the sidebar group "Work". This skill only starts sessions — it never implements, branches, or
  touches the issues itself. Use when the user says "/new-session-work 123 456", "start work sessions for
  #123 and #124", or "spin up a /work session per issue". Always runs inline in the calling session: a
  subagent cannot start sessions.
argument-hint: "<#ISSUE> [<#ISSUE>...]  (issue numbers, #numbers, or github.com/<owner>/<repo>/issues/<N> URLs)"
---

# New Session Work

**Command**: `/new-session-work <#ISSUE> [<#ISSUE>...]`

Starts one new session per GitHub issue. Each one:

- runs `/work #<number>` as its whole prompt,
- is a **top-level** session (detached from the session that ran this skill),
- is filed under the sidebar group **Work**,
- is titled `#<number> <issue short description>` (e.g. `#123 add refund flow`),
- works in its **own git worktree** of the project repository.

This skill **only starts sessions**. It never implements, branches, or touches the issues itself.

**Always run inline in the calling session** — never delegate any step to a subagent (`Agent`, fork, workflow):
a subagent cannot start sessions.

## Configuration

| Setting     | Value                                                                  |
| ----------- | ---------------------------------------------------------------------- |
| Repo path   | the **main checkout** of this repository (resolved below, not hard-coded) |
| GitHub repo | `jacoelt/backrecorder`                                                 |

This is a project skill, so it is committed and runs on any machine: the repo path is resolved at run time
rather than written down. Take the parent of `git rev-parse --path-format=absolute --git-common-dir` from the
current session's folder — that is the main checkout even when this session is itself inside a worktree
(`--show-toplevel` would return the worktree, and every new session's worktree would then be cut from it).
If that fails, ask the user for the path and stop. If the GitHub repo is ever changed to a placeholder
(`<owner>/<repo>`), derive it from that folder's `origin` remote:
`gh repo view --json nameWithOwner -q .nameWithOwner`.

## Step 0 — Parse the arguments

`$ARGUMENTS` is required. If empty, ask for at least one issue number and stop.

- **Issues:** every match of `#?\b\d+\b` (`#123` or `123`), plus numbers extracted from
  `github.com/<owner>/<repo>/issues/<N>` URLs. A URL pointing at a different repo than the configured one →
  ask rather than guess. De-duplicate, keep order. None found → ask for a valid issue number and stop.
- Any other unrecognized token → ask what it means rather than guessing.

## Step 1 — Fetch each issue from GitHub

Fetch every issue in parallel (one Bash call per issue, all in the same message):

```
gh issue view <N> --repo <owner>/<repo> --json number,title,state,labels,body
```

- `gh` not installed / not authenticated (`gh auth status` fails) → stop and tell the user to run
  `gh auth login`; the session title depends on it.
- Issue not found (or the number is a pull request, not an issue) → drop it, report it at the end, carry on
  with the others.
- Issue closed → ask, in **one** `AskUserQuestion` call covering every closed issue: "start anyway?".
  Drop the ones the user declines and report them as skipped.

## Step 2 — Build each session title

`#<number> <short description>`:

- the issue number with a leading `#` (`123` → `#123`);
- the short description is the issue title cut to its gist: 3–6 words, lowercase, filler words and bracketed
  prefixes (`[Bug]`, `[Feature]`, …) dropped;
- keep the whole title under 60 characters.

Example: #123 "[Feature] Add a refund flow for failed card top-ups" → `#123 refund flow for failed top-ups`.

## Step 3 — Start each session

Load the tools first if they are deferred, in one `ToolSearch` call:
`select:mcp__ccd_session__start_session,mcp__ccd_session_mgmt__detach_session,mcp__ccd_sidebar__list_groups,mcp__ccd_sidebar__create_group,mcp__ccd_sidebar__move_sessions,mcp__ccd_session_mgmt__list_sessions,mcp__ccd_session_mgmt__set_session_title`

For each issue, in order (write one bold line naming the issue right before each call):

1. **Start it** with `mcp__ccd_session__start_session`:
   - `initiation`: `"user_asked"` — invoking this skill is the user's request for these sessions.
   - `context`: `"fresh"`
   - `cwd`: the repo path from Configuration.
   - `use_worktree`: `true`
   - `branch_name`: `issue-<number>` (cosmetic — `/work` creates or resumes the real branch).
   - `title`: the Step 2 title.
   - `prompt`: exactly `/work #<number>` — nothing else.
   - `background` (required for `"fresh"`): `Started by /new-session-work from an orchestrator session. The prompt is a slash command: just run /work #<number> as written.`
   - Leave `model`, `effort` and `permission_mode` unset (inherit).

   If the app refuses the start (folder not trusted, needs a click, …), report the refusal for that issue and
   continue with the next one — don't retry the same call.

2. **Detach it to top level**: `mcp__ccd_session_mgmt__detach_session` with the new session's id.

After the last start:

3. **File them under Work**: find the group with `mcp__ccd_sidebar__list_groups` (exact name `Work`, look it
   up once per run); if it doesn't exist, create it with `mcp__ccd_sidebar__create_group`. Then call
   `mcp__ccd_sidebar__move_sessions` **once** with that `group_id` and **all** the new session ids, so the user
   approves the move once.

4. **Check** with `mcp__ccd_session_mgmt__list_sessions` that each session has its title, no `startedBy`, and
   `group.name == "Work"`. If the app renamed a session, set it back with
   `mcp__ccd_session_mgmt__set_session_title`. Report any other mismatch; don't loop.

## Step 4 — Report

One line per issue: the session link (`[title](#<sessionId>)`) and any failure (not found, refused, skipped by
the user). Nothing else — the sessions report through their own `/work` runs, not back to this one.
