<p align="center">
  <img src="docs/mark.svg" alt="" width="84">
</p>

<h1 align="center">Tsukaima <sub>使い魔</sub></h1>

<p align="center">
  A familiar for your <a href="https://github.com/NousResearch/hermes-agent">Hermes Agent</a>.
</p>

<p align="center">
  <a href="https://tsukaima.app">Website</a> ·
  <a href="https://github.com/TsukaimaApp/app/releases/latest">Download APK</a> ·
  <a href="CHANGELOG.md">Changelog</a> ·
  <a href="docs/protocol/README.md">Protocol notes</a>
</p>

<p align="center">
  <a href="https://github.com/TsukaimaApp/app/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/TsukaimaApp/app?color=6A5EBF"></a>
  <a href="LICENSE"><img alt="Licence: Apache-2.0" src="https://img.shields.io/badge/licence-Apache--2.0-6A5EBF"></a>
  <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B-6A5EBF">
</p>

Tsukaima is an Android app for Hermes Agent, the open-source agent from Nous Research. It connects straight to the
Hermes you run, shows each tool call as it happens, and puts Approve and Deny under your thumb. There is no Tsukaima
server, no account and no telemetry.

<p align="center">
  <img src="docs/img/chat.png" alt="The chat screen during a turn: a thought, a tool call, a reply with a code block and the task list" width="300">
</p>

<p align="center"><sub>The pictures on this page are drawn from the app's design, as on <a href="https://tsukaima.app">tsukaima.app</a>. They are not screenshots.</sub></p>

## Install

