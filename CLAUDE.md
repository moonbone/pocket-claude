# pocket-claude: working notes

What the project is and how to set it up: `README.md`. This file is what a new
session needs to work on it: how it runs here, how to deploy and check a change,
and what's easy to get wrong.

## How it runs on this laptop

- `pocket-claude.service` (systemd user unit, symlinked from `server/`): the Node
  server on :8788. After a server change: `systemctl --user restart pocket-claude.service`.
  Logs: `journalctl --user -u pocket-claude`. A restart interrupts running jobs
  (reviews, replies, scans are marked as errors), so check the log first.
- `pocket-stt.service` (from `stt/`): our own speech-to-text on 127.0.0.1:8789, bearer
  `STT_TOKEN`. Voice commands and meetings go there. Never send pocket audio to
  `~/git/transcriber` (another project).
- A beta (`src/beta.js`, `pocket-claude-beta.service`, run from a worktree on 127.0.0.1:8798,
  reached through `/pc/beta/api` and the `beta` build type of the apps) is how a big
  change was tried next to the stable one. None runs now: the agent went into `main`
  on 2026-11-23. To bring one back, see README → Beta.
- Data lives in `server/data/<kind>/<id>.json` (gitignored): tasks, reviews,
  inbox-scans, inbox-proposals, meetings, commands, keep-lists. `Store` in `jobs.js`.
- Reachable from outside through CloudFront (`/pc/*`, see README → Auth). Calling
  the API locally: `curl -H "Authorization: Bearer $POCKET_TOKEN" http://127.0.0.1:8788/pc/api/...`
  with the token from `server/.env`.

## Claude runs (server/src/claude.js)

Every Claude call is `runClaude()`: `claude -p` inside a bwrap sandbox (`sandbox.js`).
The one exception is the chat on a task: `chat-session.js` keeps the same `claude -p`, in
the same sandbox, open between messages (stream-json in and out, as the Agent SDK does).

- `tools` is the built-in tool set (`[]` = none); `allowedTools` is what may run
  without asking. In `-p` mode anything not allowed is denied silently, so a
  missing name shows up as Claude saying it "has no access".
- The claude.ai connectors (Gmail, Calendar, Docs, Drive, Sheets, Dropbox) load only
  with `calendar: true` (it mounts a copy of `~/.claude.json` and the OAuth
  credentials; the name is historical). Without it no connector tool exists.
- `dateContext()` goes into every prompt: local date and time, and `PC_OWNER_CONTEXT`
  from `server/.env` (personal facts every run should know).
- Only the connectors a run has an allowed tool of are loaded (`writeConfigCopy`
  turns the others off in the config copy): all of them together are ~120k tokens of
  tool descriptions per run. `claude mcp list` shows the connectors; keep
  `CONNECTORS` in claude.js in step with it.
