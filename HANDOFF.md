# Handoff: state as of 2026-10-13 20:35

## Update 2026-10-14 02:00
- **Own speech-to-text:** `stt/` (`pocket-stt.service`, 127.0.0.1:8789, bearer `STT_TOKEN`). It keeps nothing, and voice requests go first. Pocket-claude's jobs on `~/git/transcriber` were deleted, and pocket-claude must not use that service again.
- **Screen chip (`d052e4e`):** server-side tested with a real screenshot and an injection. Not yet tried on the phone.
- **Wear OS app (`:wear`, merged as 7ab9f49):** builds, never run on a watch. The token reaches the watch through the Wearable Data Layer, published by the phone when Settings → Save & test is tapped. Install over the watch's Wireless debugging; see README → Watch.

## Update 20:35
- **Hebrew voice works end to end** over the server path. The phone's on-device recognizer
  supports 36 languages and Hebrew isn't one, so the server/transcriber path is the only
  option. Fixes: the noise floor is now the quietest of the first 300 ms, and every
  recording logs `recorded … noise= peak=` under `PocketSpeech`.
- **Replies are text only.** `Prefs.speakReplies` defaults to false. There's no Settings
  switch for it yet.
- **CloudFront is live.** Distribution E1L5LFFA0OHKNK has origin `pocket-claude-origin`
  (moonbone.farted.net:8788, http-only) and behavior `/pc/*` (https-only, CachingDisabled,
  AllViewer). The owner applied it; auto mode blocks me from running
  `update-distribution`. The original config is saved in `~/cf-pc/cfg.json`. The router
  forwards 8788 to 192.168.1.x:8788.
  - Verified: no token gets 401, a token gets 200, http gets 403, and a Hebrew calendar
    command through CloudFront works.
  - The away URL for the app is `https://xxxxxxxx.cloudfront.net`.
- Still open:
  - (done) systemd user unit `pocket-claude.service`, symlinked from `server/`, enabled, linger on. Logs: `journalctl --user -u pocket-claude`
  - (done) DHCP reservation for 192.168.1.x
  - (done) mic indicator fixed: ASI had kept a recognition session open for our app; restarting the phone cleared it (see memory pocket-claude-phone)
  - restricting the origin to CloudFront (a secret header or CloudFront IP ranges)
  - the meetings end-to-end test
  - (done) first commit


Plan: `~/.claude/plans/i-want-to-write-fluttering-quill.md` (build order steps 1–5).
Nothing is committed yet (`git init` was run, there's no first commit). The owner hasn't
answered whether to commit.

## Done and verified
- **Server `/commands` path.** Tested with curl on localhost: the calendar works ("מה יש לי
  ביומן מחר?" found a real event), and a wrong token gets 401. The calendar needed the
  full OAuth login inside the sandbox (`sandbox.js`, `!configCopy` branch). A setup-token
  doesn't load the claude.ai connectors.
- **Android app builds.** `./gradlew assembleRelease` gives a 2.6 MB APK (R8 minified,
  debug-signed). The debug APK is 55 MB because of material-icons-extended, which is too
  big to send to the phone.
- **Phone: Pixel 8 Pro, Android 17.**
  - Paired over Wireless debugging. Use the SDK adb at `~/Android/Sdk/platform-tools/adb`
    (the pacman adb has no mDNS). Connect with `adb mdns services`, then
    `adb connect <ip:port>`. Last seen at 192.168.1.y.
  - The first APK (without the Whisper path) was installed by sending it to the owner.
  - The assistant role was set over adb:
    `adb shell cmd role add-role-holder android.app.role.ASSISTANT dev.moonbone.pocketclaude 0`.
    Selecting it in Settings hadn't worked for the owner.
  - `voice_recognition_service` stayed on Google, so other apps aren't affected.
  - `adb shell input keyevent KEYCODE_ASSIST` opens the overlay fine (the Compose
    overlay renders).

## The current problem: Hebrew speech-to-text
- The phone's on-device recognizer (SODA) has no Hebrew pack. The app showed "Speech
  recognition failed (11)".
- `googlequicksearchbox` no longer exports a RecognitionService. The ones left
  (`com.google.android.as`, `com.google.android.tts`) are offline SODA too, and so is the
  RECOGNIZE_SPEECH activity.
- **Fix written, built, NOT installed or tested:**
  - **App (`Speech.kt`):** on Android 13+, calls `checkRecognitionSupport` on the
    on-device recognizer (it logs tag `PocketSpeech` with the installed, pending and
    supported languages).
    - If the language is installed: on-device recognition.
    - Otherwise: `triggerModelDownload` when the language is supported, and records the
      request with `AudioRecord` (16 kHz WAV, simple voice-activity end-pointing) and
      sends it to the server.
  - **Server:** new `POST /pc/api/voice?lang=` takes a raw WAV, runs
    `transcribeShort()` (meetings.js) through the transcriber with no speaker detection,
    then handles it like a typed command. The phone polls `/commands/:id`, and the `text`
    field fills in once it's transcribed.
- **Known bottleneck:** the transcriber (`~/git/transcriber`) runs Whisper on the CPU
  with ONE worker shared by transcription and speaker detection (first in, first out). A
  voice command waits behind any meeting being processed. When I tested, a 2-hour
  `REC0001.WAV` speaker-detection job was blocking the queue. I deleted my queued test
  job. Options to discuss with the owner:
  - a priority lane or a second worker in the transcriber (another project, needs a
    service restart)
  - a Hebrew on-device pack, if `checkRecognitionSupport` shows one is supported
  - Gboard's voice typing in the "Or type…" field works today as a manual fallback

## Next steps
1. Start the server: `cd server && npm start`. Run it outside wa-bot-launched sessions
   if possible (see memory: those die with wa-bot).
2. Reconnect adb, install `android/app/build/outputs/apk/release/app-release.apk`
   (`adb install -r`), open the overlay, and read `adb logcat -s PocketSpeech` for what
   the phone supports in Hebrew.
3. Decide the speech-to-text approach above, then test Hebrew end to end. Also test
   English on-device.
4. Meetings (step 4) have no end-to-end test yet: record about 2 minutes, then check the
   transcript, summary and action items, that "Do it" works, and that an injection in
   the transcript has no effect.
5. Step 5: the systemd user unit, the CloudFront `/pc/*` behavior plus an origin on 8788,
   and the router port forward. The owner has to do `aws login` and the router part.

## Open decisions for the owner
- **First commit of the repo.** `.env`, `data/`, `logs/`, `node_modules/` and the Gradle
  build outputs are gitignored.
- **Login refresh risk.** Calendar runs mount `~/.claude/.credentials.json` read-only. If
  the token expires during a run, the sandboxed claude burns the refresh token and every
  claude on the machine is logged out. A per-run writable copy that's saved back was
  proposed, but auto mode blocked it as weakening security, so it needs the owner's
  explicit go-ahead.
- **Token entry.** Building `POCKET_TOKEN` into the APK was blocked as a credential
  leak. The owner pastes it into the app's Settings instead.
