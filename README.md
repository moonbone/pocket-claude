# pocket-claude

A replacement for Google Assistant. Long-press power, speak, and Claude on the
laptop carries out the request (calendar, web search, or a handoff to a
Claude Code remote session). The app also records meetings: they're
transcribed by the local `transcriber` service and summarized into action
items, each run only when you tap "Do it".

```
server/    Node/Express on :8788, all routes under /pc/api, Bearer POCKET_TOKEN
android/   Kotlin + Compose app, package dev.moonbone.pocketclaude
```

## Server

```sh
cd server
cp .env.example .env    # set POCKET_TOKEN (openssl rand -hex 32), TRANSCRIBER_PASSWORD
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

Once the app is the default assistant, Android also makes its stub recognizer the
system's default speech recognizer. The app itself uses the on-device recognizer
(or Google's, picked explicitly), but other apps that rely on the default
recognizer will get an error.
