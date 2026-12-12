# State machines

How Tsukaima writes an explicit state machine, and a catalogue of the ones that exist. Agents find every marked
machine with `rg 'State machine:' app/src/main`. `StateMachineCatalogueTest` keeps the catalogue below and those
markers in sync.

## How to write one

**When.** Make a lifecycle explicit when two or more flags, nullables or jobs encode one lifecycle, when an async
result can land in the wrong state, or when a confirmed bug came from an illegal combination of flags. Lone toggles,
Compose-local open/closed flags and stateless predicates stay as they are.

**Shape.** An Android-free machine lives in `domain/<area>/<Name>.kt`. A UI-only one may sit next to its composable
as an `internal object`, but it is still pure.

- `sealed interface <Name>State`: each `data object` / `data class` has a one-line KDoc saying what is true in it.
  Data that belongs to one phase lives in that state.
- `sealed interface <Name>Event`: past-tense facts (`Circled`, `TicketReady`, `Dropped`).
- `sealed interface <Name>Effect`: imperative verbs (`SendPart`, `Post`, `Cancel`, `StartTimer`).
- `object <Name> { fun next(state, event, …): Step<State, Effect> }`: pure, with no coroutines, Android, IO, clock
  or randomness; those are passed in (`now`, `flair`).
- [`Step`](../app/src/main/kotlin/app/tsukaima/domain/Step.kt) is `Step(state, effects)`. The same state with no
  effects means the event was ignored or refused; every refusal is listed in the KDoc table. The holder runs the
  effects in list order.

**Generation guard.** An async result carries the token it was issued under (generation, epoch or send id), and the
machine drops a result whose token is stale. Call it a generation guard everywhere.

**Holder.** Exactly one `MutableStateFlow<State>` (or one `var state` inside an actor or single-threaded scope) and
one `dispatch(event)` that computes the `Step`, publishes the state, then runs the effects in an exhaustive `when`.
No mirrored copies (`_state.value = machine.state.value`). Jobs live in the holder, keyed to the state that started
them, and are cancelled when that state is left. The KDoc states the threading model in one of three forms:

- "runs in [scope], single-threaded; fields unguarded";
- "actor with sealed Input and epoch";
- "one lock guards X; never taken by a callback".

**Projections.** What the UI shows (status labels, tones, voice phases, captions) is a pure function or extension
val of the machine state, never stored beside it. A predicate over a sealed type is declared once, public, in that
type's file: three private copies of "waiting" once drifted apart.

**KDoc marker.** The machine's main declaration KDoc opens with the rule in plain words, then the literal marker
line `State machine: <Name> (docs/state-machines.md#<anchor>)`, then the table: one `From --event--> To [effects]`
per line, then `Refused:` and `Threading:` lines. Wire names go in backticks.

**Tests.** `<Name>Test.kt` in the mirror package. The helpers in `app/src/test/kotlin/app/tsukaima/domain/
TransitionTable.kt` give `Row(from, event, to, effects)`, `assertTable(next, rows)` (the failure names each wrong
row) and `assertCovers(states, events, rows, stateKind, eventKind)` (every state and event pair has a row, a
transition or a declared refusal). Every line of the KDoc table is a row. Each confirmed bug also gets its own
sentence-named regression test.

### Sketch of the target shape

A toy, not code from the app:

