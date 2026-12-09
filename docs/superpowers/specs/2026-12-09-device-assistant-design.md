# 0.18: the device assistant update — design

Date: 2026-12-09. Baseline: Tsukaima 0.17.0 (`7d16d20`), Hermes 0.23 and 1.0. Mockups:
<https://claude.ai/artifact/A9HN4tMtGCp3omrvUfcCCU> (boards named below).

Decisions the user made are stated plainly. Everything else is the controller's call and is marked **(call)**.

## 1. Intent

The user's request: *"0.18: the device assistant update. Google Assistant style circle to search. GPT-Live models in
device assistant. Custom model picker for GPT-Live backend, with override (so I can type fast:syn:small:vision)."*

The assistant sheet (long-press home, `AssistActivity`) becomes the fast way to ask Hermes about what is on screen,
by voice. Three parts:

1. **Read the screen.** The gesture holds a picture of the screen; the user circles part of it or just speaks, and
   the picture goes to Hermes with the question.
2. **Live voice in the sheet.** The sheet can run a GPT-Live conversation; today it always uses phone voice.
3. **Assistant model.** A model setting that applies only to the assistant sheet's chats, because, in the user's
   words, *"voice mode needs fast responses, text mode doesnt"*. It replaces only the text model (the Hermes model
   that does the work). The GPT-Live voice model stays the server's (`voice.gpt_live.model`).

## 2. Goals, non-goals, anti-goals

Goals
- One gesture, then circle or speak: one turn carrying the right image.
- A spoken exchange in the sheet answers faster than the user's chat model would.
- A typed model name (`fast:syn:small:vision`) works even though no list offers it.

Non-goals
- The assistant model does not apply to voice mode inside an ordinary chat (user: "only in the assistant sheet").
- No change to which GPT-Live voice model the server runs.
- No hotword, nothing on the lock screen (unchanged).
- No reading of the screen's text or view structure (assist structure); the picture only **(call)**.

Anti-goals
- The screen leaving the phone without the user doing something. Nothing is sent on the gesture alone.
- A live session, billed by the minute, running where the user cannot see it.
- A launch by another app (`ACTION_ASSIST` without the session nonce) obtaining or sending a screenshot.

## 3. Behaviour

### 3.1 Read the screen (boards "1 · Long-press", "2 · You circle", "3 · Hermes answers", "No circle", "C")

- Opt-in: Settings → Voice → **Read the screen**, off by default **(call)**. Off: the sheet behaves as in 0.17.
- On a trusted assistant gesture with the switch on, the screen is held as a still picture under the sheet, with the
  hint "Circle something, or just ask". Nothing is sent yet (user chose "send when you commit").
- The capture is sent when the user does one of:
  - **finishes a circle**: the circled part is sent;
  - **starts speaking** without a circle: the whole screenshot is sent with the utterance.
