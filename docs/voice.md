# Voice

How voice mode, live voice and the device-assistant slot behave. The short version is in the [README](../README.md#voice).

## Phone voice and voice on Hermes

Tap the composer's mic (shown while the field is empty) to open voice mode. It listens continuously and sends
whatever it recognises as a final utterance, including background speech, so mute while others talk. Replies are
read aloud sentence by sentence as they stream; fenced code blocks and delivered files are shown, never spoken.
Tap the orb while it speaks to interrupt and talk. Risky actions still need a tap on Approve: voice never answers
approvals, questions or password prompts. A phone access request (Hermes asking for health data, the calendar and
so on) shows as a small card above the voice controls, with the chat card's Allow, Deny and "Allow for…", and the
voice says once per request "Hermes needs you to answer something on screen" (live voice too). End
returns to the chat (the transcript is already in the session); Keyboard returns with the composer focused. Voice closes when the app leaves the screen; rotation keeps it. After
2 minutes without hearing you it rests at "Tap to speak". Spoken turns reach Hermes flagged as voice turns (its
voice-chat model and persona apply), and a turn after you interrupted a reply says so.

Recognition uses the platform recogniser, on-device first (API 31+), and falls back to the default recogniser
when the language pack is missing. Speech uses the system text-to-speech engine; without one, replies are shown
only. Both follow one language setting, the system default unless you pick another in Settings → Voice → Language
or with the translate button on the voice screen.

Settings → Voice → Voice processing is one switch for both directions: "On this phone" (above) or "On Hermes".
On Hermes, the phone records one utterance at a time, detects the end of speech itself, uploads it as Opus (WAV if
the encoder is unavailable; only while the mic is listening) to the dashboard's `/api/audio/transcribe`, and Hermes
transcribes it with its configured speech-to-text. There are no live partial words; the status line shows
"Transcribing…" until the text arrives. Replies are spoken sentence by sentence through `/api/audio/speak` with
Hermes' configured text-to-speech and played on the phone. Hermes' own language settings decide both ways, so the
voice language then has no effect. Audio is held in memory for one utterance and never saved. Recognising on one
side and speaking on the other is not offered. The switch applies from the next voice session. In a loud room,
two 30-second clips in a row that transcribe empty stop listening with "Too noisy to hear you — tap to retry".

To use Tsukaima as the device assistant, open Settings → Voice → "Use as device assistant" and pick it in the
system's assistant picker. Long-press home (or the corner swipe) shows a sheet that handles one exchange per
invocation and then waits at "Tap to speak"; "Continue in Tsukaima" opens the chat. Assistant chats are reused for
30 minutes, then a new chat starts. Anything needing approval is handed to the app ("That needs your approval. I’ve
opened it in Tsukaima."), except a phone access request, which the sheet shows as a small card to answer there.
Launches of the sheet by other apps (`ACTION_ASSIST`) open idle on a new chat and never
listen until tapped.

### Live voice in the sheet

With "Live voice (GPT-Live)" on and GPT-Live on your Hermes, the gesture opens a live conversation in the sheet. The
sheet shows the running time, "Live voice · billed by the minute" and an End button. The conversation ends when the
sheet closes (back, a tap outside, a swipe down, another app, the screen lock); it never continues behind a
notification here. "Continue in Tsukaima" opens the same chat without the live session. If a live session cannot
start, the sheet uses phone voice. Only one live session runs at a time: opening live voice in the sheet ends a live
session running in the app (as End would), and opening it in the app ends the sheet's.

### Read the screen

Settings → Voice → Device assistant → Read the screen, off by default. With it on, the gesture holds the screenshot
Android gives the assistant, in memory, under the sheet. Nothing is sent on the gesture. Then:

- Draw a loop around something. It becomes a frame around what you circled, and that part goes to Hermes at once
  with the line "Look at this part of my screen."; the answer is spoken. To ask your own question, cut in as in any
  voice session (tap the orb in phone voice, talk over it in live voice); the picture is already in the chat. Drag
  a corner of the frame to correct it: the corrected part is sent and the earlier answer stops.
- Or speak without circling. The whole screen goes with what you said, at the moment that is sent: a final
  utterance in phone voice, the voice's request to Hermes in live voice. Words merely overheard send nothing.

Once you have circled or spoken, the picture and its question go together even if the sheet closes meanwhile; a
picture is never left queued without its turn. A second gesture while the sheet is open keeps the first picture
(Android's new screenshot would show the sheet itself). Turning the phone (or unfolding it, or a split screen) drops
a held picture: the sheet stays and so does voice, and it says "The screen changed. Long-press again to circle.";
the next long press takes a new picture, which shows the dimmed sheet over the app. The picture is sent once per gesture, scaled so its long side is at most 1600 pixels, to your Hermes and nowhere
else. In live voice the app sends no turn of its own: the picture goes with the next request the voice hands to
Hermes, and for a circle the voice is told to hand over at once.

A screen an app protects (banking apps, private browser tabs) comes back as one flat colour. It is not sent and the
sheet says "This screen can't be read". If Android gives no screenshot within 0.7 s (you can switch it off in
Android's assistant settings), the sheet opens as a plain voice sheet. A launch by another app never gets a picture
and never starts live voice.
Only the picture is read: the screen's text and view structure are neither requested nor read.

### Assistant model

Settings → Voice → Device assistant → Assistant model picks the model that answers in the sheet: "Same as new chats",
one from Hermes' list, or a name you type, sent to Hermes as typed. It is set on the sheet's chat for that session
only, in phone voice and live voice alike, and replaces only the text model: the GPT-Live voice stays the server's.
Pick one that reads images if you use Read the screen. If Hermes refuses the name, the sheet says so and the chat
keeps its model. A chat continued in the app keeps the assistant model until you change it there.

Not supported: a hotword, and anything on the lock screen. Android 10 and 11: while Tsukaima is the assistant, its
recogniser becomes the device's default speech recogniser and forwards to the system one, so voice input from the
assistant gesture and other apps keeps working there (only for apps that hold the microphone permission
themselves); Android 12+ keeps the two apart.

## Live voice (GPT-Live)

When your Hermes runs GPT-Live (`voice.voice_chat_mode: gpt-live` and an OpenAI key on the server) and Settings →
Voice → "Live voice (GPT-Live)" is on (the default), the mic opens a live conversation instead: you and the voice
talk freely, with no turns, while Hermes does the work. The switch’s caption says what the server reports ("On this
server: GPT-Live, voice marin", "Off on this server (chained voice)", "On the server but not ready", "Couldn’t ask
the server"); with the switch off, or on a server without GPT-Live, voice mode works as above. The voice is seeded
with the chat’s recent text turns. Whenever it hands a request to Hermes, that request runs as an ordinary turn in
the open chat (with the last few minutes of the spoken exchange as context, and Hermes asked for speakable prose),
so the transcript shows the prompt, the tool rows and the reply; the voice says when Hermes is working and
paraphrases the answer. A request that needs approval or an answer is announced ("Hermes needs you to answer
something on screen") and answered with a tap, as above. Asking for something else while such a request waits does
not cancel it: the new request goes in the queue behind it and the voice reminds you to answer the request on
screen. Saying only "stop", "that’s all", "goodbye", "cancel" (or a few other English phrases, optionally after "hey
Hermes") ends the conversation: the mic goes off at once and the status line shows "Ending…" until the session has
closed. End and Keyboard end it too.

GPT-Live is billed per minute of session time, idle time included, on the server’s OpenAI account, so the status
line always shows the running time ("Listening · 1:24") and the end toast says how long it was ("Live voice ended ·
1:24"). Unlike phone voice, it keeps going with the screen off or another app in front: a "Live voice with Hermes"
notification shows the time and has an End button. Leaving the chat ends it; another app taking the audio (a phone
call) ends it too, also while it is still connecting: the screen then shows "Live voice stopped: another app is using
audio" and does not switch to phone voice. If a session can’t start for any other reason, the app says "Live voice
couldn’t start — using phone voice" and opens phone voice instead. A session that drops later is not retried: the
voice screen shows "Live voice dropped" until
End or Keyboard. The voice, its persona and the language are the server’s; the language and voice-processing
settings do not apply. The assistant sheet uses live voice too when this switch is on (see below). Audio is routed to a connected headset, else
the loudspeaker; headphones help on phones whose echo cancelling is weak.

The OpenAI key never reaches the phone: the app sends its WebRTC offer and the seed history to Hermes, which opens
the session with OpenAI (or the endpoint set in its `voice.gpt_live` config) and returns the vendor’s answer. The
audio itself then streams between the phone and the vendor; transcripts and requests travel on the same connection,
and every request the voice hands over goes to Hermes as above.
