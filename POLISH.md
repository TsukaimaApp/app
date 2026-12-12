# POLISH.md: unattended polish run, 2026-12-12

Branch `refactor/state-machines` (stacked on the unmerged `feat/device-assistant`, which carries 0.18.0), from `856c651` to the commit that adds this file. Nothing was pushed, tagged, released or signed, and the version is unchanged (0.18.0, versionCode 41). Only debug variants were built.

Afterwards, at your request, round 6 worked the remaining backlog (section below), and 0.19.0 was released from this branch, merged into `main`. Rounds 7 and 8 then carried out your decisions on the open questions, and 0.20.0 was released.

## In short

- 87 commits, each gated alone with `./gradlew assembleDebug lintDebug testDebugUnitTest` and committed only when green: 17 test-only, 62 fix groups, 6 large state-machine units signed off by the Fable 5.2 advisor, 2 partial reverts by the fresh reviewer.
- Unit tests went from 1,347 to 1,824 `@Test`s. Diff: 115 production files (+3,390 / -752), 76 test files (+9,021 / -34).
- `LiveGatewayTest` (the app's own socket client against the test Hermes 1.0, never production) passed after round 3 and again at 09:13 on the final code.
- No group stayed red, so nothing was stashed. No test was weakened or deleted; the reviewer checked every round.
- Not done anywhere: a run on a phone. Not done during the run itself: a release (R8) build. The 0.19.0 release build after round 6 was the first. The only build-file changes are in `0eb86e5`: Turbine removed (unused), the duplicate location permission entries in the manifest merged, a widget preview added. Their release-build effect is untested because release builds were off limits.

## How it ran

Five rounds. Each round: audit lanes (rounds 1-2 ran all seven: UI, states, performance, correctness, accessibility, build hygiene, test gaps), a separate verifier per finding that tried to disprove it, a planner that grouped the survivors by file ownership, test groups first, then fix groups in parallel (no two agents on one file), each group parked as a patch and gated alone, one Gradle build at a time, then a fresh reviewer that read the round's whole diff and reverted anything beyond its finding.

Rounds 3-5 ran no fresh audit: the review relaunched from the earlier session (state machines plus every Hermes contact point, checked against the Hermes 1.0 source with two skeptics per finding) had confirmed more high- and medium-severity bugs than a round could fix, so those came first. Its outputs (56 ranked contact-point and UX bugs, 63 confirmed state-machine bugs, 29 conversion work items) were the backlog.

Large units (after your scope update): the advisor signed off the design before work started and the gated-green diff before commit; one revision was allowed. All 6 were approved at both points. The convention they follow is in `docs/state-machines.md`, with a catalogue, a `Step` type, a transition-table test helper and a test that keeps the catalogue and the KDoc markers in sync. `AGENTS.md` points agents at it.

Deadline handling: no round started after 08:45, no fix batch after 09:15, no large unit after 08:30; gates would have refused to apply anything after 09:45. Round 5 ended at 09:11 and nothing was in flight after that.

## Fixed, by commit

Commit subjects name the scope and the finding ids. Ids: `r1-…`/`r2-…` come from this run's audits; `LER-`, `TC-`, `WS-`, `AUTH-`, `pr:`, `sor:`, `pa:`, `ops:`, `am:`, `mc:`, `sm:`, `h:…` from the Hermes contact audit and bug hunt; `sm-bNN` / `sm-wNN` from the state-machine review.

### Round 1 (03:23–04:31)

- `9c4c311` (tests) test(chat): cover ChatProcesses stop, output events, refreshes and sheet polling [r1-tests-01]
- `5f45c8c` (tests) test: cover the Shortcuts launch-token gate and SessionBindings [r1-tests-02, r1-tests-11]
- `a33c381` (tests) test(chat): pin ChatSync decoders, AgentStatus running/turnLive and stepsText [r1-tests-04, r1-tests-05, r1-tests-12]
- `fcb8bae` (tests) test(api): cover ApiException.fromResponse edge cases and untested HermesApi routes [r1-tests-07, r1-tests-08]
- `ef1998e` (tests) test: pin SettingsStore app-lock/offline-send/modelProvider and attachment helpers [r1-tests-03, r1-tests-10]
- `aa5d709` (fix) fix(chat): keep camera path and search across recreation, offer Retry on failed open, cut per-emission recomposition [r1-states-01, r1-corr-02, r1-states-02, r1-states-10, r1-perf-01, r1-perf-03]
- `bcfd350` (fix) fix(voice): stop the whole reply when a call or another app takes audio focus [r1-corr-01]
- `3ab9e6b` (fix) fix(ui): keep dialog cards above the IME, tint dialog bar icons per theme, drop fake-button tap swallowers [r1-ui-01, r1-ui-05, r1-a11y-04]
- `92d3579` (fix) fix(a11y): one Switch stop per settings switch row, headings, long-press labels, drawer insets, wrapping button rows [r1-a11y-02, r1-a11y-09, r1-a11y-11, r1-ui-03, r1-perf-07, r1-states-07, r1-states-14]
- `2927f31` (fix) fix(cron): show load error with Retry instead of empty list, pad cron editor above the IME [r1-states-05, r1-ui-02]
- `208fd58` (fix) fix(shell): keep toasts above the IME, stop double start inset beside the wide pane [r1-ui-04, r1-ui-06]
- `2b0aaa8` (fix) fix(chat): quiet transcript a11y double reads, state on tool rows, draw-phase thinking sheen [r1-a11y-01, r1-a11y-05, r1-a11y-06, r1-perf-04]
- `808de8f` (fix) fix(a11y): announce current menu option, drop picker chips' selected state, dim empty search arrows, live voice errors [r1-a11y-03, r1-a11y-10, r1-ui-08, r1-a11y-12]
- `045f6e2` (fix) fix(settings): reload server-backed pages when Hermes is reachable again, test skill toggle and pairingEntry fallbacks [r1-states-06, r1-tests-09]
- `7b61df4` (fix) fix(device): lock phone-access queue removal, log register/claim failures [r1-corr-03, r1-corr-05]
- `42bfcac` (fix) fix(widget,share): guard widget title/approval collections, delete copies finished after a cancelled share [r1-corr-04, r1-corr-09]
- `7a3cc42` (fix) fix(logs): clear stale lines when the level filter changes [r1-states-12]
- `89ee7d9` (fix) fix(onboarding): scroll the onboarding column so it isn't truncated in landscape or at large font scales [r1-ui-10, r1-states-13]
- `0eb86e5` (fix) chore(build): drop unused Turbine, clear UseKtx/InlinedApi/ModifierParameter lint, dedupe location perms, add widget preview [r1-bh-02, r1-bh-03, r1-bh-04, r1-bh-05, r1-bh-06, r1-bh-07]

### Round 2 (04:32–05:27)

- `b558633` (tests) test(device): pin PrefsDeviceStore and PrefsAlarmBook persistence [r2-r2-tests-03]
- `6159117` (tests) test(widget): pin WidgetUpdater approval dedupe/cancel/title eviction and StatusWidget privacy rendering [r2-r2-tests-04]
- `dc2b175` (tests) test(settings): pin crashSummary, offlineSendLabel, riskText and uncovered settingsSummary pages [r2-r2-tests-06]
- `5aa237d` (tests) test(chat,drawer): pin ageLabel w/mo/y/skew branches and command-note/connection-settle reducers [r2-r2-tests-08, r2-r2-tests-09]
- `619b49d` (fix) fix(chat): keep offline new-chat messages visible and keyed, quiet offline opens, order outbox writes [r2-states2-01, r2-states2-02, r2-states2-04, r2-r2-corr-03]
- `e28fda8` (fix) fix(device): apply phone-access off locally before registering; test claim/register logging and expired answers [r2-r2-corr-02, r2-r2-tests-02]
- `c4ed6df` (fix) fix(chat,share): flow card action rows at large font, name health grants by metric [r2-r2-ui-02, r2-r2-ui-03, r2-r2-tests-01]
- `5230af2` (fix) fix(ui): scroll confirm dialog body with pinned buttons, wrap bubble captions, two-line offline bar [r2-r2-ui-01, r2-states2-07, r2-r2-ui-07, r2-states2-10]
- `aa62a38` (fix) fix(settings,cron,drawer): wrap Settings notes, ellipsize pill labels, keep cron menu across rotation, a11y headings/state [r2-states2-05, r2-r2-ui-08, r2-a11y-r2-02, r2-a11y-r2-11, r2-a11y-r2-12, r2-states2-11, r2-states2-12]
- `63f6e4d` (fix) fix(startup): no intent replay after process death, reset corrupt settings, report shortcut use [r2-states2-03, r2-r2-corr-01, r2-bh2-08]
- `a3b9d58` (fix) fix(a11y): name text fields and expose errors, label voice orb and status taps, announce search count, fix chip/dialog semantics and contrast [r2-a11y-r2-01, r2-a11y-r2-03, r2-a11y-r2-04, r2-a11y-r2-05, r2-a11y-r2-06, r2-a11y-r2-14, r2-a11y-r2-15, r2-a11y-r2-10, r2-a11y-r2-09]
- `5515f8f` (fix) fix(settings): catch failed settings writes, finish report save after leaving Settings, cover guards and setters [r2-r2-corr-04, r2-r2-corr-11, r2-r2-tests-05]
- `c4783a7` (fix) fix(chat): no background audio start after leaving the app, prepare off the UI thread, name the video frame [r2-r2-corr-05, r2-a11y-r2-13]
- `bb5d801` (fix) fix(ui): theme assist/share nav bar from app Theme, pad display cutout in full-screen dialogs, tint lock mark, cap toast width [r2-r2-ui-04, r2-r2-ui-05, r2-r2-ui-09, r2-r2-ui-13]
- `106871b` (fix) fix(status): hide empty last-known heading offline, fall back to cached chat at cold start [r2-states2-09]
- `ca566c2` (fix) fix(io): log gateway drops and live voice start failures, read download error off Main, refuse unschedulable alarms [r2-r2-corr-06, r2-r2-corr-07, r2-r2-corr-08, r2-r2-corr-10]
- `57b9d8d` (fix) perf(chat): memoize model picker tree, lazy picker rows, drop always-true devices guard [r2-r2-perf2-04, r2-bh2-04]
- `2ab1250` (fix) chore(build): clear remaining compile warnings, drop duplicate night Assist theme, pin SavedChat edges [r2-bh2-01, r2-bh2-02, r2-bh2-03, r2-bh2-05, r2-bh2-06, r2-bh2-07, r2-r2-tests-07]
- `5243206` partial revert of `5230af2` by the fresh reviewer — The finding (r2-r2-ui-07) only asks for weight(1f, fill=false) on the caption Texts. Replacing BoxWithConstraints with fillMaxWidth(0.82f).wrapContentWidth is a drive-by perf refactor that the comment itself justifies as avoiding subcomposition. It also changes layout: the outer column is now always at least 82% wide. It affects every transcript user row and is not needed for the fix. The ConfirmD
- `e307e09` partial revert of `c4783a7` by the fresh reviewer — r2-r2-corr-05 only asks to start playback only when the lifecycle is at least STARTED after the fetch. Moving MediaPlayer.prepare() to Dispatchers.IO and making start() suspend ('prepare off the UI thread' in the commit title) is a perf change no listed finding asks for. It needs a new generation/race protocol and cancellation handling, which is risky concurrency logic beyond scope. With the origi

### Round 3 (05:28–06:46)

- `4f119e7` (tests) test(gateway): pin CanonicalWire baseline before wire fixes [TC-1, pr:F1, pr:F2, sm:branch-verify-reads-oldest-page]
- `b947b45` (tests) test(chat): pin ChatReducer baseline before reducer fixes [TC-2, LER-2, LER-4, h:transcript-duplicate-row-id-crash]
- `af73404` (tests) test(device,conn): pin DeviceController and ConnectionManager baseline before fixes [TG3, pa:1, pa:2, pa:4, LER-6, h:network-offline-poll]
- `de67c3d` (fix) fix(gateway): keep staged images across reconnect, answer prompts under their profile, report unknown prompts unsent, branch reads newest page [TC-1, am:staged-images-lost-on-reconnect, h:data-loss-1, h:network-staged-images, sm-b02, pr:F1, WS-1, bn:2, pr:F2, WS-2, bn:1, h:network-prompt-answer-dropped, h:silent-failure-notification-approve-noop-after-reconnect, sm-b01, sm:branch-verify-reads-oldest-page, h:data-loss-6]
- `f9197b5` (fix) fix(chat): unique local ids across binds, failed string tool results, carry queued echoes on rebuild, ignore queued-admission settlements [h:transcript-duplicate-row-id-crash, LER-2, h:transcript-gateway-tool-failures-show-done, TC-2, sor:F5, h:silent-failure-queued-echo-vanishes-on-reconnect, h:transcript-gateway-reconnect-drops-rows, LER-4]
- `306ad54` (fix) fix(chat): start the Hermes 1.0 resume watermark at last_sequence and re-resume on replay_gap [LER-1, sor:F1, LER-3, sor:F3, h:silent-failure-replay-gap-ignored]
- `c75e0aa` (fix) fix(nav): track a new chat's bound session on its entry, gate widget voice on the app lock, clear away time on unlock [h:lifecycle-live-voice-notification-tap-ends-session, h:data-loss-2, h:lifecycle-new-chat-blank-after-process-death, h:lifecycle-widget-voice-runs-behind-app-lock, sm-b16]
- `7349a52` (fix) fix(device): per-request leases, skip expired requests, re-register on server/profile change [pa:1, h:device-bg-stale-lease-double-run, sm-b14, pa:2, h:device-bg-expired-card-still-runs, pa:4, h:device-bg-profile-switch-not-registered]
- `5284797` (fix) fix(connection): show Stopped only for a down gateway, treat a live socket as reachable, wake the poll on reconnect [LER-6, h:silent-failure-degraded-gateway-shown-as-stopped, h:network-offline-poll]
- `21c7ab9` (fix) fix(livevoice): keep the live delegation through a socket blip [h:concurrency-live-delegation-dropped-on-socket-blip]
- `97ae113` (fix) fix(api): authed profile-scoped status, profile-scoped voice, untimed cron trigger, drawer paging and compacted tool results [AUTH-2, ops:01, AUTH-3, ops:03, voice:profile-scope, ops:02, sm:drawer-paging-pinned-backfill, sm:tool-results-miss-compacted-rows]
- `f86c0d2` (fix) fix(assist): close the sheet when voice ends, stop an inherited turn on tap, forget a failed resume, resend a refused Final [h:voice-assist-ghost-window, sm-b04, sm-b05, h:voice-assist-resumed-busy-chat, h:voice-assist-dead-after-resume-failure, h:data-loss-4]
- `e51b70f` (fix) fix(chat): cap composer at 10 images, keep the draft across Edit, More only with send items [am:more-than-ten-images, TC-9, h:data-loss-3, sm-b17]
- `269a6b9` (fix) fix(alarms): re-arm alarms at app start, lock the alarm book, move passed weekly alarms forward at boot [h:lifecycle-alarms-not-rescheduled-after-force-stop, sm-b33, sm-b34]
- `f66441d` (fix) fix(router): decline theme.*, device.* and setup_beat with 4404, not -32601 [WS-5]
- `2c59fb9` (large, signed off by the Fable 5.2 advisor) refactor(domain): state-machine convention, Step result, transition-table tests and catalogue [sm-w01]
- `b10c814` (large, signed off by the Fable 5.2 advisor) refactor(media): VideoPhase step machine and two-way NowPlaying exclusivity [sm-w11, sm-b18, sm-b19]
- `2586325` (large, signed off by the Fable 5.2 advisor) refactor(status): GatewayOp step machine for Status gateway actions [sm-w16]

### Round 4 (06:47–07:57)

- `db37bb3` (tests) test(connection): await published state after authRequired in baseline test [r3-flake-01]
- `c4b2c10` (tests) test(livevoice): pin LiveVoiceController session lifecycle baseline for sm-w13 [sm-w13]
- `b9679fe` (fix) fix(gateway): send replay epoch on events.since and keep the cut after a failed post-rewind submit [sor:F2, WS-3, h:network-replay-epoch, TC-4, h:data-loss-5, h:silent-failure-rewind-restored-after-server-cut]
- `4676e30` (fix) fix(chat): idempotent retry via submission_id and one screen-part waiter [TC-3, WS-4, h:network-ambiguous-send, h:concurrency-screen-correction-double-submit, sm-b09, sm-b06, h:concurrency-circle-before-session-lost, h:voice-circle-marked-sent-but-dropped]
- `03dfe3c` (fix) fix(chat): retry a refused resume while connected and restart after a held reclaim [sor:F4, h:network-resume-fail-unsubscribed, sm-b42]
- `015aa84` (fix) fix(chat): turn-end warnings and failure reasons, reopen a cut reply, seal streamed interims, no duplicate reused final [LER-5, h:network-split-reply, h:transcript-reused-final-duplicated, h:transcript-interim-seal-ignored]
- `f3c0e2a` (fix) fix(device): keep a computed answer until Hermes accepts it, never rerun the handler [pa:3]
- `40b1289` (fix) fix(api): server reason on login refusals, cron always names the profile, 404 fence read ends a delete, archive unpins [AUTH-1, ops:04, sm:delete-absent-sent-unfenced, sm:archive-keeps-pin]
- `2b8a17b` (fix) fix(auth): keep rotated gateway session cookies, log each new gateway drop cause [AUTH-6, WS-6]
- `c1a0c22` (fix) fix(cron): server reason in failure toasts, stale saves leave a newer editor alone, latest load wins [ops:06, sm-b53, sm-b54]
- `18c5e86` (fix) fix(drawer): rename refusal shows server reason, list row wins in menu lookup, failed older-chats restores limit, server switch clears search [sm:rename-error-detail-dropped, sm:search-hits-lack-pinned, sm-b56, sm-b57]
- `00b8396` (fix) fix(chat): failed code copy no longer crashes, typed connection env survives a failed send [sm-b35, sm-b37]
- `d12ce0f` (fix) fix(voice): one fence rule for speech and chunker, language change keeps a transcribing utterance [sm-b62, sm-b63]
- `89e6407` (fix) fix(device): Always label names the grant key's full scope [h:device-bg-always-label-scope]
- `15d4392` (large, signed off by the Fable 5.2 advisor) refactor(chat): one public AgentStatus.awaitsUser for voice, live voice and the assist sheet [sm-w02, sm-b13]
- `8d3bf3d` (large, signed off by the Fable 5.2 advisor) refactor(livevoice): LiveSession step machine for the live voice stage, transport Lost event, mute re-apply [sm-w13, sm-b22, sm-b23]
- `ba114cc` (large, signed off by the Fable 5.2 advisor) fix(livevoice): the old turn's end never settles a capped delegation [sm-w14, sm-b20]

### Round 5 (07:58–09:11)

- `37b22c5` (tests) test(gateway): baseline tests for respond and create/slash behaviour [pr:F3, sor:F6, mc:typed-compress-timeout]
- `f891fd4` (tests) test(chat,notifications): baseline tests for turn end across reconnect and task-done notify [h:silent-failure-turn-end-lost-across-reconnect, bn:3]
- `bbf76e1` (tests) test(chat): baseline tests for request cards, session title and thinking delta [LER-7, LER-8, pr:F5, pr:F6]
- `f75b27e` (fix) fix(gateway): withdraw a prompt whose canonical answer the gateway refuses [pr:F3]
- `67cd73c` (fix) fix(gateway): keep one create key across retries; typed /compress gets the compress deadline [sor:F6, mc:typed-compress-timeout]
- `4cf4b67` (fix) fix(chat): pass on a turn end learned only from the resume [h:silent-failure-turn-end-lost-across-reconnect]
- `8e5ad27` (fix) fix(chat): Hermes 1.0 titles, blank thinking delta, resolved cancel, approval description [LER-7, LER-8, pr:F5, pr:F6]
- `e4e8e59` (fix) fix(notifications): learn chat titles from session.info and session.updated on Hermes 1.0 [bn:3]
- `3ef1860` (fix) fix(chat): keep a branch's draft, clear stale sheet notes, hold offline shares with files [h:data-loss-9, sm-b08, h:data-loss-8]
- `073a344` (fix) fix(auth): end the sign-in on the server before signing out [AUTH-5]
- `a2a7c1c` (fix) fix(status,cron,nav): refresh on pairing.changed and cron.changed, single-top Settings [ops:05, sm-b58]
- `434fd82` (fix) fix(chat,voice): process start from started_epoch, 1.0 no-STT texts fatal, tool images outside media roots [sw:1, voice:stt-missing-provider-not-fatal, am:tool-image-outside-media-roots]
- `488421a` (fix) fix(chat,drawer,reasoning): keep typed text over a refused edit, supersedable post-mutation reload, no spell on effort arriving [sm-b41, sm-b55, sm-b38]

Most user-visible of these:
- Hermes 1.0 reconnects: images attached before a reconnect are no longer lost; approval and clarify answers carry the profile and survive a reconnect; the reply to them is awaited; replay after a reconnect sends the epoch and handles a replay gap; the resume is retried; a turn that ends while the socket is down still ends in the app; sends and session creation are idempotent on retry; failed and interrupted tools no longer show as done; Branch reads the right page; a degraded gateway is no longer shown as stopped.
- Transcript: a crash on duplicate row ids after repeated reconnects, queued echoes vanishing on reconnect, split and duplicated replies.
- Phone access: per-request leases (no double runs, expired cards go away), re-registration on a profile switch, result posts retried.
- Voice and assistant: the whole reply stops when a call takes audio focus; live voice keeps its answer through a socket blip; the assistant sheet no longer lingers as a ghost window or goes dead after a failed resume; a circle made before the session is ready is not marked sent and dropped.
- App lifecycle: tapping the live-voice notification no longer ends the session; a new chat survives process death; the widget mic and Voice shortcut no longer bypass the app lock.
- Accessibility, insets, offline and error states across chat, settings, drawer, cron, status, logs and dialogs.

### Round 6 (10:57–12:31, started by you after the run)

No fresh audit: it worked the round 5 backlog. Every unit was gated alone and committed only when green. The four large units were signed off by the Fable 5.2 advisor before work and again on the green diff. The fresh reviewer kept every commit.

- `f622bd4` (tests) test(gateway): pin CanonicalWire 1.0 turn-control and session-edit baseline [TC-8, mc:compress-retry-not-idempotent, am:attach-before-resume-after-reconnect, mc:deferred-pick-outcome-ignored]
- `743dd51` (tests) test(chat): pin ChatReconnector session.info/updated and ChatSubagents watch-page baseline [mc:deferred-pick-outcome-ignored, sw:2, sm-b39]
- `9ca011c` (tests) test(chat): pin ChatEdits refusal codes and steer/send failure baseline [TC-6, TC-7, h:data-loss-7, mc:compact-usage-stale-1-0]
- `11dfeda` (fix) fix(chat): act on a deferred model pick's refused/confirmation outcome [mc:deferred-pick-outcome-ignored]
- `c42b473` (fix) fix(gateway): CanonicalWire turn control, compress retry, attach and steer fixes [TC-8, TC-7, mc:compress-retry-not-idempotent, am:attach-before-resume-after-reconnect]
- `e2d25c5` (fix) fix(chat): hydrate subagent rows from subagent.list on bind, read ended child once back online, keep page draft [sw:2, sm-b39, sm-b40]
- `c5346dd` (fix) fix(chat): keep failed typed sends in the draft, queue refused steers, clear usage after compact [h:data-loss-7, TC-7, mc:compact-usage-stale-1-0]
- `1948f52` (fix) fix(device,widget): clear phone-access grants on sign-out, close only the answered approval, reset stale widget status on reconnect [h:device-bg-grants-survive-signout, sm-b29, sm-b30]
- `dca4466` (fix) fix(chat): map Hermes 1.0 rewind refusals (4001 reason + data) in edits [TC-6]
- `2b24be2` (fix) fix(background): re-read a hand-off policy overtaken by reevaluate, defer service stop until startForeground ran [sm-b31, sm-b32]
- `bba8638` (fix) fix(connection): scope auth failures, polls and assistant chat to the current account [sm-b46, sm-b48, sm-b45, sm-b47]
- `c3d0313` (fix) fix(chat): attach a BMP refused by Hermes 1.0 image staging as a file [am:bmp-refused-on-1-0]
- `a27e091` (fix) fix(assist): keep a corner drag from crashing on a frame from before a rotation [sm-b10]
- `496b16b` (fix) fix(assist): wait for the screenshot while settings are still loading on a cold start [sm-b12]
- `f7c58c4` (fix) fix(settings): refuse overlapping sign-in/sign-out, drop a connection-test result once its URL is edited [sm-b59, sm-b60]
- `36677c4` (large, signed off by the Fable 5.2 advisor) fix(gateway): resubscribe to sessions a closed chat left running after a reconnect [h:silent-failure-left-chats-unsubscribed-after-reconnect]
- `dbd163d` (large, signed off by the Fable 5.2 advisor) refactor(assist): ScreenAsk as a pure step machine that counts a picture sent only once Hermes accepts it [sm-w06, sm-b07]
- `184844d` (large, signed off by the Fable 5.2 advisor) fix(voice): run one phone voice per process, newest open closes the other [h:voice-two-phone-voices-share-tts]
- `d3db482` (large, signed off by the Fable 5.2 advisor) refactor(assist): AssistSheet phase as a pure projection for the assistant sheet [sm-w05]
- `2e84436` (fix, by the orchestrator) fix(connection): the gateway ticket reports an auth failure under the epoch it started in [sm-b45]. A fixer reported this leftover of `bba8638`: the file was outside its group.

After round 6, `LiveGatewayTest` against the test Hermes 1.0 passed again. Unit tests: 2,018 `@Test`s.

### Round 7 (17:59–20:27, your decisions)

No audit: it carried out your answers to the "Needs your decision" list (below) and the technical follow-ups. Same rules as round 6. The fresh reviewer kept every commit. Three groups went red only because a baseline test written earlier in the round pinned the behaviour your decision changes; the orchestrator flipped those baselines and landed the groups by hand (marked below).

- `a786e1c` (tests) test(chat): baseline slash routing and rename rollback before G-chatvm [D15, T12/sm-b43]
- `cee4c6b` (tests) test(states): baseline remote settings sections, status auth, logs loading and failed-turn notices before D8/D17 [D8, D17]
- `ac4c7d6` (tests) test(baseline): pin root URLs, events.since replay, post-rewind submit failure and sign-out device identity before D20/T10/T5/D22 [D20, T10, T5, D22]
- `efed6a1` (fix) fix(settings): tell not-loaded, failed and empty sections apart; ink1 on selected rows; 48dp drawer row touch area [D8 sm-b61, D2 r1-a11y-08, D4 r2-a11y-r2-08]
- `f4e7ae1` (fix) fix(theme): AA contrast tokens, light-theme spell colours, 48dp reasoning picker targets [D1, D7, D4]
- `27764ad` (fix) fix(device): tell the old Hermes phone access is off before sign-out clears credentials [D22]
- `6f7c800` (fix) fix(gateway): outer timeout after a committed rewind is RewoundThenFailed; replayed prompt events go through inbound; drop dead Input.Send null-reply branch [T5, T10, T12 sm-b49]
- `8b63476` (fix) fix(status,cron): full-contrast paused/stale rows with ink2 labels; sign-in-expired Status state; 48dp tappables [D3, D8, D4]
- `6c0443f` (fix) fix(logs): Loading and No log lines yet placeholders; 48dp touch area on back and filter chips [D8, D4]
- `bc2111a` (fix) fix(theme): apply the Theme setting before the first frame from a synchronous cache [D5, r1-ui-12]
- `0edbbf6` (fix) fix(connections): settled card says Connected: <names>, Expired or Skipped; 48dp touch area on card buttons [D19, sm-b36, D4]
- `f3f10cd` (fix) fix(widget): drop lower rows at small heights so the status line never clips [D6]
- `0c9a62c` (large, signed off by the Fable 5.2 advisor) fix(server-url): keep a reverse-proxy sub-path in the server address and scope credentials to it [D20, AUTH-4]
- `6af925f` (large, signed off by the Fable 5.2 advisor) fix(assist): phone-access card in voice and the assistant sheet, drop the picture on a turned screen, failed-open outbox [D10, D9, T1, D18, D4]
- `379b455` (large, signed off by the Fable 5.2 advisor) fix(voice): live voice takeover, queued delegation, focus-loss end, Ending state, server STT restart [D11, D12, D13, D14, D10, T4]
- `f9417da` (large, signed off by the Fable 5.2 advisor) fix(ui): 44dp controls take 48dp of touch room across chat cards, buttons, chips and switch [D4]
- `fdfd463` (fix, landed by the orchestrator) fix(theme): light accent #6556C7 so accent text and white-on-accent meet AA [D1]
- `f7c6da8` (fix, landed by the orchestrator) fix(notifications): post "Hermes couldn't finish" for a turn that fails in the background [D17]
- `61c56c2` (fix, landed by the orchestrator) fix(chat): bare /model, /compact and /fork run the app's own controls on Hermes 1.0; a failed rename no longer undoes a later one [D15, sm-b43]
- `5b1a8d8` (fix, landed by the orchestrator) fix(chat): ignore a cancelled or steered message.complete for another admission; keep finished side notes and subagent rows over a rebuild [T6, T9]

### Round 8 (20:40–21:30, round 7's leftovers)

The fresh reviewer kept every commit.

- `e58a8ae` (tests) test: pin gateway backoff, probeBase fallback and chat open-failure baselines [R8-INPUT TG1]
- `5d54093` (tests) test: pin turn-status, fallback, interrupted-end and spoken barge-in baselines for L2 and T3 [R8 TG2]
- `224aa3e` (fix) fix(data): probeBase root fallback takes the root only when it answers Hermes's health [R8-INPUT item 6, R7-LEDGER L1]
- `9e92502` (large, signed off by the Fable 5.2 advisor) fix(chat): expired staged files, open retry, resume-required reconnect, delivered-drop dedupe, screen-part voice claim [R8-INPUT, DECISIONS T2 T3 T7 T8, R7-LEDGER]
- `b514300` (large, signed off by the Fable 5.2 advisor) refactor(chat): ChatReducer state-machine marker, ModelFallback step machine, one startsTurn test [SM-BUGS sm-b50 sm-b52, R8-INPUT, DECISIONS]
- D21 ("Hermes refused the connection"): its group went red on one existing test that pinned the old backoff. The orchestrator landed it by hand as `0e142cc`, with an escalating wait (30 s, 1, 2, then 5 min) instead of a flat 5 minutes, because close 4513 is also what a restarting gateway answers.

After round 8, unit tests: 2,273 `@Test`s.

## Reverted, and why

- Round 2: `5230af2` (partial), committed as `5243206`. The finding (r2-r2-ui-07) only asks for weight(1f, fill=false) on the caption Texts. Replacing BoxWithConstraints with fillMaxWidth(0.82f).wrapContentWidth is a drive-by perf refactor that the comment itself justifies as avoiding subcomposition. It also changes layout: the outer column is now always at least 82% wide. It affects every transcript user row and is not needed for the fix. The ConfirmDialog scroll with pinned buttons (states2-07 alternative) and the OfflineBar maxLines=2 are in scope.
- Round 2: `c4783a7` (partial), committed as `e307e09`. r2-r2-corr-05 only asks to start playback only when the lifecycle is at least STARTED after the fetch. Moving MediaPlayer.prepare() to Dispatchers.IO and making start() suspend ('prepare off the UI thread' in the commit title) is a perf change no listed finding asks for. It needs a new generation/race protocol and cancellation handling, which is risky concurrency logic beyond scope. With the original synchronous prepare, the lifecycle check alone fixes the finding.

Both reverts were partial; the rest of each commit (the part the finding asked for) stays.

## Your decisions (2026-12-12) and where they landed

You answered the open questions on 2026-12-12. Every answer was carried out in rounds 7 and 8:

- Text colours below AA: AA values adopted, including the light accent #6556C7 and white on accent (`f4e7ae1`, `fdfd463`).
- Selected rows: full-strength ink1 text (`efed6a1`).
- Dimmed paused cron and stale Status rows: no dimming, an ink2 "Paused" or "Last known · N min ago" label instead (`8b63476`).
- 44dp vs 48dp touch targets: the 44dp look stays, with 48dp of touch room (`f9417da` and the group commits).
- Cold-start theme flash: fixed (`bc2111a`).
- Widget at small sizes: lower rows hidden (`f3f10cd`).
- Sparkle colours: retuned for the light theme only (`f4e7ae1`).
- Empty and error copy for Logs, Settings and Status: your copy (`efed6a1`, `6c0443f`, `8b63476`).
- Assistant sheet after rotation: the picture is dropped, with "The screen changed. Long-press again to circle." (`6af925f`).
- Phone-access card in voice and the assistant sheet: a compact card (`6af925f`).
- Second live session from the assistant: takes over (`379b455`).
- Live voice while a card waits: queues behind the card (`379b455`).
- Audio focus lost while connecting: "Live voice stopped: another app is using audio" (`379b455`).
- After a stop phrase: "Ending…" (`379b455`).
- Bare /model, /compact, /fork on Hermes 1.0: handled by the app (`61c56c2`).
- Edit with composer chips: no change, as decided.
- Failed turn in the background: "Hermes couldn't finish" (`f7c6da8`).
- Outbox hidden under an open error: shown under it (`6af925f`).
- Settled connection card: "Connected: <name>", "Skipped" or "Expired" (`0edbbf6`).
- Reverse-proxy sub-path addresses: supported (`0c9a62c`).
- Socket refused (403 or 4513): "Hermes refused the connection" and slower retries (round 8).
- Sign-out: tells the old Hermes that phone access is off first, keeps the device id (`27764ad`).

The technical follow-ups from the same list were done too: the voice.error live region, the TC-4 rewind timeout, LER-4's foreign admission, replayed prompts through CanonicalWire, sor:F4's bounded open retry, the ambiguous-send duplicate, the expired staged file, `claimTurn`, `usesLanguage` for server speech, and finished side notes kept over a rebuild. WS-5 stays as it is: the phone keeps declining Desktop-only requests.

Still open, with no decision needed: `pr:F3` (wait for Hermes's reply to approval and clarify answers), `prompt-unknown-until-resume`, reading the 1.0 resume snapshot's `pending` list, `sor:F7`, and the remaining state-machine conversions.

## What the next round would look at

- Round 8 left: the 1.0 resume snapshot's `pending` list (rest of T9), `sor:F7`, `sm-b11` and `sm-b44` (sm-w08/sm-w26), `sm-b03` (sm-w04), `pr:F3`.
- State-machine conversions still pending in `docs/state-machines.md` (`sm-w15` was done in round 8).
- A fresh audit of all seven lanes on the new code (rounds 3-8 did not audit).
- A phone smoke test, which also covers the 0.18.0 device assistant that was never run on a phone.

## Dropped by the verifiers

Findings from the round 1-2 audits that a verifier disproved, or whose proposed fix was wrong. Several are real problems with a wrong fix; some reappear above.

- r1-ui-09: Shrunk wordmarks keep the 28sp wordmark's 30.8sp line height — The premise is right. Type.kt's style() turns 28.0 x 1.1 into an absolute 30.8.sp line height, and copy(fontSize = 17.sp/22.sp) leaves it at 30.8sp. The claimed visible effect does not happen, though. Both call sites (AssistOverlay.kt:183 and SessionsDrawer.kt:286) use material3 Text with an explici
- r1-ui-11: Assistant sheet and share card stretch edge to edge on landscape and tablets, with no cutout inset — The observation holds, but the proposed fix is wrong as written. Low severity at most.

What is true:
- AssistOverlay.kt:146-147: the sheet Column is `.align(BottomCenter).fillMaxWidth()` with no width cap.
- share/ShareCard.kt:68-72 (the finding cites a ui/voice path, but the file is in share/): th
- r1-states-03: After process death, a conversation started as "New chat" reopens as a fresh empty chat — The bug is real, but part of the problem statement is wrong and the proposed fix causes a regression of its own.

Confirmed: the Chat destination (TsukaimaNavHost.kt:114-119) builds ChatViewModel(ContainerChatBackend(container), session) from the route argument only. A new chat is `chat` with sessio
- r1-states-04: A long model name pushes the chat's More (overflow) button off the top bar, worse at font scale 1.3+ — The problem is real. state.model is the raw server model id with no shortening (ChatScreen.kt:562 passes `state.model ?: "Model"`). In a Row, children without a weight are measured in order against the width that is left. So at ChatTopBar.kt:41 the chip can take all of the remaining width, and the M
- r1-states-08: The drawer says "No sessions match." with no query (empty server or failed load) and shows nothing while loading — The observation holds. In the main list branch, SessionsDrawer.kt:157 shows "No sessions match." whenever `grouped` and `pinned` are empty and `!loading`, even when `query` is blank. That happens when no server is configured (DrawerViewModel sets sessions=empty, loading=false), when the server has n
- r1-states-09: The Cron editor silently closes and drops the typed draft after process death — The symptom is real. CronViewModel (app/src/main/kotlin/app/tsukaima/ui/cron/CronViewModel.kt) holds the draft only in a MutableStateFlow and has no SavedStateHandle. AppShell uses rememberNavController, so the CronEdit entry is restored after process death. TsukaimaNavHost.kt:150-152 then builds a 
- r1-states-11: Assistant sheet: the non-scrolling status block can push "Continue in Tsukaima" out of the sheet at large font, in landscape or while circling — The overflow is real in extreme cases. In AssistOverlay.kt lines 144-233 the Column is `heightIn(max = maxSheet)`, and only `Results` is weighted (`weight(1f, fill = false)`). The header, the SentChip, the 72dp indicator row with its unbounded `utterance` Text (line 206), and the "Continue in Tsukai
- r1-perf-02: session.resume / session.history typed decoding and transcript rebuild run on the main thread when a long chat opens — The observation is partly true but the finding does not hold as an actionable fix. Checked against the code at 03:35 CET.

1. Decoding does run on Main. ChatViewModel defaults to Dispatchers.Main.immediate (line 77). GatewaySession.resume/history call rpc() and then decode() (GatewaySession.kt:38-49
- r1-perf-05: Application.onCreate does a SharedPreferences read and a ShortcutManager IPC on the main thread at every process start — Checked TsukaimaApp.kt:18-46, Shortcuts.kt, AppContainer.kt (appScope is Dispatchers.Default; WidgetUpdater is built at line 379), StatusWidget.kt:57-61 and MainActivity.kt:125. The observation is correct: Shortcuts.publish runs on Main in onCreate. It reads the 'launch' SharedPreferences through to
- r1-perf-06: Drawer state is collected at the shell root, so every drawer change (each search keystroke, each sessions refresh) recomposes the whole shell — The finding's premise is wrong. Line 127 is `val drawerState by drawerVm.state.collectAsStateWithLifecycle()`, a local delegated property. Kotlin compiles it so that every access calls `State.getValue()` at the point of use, and a lambda that uses it captures the delegate (the remembered State objec
- r1-perf-08: A streaming reply is re-parsed from scratch on every delta, in composition on the main thread, and the transcript row list is rebuilt per delta — The code is as cited: AssistantMessage.kt:54 runs `remember(text, streaming) { Markdown.parse(text, streaming) }`, and ChatScreen.kt:656 rebuilds rows with `remember(items, ...) { TranscriptRows.build(...) }`. The part that does not hold is the claim of re-parsing "on every delta" with "no throttlin
- r1-corr-07: Sign-out runs in viewModelScope; leaving Settings mid-way leaves a half-signed-out app — Checked at 03:32 CET. In principle the code path is as described: SettingsViewModel.signOut() (SettingsViewModel.kt:322-339) launches in viewModelScope, and HermesRepository.signOut() (HermesRepository.kt:87-92) has suspension points at withContext(io){creds.clear()} and the DataStore write. In prac
- r1-a11y-14: Assist sheet has two adjacent buttons for the same tap action — The observation is accurate. At AssistOverlay.kt:195 the Row is clickable with Role.Button and onTap. VoiceIndicator (VoiceIndicator.kt:53-80) also becomes its own clickable Role.Button when onTap != null. TalkBack therefore stops on two separate buttons that do the same thing. The Row's merged labe
- r1-bh-01: Exception class names reported to Hermes are obfuscated in release builds — The R8 renaming itself is real: release mapping.txt:432604 has `kotlinx.serialization.SerializationException -> r9.c`, and no rule keeps Throwable names. But the failure the finding describes does not happen in the cited code paths.

1) DeviceController.kt:209/237 only wrap handler.prompt()/run(). T
- r1-bh-08: Manual kotlinx.serialization and OkHttp/Okio R8 rules duplicate the libraries' bundled consumer rules — This finding is only partly true, and the fix cannot be checked under the debug-only rule.

What holds: release/configuration.txt (built 2026-12-09) does pull in kotlinx-serialization-r8.pro, kotlinx-serialization-common.pro and okhttp-release/proguard.txt. Those library files already cover these ap
- r2-r2-ui-06: Voice screen's fixed 180dp indicator doesn't fit short windows; in landscape it scrolls away with the status line — The finding is accurate about the layout but wrong to call it a defect, and the fix would not solve what it describes.

1) Scrolling away is the intended design. The KDoc for VoiceScreen says the indicator, the status line and the transcript sit in one "scrolling column that keeps the newest words i
- r2-r2-ui-10: Formula dialog uses the platform dim instead of the theme scrim, stretches full width on tablets, and can't scroll vertically — The observations are accurate. FormulaDialog (MathBlock.kt:312) uses DialogProperties(usePlatformDefaultWidth = false) with no DialogWindowChrome and no scrim, so it keeps the platform dim. Its card is fillMaxWidth() with no widthIn cap, and the formula Box scrolls only horizontally.

Two things bre
- r2-r2-ui-11: Same accent-link affordance uses different tokens: 'Approve for…' is `accent`, 'Allow for…' is `accentPressed` — The contrast numbers hold: #7C6FCF on #FFFDF7 is 4.10:1, and #6A5EBF on the same background is 5.21:1. The consistency argument, which is the reason the finding gives for the fix, does not hold.

1) The two cards have different backgrounds. ApprovalCard draws on FloatingCard's colors.surfaceRaised. 
- r2-states2-06: Rotating or folding the phone mid-recording throws away the audio clip — The mechanics in the finding are accurate. ChatScreen.kt:296 holds the recorder in `remember`. MainActivity declares no `configChanges` in AndroidManifest.xml, so a rotation recreates the activity. The DisposableEffect at ChatScreen.kt:322-330 then cancels the recording and clears `recordingSince`.