```kotlin
/** What the door is doing. */
sealed interface DoorState {
    /** Shut; a code opens it. */
    data object Shut : DoorState
    /** Open since [since]; closes by itself after [HOLD_MS]. */
    data class Open(val since: Long) : DoorState
}

sealed interface DoorEvent {
    data class CodeEntered(val ok: Boolean, val now: Long) : DoorEvent
    data class TimerFired(val now: Long) : DoorEvent
}

sealed interface DoorEffect {
    data object Unlatch : DoorEffect
    data object Latch : DoorEffect
}

/**
 * The door opens only for a right code and shuts itself after [HOLD_MS].
 *
 * State machine: Door (docs/state-machines.md#door)
 *
 *     Shut --CodeEntered(ok)--> Open(now) [Unlatch]
 *     Open --TimerFired, held HOLD_MS--> Shut [Latch]
 *     Refused: CodeEntered(not ok) in Shut; CodeEntered in Open; TimerFired in Shut or before HOLD_MS.
 *     Threading: runs in the holder's scope, single-threaded; fields unguarded.
 */
object Door {
    const val HOLD_MS = 5_000L

    fun next(state: DoorState, event: DoorEvent): Step<DoorState, DoorEffect> = when {
        state is DoorState.Shut && event is DoorEvent.CodeEntered && event.ok ->
            Step(DoorState.Open(event.now), listOf(DoorEffect.Unlatch))
        state is DoorState.Open && event is DoorEvent.TimerFired && event.now - state.since >= HOLD_MS ->
            Step(DoorState.Shut, listOf(DoorEffect.Latch))
        else -> Step(state)
    }
}
```

