// Always-listening voice front end (foreground service, microphone type, ongoing notification).
// Mic -> 32 ms frames -> Silero VAD on every frame + "hey tv" KWS while idle. On wake: duck media
// volume, beep, capture the command with GymCoach's end-of-speech state machine (a one-breath
// "hey tv play iron man" keeps the words after the wake word), restore volume, transcribe with
// Whisper Unchained, then hand the text to the same CommandRouter the MCP/REST server uses.
// "Talk" in the notification (or POST /voice/talk) starts a capture without the wake word.
// POST /voice/inject feeds a WAV through the exact same path, for emulator testing.
// On a Remote the heard text goes to the selected Player instead (RemoteClient), and the
// acknowledgement, questions and failures are spoken here, next to the person.

package dev.shirazi.heytv.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import dev.shirazi.heytv.MainActivity
import dev.shirazi.heytv.audio.AudioConfig
import dev.shirazi.heytv.audio.PcmRingBuffer
import dev.shirazi.heytv.driver.CinemaAccessibilityService
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import kotlinx.coroutines.runBlocking
import dev.shirazi.heytv.command.CommandRouter
import dev.shirazi.heytv.command.CommandSink
import dev.shirazi.heytv.remote.RemoteClient
import dev.shirazi.heytv.remote.Targets
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue

class VoiceService : Service() {

