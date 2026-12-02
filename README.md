# Hey TV (prototype)

Voice-driven CinemaHQ (`com.app.mlounge`) box. M1 = accessibility driver + command router + MCP/HTTP control server. M2 = voice (sherpa-onnx KWS "hey tv" + Silero VAD, copied from GymCoach) → Whisper Unchained → this router.

## Run on the emulator
```
./gradlew assembleDebug            # JAVA_HOME = Android Studio jbr
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings put secure enabled_accessibility_services dev.shirazi.heytv/dev.shirazi.heytv.driver.CinemaAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb forward tcp:8765 tcp:8765
```
Token: shown in the app, or `adb shell run-as dev.shirazi.heytv cat shared_prefs/heytv.xml`.

## Control
- REST: `POST /command {"text":"play iron man"}`, `POST /parse`, `GET /screen`, `GET /status`, `GET /log`, `POST /config {"llm_api_key":..}`
- MCP: `claude mcp add --transport http heytv http://<phone>:8765/mcp --header "Authorization: Bearer <token>"`
  Tools: play_title, command, next_source, pause, resume, search, open_result, open_sources, list_sources, play_source, back, ensure_ready, screen, detail, status

## CinemaHQ facts the driver relies on (9.1, TV layout)
- No resource-ids except the ExoPlayer frame (`exo_content_frame`); everything is matched by text / content-desc.
- Pick the **TV** interface on phones too (same tree as the Shield).
- Sidebar is focus-driven: touch/a11y scrolling is ignored → D-pad global actions (API 33+) or relaunch.
- Search field: tap gesture (a11y click doesn't give IME focus); text via ACTION_SET_TEXT works once the right window is read (the cursor handle is a separate CinemaHQ window).
- Request content-change events or the node cache goes stale.
- No MediaSession: pause/play = reveal overlay with a tap, then press "Pause"/"Play".
- Launch interstitials: notification prompt, cloud backup, profile picker, update nag (always "Later"), EarnFM notice, interface chooser.

## Voice (M2)

`VoiceService` (foreground service, microphone type, ongoing notification with **Talk** / **Stop**)
listens continuously: 32 ms frames -> Silero VAD + sherpa-onnx open-vocabulary KWS (same 2.0.3 AAR
and GigaSpeech 3.3M model as GymCoach; `gradlew` downloads and SHA-256 checks them).

Wake word, two tiers (tuned 2026-12-01 against 18 TTS clips + 7 look-alike sentences):

| tier | keywords (BPE) | when it fires |
|---|---|---|
| strict | `▁HE Y ▁T V`, `▁HE ▁T V`, `▁HA Y ▁T V` (boost 1.0, #0.20, +0.12 during playback) | wakes immediately: duck media volume, beep |
| soft | `▁T V` (#0.15, +0.12 during playback) | sends the last 1.8 s to Whisper; wakes only if it reads "hey TV" (or ends in "ITV"/"ATV") |

The "hey" half is what the model misses; "TV" alone fires on almost everything, so the soft tier
is Whisper-verified (~0.5 s, no beep until accepted). Rejected: "A TV" (false-wakes on "turn the TV
down"). Emulator results: 14/15 wake clips idle, 13/15 during playback, 0 false wakes; verification
rejected every look-alike sentence.

After the wake the GymCoach end-of-speech detector captures the command (one breath "hey tv play
iron man" keeps the words), Whisper Unchained transcribes it (plain `/v1/audio/transcriptions`, raw,
not logged), and the text goes through the same `CommandRouter` as MCP/REST.

Endpoints: `POST /voice/start|stop|talk`, `POST /voice/inject` (16 kHz mono WAV through the live
path; emulator testing), `POST /voice/kwstest?playback=0|1` (fresh spotter over a WAV),
`GET /voice/lastinject`. Tuning via `POST /config`: `wake_threshold`, `wake_boost`,
`wake_playback_boost`, `wake_soft_threshold`, `duck_percent`, `stt_base_url`, `stt_api_key`.

The mic keeps working with the app in the background because the accessibility service is
enabled (checked: AudioRecord not silenced while CinemaHQ plays). Start listening once from the app
(Android 14+ won't start a mic service from the background).

Source picking also learned: raw files with AV1/HEVC/10-bit/HDR are penalised (an older phone can't
decode them in hardware; an AV1 MKV never started on the emulator); every pick is confirmed by
waiting for the player (up to 25 s while loading) and falls through to the next source if it never
opens; providers that start in < 8 s get +0.25.