- Tapping the sheet's indicator sends nothing and keeps its 0.17 meaning (listen again, cut in) **(call)**.
- A capture is sent once. Later utterances rely on it being in the chat and do not carry it again **(call)**.
- Selection is style **C** (user's pick): a loose freehand loop becomes a tidy rounded frame around what was
  circled, sent when the finger lifts. The frame's corners stay draggable; moving one sends the corrected part again
  as a new message.
- A circle answers at once (user's decision, option 1 of three): the circled part goes as an image turn with a fixed
  line **(call: "Look at this part of my screen.")**, and the reply is shown and spoken unasked, as circle to search
  does elsewhere. If the user starts talking while it answers, that is a spoken interruption as today: the reply
  stops and the question becomes the next turn, with the picture already in the chat.
- A corrected frame (a dragged corner) interrupts a reply still running and sends the corrected part the same way
  **(call)**.
- The sheet shows what was sent: a thumbnail chip with "Sent to Hermes: the part you circled" or "…the whole
  screen".
- One capture per gesture. A second gesture while the sheet is open takes a fresh one **(call)**.
- The image goes to the assistant's text model (§3.3), as an ordinary image attachment on the assistant's chat.
- A blank capture (the app under the sheet marks its window secure) is not sent; the sheet says "This screen can't
  be read" and works as a plain voice sheet **(call)**.
- Untrusted launches never capture. The app lock rule is unchanged: a locked app opens the app instead of the sheet.

### 3.2 Live voice in the sheet (board "Live voice in the sheet")

- Follows the existing Settings → Voice → "Live voice (GPT-Live)" switch; no separate switch **(call, shown to the
  user, not contradicted)**. Switch on and the server reports GPT-Live available: the trusted gesture opens a live
  conversation. Otherwise phone voice, as today. If a live session cannot start, the sheet falls back to phone voice
  with the existing "Live voice couldn't start — using phone voice" line.
- The live conversation **ends when the sheet closes** (user's decision): back, scrim tap, swipe down, app switch,
  screen lock. It does not continue behind the notification. "Continue in Tsukaima" opens the app on the same chat;
  the live session is not carried over **(call: the user restarts voice there if wanted)**.
- The sheet shows the running time ("Listening · 0:24"), "Live voice · billed by the minute", and an End button.
- With a capture **(call, from the builder check)**: `LiveVoiceController` submits a Hermes turn only when the
  voice model delegates, speaks only the active delegation's reply, and a new delegation interrupts a running turn.
  So the app sends no image turn of its own in live voice. The pending picture is attached to the next delegation's
  prompt: one turn, spoken by the voice as any handed-over request is. For a circle, the app adds a line to the live
  conversation telling the voice that the user circled part of their screen and that it should ask Hermes to look
  now, so the delegation happens at once. Without a circle, the whole screenshot rides on the first delegation after
  the user speaks. If the voice answers without delegating, the picture stays pending for the next delegation.
- Approvals, questions and password prompts: unchanged (the app opens).

### 3.3 Assistant model (boards "Settings → Voice: the new rows", "Assistant model: list, or type any name")

- Settings → Voice → Device assistant → **Assistant model**. Choices: "Same as new chats" (default), the models
  Hermes offers (the same source as the chat's picker), or a typed name.
- The typed name is sent to Hermes as typed. If Hermes refuses it, the sheet says so and the chat keeps the model it
  had **(call)**.
- If Hermes asks for the expensive-model confirmation (`confirm_required`), the sheet confirms it without a dialog,
  because the user chose that model in Settings; the picker's text says so **(call)**.
- Applies to every chat the assistant sheet creates or resumes, when the sheet opens it, as a session-scoped switch
  (the profile default and other chats are untouched). It applies in phone voice and live voice alike.
- An assistant chat later continued in the app keeps that model until the user changes it there **(call)**.
- The picker's hint tells the user to pick a model that reads images when Read the screen is on. The app does not
  check this **(call: Hermes reports what it reports)**.

## 4. Constraints found in the code

- `TsukaimaVoiceSession` finishes at once and its doc says the screen's assist data "is neither requested nor
  read". `voice_interaction_service.xml` already has `supportsAssist="true"`.
- `AssistActivity` is `noHistory`/`singleTask`, finishes in `onStop`, and trusts a launch only by its nonce
  (`AssistLaunch`, `AssistNonce`).
- `ChatViewModel.openVoice` forces phone voice for `VoiceMode.Assist` (line ~1006).
- Live voice today runs through `LiveVoiceController` and `LiveVoiceService` (foreground service types microphone
  and mediaPlayback) and outlives the screen.
- A model switch is `GatewaySession.switchModel(sessionId, model, provider)`: `config.set` with
  `"<model> --provider <slug> --session"` on Hermes 0.23, `session.mutate` `model` `{model, provider}` on the
  Hermes 1.0 wire (`CanonicalWire.model`).
- Images are sent as attachments (`ChatAttachments`); on the 1.0 wire they are listed explicitly after
  `runtime.describe`.
- The server's voice-live session request has no model field (`speech/voice/live.py`).

## 5. Approaches

**Getting the screenshot**
1. *The assistant's own screenshot* (`VoiceInteractionSession.onHandleScreenshot`): Android hands the default
   assistant a bitmap on the gesture. No permission, no dialog per use; the user can also turn it off in Android's
   assistant settings. Secure windows come back blank. **Chosen.**
2. *MediaProjection*: a system consent dialog on every use, and a foreground service. Defeats a one-gesture flow.
3. *Accessibility service* (`takeScreenshot`): a far heavier permission than the feature warrants.

**Applying the assistant model**
1. *Session-scoped switch when the sheet opens its chat*, with the existing `switchModel`. No server change, no
   effect on other chats. **Chosen.**
2. *A parameter on each prompt*: Hermes has none for the model.
3. *Changing the profile's default model around the turn*: affects every other chat and client.

**Where the selection is drawn**
1. *In `AssistActivity`*, over the still picture, with the sheet at the bottom: one window, existing trust and
   lifecycle rules. **Chosen (call).**
2. *In the session's own window* (`onCreateContentView`): a second UI surface with its own lifecycle.

## 6. Left to the builder

- How the bitmap travels from the session to `AssistActivity` (in-process holder keyed by the nonce is the obvious
  way; never through the intent), and that it is dropped when the sheet finishes.
- Turning a loop into a frame (bounding box with padding, clamped to the screen), minimum loop size, the image's
  encoding and size cap (the existing attachment limits apply: 12 MB; downscale as the camera path does).
- Whether the session must stay alive until the screenshot arrives, and the order of `onHandleScreenshot` and
  `onShow` across Android 10 to 17. If no screenshot arrives within a short wait, the sheet opens without one.
- A typed model name has no provider. On 0.23 send `"<name> --session"` (no `--provider`); on the 1.0 wire find what
  `session.mutate` accepts for a bare name, against the test Hermes (`http://100.69.91.116:9119`, never production).
  The typed name is stored as text; listed picks store model and provider.
- Ending live voice with the sheet: `AssistActivity.onStop` must end the session and its service.
- Settings storage for the two new values, the picker UI, strings in the app's voice, tests in the existing style
  (pure policy classes with unit tests, as `AssistSessionPolicy` and `AssistLaunch`).
- Docs: CHANGELOG 0.18.0, README (voice, permissions unchanged), `docs/voice.md`, the site's Voice and FAQ text
  ("Does anything go to Nous or to the author?" gains the screen-reading sentence), build rulings.

## 7. Risks

- `onHandleScreenshot` may deliver nothing on some vendor builds or when the user disabled screenshots for the
  assistant in Android settings. The sheet must work without it and say that the screen was not read.
- The build machine has no phone. As with 0.17, everything that touches the device is unit-tested against fakes
  and first runs on the user's phone.
