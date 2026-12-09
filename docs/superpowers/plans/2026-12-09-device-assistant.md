# 0.18 Device Assistant Update Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The assistant sheet reads the screen (circle or speak), can run live voice, and uses its own text model.

**Architecture:** Pure policy and geometry in `domain/assist/` with unit tests; Android glue in `assist/`; the sheet's
drawing layer in `ui/voice/`. The screenshot comes from `VoiceInteractionSession.onHandleScreenshot` and reaches
`AssistActivity` through an in-process holder keyed by the launch nonce. The assistant model is a session-scoped
`switchModel` when the sheet's chat has a live session.

**Tech Stack:** Kotlin, Jetpack Compose, coroutines, JUnit (existing test style, fakes, no Robolectric additions).

**Spec:** `docs/superpowers/specs/2026-12-09-device-assistant-design.md`

## Global Constraints

- Nothing is sent on the gesture alone. A capture is sent once per gesture, only on a finished circle or first speech.
- Untrusted launches (no nonce) never obtain or send a capture.
- "Read the screen" is off by default. Off: the sheet behaves exactly as 0.17.
- The assistant model applies only to chats the sheet opens. Session-scoped; never the profile default.
- A live conversation in the sheet ends when the sheet closes.
- Fixed strings: hint "Circle something, or just ask"; circle prompt "Look at this part of my screen."; chips
  "Sent to Hermes: the part you circled" / "Sent to Hermes: the whole screen"; blank capture "This screen can't be
  read"; live line "Live voice · billed by the minute".
- Never test against production Hermes; the test Hermes is `http://100.69.91.116:9119` (`.local/hermes-test-creds.env`).
- Build: `ANDROID_HOME=~/android-sdk ./gradlew --offline -q --rerun-tasks :app:testDebugUnitTest :app:lintDebug :app:assembleRelease`;
  one Gradle build at a time; check the exit code and lint summary before committing.
- Version 0.18.0, versionCode 41.

## Review Focus

1. No screenshot arrives (vendor build, Android setting off): the sheet opens as a plain voice sheet within the wait.
2. Blank (secure-window) capture: not sent, sheet says so, voice still works.
3. A loop too small or a stray tap: no frame, nothing sent.
4. Typed model refused by Hermes: the sheet says so and the turn still runs on the model the chat had.
5. Sheet closed while the image uploads or a live session connects: nothing is sent afterwards, the session ends.

Each has a test in the task named beside it: 1 → Task 4, 2 → Task 4, 3 → Task 5, 4 → Task 2, 5 → Tasks 6 and 8.

---

### Task 1: Settings values

**Files:** Modify `data/prefs/SettingsStore.kt`; Test `SettingsStoreTest` (existing style).

**Interfaces — Produces:**
- `data class AssistModel(val model: String, val provider: String?)` (`provider == null` = a typed name) in
  `domain/assist/AssistModel.kt`.
- `Settings.assistModel: AssistModel? = null` (null = "Same as new chats"), `Settings.readScreen: Boolean = false`.
  Keys `assist_model`, `assist_model_provider`, `read_screen`.

- [ ] Tests: defaults are `null` / `false`; a typed name round-trips with `provider == null`; a listed pick
  round-trips with its provider; clearing removes both keys.
- [ ] Implement, run `SettingsStoreTest`, commit.

### Task 2: Applying the assistant model

**Files:** Modify `data/gateway/GatewaySession.kt`, `data/gateway/CanonicalWire.kt`, `ui/chat/ChatViewModel.kt`,
`ui/chat/ChatBackend.kt`; Tests `CanonicalWireTest`, `GatewaySessionTest`, `ChatViewModelTest` (or the nearest
existing model-switch test file).

**Interfaces — Produces:**
- `GatewaySession.switchModel(sessionId, model, provider: String?, confirmExpensive)`: null provider sends
  `"<model> --session"` on 0.23.
- `CanonicalWire.modelPick` accepts a value without `--provider`; payload then carries `model` only. Before writing
  it, send that payload once to the test Hermes 1.0 from `scripts/` or the live test and record what it answers in
  `docs/protocol/README.md`; if the gateway requires a provider, resolve it from `modelOptions()` when the name is
  listed, else surface the server's error (Review Focus 4).
- `ChatViewModel.applyAssistModel(pick: AssistModel): Unit`: once per live session id; skips when the chat's model
  already equals the pick; on `confirm_required` re-sends with `confirmExpensive = true` (no dialog); on failure sets
  `ChatUiState.assistNote = "Couldn’t use <name>: <server message>"` and leaves the model alone. Never writes
  `Settings.model`/`modelProvider` (unlike `setModel`).

- [ ] Tests: bare name on both wires; confirm_required is confirmed once; refusal sets `assistNote` and the next
  `sendText` still submits; a second call for the same session sends nothing; `Settings.model` unchanged.