In the app, [ScreenAsk](#screenask), [LiveSession](#livesession) and [GatewayOp](#gatewayop) follow this shape.

## Catalogue

One row per machine. `Marker` is `yes` when the file carries the marker line, `pending` when the entry is
catalogued but its file has not been given the marker yet. The test reads this table.

| Machine | Anchor | File | Form | Marker |
|---|---|---|---|---|
| ScreenAsk | screenask | app/src/main/kotlin/app/tsukaima/domain/assist/ScreenAsk.kt | Step machine | yes |
| ChatReducer | chatreducer | app/src/main/kotlin/app/tsukaima/domain/chat/ChatReducer.kt | reducer | yes |
| ModelFallback | modelfallback | app/src/main/kotlin/app/tsukaima/domain/chat/ModelFallback.kt | Step machine (no effects) | yes |
| NotificationCoordinator | notificationcoordinator | app/src/main/kotlin/app/tsukaima/notifications/NotificationCoordinator.kt | decision table / per-kind bookkeeping | yes |
| GatewayClient | gatewayclient | app/src/main/kotlin/app/tsukaima/data/gateway/GatewayClient.kt | actor with sealed Input and epoch; publishes ConnectionState | pending |
| AgentStatus | agentstatus | app/src/main/kotlin/app/tsukaima/domain/chat/AgentStatus.kt | projection | yes |
| VideoPhase | videophase | app/src/main/kotlin/app/tsukaima/ui/chat/components/VideoPhase.kt | Step machine (UI-only, next to its composable) | yes |
| GatewayOp | gatewayop | app/src/main/kotlin/app/tsukaima/ui/status/GatewayOp.kt | Step machine (UI-only, next to its view model) | yes |
| LiveSession | livesession | app/src/main/kotlin/app/tsukaima/domain/livevoice/LiveSession.kt | Step machine | yes |
| SessionWatch | sessionwatch | app/src/main/kotlin/app/tsukaima/data/gateway/SessionWatch.kt | Step machine (next to its holder) | yes |
| AssistSheet | assistsheet | app/src/main/kotlin/app/tsukaima/domain/assist/AssistSheet.kt | projection | yes |

### ScreenAsk

When the picture of the screen leaves the phone in the assistant sheet.

- File: `domain/assist/ScreenAsk.kt`. Holder: `AssistScreen` in `assist/AssistActivity.kt`, one `MutableStateFlow`
  and one `dispatch`; `hold()` publishes `ScreenAsk.start(captured, blank)`, the start entry, instead of rebuilding
  anything.
- States: `None`, `Held`, `Sending(part, frame, attempt)`, `Sent(part, frame)`, `Failed(part, frame)`,
  `Unreadable`, `Changed`. Events: `Circled(frame, attempt)`, `Spoke(attempt)`, `Delivered(attempt)`,
  `DeliveryFailed(attempt)`, `Closed`, `ScreenChanged`. Effects: `SendPart(frame, interruptRunning)`, `AttachWhole`.
- Turned screen (D9): after a configuration change `AssistScreen.resized` compares the window with the picture's
  size (`AssistSheetPolicy.screenChanged`: orientation, or a shape more than 15 % off; the same size, as after a
  night-mode recreation, is no change). A change sends `ScreenChanged`: from `Held`, `Sending`, `Sent` or `Failed`
  to `Changed`, where the holder drops the picture, its thumbnail and the selection; `None`, `Unreadable` and
  `Changed` refuse it. `Changed` refuses `Circled`, `Spoke` (so no whole screen goes with a spoken turn) and the
  stale `Delivered`/`DeliveryFailed`; `Closed` ends it. The sheet says `AssistSheetPolicy.SCREEN_CHANGED`. The next
  long press leaves it through the start entry: `AssistActivity.onNewIntent` takes that gesture's screenshot only in
  `Changed` (in every other state it is cleared, as the first picture stays), and that picture shows the scrim and
  the sheet over the app.
- Delivery: a picture counts as `Sent` only once Hermes accepted its upload (`ChatViewModel.uploadScreen` returned
  its attachment). Each picture goes to the chat as a `ScreenPicture` whose callback reports the outcome on all three
  routes (a circled part, a part handed over by the live voice, the whole screen with a spoken turn); a part that
  gave up waiting for the live session reports a failure, one a newer frame replaced reports nothing. `Failed`
  keeps the picture: a circle (the same frame included) or a spoken turn sends it again, and the sheet offers the
  whole screen again (sm-b07). The holder issues the attempt numbers and never reuses one, so a late outcome of an
  older try is refused: the generation guard.
- Projections: `circledFrame` (the frame drawn while a part is sending, sent or failed; null in `Changed`);
  `AssistSheetPolicy.sentLabel` shows the chip only in `Sent`.
- Threading: pure; the holder dispatches on the main thread.
- Tests: `ScreenAskTest`, `ScreenAskTableTest`, `AssistSheetPolicyTest`, `AssistScreenRotationTest`, the
  `AssistOverlayUiTest` line, the `ScreenPicture` tests in
  `ChatViewModelTest` and `ChatViewModelLiveVoiceTest`.

### ChatReducer

The pure fold of gateway frames and local UI actions into `ChatState`.

- File: `domain/chat/ChatReducer.kt`. Holder: `ChatViewModel` and its helpers, which run the RPCs and report each
  half back (`onSubmitted` then `onSubmitAccepted`, `onStopRequested` then `onStopAck`).
- Form: reducer, `(ChatState, input) -> ChatState`, effects left to the caller. It stays a reducer and is not
  migrated to `Step`. Impure inputs (`now`, `flair`) are passed in. Its KDoc has no transition table: the status
  is [AgentStatus](#agentstatus) (the reducer reads `awaitsUser` from there, with no copy of its own) and the
  fallback mark is [ModelFallback](#modelfallback).
- Turn start: `ChatItem.startsTurn()` (in `ChatReducer.kt`, as `ChatState.kt` holds `ChatItem`) is the one test of
  the user message that started a turn: not queued, not failed, not a steer. The turn end, the serving-model label,
  the history matching and `TranscriptRows.build` read it. sm-b52: a failed ("Not sent") echo below the live turn
  started it at the turn end and in the transcript, so an interrupted end left that turn's running tools Running,
  and the live turn's steps were folded as if they were an earlier turn's.
- Not fixed yet, sm-b51: after a failed resume (or one with no stored id) `onConnectionRestored` goes to Idle even
  when request cards are open. The same function serves the resume that found the turn over, so the fix needs a
  separate entry called from `ChatReconnector` (status from the open cards, else Idle).
- Threading: pure; the holder applies it inside one `MutableStateFlow.update` on the main thread.
- Tests: `ChatReducerTest`, `ChatReducerBaselineTest`, `ChatReducerTurnStatusBaselineTest`,
  `ChatReducerRestoreAndTurnStartTest`, the `Recorded*Test` fixtures.
- Marker: yes.

### ModelFallback

Whether a fallback model serves the session, so the phone keeps the session's own model when `session.info` names
the fallback's.

- File: `domain/chat/ModelFallback.kt`. Holder: `ChatReducer`; `ChatState.fallback` is the one stored copy, mapped
  to a state and back in one place (`withFallback`), and every write goes through `ModelFallback.next`.
- States: `Primary`, `FallbackServing`. Events: `FellBack` (the "Model fallback" warning line), `PrimaryRestored`
  (the "Primary model restored" line), `ModelChosen`, `Rebound` (a new live session id), `TurnServed(servedBy, own)`
  (a `message.complete`'s `usage.model` and the session's own model). No effects.
- sm-b50: with no restored line (Hermes restored the primary quietly, or the phone was away), the mark stuck and
  every later `session.info` model was ignored. A turn served by the session's own model now ends it. It counts
  only when the own model is known and `usage.model` is non-blank and equal to it, and only on the normal
  `message.complete` path (not a queued admission's settlement, not a replay at or below the watermark). The
  reply's model label is unchanged.
- Threading: pure.
- Tests: `ModelFallbackTest` (table, coverage and the reducer regression), `ChatReducerTurnStatusBaselineTest`,
  `RecordedStatusTest`, `ChatReconnectorModelBaselineTest`.
- Marker: yes.

### NotificationCoordinator

The decisions behind every notification, free of Android and coroutines.

- File: `notifications/NotificationCoordinator.kt`. Holder: `NotificationHub`.
- Form: a decision table with per-kind bookkeeping (approvals, connection operations, task done, gateway, cron,
  pairing), not one machine. Only the gateway-down tracking is tabulated in the KDoc; the KDoc bullet list covers
  the rest.
- Threading: every bookkeeping method is `@Synchronized` on the coordinator.
- Tests: `NotificationCoordinatorTest`.

### GatewayClient

The long-lived chat WebSocket and the `ConnectionState` it publishes.

- File: `data/gateway/GatewayClient.kt`; states in `data/gateway/ConnectionState.kt`: `Disconnected`,
  `Connecting`, `Connected`, `Reconnecting`.
- Form: actor with a sealed `Input` (`Connect`, `Disconnect`, `Send`, `TicketReady`, `TicketFailed`, `Opened`,
  `Message`, `Dropped`, `Tick`, `Retry`) and an epoch. Every socket and timer input carries the epoch it was created
  in, so late callbacks from a dead socket are dropped: the generation guard.
- Threading: actor-confined state, inputs handled one at a time in arrival order.
- Tests: `GatewayClientTest`.
- Marker: pending.

### AgentStatus

What the agent is doing, as shown in the chat status line, and the predicates derived from it.

- File: `domain/chat/AgentStatus.kt`. Produced by `ChatReducer`; read by the chat, voice and live voice screens.
- Form: projection. Each status carries its own label and tone; `running`, `awaitsUser` and `turnLive` are
  extension vals declared once in this file. `voicePhase` in `domain/voice/VoiceState.kt` is a further projection.
- `running`: thinking, a tool or a reply (what Stop interrupts). `awaitsUser`: a request card waits for the user
  (Approval, Question, Secret, Connection). `turnLive` is `running || awaitsUser`: a send is queued behind the turn.
- `voicePhase` and `LiveVoiceController` read `awaitsUser` for `VoicePhase.Approval`, and the assistant sheet in live
  voice opens the app on it. `ChatReducer` reads `awaitsUser` too.
- sm-b13: the phone voice's old copy lacked Connection. A pending connection request now shows `VoicePhase.Approval`
  ("Waiting for a connection", amber) instead of Idle, and the assistant sheet in live voice opens the app for a
  connection card.
- Tests: `AgentStatusTest` (a table over every status), `VoicePhaseAwaitsUserTest`.
- Marker: yes.

### VideoPhase

One video card in the chat, from its poster to playing, and the one-thing-plays-at-a-time rule across audio and video.

- File: `ui/chat/components/VideoPhase.kt` (UI-only, beside its composable). Holder: `VideoFrame` in
  `ui/chat/components/MediaPlayers.kt`, one remembered state and one `dispatch`; the tap, the `VideoView` callbacks,
  `ON_STOP` and a `NowPlaying` yield are its events.
- States: `Poster`, `Fetching`, `Failed`, `Preparing(autoplay)`, `Playing`, `Paused(atMs)`, `Ended`. Events: `Tap(atMs)`,
  `Fetched`, `Prepared`, `Completed`, `Error`, `Stopped(atMs)`. Effects: `Fetch`, `ReleaseOthers`, `Start`, `Pause`,
  `SeekTo(ms)`.
- Only `Preparing(autoplay)` starts on `Prepared`, so a prepare that `VideoView` runs again when its surface comes
  back keeps the video paused at its place (sm-b18). `NowPlaying` in `MediaPlayers.kt` is the shared owner: a video
  claims it with every `Start`, `AudioPlayback` when it starts or resumes, and the previous owner yields (sm-b19).
- Threading: main thread only; fields unguarded.
- Tests: `VideoPhaseTest`, `NowPlayingTest`.

### GatewayOp

The Status screen's gateway Start, Stop and Restart, from the tap until the polled status shows the gateway got there.

- File: `ui/status/GatewayOp.kt` (UI-only). Holder: `StatusViewModel`, one `op` and one `dispatch` that projects it
  onto `StatusUiState.busy`; the confirm dialog stays `StatusUiState.confirm`, outside the machine.
- States: `Idle`, `Calling(kind)`, `Polling(kind, polls, beforePid, sawDown)`. Events: `Tapped(kind)`,
  `Answered(ok, beforePid)`, `Polled(status, reachable)`, `Abandoned`. Effects: `Call(kind)`, `Poll`.
- Start is done at `running`, Stop at `stopped`. A Restart is done when a poll saw the gateway down and a later one
  sees it `running`, or when it runs under a `gateway_pid` other than the one read fresh at tap time (both known).
  The `gateway_updated_at` heartbeat no longer settles it (sm-b26, sm-b27). An unreachable poll is never a down.
- The refresh beside it is not a machine: a `platforms.changed` during a refresh sets a rerun flag, and the same job
  loads once more (sm-b28).
- Threading: viewModelScope on Main, single-threaded; fields unguarded.
- Tests: `GatewayOpTest`, `StatusViewModelTest`.

### LiveSession

One live voice session, from the controller's construction to its single end.

- File: `domain/livevoice/LiveSession.kt`. Holder: `LiveVoiceController`, one `stage` and one `dispatch` that runs
  the effects in order and stops once an effect moved the stage on (a refused `session.close` ends the session
  inside `SendClose`, so no close timer is armed after it). The start job, the close timer and the meter are
  started by effects; a late `StartTimedOut` or `CloseTimedOut` is refused outside the stage that started it. The
  start job is not cancelled when the session comes up: `session.started` may arrive while `transport.start` runs.
- States: `Idle(note)`, `Starting(note)`, `Up(startedAt)`, `Closing(reason, wasUp)`, `Ended(reason, seconds)`.
  Inputs: `Launched(history)`, `Noted(text)`, `Started(muted)`, `StartFailed`, `StartTimedOut`, `Stop(reason)`,
  `CloseUnsent`, `CloseTimedOut`, `ServerClosed(reason, usage)`, `TransportLost(reason)`, `StreamEnded`. Effects:
  `Connect(history)`, `SendNote(text)`, `ReapplyMute`, `StartMeter`, `MuteMic`, `CancelWork`, `SendClose`,
  `ArmCloseTimer`, `Teardown(reason, seconds)`.
- A start that fails, times out, is closed by the server or loses its stream ends `start_failed` (the chat falls back
  to phone voice). A transport that lost the audio focus while starting ends `audio_focus_lost` instead: another app
  has the audio, so there is no fallback, and the screen rests on "Live voice stopped: another app is using audio"
  (D13). Every stop that closes (`Starting` or `Up` to `Closing`) runs `MuteMic` first: the mic track goes off at
  once and `setMuted` is ignored until the end. A session closing after it came up publishes `LiveInfo.ending`, phase
  Idle, and the line says "Ending…" until `session.closed` or the close timeout (D14).
- Seconds: `next` takes the meter's shown seconds. An end after the session came up reports the meter, one that
  never came up 0; the server's `usage.seconds` wins when finite (rounded, at least 0).
- `LiveEvent.Lost(reason)` is emitted only by transports (`WebRtcLiveTransport`'s `lost()`); the server's
  `session.closed` stays `LiveEvent.Closed`. While closing, a lost transport or a stream end ends the session with
  the stop's reason; only `session.closed` brings its own reason and usage (sm-b23). A mute tapped before
  `session.started` is applied again (track and `session.input_audio.mute`) once the session is up (sm-b22).
- The voice phase is Idle unless `LiveStage.isUp` (Up, or Closing after Up). Delegation and the reply feed stay
  outside the machine and check only the stage.
- A delegation submitted at the `INTERRUPT_SETTLE_MS` cap with the old turn still live ignores the next turn end
  (`awaitingOldEnd`) and settles on its own turn's end, or `SUBMIT_SETTLE_GRACE_MS` after the ignored one (sm-w14,
  sm-b20); known residual: text the old turn emits after the new bubble is still spoken.
- A delegation while the turn waits on a request card (`awaitsUser`) does not interrupt it (D12): it is submitted at
  once as a queued `voice-live` turn (`ChatViewModel.sendLive(queued = true)`), the voice says `WAITING_SAY`, the
  waiting turn's end is ignored through `awaitingOldEnd`, and the reply is read below the queued bubble wherever the
  waiting turn's rows push it.
- Threading: runs in the controller's scope, single-threaded; fields unguarded.
- Tests: `LiveSessionTest`, `LiveVoiceStageTest`, `LiveVoiceLifecycleBaselineTest`, `LiveVoiceControllerTest`.

### SessionWatch

Sessions with a live turn that no open chat holds, resumed quietly on each Hermes 1.0 reconnect so their prompts and
ends still reach the notifications (h:silent-failure-left-chats-unsubscribed-after-reconnect).

- File: `data/gateway/SessionWatch.kt`, machine and holder. Holder: `SessionWatcher`, built in `AppContainer`. It hears
  `message.start`, `tool.*`, `message.complete` and `error` on the gateway events plus the turn ends chats report,
  `session_id` of every forwarded server request, and `gateway.ready` (one connection generation each).
- States: `Away(watched, held)`, `Attached(watched, held, generation)`. Events: `TurnSeen`, `TurnEnded`, `Held`,
  `Released`, `Connected(generation, canonical)`, `Lost`, `Resumed(asked, generation, sessionId, live, open)`,
  `Refused`, `SignedOut`. Effects: `Resume(ids, generation)`, `CancelRun`, `Offer(request)`, `ReportEnd(id)`.
- A chat holds its live id from `ChatBackend.bindSession` until `releaseSession` (the view model is cleared) or a bind
  to another live id. The quiet resume is `GatewaySession.resumeQuiet` (`omit_messages`) through
  `CanonicalWire.resume`, so its prompts stay answerable from a notification. Open prompts go back through
  `ConnectionManager.reoffer`; `running: false` with no `pending` input reports one payload-less `message.complete`.
  An RPC error drops the id; a drop or a timeout keeps it. At most 16 ids; a sign-out forgets them. Nothing on 0.23.
- Threading: one lock guards the state and the run; effects are non-blocking and run under it.
- Tests: `SessionWatchTest`, `ConnectionManagerTest`, `CanonicalWireTest`.

### AssistSheet

What the assistant sheet shows, from the gesture to the sheet closing (sm-w05).

- File: `domain/assist/AssistSheet.kt`. Read by `AssistActivity`: its outer level (`AssistContent`, with no chat yet)
  and again inside the chat (`AssistChat`), with the chat's own facts.
- Form: projection. `AssistSheet.phase(loaded, appLocked, onboarded, trusted, tapped, voiceOpen, wasOpen,
  micGranted)` takes primitives only, each owned elsewhere: the settings flow, the lock judged when the sheet opens,
  the saved launch trust (`AssistLaunch`, set again by a trusted `onNewIntent`), the saved tap, the chat's voice, the
  saved `voiceShown` latch and the microphone permission. Nothing is stored beside them.
- Phases: `Loading`, `Redirect(Lock | Onboarding)`, `AtRest`, `AskingMic`, `Starting`, `Open`, `Ended`; the first
  row of the KDoc table that holds wins. Lock starts the app with no extras; Onboarding opens it through `openApp()`. Every
  phase with a chat shares one `AssistChat` call site, so its view model, saved flags and effects outlive a change.
- `firstStart(phase, started)` is the chat's one-shot decision: Starting starts voice (a restored chat's new view
  model has none), AskingMic asks for the microphone only the first time, Open and Ended do nothing, so voice that
  ended is never started again after a rotation or a restore (sm-b05). The close itself stays an effect that reads
  the chat's voice again when it runs: a live start failure clears voice only until the phone voice takes over.
  A denied microphone is a toast and a close, not Ended.
- Threading: pure; the activity reads it on the main thread.
- Tests: `AssistSheetTest` (all 256 input combinations, `firstStart` over every phase and `started`).

## Pending conversions

Implicit machines found in the audit and not converted yet. The ids are audit ids, 2026-12 polish pass. Each later
unit deletes its row here and adds its catalogue entry above in the same commit.

| Id | Title | Note |
|---|---|---|
| sm-w03 | Gateway prompt lifecycle: no silent loss after a reconnect (CanonicalWire PromptBook + re-attach) | sm-b01 fixed in place |
| sm-w04 | Explicit attachments on the 1.0 wire: drop CanonicalWire.staged | sm-b02 fixed in place |
| sm-w06 | VM ScreenHandoff and typed AssistNote | the ScreenAsk part landed (catalogue above) |
| sm-w07 | Selection frames normalised to 0..1; no coerceIn crash after rotation | |
| sm-w08 | Assistant model apply state (attempted vs applied) | |
| sm-w12 | Device request queue with per-request leases (DeviceQueue) | sm-b14 fixed in place |
| sm-w15 | Chat reducer fixes: restored status, failed echoes, fallback exit | sm-b51 (status after a failed resume with open cards) remains; needs ChatReconnector |
| sm-w17 | Connection manager account scoping: auth epoch, account pointers, wake drain, per-URL poll | |
| sm-w18 | Drawer list and search: one superseding load per server | |
| sm-w19 | Cron editor session id and a single load slot | |
| sm-w20 | Settings: account op guard, connection-test result per URL, per-section loaded state | |
| sm-w21 | Background hand-off: decision under lock, deferred stopService | |
| sm-w22 | Widget approvals per id | |
| sm-w24 | Small UI guards: code copy crash, connection env, reasoning cast, subagent tail and draft, Settings single-top | |
| sm-w25 | VM helpers: ChatReconnector flush reconnect, single EditMode | |
| sm-w26 | ChatViewModel: loss during the open's tail, conditional rename rollback | |
| sm-w27 | Voice and assist small fixes: fence predicate, language change while transcribing, cold-start screenshot | |
| sm-w28 | Optional, L: VoiceController MicState and speech-queue reducer | |
| sm-w29 | Optional, L: live delegation sealed state | |

sm-w09 (AppLock away period), sm-w10 (composer send-menu gate) and sm-w23 (phone alarms lock and boot reschedule)
landed as fixes and are not listed.