- The model and effort come from the app (Settings → Claude, `claude-settings.js`,
  `data/claude-settings.json`); `PC_MODEL`/`PC_EFFORT` are only the defaults. Every
  run logs its usage (`usage.js`, `data/usage/`, the app's Usage screen); give each
  `runClaude` call a `kind`.

Who gets which tools, and why. Untrusted text (web results, mail, files) and
anything that sends or shares must never meet in one run:

| Run | Tools | Where |
|---|---|---|
| Voice command / meeting action | Calendar + WebSearch (+ handoff to the computer for voice) | `assistant.js` |
| Hourly task review | WebSearch only | `tasks.js` `runReview` |
| Reply on a task | the list in `task-tools.js`: Gmail read + drafts (no send/reply/forward), Calendar read/create/update, Docs/Drive read/create/edit (no share/trash), Dropbox read only, WebSearch | `tasks.js` `runReply` |
| Inbox scan (07:55, 17:55) | Gmail read only, nothing else | `inbox.js` `SCAN_TOOLS` |
| Agent: calendar observer | Calendar `list_events` and `list_calendars` only; the digest's events are read from what they returned | `agent-tools.js` |
| Agent: planner | Calendar and Kids Cash read only (list, search, get; list_accounts, get_account), held by the guard to a few calls; nothing that writes or sends (it reads mail-derived proposals) | `agent-tools.js` |
| Agent: voice router | none at all: it reads only the owner's transcribed words and picks the quick helper, the agent or both | `agent-tools.js`, `voice.js` |
| Agent: purchase, preparing | Chrome page tools on the one shop's host only (`browser.js`); the owner's name and address as text, login placeholders, no card; `ask_owner` waits for the owner's code or approval (`owner-ask.js`) | `purchases.js` |
| Agent: purchase, ordering, after the owner approved the screenshots | the same, plus the card placeholders | `purchases.js` |
| Agent: research worker | WebSearch only; the server builds the prompt from the task, never from the planner's text | `agent-tools.js` |
| Agent: draft-reply worker | Gmail `get_thread`, held to the one thread; the recipient is read from what it returned | `agent-tools.js` |
| Agent: executor, after the owner approved | exactly one write tool for the approved kind (Gmail send or reply, Calendar create or update, Kids Cash add_transaction or set_balance, Drive create_file for a new Doc, Docs update_doc to add text at a Doc's end), held to one call with exactly the approved arguments | `agent-tools.js`, `agent-actions.js` |
| Agent: routine (once or on a schedule), after the owner approved its card | only the read tools the card named: mail, calendar, Drive/Docs, Kids Cash, web search; mail and web may be together (owner's decision, 2026-12-12) | `agent-tools.js` `ROUTINE_SCOPES`, `agent-routines.js` |
| Task: browser job, when the owner's message on a task asks for one | Playwright's MCP server on a Chromium of its own (empty profile, internet only through a proxy that refuses home and private addresses, nothing held: owner's choice, 2026-12-25); no connectors; prompt from the whole task, the reply's messages included; stops before sending by its prompt's rule | `web-browser.js`, `task-browser.js` |
| Task: sending the form, after the owner approved its card | the same browser: snapshot and one click on the named button | `task-browser.js` |
| Keep list from a photo | none to read; then Chrome on keep.google.com only | `keep.js` |

The owner reviews `task-tools.js` directly: keep it the single place for the reply
run's tools, with what's left out and why. The same goes for `agent-tools.js` and
the agent's runs.

A tool list can't say with what arguments a tool is called or how often. Where that
matters a run also gets `guard` (`runClaude({ guard })`, rules in `agent-tools.js`):
`tool-guard.js` runs as a hook inside the sandbox, refuses a call the rules don't
allow, and logs every call and what it returned. `runClaude` then resolves to
`{ text, guard }`. Take from that log whatever it holds (the events, the sender of a
mail, whether a send happened) and not from the run's answer. Test the guard with
read-only tools only.

## Features and where they live

- **Tasks** (`tasks.js`, `ui/TasksScreen.kt`): todo/doing/done, an hourly review
  (phone `TaskReviewWorker`, 08:00–21:00) that writes a suggestion per task and
  maybe a notification, and a per-task chat (`postMessage` → `runReply`). A chat's
  session is started by `POST /tasks/:id/open`, closed after 15 idle minutes, and at most
  two stay open; the phone follows the answer on `GET /tasks/:id/stream` and falls back to
  polling. The log line `task reply done` has the times (`warm`, `first`, `all`).
  Links in messages and notes are tappable (`linkified()`, also bare domains like
  `gov.il`), and text is selectable for copying.
- **Tasks from the inbox** (`inbox.js`, `ui/InboxScreen.kt`, `tasks/InboxScanWorker.kt`):
  the server scans at 07:55 and 17:55 (Asia/Jerusalem) what arrived since the last
  scan and stores proposals. The phone asks every 15 minutes for the current slot's
  scan and notifies once per scan; the notification opens the screen where each
  proposal is added or dismissed. `POST /inbox/scans?force=1` scans now.
- **The agent** (`agent.js`, `agent-prompts.js`, `agent-actions.js`, `agent-routes.js`, `voice.js`, `purchases.js`, `browser.js`,
  `backend.js`; `ui/AgentScreen.kt`; contract in `docs/agent-design.md`): cycles at
  `PC_AGENT_SLOTS`, on "Run now" and on a message from the owner. A cycle is
  observer → planner → workers. Tasks, reminders, notes and research happen without
  asking; mail and calendar writes become approval cards and run only after
  `POST /agent/actions/:id/approve`, on the text the owner read. A failed action
  that may have gone out anyway is marked `needsCheck` and needs `confirmRetry` to
  run again. It reaches the task
  list through `backend.js`.
- **Home screen widget** (`tasks/TasksWidget.kt`), **meetings** (`meetings.js`),
  **Keep list** (`keep.js`), **coffee machine** (`home.js`), **watch app** (`android/wear`).

## Deploying the Android app

- Build the release APK (R8, about 4 MB): `cd android && ./gradlew -q :app:assembleRelease`
  → `app/build/outputs/apk/release/app-release.apk`. The debug APK is too big to send.
- The build needs `android/.env` (git-ignored; `android/.env.example`): the server's
  public URL and the laptop's LAN address. The phone and the watch (models, addresses,
  serials) are in `CLAUDE.local.md`, which is not in git. Use the SDK adb:
  `~/Android/Sdk/platform-tools/adb` (the pacman adb has no mDNS).
  - `adb mdns services` shows a device only while Wireless debugging is on. It usually
    connects by itself a few seconds later; `adb devices` then lists it by its mDNS
    name. `adb connect ip:port` often fails even then; restarting the adb server
    (`adb kill-server; adb start-server`) usually helps.
  - If it won't connect, the owner opens "Pair device with pairing code" and sends
    the code: `adb pair <ip:pairing-port> <code>` while that dialog is open.
  - The watch may be connected too: always pass `-s` with the device's serial.
- Install: `adb -s <phone> install -r app-release.apk`. Then check the assistant role:
  `adb shell cmd role get-role-holders android.app.role.ASSISTANT` must print
  `dev.moonbone.pocketclaude`. A manifest change can reset it to Google; fix with
  `adb shell cmd role add-role-holder android.app.role.ASSISTANT dev.moonbone.pocketclaude 0`.
- To look at a screen: `adb shell am start -f 0x34000000 -n dev.moonbone.pocketclaude/.MainActivity --es tab tasks --es task <id|inbox>`
  (the flags make the intent reach the running activity), then
  `adb exec-out screencap -p > shot.png`. Check what's on screen before any tap or
  swipe: the owner may be using the phone.

## Conventions

- Commit messages: a short title, then why, in plain prose. Push only when the owner
  asks. Work on `main`; `.claude/worktrees/` belongs to other sessions, leave it alone.
- No test suite: check server changes with `node -e "require('./src/<module>')"`, a
  real call through curl or `runClaude`, and the log. Android: build, install, and
  look at the screen.
- Hebrew is the default language of everything Claude writes for the owner, unless
  the input is English.
- Don't create test content in the owner's accounts (Drive, Gmail, Calendar)
  without asking; read-only checks are fine.