- r2-states2-08: Drawer search in landscape: fixed header and Settings footer leave almost no room for results above the keyboard — The cramped-space arithmetic is roughly right: header is about 125dp, the footer about 61dp, and imePadding is on the drawer Column. The proposed fix is wrong, though.

1) Landscape phones are almost always wider than 720dp, which is Dimens.wideBreakpoint. On those, AppShell.kt:134/254 shows Session
- r2-states2-13: Settings: switching between one and two panes (fold/unfold, rotation on wide screens) resets the open page's local state — The problem is real. In SettingsScreen.kt, SettingsPageBody is called from two different places: line 370, inside the two-pane Row, and line 377, inside the one-column Box. `twoPane = wide && (paneChoice ?: landscape)` (line 336), so rotating a wide screen flips the branch when the user has not set 
- r2-perf2-03: Assist sheet copies the full-screen hardware screenshot on the main thread before its first frame — Checked AssistActivity.kt:91-128 and 316-395, and domain/assist/ScreenAsk.kt. The facts are right. `hold()` runs on main from onCreate before setContent. It copies the HARDWARE bitmap to ARGB_8888, which is a RenderThread readback that main blocks on, then samples 64 pixels. `circled()` crops on mai
- r2-perf2-05: Recording a clip (MediaRecorder prepare/start/stop) and capture-file housekeeping run on the main thread — The facts in the finding are right. AudioClipRecorder.start() calls Captures.newFile (mkdirs, listFiles, deletes) and then MediaRecorder prepare()/start(). stop() calls MediaRecorder stop()/release(). All of them are called synchronously from main-thread handlers: startClip (ChatScreen.kt:297), onRe
- r2-perf2-06: Every draft autosave (600 ms typing pause) re-reads, re-decodes and rewrites the whole saved transcript — The mechanism is described correctly. In FileChatStore.saveDraft -> change() -> writing { read(key) ... } (ChatStore.kt:102-115), every draft save decodes the whole Kept JSON, re-encodes it and does a temp-write plus rename. ChatViewModel.kt:297 sends the distinct composer text through debounce(600 
- r2-perf2-07: With in-chat search open, every streaming delta re-scans the whole transcript on the main thread — The code is cited correctly. At ChatScreen.kt:555, `found` is remembered on `state.chat.items`, and the list changes on every delta. So while search is open during a streaming turn, `ChatSearch.matches` does a linear ignoreCase `contains` over every user, assistant and tool text on main. The cost is
- r2-perf2-08: BackgroundLog does a synchronous read-modify-write of its file on the main thread (Application.onCreate and every service callback) — The mechanics are right but the trade-off is not worth it. BackgroundLog.note(ctx, …) does run a synchronous readLines plus writeText inside synchronized(lock). It is called on main from TsukaimaApp.onCreate:21 and from GatewayService.onStartCommand, onTimeout and onDestroy. onDestroy does follow a 
- r2-r2-corr-12: `runCatching` around the suspend `session.transcript` call swallows cancellation and any failure, with no log — The cited code exists: CanonicalWire.kt:287 does `runCatching { send("session.transcript", ...) }.getOrNull()`. But the cancellation bug it describes cannot happen in practice. CanonicalWire.request has one production caller, GatewayClient.request (GatewayClient.kt:201-205), and that call runs insid
- r2-r2-tests-10: ShareModel's copy and cancel cleanup (r1-corr-09) is untested and cannot be tested without a seam — One part of the finding is true: no test covers ShareModel's copy and cancel cleanup. The only share tests are ShareIntakeTest and SharedFileStoreTest, and nothing in app/src/test references ShareModel.

The main claim is false. The finding says the class "cannot be tested without a seam" because a

## Pre-existing workflows

- `wf_b211dec5-e65` (state-machine discovery) and `wf_fa69a5b8-555` (Hermes contact audit and bug hunt) were running, read-only, when the rules arrived and could not take new instructions. Their in-flight agents were allowed to finish, then both were stopped at about 03:27. Their finished results were kept, and all remaining work was relaunched under both rules as `wf_17dff775-235` (read-only, 33 of 33 units, finished at about 05:40).
- Round workflows: `wf_b7344db7-874` (round 1; its planner failed on an output limit and it was resumed from cache with a shorter planner, no work lost), `wf_d924681a-ec1`, `wf_74be6807-14f`, `wf_5a6ec28f-260`, `wf_bbb6c955-0ea`. All have finished; none is running.
