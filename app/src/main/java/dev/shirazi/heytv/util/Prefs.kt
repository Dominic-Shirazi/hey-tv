// SharedPreferences-backed settings: LLM endpoint/key, control-server token, CinemaHQ profile name,
// and per-provider reliability scores used to rank sources ("least buffering" beats resolution).
// Secrets live only on the device (entered in the app or pushed via the /config endpoint).

package dev.shirazi.heytv.util

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

class Prefs(context: Context) {
    private val app = context.applicationContext
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("heytv", Context.MODE_PRIVATE)

    var llmBaseUrl: String
        get() = sp.getString("llm_base_url", "http://192.168.0.203:8081/v1")!!
        set(v) = sp.edit().putString("llm_base_url", v.trim().trimEnd('/')).apply()

    var llmModel: String
        get() = sp.getString("llm_model", "bonsai2-27b")!!
        set(v) = sp.edit().putString("llm_model", v.trim()).apply()

    var llmApiKey: String
        get() = sp.getString("llm_api_key", "")!!
        set(v) = sp.edit().putString("llm_api_key", v.trim()).apply()

    var profileName: String
        get() = sp.getString("profile_name", "Main Profile")!!
        set(v) = sp.edit().putString("profile_name", v.trim()).apply()

    var serverPort: Int
        get() = sp.getInt("server_port", 8765)
        set(v) = sp.edit().putInt("server_port", v).apply()

    /** Bearer token for the LAN control server; generated once. */
    val serverToken: String
        get() {
            sp.getString("server_token", null)?.let { return it }
            val bytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
            val tok = bytes.joinToString("") { "%02x".format(it) }
            sp.edit().putString("server_token", tok).apply()
            return tok
        }

    // ---- voice (M2) ----

    /** Whisper Unchained OpenAI-compatible base (Head-PC). Emulator: http://10.0.2.2:5000/v1 */
    var sttBaseUrl: String
        get() = sp.getString("stt_base_url", "http://192.168.0.2:5000/v1")!!
        set(v) = sp.edit().putString("stt_base_url", v.trim().trimEnd('/')).apply()

    var sttApiKey: String
        get() = sp.getString("stt_api_key", "")!!
        set(v) = sp.edit().putString("stt_api_key", v.trim()).apply()

    var wakeBoost: Float
        get() = sp.getFloat("wake_boost", 1.0f)
        set(v) = sp.edit().putFloat("wake_boost", v).apply()

    var wakeThreshold: Float
        get() = sp.getFloat("wake_threshold", 0.20f)
        set(v) = sp.edit().putFloat("wake_threshold", v).apply()

    var wakePlaybackBoost: Float
        get() = sp.getFloat("wake_playback_boost", 0.12f)
        set(v) = sp.edit().putFloat("wake_playback_boost", v).apply()

    /** Soft "TV"-only trigger threshold (Whisper-verified); 0 disables. */
    var wakeSoftThreshold: Float
        get() = sp.getFloat("wake_soft_threshold", 0.15f)
        set(v) = sp.edit().putFloat("wake_soft_threshold", v).apply()

    /** Media volume (percent of max) while listening after a wake; 0 = don't duck. */
    var duckPercent: Int
        get() = sp.getInt("duck_percent", 15)
        set(v) = sp.edit().putInt("duck_percent", v.coerceIn(0, 100)).apply()

    // ---- talk-back (Voicebox on Head-PC, reachable on LAN and Tailscale) ----

    /** Emulator: http://10.0.2.2:17493 */
    var ttsBaseUrl: String
        get() = sp.getString("tts_base_url", "http://192.168.0.2:17493")!!
        set(v) = sp.edit().putString("tts_base_url", v.trim().trimEnd('/')).apply()

    /**
     * Voicebox profile: "Coach (original sample)" (chatterbox_turbo). The older "Coach" profile
     * (b4305887…) has a sample take that Chatterbox sometimes replays instead of the line, so a
     * stored copy of that id is swapped for the new one.
     */
    var ttsProfileId: String
        get() = sp.getString("tts_profile_id", COACH_PROFILE)!!.let { if (it == OLD_COACH_PROFILE) COACH_PROFILE else it }
        set(v) = sp.edit().putString("tts_profile_id", v.trim()).apply()