    private lateinit var prefs: Prefs
    private lateinit var audio: AudioManager
    @Volatile private var running = false
    @Volatile private var busy = false
    @Volatile private var talkRequested = false
    @Volatile private var cancelRequested = false
    private var loop: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val verifier = Executors.newSingleThreadExecutor()
    private val worker2 = Executors.newSingleThreadExecutor()
    @Volatile private var verify: Future<Boolean>? = null
    private var verifyAnnounced = false
    private var pendingEarcon = false
    private var savedVolume = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        audio = getSystemService(AudioManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Hey TV listening", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_TALK -> talkRequested = true
            ACTION_CANCEL -> { cancelRequested = true; return START_STICKY }
        }
        if (!running) startListening()
        return START_STICKY
    }

    private fun startListening() {
        val n = notification("Listening for \"hey tv\"")
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIF_ID, n)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "heytv:voice").apply { acquire() }
        running = true
        instance = this
        loop = Thread({ runLoop() }, "heytv-voice").also { it.start() }
    }

    override fun onDestroy() {
        running = false
        loop?.join(1500)
        worker.shutdownNow()
        verifier.shutdownNow()
        restoreVolume()
        runCatching { wakeLock?.release() }
        if (instance === this) instance = null
        state = "off"
        HeyLog.i("voice: stopped")
        super.onDestroy()
    }

    // ------------------------------------------------------------------ capture loop

    private fun runLoop() {
        val wake: WakeWordEngine
        val vad: SileroVad
        try {
            wake = WakeWordEngine(assets, tuning())
            vad = SileroVad(assets)
        } catch (e: Throwable) {
            HeyLog.w("voice: model load failed", e); state = "error: models"; stopSelf(); return
        }
        val minBuf = AudioRecord.getMinBufferSize(AudioConfig.SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, AudioConfig.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, AudioConfig.CHUNK_SAMPLES * 8))
        } catch (e: SecurityException) {
            HeyLog.w("voice: no RECORD_AUDIO permission", e); state = "error: mic permission"; stopSelf(); return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            HeyLog.w("voice: AudioRecord failed to initialise"); state = "error: mic"; stopSelf(); return
        }
        val ring = PcmRingBuffer(AudioConfig.PRE_ROLL_SAMPLES)
        val eos = EndOfSpeechDetector(trailingSilenceMs = 900L, speechOnsetTimeoutMs = 5_000L, maxClipDurationMs = 12_000L)
        val buf = ShortArray(AudioConfig.CHUNK_SAMPLES)
        val recentProb = FloatArray(4)
        var frameNo = 0L
        var lastTuneCheck = 0L
        var lastRawPlaying = audio.isMusicActive
        var rawSince = 0L
        var playingStable = lastRawPlaying
        Speaker.get(this).warm(CommandRouter.COMMON_PHRASES)
        Hints.refreshIfStale(this, prefs)
        var wasSpeaking = false
        rec.startRecording()
        state = "listening"
        HeyLog.i("voice: listening (threshold %.2f, +%.2f during playback)".format(prefs.wakeThreshold, prefs.wakePlaybackBoost))
        try {
            while (running) {
                var n = 0
                while (n < buf.size && running) {
                    val r = rec.read(buf, n, buf.size - n)
                    if (r < 0) { HeyLog.w("voice: AudioRecord.read=$r"); Thread.sleep(50); break }
                    n += r
                }
                if (n < buf.size) continue
                // Injected test audio replaces live mic frames one-for-one (keeps real-time pacing).
                val injected = injectQueue.poll()
                val chunk = injected ?: buf.copyOf()
                // Debug: keep exactly what the loop processed around an injection.
                if (injected != null) { if (debugTrail == 0) debugPcm.reset(); debugTrail = 40 }
                if (debugTrail > 0) {
                    for (v in chunk) { debugPcm.write(v.toInt() and 0xff); debugPcm.write((v.toInt() shr 8) and 0xff) }
                    if (injected == null) debugTrail--
                }
                val now = SystemClock.elapsedRealtime()
                val f = AudioConfig.pcmShortToFloat(chunk)
                ring.write(chunk)
                val prob = vad.probability(f)
                recentProb[(frameNo++ % recentProb.size).toInt()] = prob
                frames = frameNo
                if (prob > peakVad) peakVad = prob

                if (now - lastTuneCheck > 2000) { wake.retune(tuning()); lastTuneCheck = now }

                if (cancelRequested) {
                    cancelRequested = false
                    talkRequested = false
                    if (eos.phase != EndOfSpeechDetector.Phase.IDLE) {
                        // Tapped again while listening: drop the capture.
                        HeyLog.i("voice: capture cancelled")
                        eos.reset(); wake.reset(); verify = null; restoreVolume()
                        state = "listening"; updateNotification("Listening for \"hey tv\"")
                        beep(ToneGenerator.TONE_PROP_NACK)
                        continue
                    }
                    // Tapped while the command runs: stop it on the TV (or here, on a Player).
                    if (busy) worker2.execute {
                        val stopped = if (prefs.isRemote) Targets.selected(prefs)?.let { RemoteClient(it).cancel() } ?: false
                            else CinemaAccessibilityService.instance?.router?.cancel() ?: false
                        HeyLog.i("voice: cancel while working -> ${if (stopped) "stopped" else "nothing to stop"}")
                    }
                }
                if (eos.phase == EndOfSpeechDetector.Phase.IDLE) {
                    if (busy) continue
                    // Don't let our own talk-back trigger the wake word; start fresh once it ends.
                    if (Speaker.speaking) { wasSpeaking = true; continue }
                    if (wasSpeaking) { wasSpeaking = false; wake.reset() }
                    // isMusicActive flickers around ExoPlayer buffering/pauses; every flip rebuilds
                    // the KWS stream (and loses a half-heard "hey"), so only switch after 1.5 s stable.
                    val rawPlaying = audio.isMusicActive
                    if (rawPlaying != lastRawPlaying) { lastRawPlaying = rawPlaying; rawSince = now }
                    if (rawPlaying != playingStable && now - rawSince >= 1500) {
                        playingStable = rawPlaying; playbackFlips++
                    }
                    val playing = playingStable
                    val hit = if (talkRequested) WakeHit("push-to-talk", false) else wake.process(f, playing, now)
                    if (hit != null) {
                        val ptt = talkRequested
                        talkRequested = false
                        val tail = ring.readLast(AudioConfig.POST_WAKE_TAIL_SAMPLES)
                        val speaking = recentProb.count { it >= 0.5f } >= 2
                        HeyLog.i("voice: wake '${hit.keyword}'${if (hit.soft) " (soft, verifying)" else ""} (playing=$playing, speech continuing=$speaking)")
                        val d = eos.beginCapture(if (ptt) ShortArray(0) else tail, speaking)
                        if (hit.soft) {
                            // Only "TV" matched: ask Whisper whether the last ~1.8 s said "hey TV"
                            // before beeping/ducking. Capture keeps running meanwhile.
                            val clip = ring.readLast(VERIFY_SAMPLES)
                            verify = verifier.submit<Boolean> { verifyWake(clip) }
                            verifyAnnounced = false
                            pendingEarcon = d.shouldPlayStartEarcon
                        } else {
                            verify = null
                            duckVolume()
                            if (d.shouldPlayStartEarcon) beep(ToneGenerator.TONE_PROP_BEEP)
                        }
                        state = "capturing"
                        updateNotification("Listening…")
                    }
                } else {
                    val v = verify
                    if (v != null && v.isDone && !verifyAnnounced) {
                        verifyAnnounced = true
                        if (runCatching { v.get() }.getOrDefault(false)) {
                            duckVolume()
                            if (pendingEarcon && eos.phase == EndOfSpeechDetector.Phase.AWAITING_SPEECH) beep(ToneGenerator.TONE_PROP_BEEP)
                        } else {
                            HeyLog.i("voice: soft wake rejected")
                            eos.reset(); wake.reset(); verify = null; state = "listening"
                            updateNotification("Listening for \"hey tv\"")
                            continue
                        }
                    }
                    when (val o = eos.processChunk(chunk, prob)) {
                        is EndOfSpeechDetector.StepOutcome.Completed -> {
                            HeyLog.i("voice: captured ${o.clipDurationMs} ms (onset ${o.speechOnsetDelayMs} ms, max=${o.hitMaxDuration})")
                            wake.reset()
                            submit(o.pcmSamples, verify)
                            verify = null
                        }
                        is EndOfSpeechDetector.StepOutcome.CancelledNoSpeech -> {
                            HeyLog.i("voice: no speech after wake (${o.waitedMs} ms) - back to idle")
                            restoreVolume(); wake.reset(); verify = null; state = "listening"
                            updateNotification("Listening for \"hey tv\"")
                        }
                        is EndOfSpeechDetector.StepOutcome.Listening -> Unit
                    }
                }
            }
        } finally {
            runCatching { rec.stop() }; rec.release()
            wake.release(); vad.release()
        }
    }

    /** Whisper check for a soft ("TV"-only) wake. */
    private fun verifyWake(clip: ShortArray): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        // No prompt here: a "Hey TV." prompt would bias Whisper into hearing it.
        val text = runCatching { WhisperClient(prefs).transcribe(clip, prompt = "") }
            .onFailure { HeyLog.w("voice: verify STT failed", it) }.getOrDefault("")
        // Said quickly, "hey TV" can come back as "ITV" / "a TV": accept those only at the very end
        // of the clip (the keyword fired there), never mid-sentence like "the new TV".
        val ok = WAKE_TEXT_RE.containsMatchIn(text) || WAKE_END_RE.containsMatchIn(text)
        HeyLog.i("voice: verify \"$text\" -> ${if (ok) "accept" else "reject"} (${SystemClock.elapsedRealtime() - t0} ms)")
        return ok
    }

    private fun submit(pcm: ShortArray, verified: Future<Boolean>? = null) {
        busy = true
        state = "transcribing"
        updateNotification("Working…")
        worker.execute {
            try {
                if (verified != null && !runCatching { verified.get() }.getOrDefault(false)) {
                    HeyLog.i("voice: soft wake rejected; dropping ${pcm.size / 16} ms clip"); return@execute
                }
                val t0 = SystemClock.elapsedRealtime()
                val raw = runCatching { WhisperClient(prefs).transcribe(pcm, Hints.prompt(this, prefs)) }
                    .onFailure { HeyLog.w("voice: STT failed", it) }.getOrNull()
                // The clip can start with the tail of the wake phrase ("TV, play Iron Man").
                val text = raw?.replace(WAKE_PREFIX_RE, "")?.trim()
                restoreVolume()
                val sttMs = SystemClock.elapsedRealtime() - t0
                lastHeard = text.orEmpty()
                if (text.isNullOrBlank()) { beep(ToneGenerator.TONE_PROP_NACK); return@execute }
                HeyLog.i("voice: heard \"$raw\" -> \"$text\" (STT $sttMs ms)")
                val speaker = Speaker.get(this)
                // A Remote sends the command to the Player it controls; a Player runs it here.
                val sink: CommandSink? = if (prefs.isRemote) Targets.selected(prefs)?.let { RemoteClient(it) }
                    else CinemaAccessibilityService.instance?.router
                if (sink == null) {
                    HeyLog.w(if (prefs.isRemote) "voice: no TV paired" else "voice: accessibility driver is off")
                    if (prefs.isRemote) speaker.say("Pick a TV in the Hey TV app first.") { if (!it) beep(ToneGenerator.TONE_PROP_NACK) }
                    else beep(ToneGenerator.TONE_PROP_NACK)
                    return@execute
                }
                state = "executing"
                updateNotification("\"$text\"")
                val r = runBlocking { sink.handleText(text) { ack -> speaker.say(ack) } }
                lastResult = (if (r.ok) "OK " else "FAIL ") + r.message
                if (prefs.isRemote) dev.shirazi.heytv.memory.TurnLog.add(this, org.json.JSONObject().put("raw", raw).put("heard", text)
                    .put("tv", Targets.selected(prefs)?.name).put("ok", r.ok).put("message", r.message).put("speech", r.speech))
                HeyLog.i("voice: ${lastResult}")
                val speech = r.speech
                if (speech != null) {
                    speaker.say(speech) { spoke ->
                        if (!spoke && !r.ok) beep(ToneGenerator.TONE_PROP_NACK)
                        // A question ("Which season and episode?"): listen for the answer right away.
                        if (r.expectReply) talkRequested = true
                    }
                } else if (!r.ok) beep(ToneGenerator.TONE_PROP_NACK)
            } finally {
                busy = false
                state = "listening"
                updateNotification("Listening for \"hey tv\"")
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun tuning() = WakeTuning(prefs.wakeBoost, prefs.wakeThreshold, prefs.wakePlaybackBoost, prefs.wakeSoftThreshold)

    @Synchronized
    private fun duckVolume() {
        if (prefs.duckPercent <= 0 || savedVolume >= 0) return
        val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val target = (audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * prefs.duckPercent / 100).coerceAtLeast(1)
        if (cur > target) {
            savedVolume = cur
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
    }

    @Synchronized
    private fun restoreVolume() {
        if (savedVolume >= 0) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
            savedVolume = -1
        }
    }

    private fun beep(tone: Int) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
            tg.startTone(tone, 150)
            Thread { Thread.sleep(400); tg.release() }.start()
        }
    }

    private fun notification(text: String): Notification {
        fun pi(action: String, code: Int) = PendingIntent.getService(this, code,
            Intent(this, VoiceService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Hey TV")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Talk", pi(ACTION_TALK, 1)).build())
            .addAction(Notification.Action.Builder(null, "Stop", pi(ACTION_STOP, 2)).build())
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text)) }
    }

    companion object {
        const val ACTION_START = "dev.shirazi.heytv.voice.START"
        const val ACTION_STOP = "dev.shirazi.heytv.voice.STOP"
        const val ACTION_TALK = "dev.shirazi.heytv.voice.TALK"
        const val ACTION_CANCEL = "dev.shirazi.heytv.voice.CANCEL"
        private const val CHANNEL = "voice"
        private const val NOTIF_ID = 7
        private const val VERIFY_SAMPLES = AudioConfig.SAMPLE_RATE_HZ * 18 / 10
        private val WAKE_TEXT_RE = Regex("(?i)\\b(hey|hay|hi|okay)\\W*(tv|t\\.\\s?v\\b|tee\\W?vee)")
        private val WAKE_END_RE = Regex("(?i)(^|[^a-z])(itv|atv|a tv|a\\.t\\.v|eh,? tv)\\W*$")
        private val WAKE_PREFIX_RE = Regex("(?i)^\\W*((hey|hay|hi|he|a)\\W*)?(itv|atv|a\\.t\\.v\\.?|tv|t\\.\\s?v\\.?|tee\\W?vee)(?![a-z])\\W*")

        @Volatile var instance: VoiceService? = null
            private set
        @Volatile var state: String = "off"
            private set
        @Volatile var lastHeard: String = ""
            private set
        @Volatile var lastResult: String = ""
            private set

        @Volatile var frames: Long = 0
        @Volatile var playbackFlips: Int = 0
        private var debugTrail = 0
        private val debugPcm = java.io.ByteArrayOutputStream()
        /** The frames the live loop processed during the last injection (+1.3 s), as PCM16 LE. */
        fun lastInjectPcm(): ShortArray {
            val b = synchronized(debugPcm) { debugPcm.toByteArray() }
            return ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xff) or (b[2 * it + 1].toInt() shl 8)).toShort() }
        }
        /** Highest VAD probability since last read via [takePeakVad]. */
        @Volatile var peakVad: Float = 0f
        fun takePeakVad(): Float = peakVad.also { peakVad = 0f }
        fun injectPending(): Int = injectQueue.size

        private val injectQueue = LinkedBlockingQueue<ShortArray>()

        /** Queue 16 kHz mono PCM to replace live mic frames (testing without a microphone). */
        fun inject(pcm: ShortArray) {
            var i = 0
            while (i < pcm.size) {
                val c = ShortArray(AudioConfig.CHUNK_SAMPLES)
                System.arraycopy(pcm, i, c, 0, minOf(c.size, pcm.size - i))
                injectQueue.add(c)
                i += c.size
            }
        }

        /** Tapping the mic again: cancel the capture, or the command the TV is working on. */
        fun cancel(ctx: Context) {
            if (instance != null) ctx.startService(Intent(ctx, VoiceService::class.java).setAction(ACTION_CANCEL))
        }

        fun talk(ctx: Context) {
            val i = Intent(ctx, VoiceService::class.java).setAction(ACTION_TALK)
            // Not running yet (a Remote's Talk button): start it as the foreground service it is.
            if (instance == null) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }
}
