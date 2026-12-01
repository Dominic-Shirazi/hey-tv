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