1. Get the signed APK from the [latest release](https://github.com/TsukaimaApp/app/releases/latest), or add
   `https://github.com/TsukaimaApp/app` to [Obtainium](https://github.com/ImranR98/Obtainium) to receive updates.
   The app does not update itself.
2. Enter your Hermes dashboard URL, for example `http://100.x.y.z:9119` or the `https://…ts.net` address Tailscale
   Serve gives it.
3. Sign in with the dashboard's username and password.

| | |
|---|---|
| Phone | Android 10 or newer, 64-bit ARM (arm64-v8a): phones, foldables and tablets. The APK is about 19 MB. |
| Server | Hermes Agent 0.23 or 1.0, reachable from the phone over a LAN, a tailnet or your own TLS proxy. |
| Phone access | The Hermes Mobile plugin (`hermes plugins install hermes-mobile-app-connector`), on Hermes 0.23.6 or later. |

The app stores the sign-in encrypted on the phone and signs in again when the session expires. Settings → Sign out
forgets the password and token, disconnects, clears notifications and returns to the first screen.

<details>
<summary>Plain http and https</summary>

Plain `http://` works for hosts that are local or private: loopback, RFC 1918, Tailscale (100.64/10), `*.ts.net`
and single-label names (`http://hermes:9119`); the tailnet is WireGuard-encrypted. Any other host must use
`https://`: the app refuses plain http to it before anything is sent (no bearer token, no password), with "Plain
http is only allowed for LAN, tailnet and single-label hosts — use https", shown inline on Test connection and
Sign in.

The rule is enforced in code (`CleartextGuard` on every HTTP request and redirect hop, and before the WebSocket
connects) because Android's network security config can allowlist domains but not address ranges. That config
(`res/xml/network_security_config.xml`) keeps cleartext permitted and trusts only the system CAs, so a
user-installed CA cannot intercept https. A reverse proxy with a private CA needs a publicly trusted certificate,
such as the one Tailscale Serve provides.

</details>

## What it does

### It asks before it acts

<img src="docs/img/approval.png" alt="An approval card: Hermes wants to run a tool, with the command, Deny and Approve" width="420" align="right">

- **Tool approvals** in the chat: Deny or Approve, plus "Approve for…" this session or always when the server
  allows it. The same buttons are on the notification.
- **Clarify questions** answered in the chat: choices, multi-select or free text.
- **Connection requests**: Connect (browser sign-in or settings fields), Skip, Skip all, Continue.
- **Masked prompts**: a `sudo` password, a skill's secret or a password-manager unlock, typed into a hidden field
  and never stored or logged. Password-manager one-time codes and save-login offers are answered in the chat too.

<br clear="right">

### While a turn runs

<img src="docs/img/steer.png" alt="The composer's menu during a turn: Steer now, Queue, Send as side question, Send as background task" width="420" align="right">

- **Streaming** over the Hermes JSON-RPC WebSocket: replies, reasoning, tool calls and mid-turn commentary.
- **Stop** from the composer or the chat's overflow menu.
- **Queue** a message for after the turn. On Hermes 1.0, Stop ends the turn and the queue runs next; on 0.23 the
  server drops the queue with the Stop and the messages show "Not sent" with Retry.
- **Steer** a running turn with a message, without stopping it.
- **Side questions** and **background tasks** from the composer's overflow menu; answers arrive as cards in the
  chat.
- **Subagents**: watch one's live transcript, stop it or message it, without stopping the turn.
- **Background commands**: "2 running" in the status line lists what the agent left running, with live output and
  Stop per command.
- Open a chat that is mid-turn and the reply streamed so far is there (on Hermes 1.0, from its next part on).
  Events missed during a drop are replayed after the reconnect.

<br clear="right">

### A transcript made for reading

- Reasoning as a margin note ("Thought for 12s", two lines until tapped).
- Earlier turns' tool calls folded to one line ("6 steps · 1 failed").
- How long each tool ran, running tools included, and time marks between messages.
- Markdown with tables, task-list checkboxes and math (LaTeX; never spoken).
- The agent's todo list as a "Tasks" checklist card that updates in place.
- A context meter in the status line ("42% ctx · 12.3k tok") and Compact context.
- A **Latest** button when you have scrolled up.
- Stopped tools show **Interrupted**, flagged tool output carries a risk note, and a reply written by a fallback
  model is labelled with that model.
- The image `vision_analyze` looked at shows on its tool row.

### Sending and receiving

- **Attachments**: files and images with a message, up to 12 MB each. On Hermes 0.23 a PDF goes as page images
  (first 25 pages); on 1.0 it is attached as a file for the agent to read with its tools.
- From the composer's +: a file, a photo taken now, a recorded audio clip, or your location as text.
- **Send to Tsukaima** from any app's share sheet: a link, text, screenshots, photos or a PDF land in the composer
  of your last chat or a new one. Nothing is sent until you tap Send.
- **Images in replies** show inline when they come from your Hermes. Images from any other host load only when
  tapped, and the card names the host.
- **File deliveries**: the agent's `MEDIA:` lines become file cards with image previews. Tap to save to Downloads
  and open. Delivered audio and video play in place.
- **Edit** a sent message or **Regenerate** a reply (long-press): Hermes rewinds the chat to that point and runs
  the turn again. **Branch** a chat at any message and keep both lines.
- **Retry** a failed send from its bubble. Long-press a message to copy its text or reasoning.
- **Slash commands** and skills from the composer (`/goal`, `/undo`, a skill by name).
- **Search inside a chat**, and **export** it as Markdown.
- **Live model switch** for the open chat (session-scoped; mid-turn picks apply at the next turn) and **reasoning effort**.

### Phone access

<img src="docs/img/phone-access.png" alt="A phone access card: Hermes wants your health data, with the categories, the period, Allow for, Deny and Allow" width="420" align="right">

With the Hermes Mobile plugin on your server, the agent can ask this phone for things through its `mobile_*` tools.
Settings → Phone access has one switch for each kind, all off by default.

- **Health** (Health Connect): read steps, distance, active energy, exercise minutes, heart rate, resting heart
  rate, sleep, weight, body fat and water; log weight, body fat and water.
- **Calendar**: read events (up to 31 days, 50 events) and add one to a writable calendar.
- **Location**: where the phone is now, from Android's own location service.
- **Alarms and timers**: set, list and cancel. They are Tsukaima's own and ring as a notification with the alarm
  sound, because Android gives no app a way into the Clock app's alarms.
- **Contacts**: look up a person by name, number or email, up to 10 matches.

Every request shows a card first: Deny, Allow, or "Allow for…" this session or always for that kind of request.
Reading and writing are asked separately, and Settings lists what is always allowed, each with "Ask again".
Requests are answered while the app is open and connected.

<br clear="right">

### Without a connection

- Chats open from a copy kept on the phone, and the chat says how old the copy is.
- Drafts are kept per chat.
- A message written offline is sent when Hermes is back, within a wait you set (10 minutes by default). After that
  it comes back as a draft.

### Voice

Tap the composer's mic to open voice mode. It sends what it hears and reads the reply aloud sentence by sentence
while it streams. Approvals, questions and password prompts still need a tap.

| Mode | Where the speech work happens |
|---|---|
| On this phone | Android's recogniser (on-device first) and the system text-to-speech engine. |
| On Hermes | Each utterance is uploaded as Opus and transcribed by your Hermes; replies come back in its voices. |
| Live voice | With GPT-Live on your Hermes, a running conversation while the agent works. Billed per minute on the server's OpenAI account, so the time is always on screen. |
| Device assistant | Make Tsukaima the assistant and a long press on home asks from anywhere, in phone voice or live voice. With Read the screen on, circle part of the screen or just ask about it. The sheet can use its own, faster model. |

There is no hotword and nothing on the lock screen. The picture of the screen is sent only after you circle or
speak, and only to your Hermes. The details, including what reaches OpenAI in live voice, are in
[`docs/voice.md`](docs/voice.md).

### Outside the chat

<img src="docs/img/foldable.png" alt="An unfolded phone held on its side: the chat list on the left, the open chat on the right" width="400" align="right">

- **Sessions drawer**: server-side search, rename, archive, delete, pin, live refresh, older chats on demand, the
  origin of chats from other platforms, and working-directory and model pickers. Archived chats are read-only, with Unarchive.
- **Notifications** through a foreground service: approvals with their buttons, questions and password prompts,
  finished replies, gateway-down and cron-failed alerts. Each kind can be switched off.
- **Home-screen widget** (what Hermes is doing, Ask, Talk) and launcher shortcuts.
- **App lock**: fingerprint, face or screen lock.
- **Cron jobs**: create, edit, pause or resume, run now.
- **Status home**: gateway state and platforms, with start, stop and restart.
- **Settings**: profile, model, skills and toolsets (both toggleable), pairing (revoke with
  confirmation), diagnostics (logs, usage), theme.
- **Wide screens**: tablets and unfolded phones get a two-pane layout.
- **Themes**: light, dark, and Material You as an option.
- **Report a problem** (Settings → Support): share a text report or save it to Downloads. It holds versions, the
  device, the server host, the last crash and the app's own log, and never your username, password or token.

<br clear="right">

## Permissions

| Permission | Used for |
|---|---|
| `INTERNET` | Talking to your Hermes server. |
| `POST_NOTIFICATIONS` (Android 13+) | Approval requests and gateway alerts. |
| `RECORD_AUDIO` | Voice mode and the assistant sheet. Asked on the first mic tap. |
| `MODIFY_AUDIO_SETTINGS` | Live voice switches the phone to call audio (communication mode, headset or loudspeaker) for the session and restores it afterwards. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` (Android 14 and later), `FOREGROUND_SERVICE_DATA_SYNC` (before) | Keeps the event connection alive in the background so notifications can arrive, shown as a persistent low-priority notification. From Android 15 the system stops a `dataSync` service after six hours a day, so the service runs as `specialUse` where that type exists. |
| `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | Keep the mic and the audio of a live voice session going with the screen off. The service runs only while a session is open, with its own notification. |
| `READ_CALENDAR`, `WRITE_CALENDAR`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `READ_CONTACTS` | Phone access → Calendar, Location, Contacts. Each is asked when its switch is turned on, and each request from Hermes is confirmed in the chat. |
| `USE_EXACT_ALARM` (`SCHEDULE_EXACT_ALARM` on Android 12), `RECEIVE_BOOT_COMPLETED` | Phone access → Alarms and timers ring at their exact time and are scheduled again after a restart. |
| `android.permission.health.*` | Phone access → Health: reading the ten categories listed above, and writing weight, body fat and water. Asked in Health Connect when the switch is turned on; nothing is read until then, and each request from Hermes is confirmed in the chat. |
| `ACCESS_NETWORK_STATE` | Merged in by the WebRTC library (live voice). The app itself does not use it. |

## Build

Requires JDK 21 and the Android SDK (`ANDROID_HOME`).

```bash
export ANDROID_HOME=$HOME/android-sdk JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
./gradlew :app:testDebugUnitTest :app:lintDebug   # tests + lint
./gradlew :app:assembleDebug                      # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease                    # app/build/outputs/apk/release/app-release.apk
```

The release build is minified (R8). Without a release key it is signed with the debug keystore;
[`docs/building.md`](docs/building.md) covers signing and the server-side smoke test.

The APK ships arm64-v8a only: the live voice engine's native WebRTC library would add 7–25 MB per extra ABI, and
every Android 10+ phone is 64-bit ARM.

## Docs

- [`CHANGELOG.md`](CHANGELOG.md): changes per release. The current version is **0.18.0** (versionCode 41).
- [`docs/protocol/README.md`](docs/protocol/README.md): auth, WebSocket RPC and REST endpoints.
- [`docs/voice.md`](docs/voice.md): voice mode, live voice and the assistant slot in detail.
- [`docs/building.md`](docs/building.md): release signing and the smoke test.
- [`docs/state-machines.md`](docs/state-machines.md): how explicit state machines are written, and their catalogue.
- [`design/`](design/): the design handoff, starting at `design/HANDOFF.md`.
- [`site/`](site/): the source of [tsukaima.app](https://tsukaima.app).

## License

Apache License 2.0, see [`LICENSE`](LICENSE). Copyright 2026 Mariusz Suchodolski.

Tsukaima is an independent client for Hermes Agent and is not affiliated with Nous Research.