- [ ] Implement, run the three test classes, commit.

### Task 3: Settings UI

**Files:** Modify `ui/settings/SettingsViewModel.kt`, `ui/settings/SettingsScreen.kt`; Test `SettingsViewModelTest`.

**Interfaces — Produces:** `setAssistModel(pick: AssistModel?)`, `setReadScreen(on: Boolean)`; Voice page gains a
"Device assistant" group: the existing "Use as device assistant" row, **Assistant model** (value shown in mono;
opens a sheet with "Same as new chats", the `modelOptions()` list, and "Or type a model name" + Use), **Read the
screen** (switch; caption "On the assistant gesture, hold a picture of the screen. It is sent to Hermes when you
circle part of it or speak."). Picker hint: "Answers in the assistant sheet, where speed counts. Pick one that reads
images if you use Read the screen. A model Hermes flags as expensive is confirmed for you."

- [ ] Tests: typed name is trimmed, blank is rejected; picks persist; "Same as new chats" clears.
- [ ] Implement per the canvas boards "Settings → Voice: the new rows" and "Assistant model: list, or type any name";
  run tests; commit.

### Task 4: The capture, from the session to the sheet

**Files:** Create `domain/assist/ScreenShot.kt`, `assist/AssistCapture.kt`; Modify `assist/TsukaimaVoiceSession.kt`,
`assist/AssistActivity.kt`; Test `ScreenShotTest`, `AssistCaptureTest`.

**Interfaces — Produces:**
- `object ScreenShot { fun isBlank(sample: IntArray): Boolean }` — true when every sampled ARGB pixel is equal
  (sample an 8×8 grid).
- `object AssistCapture { fun offer(nonce: String, bitmap: Bitmap); fun take(nonce: String): Bitmap?; fun clear() }`
  — one slot; `take` empties it; a mismatched nonce returns null and clears.
- `TsukaimaVoiceSession`: when `Settings.readScreen`, `onShow` waits for `onHandleScreenshot` up to
  `CAPTURE_WAIT_MS = 700` before starting `AssistActivity`; otherwise starts at once as today. Either way it then
  finishes. A null or late screenshot starts the activity without a capture.
- `AssistActivity`: on a trusted launch takes the capture by its nonce into a `remember`ed state; `onNewIntent`
  with a fresh nonce replaces it; `finish()` clears it.

- [ ] Tests: blank and non-blank samples; take with the wrong nonce yields null and empties the slot; take twice
  yields null the second time (Review Focus 1, 2).
- [ ] Implement, run tests, commit.

### Task 5: Selection geometry

**Files:** Create `domain/assist/Selection.kt`; Test `SelectionTest`.

**Interfaces — Produces:**
- `data class Frame(val left: Float, val top: Float, val right: Float, val bottom: Float)`
- `object Selection { fun frame(points: List<Pair<Float, Float>>, width: Float, height: Float, pad: Float, min: Float): Frame?;
  fun moveCorner(frame: Frame, corner: Int, x: Float, y: Float, width: Float, height: Float, min: Float): Frame }`
  — `frame` is the points' bounding box grown by `pad`, clamped to the screen; null when either side is under `min`
  before padding. Corners 0..3 = TL, TR, BL, BR; `moveCorner` never yields a side under `min`.

- [ ] Tests: a loop gives its padded box; clamping at each edge; a tap or a tiny loop gives null (Review Focus 3);
  `moveCorner` clamps and keeps `min`.
- [ ] Implement, run, commit.

### Task 6: When the capture is sent

**Files:** Create `domain/assist/ScreenAsk.kt`; Test `ScreenAskTest`.

**Interfaces — Produces:**
```kotlin
sealed interface ScreenAskState { object None; object Held; data class Sent(val part: Boolean, val frame: Frame?); object Unreadable }
sealed interface ScreenAskEffect {
    data class SendPart(val frame: Frame, val interruptRunning: Boolean) : ScreenAskEffect   // fixed prompt, at once
    object AttachWhole : ScreenAskEffect                                                      // rides on the utterance
}
class ScreenAsk(captured: Boolean, blank: Boolean) {
    val state: StateFlow<ScreenAskState>
    fun circled(frame: Frame): ScreenAskEffect?        // Held → Sent(part); Sent(part) → corrected part, interruptRunning = true
    fun speechStarted(): ScreenAskEffect?              // Held → Sent(whole) + AttachWhole; else null
    fun closed()                                       // → None; later calls return null
}
```
- [ ] Tests: nothing before a commit; circle then speech sends once; speech then circle sends the whole once and
  ignores the circle; corrected frame interrupts; blank starts `Unreadable` and never emits; after `closed()` nothing
  is emitted (Review Focus 5).
- [ ] Implement, run, commit.

### Task 7: Sending the picture

**Files:** Modify `ui/chat/ChatViewModel.kt`, `ui/chat/ChatAttachments.kt` (only if a helper is needed),
`ui/chat/ChatVoice.kt`, `domain/voice/VoiceController.kt`, `domain/livevoice/LiveVoiceController.kt`; Tests in the
existing `ChatViewModel*Test`, `VoiceControllerTest`, `LiveVoiceControllerTest`.

**Interfaces — Produces:**
- `ChatViewModel.sendScreenPart(image: PickedFile, interruptRunning: Boolean)`: uploads the image through the
  existing attachment path, then starts a voice turn with text `SCREEN_PART_PROMPT = "Look at this part of my
  screen."`; with `interruptRunning` it stops a live turn first (the existing interrupt), then sends. In live voice
  it instead stores the image as pending and calls `voice.nudgeLive(NUDGE)`.
- `ChatViewModel.offerScreen(image: PickedFile)`: stores the pending image; the next `sendText(voice = true)` or
  `sendLive` takes it as its attachment. Cleared by `closeVoice()` and when used.
- `LiveVoiceController.nudge(text: String)`: sends `{"type":"session.instructions.append","event_id":…,"content":text}`;
  `NUDGE = "The user just circled part of their screen. Ask Hermes to look at it now."`
- A turn whose image upload has not finished when the sheet closes is not sent.

- [ ] Tests: part turn carries one image and the fixed text, marked as a voice turn; `offerScreen` then `sendText`
  attaches once, the following `sendText` has none; live: `sendScreenPart` sends the nudge and no turn, and the next
  `sendLive` carries the image; `closeVoice()` drops a pending image (Review Focus 5).
- [ ] Implement, run, commit.

### Task 8: The sheet

**Files:** Create `ui/voice/ScreenLayer.kt`; Modify `ui/voice/AssistOverlay.kt`, `assist/AssistActivity.kt`,
`ui/chat/ChatViewModel.kt` (`openVoice`); Tests: `AssistSheetPolicyTest` for the pure parts below.

**Interfaces — Consumes:** Tasks 2, 4, 5, 6, 7.

**Produces:**
- `ScreenLayer(bitmap, state: ScreenAskState, onLoop: (List<Pair<Float,Float>>) -> Unit, onCorner: (Int, Float, Float) -> Unit)`:
  the still picture full-screen under the sheet; a freehand stroke while drawing; on lift the stroke becomes the
  rounded frame (style C) with four corner handles and the dim outside it; hint pill while `Held`.
- `AssistOverlay` gains `screen: ScreenAskState`, `thumbnail: ImageBitmap?`, `note: String?`: the sent chip, the
  "This screen can't be read" line, `assistNote` from Task 2. In live voice it shows "Listening · m:ss", "Live voice ·
  billed by the minute" and an End button (`onEnd`).
- `ChatViewModel.openVoice`: `VoiceMode.Assist` no longer forces the phone engine; it follows `liveVoiceEnabled` and
  the probe like `InApp`. `AssistActivity.onStop` (not changing configurations) calls `closeVoice()` and
  `ScreenAsk.closed()` before `finish()`.
- `AssistActivity` crops the bitmap to a `Frame` (or takes it whole), encodes JPEG quality 85 with the long side
  capped at 1600 px as a `PickedFile`, and calls Task 7's methods on Task 6's effects. `speechStarted()` is called
  the first time `VoiceState.heard` is non-blank after the sheet opened. `applyAssistModel` is called when
  `Settings.assistModel != null` and the chat's live session id appears.
- `object AssistSheetPolicy { fun scale(w: Int, h: Int, cap: Int = 1600): Pair<Int, Int> }` and
  `fun liveInSheet(liveVoiceSetting: Boolean, status: VoiceLiveStatusDto?): Boolean`.

- [ ] Tests: `scale` keeps the aspect and never upscales; `liveInSheet` truth table.
- [ ] Implement per the canvas boards; previews for Held, framed, sent, unreadable, live. Run tests, commit.

### Task 9: Release work

**Files:** `app/build.gradle.kts` (0.18.0 / 41), `CHANGELOG.md`, `README.md`, `docs/voice.md`,
`docs/protocol/README.md`, `docs/superpowers/2026-10-20-build-rulings.md`, `site/index.html` (Voice fact "Device
assistant", FAQ "Does anything go to Nous or to the author?"), `scripts/site/check-page.mjs` if required text moves.

- [ ] Write the docs in the project's voice; the changelog states what was never run on a phone.
- [ ] Full build (command above): exit 0, lint 0 errors. Site `check.sh` and `audit.sh` pass.
- [ ] Commit. Do not push or tag: the APK goes to the user for a phone test first.
