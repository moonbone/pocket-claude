# pocket-claude

A replacement for Google Assistant. Long-press power, speak, and Claude on the
laptop carries out the request (calendar, web search, or a handoff to a
Claude Code remote session). The app also records meetings: they're
transcribed by our own speech-to-text service (`stt/`) and summarized into action
items, each run only when you tap "Do it".

The **Tasks** tab is a to-do list kept on the server (`data/tasks/`). Each task is
to do, doing or done. About once an hour between 08:00 and 21:00 (phone time),
the phone has Claude go over the open tasks. Claude writes a next-step
suggestion on each task, and when there's something worth saying it sends a
notification. You can turn this off in Settings, or ask for it on demand with
"Ask Claude for suggestions".

Tapping a task opens a conversation with Claude about it. Claude answers in the
background and can read Gmail and Dropbox, write Gmail drafts (never send),
create calendar reminders, and work in Google Docs and Drive. The exact list of
allowed tools, with what's left out and why, is `server/src/task-tools.js`.

**Tasks from the inbox.** At 08:00 and 18:00 Claude reads what came into the Gmail
inbox since the last time (read-only, no other tools) and proposes tasks. A
notification opens a screen where each one is added to the list or dismissed.
It's also on the Tasks tab, with a button to check now. See `server/src/inbox.js`.

**Share → Add to Keep** takes a photo of a handwritten list. Claude reads the
items with no tools at all, and shows them next to the photo. You correct or untick
what it got wrong, and only after
you approve does a locked-down `claude -p --chrome` on the laptop add the items
to the Keep note (default `סופר`, set with `PC_KEEP_NOTES`). That run has only
the Chrome tools, and `server/keep-guard.js` denies any page but
keep.google.com. Chrome must be open with the Claude extension connected. See
`server/src/keep.js`.

**The agent** (the **Assistant** tab) works on your day by itself. A few times a
day (07:45, 11:00, 14:00, 17:00, 20:00, set with `PC_AGENT_SLOTS`), when you
write to it, or on "Run now", it goes over the open tasks, the next two days of
the calendar and what the inbox scan proposed, and decides what to do. What
stays on the laptop it does without asking: it adds tasks to the list, sets
reminders that ring on the phone, researches a task on the web, writes a
morning brief and notes. Anything that leaves the laptop waits for you: sending
or answering mail, creating or changing a calendar event. Each of those is a
card with the whole text; you can edit it, approve it or dismiss it, and what
runs is exactly what you approved: a check outside the model refuses any other
call. If it isn't clear whether an approved action went out, the card says so
and asks before a second try. It remembers what you tell it about yourself
(you can see and delete each entry). It can remind you by place ("when I get
close to home", "when I leave work"): the places are saved on the phone, which
watches for them, and their location never leaves it. Leaving work can also
bring a short update for the way home. Every step is its own sandboxed Claude run
with its own tools, and no run has both untrusted text (mail, invitations, web)
and a way out (send, WebSearch): the lists are in `server/src/agent-tools.js`,
the design in `docs/agent-design.md`.

The assistant is also the front door for voice: whatever you say
to the phone's assistant or the watch goes to it, and a short routing step
hands what the quick voice helper does best (the calendar, a quick question,
the coffee machine, work on the computer) to that helper, which answers at once.

**Auth.** Each request carries either `POCKET_TOKEN` or a JWT that lasts a day.
The JWT is signed with `JWT_SECRET`, which never leaves the laptop. Minting
one (`POST /pc/api/auth/token`) needs `POCKET_TOKEN`, and the request must come
straight from the home LAN or the VPN to it (`PC_MINT_SUBNETS`, by default
192.168.1/2/3.0/24). It must have no CloudFront or proxy headers and must not
come from the main router's address. So a leaked token is no use for minting without access to
the network too. The app works only with JWTs. It sends the token only to
the home network URL, to mint one, and mints a new one every 4 hours on home
Wi-Fi. Away from home it keeps using the last one, and once that expires the
app stops working until it's back on home Wi-Fi. The server still accepts the
token on every route (legacy, not deprecated yet; the watch uses it). See
`server/src/auth.js`.

**Connector.** `/pc/mcp` is an MCP server with the task list, so Claude in any chat
or voice call can list, read, add and change tasks. It can't delete a task, write
in its conversation or approve the assistant's actions. It has its own sign-in (OAuth,
approved by signing in with Google as `PC_OWNER_EMAIL`), and its tokens don't
work on `/pc/api`. To set it up:

1. Add `PC_PUBLIC_URL` as an Authorized JavaScript origin on a Google OAuth web
   client (Google Cloud console → Credentials).
2. Set `PC_PUBLIC_URL`, `PC_GOOGLE_CLIENT_ID` and `PC_OWNER_EMAIL` in `server/.env`
   and restart the server. The log says `mcp is on at …`.
3. In Claude: Settings → Connectors → add a custom connector with
   `<PC_PUBLIC_URL>/pc/mcp`, and sign in.

If Claude can't find the sign-in, have CloudFront send `/.well-known/*` to this
server too: discovery normally works under `/pc/*` alone, but a client that looks
only at the root needs it. `GET /pc/api/connections` lists what is connected, and
`DELETE /pc/api/connections/<id>` disconnects it at once. See `server/src/mcp.js`
and `server/src/mcp-auth.js`.

```
server/    Node/Express on :8788, all routes under /pc/api, Bearer POCKET_TOKEN or JWT
android/   Kotlin + Compose app, package dev.moonbone.pocketclaude
```

## Server

```sh
cd server
cp .env.example .env    # set POCKET_TOKEN and JWT_SECRET (openssl rand -hex 32), STT_TOKEN
npm install
npm start
```

`sandbox.js`, `claude.js` and `remote.js` are copied from `~/git/wa-bot/src/`
(see their header comments), not shared.

## Beta

A beta of the server and of both apps can run next to the stable ones, at the same
address: nothing new to forward.

- **Server.** The stable server passes `/pc/beta/api/*` to a beta server on
  `127.0.0.1:8798` (`src/proxy.js`). The beta is `src/beta.js`, run from its own
  worktree by `pocket-claude-beta.service`. It serves what is new (the agent)
  and passes every other route back to the stable server, so tasks, inbox and
  meetings exist once. It reads the stable server's `.env` (`PC_ENV_FILE`) and
  keeps its own `data/` and `logs/`.

  ```sh
  git worktree add ~/git/pocket-claude-beta agentic-assistant
  cd ~/git/pocket-claude-beta/server && npm ci
  ln -s ~/git/pocket-claude-beta/server/pocket-claude-beta.service ~/.config/systemd/user/
  systemctl --user daemon-reload && systemctl --user enable --now pocket-claude-beta.service
  ```

- **Apps.** `./gradlew :app:assembleBeta :wear:assembleBeta` builds
  "Pocket Claude β" (`dev.moonbone.pocketclaude.beta`), which installs next to
  the stable app and talks to `/pc/beta/api`. Paste `POCKET_TOKEN` in its
  Settings like in the stable app. Its hourly task review and inbox
  notifications start switched off, because the stable app already does them.

## Android

```sh
cd android
./gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug                  # phone paired over Wireless debugging
./gradlew assembleDebug -Ppocket.serverUrl=https://…   # or POCKET_SERVER_URL in android/.env (see .env.example)
```

On first launch, open **Settings** and paste `POCKET_TOKEN` from `server/.env`. Then
**Open assistant settings** → *Default digital assistant app* → Pocket Claude.

### Watch (Wear OS)

`android/wear` is a separate APK with the same package. Build both with
`./gradlew :app:assembleRelease :wear:assembleRelease` on the same machine: the
Data Layer only connects apps signed with the same key. The watch gets the
server URL and token from the phone (Settings → **Save & test** publishes them;
the watch's **Settings → Get from phone** asks for them). Install the watch APK
with adb over the watch's Wireless debugging.

Once the app is the default assistant, Android also makes its stub recognizer the
system's default speech recognizer. The app itself uses the on-device recognizer
(or Google's, picked explicitly), but other apps that rely on the default
recognizer will get an error.
