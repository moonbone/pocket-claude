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
items with no tools at all. You untick anything it got wrong, and only after
you approve does a locked-down `claude -p --chrome` on the laptop add the items
to the Keep note (default `סופר`, set with `PC_KEEP_NOTES`). That run has only
the Chrome tools, and `server/keep-guard.js` denies any page but
keep.google.com. Chrome must be open with the Claude extension connected. See
`server/src/keep.js`.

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

## Android

```sh
cd android
./gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug                  # phone paired over Wireless debugging
./gradlew assembleDebug -Ppocket.serverUrl=https://…   # different default server URL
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