    // ---- role: a Player drives CinemaHQ on its own screen; a Remote listens and sends commands ----

    /** "player", "remote", or "" before the first-run choice. */
    var role: String
        get() = sp.getString("role", "")!!
        set(v) = sp.edit().putString("role", v).apply()

    val isRemote get() = role == ROLE_REMOTE

    /** Name players announce on the network ("Living room"). */
    var deviceName: String
        get() = sp.getString("device_name", "")!!
        set(v) = sp.edit().putString("device_name", v.trim()).apply()

    /** [deviceName], else the name set in the system's settings (Shields: "SCREEN"), else the model. */
    val displayName: String
        get() = deviceName.ifBlank {
            runCatching { android.provider.Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
        }

    /** Start the wake-word listener whenever the accessibility service comes up (boot included). */
    var voiceAutostart: Boolean
        get() = sp.getBoolean("voice_autostart", false)
        set(v) = sp.edit().putBoolean("voice_autostart", v).apply()

    /** Remote: paired players as a JSON array of {name, host, port, token}. */
    var targetsJson: String
        get() = sp.getString("targets", "[]")!!
        set(v) = sp.edit().putString("targets", v).apply()

    /** Remote: "host:port" of the player commands go to. */
    var selectedTarget: String
        get() = sp.getString("selected_target", "")!!
        set(v) = sp.edit().putString("selected_target", v).apply()

    var talkBack: Boolean
        get() = sp.getBoolean("talk_back", true)
        set(v) = sp.edit().putBoolean("talk_back", v).apply()

    /** "show|season|episode" last started, so "next episode" survives a service restart. */
    var lastEpisode: String
        get() = sp.getString("last_episode", "")!!
        set(v) = sp.edit().putString("last_episode", v).apply()

    /** "provider|label" of the source last started, so next_source survives a service restart. */
    var lastSource: String
        get() = sp.getString("last_source", "")!!
        set(v) = sp.edit().putString("last_source", v).apply()

    /** TMDB key (API Read Access Token or v3 API key) for title lookups; blank = off. */
    var tmdbKey: String
        get() = sp.getString("tmdb_key", "")!!
        set(v) = sp.edit().putString("tmdb_key", v.trim()).apply()

    // ---- sports ----

    /** Teams that win a tie ("the ducks" = Oregon, not Anaheim). Comma-separated display names. */
    var favoriteTeams: List<String>
        get() = sp.getString("favorite_teams", "Oregon Ducks")!!.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("favorite_teams", v.joinToString(",")).apply()

    /** "Today" and game times are in this zone. */
    var homeZone: String
        get() = sp.getString("home_zone", "America/Los_Angeles")!!
        set(v) = sp.edit().putString("home_zone", v.trim()).apply()

    // ---- provider reliability (name without quality suffix, e.g. "HdHub") ----

    fun providerScore(provider: String): Float = sp.getFloat("prov_$provider", 0f)

    fun recordProvider(provider: String, delta: Float) {
        val now = (providerScore(provider) + delta).coerceIn(-5f, 5f)
        sp.edit().putFloat("prov_$provider", now).apply()
        HeyLog.i("provider '$provider' score -> %.2f".format(now))
    }

    fun providerScores(): Map<String, Float> =
        sp.all.filterKeys { it.startsWith("prov_") }
            .mapNotNull { (k, v) -> (v as? Float)?.let { k.removePrefix("prov_") to it } }
            .toMap()

    companion object {
        const val ROLE_PLAYER = "player"
        const val ROLE_REMOTE = "remote"
        const val COACH_PROFILE = "be41faf4-44b3-4ead-9c7e-495c04239c64"
        private const val OLD_COACH_PROFILE = "b4305887-e690-4a54-b047-ba1bd10f2c06"
    }
}
