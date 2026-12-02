// SharedPreferences-backed settings: LLM endpoint/key, control-server token, CinemaHQ profile name,
// and per-provider reliability scores used to rank sources ("least buffering" beats resolution).
// Secrets live only on the device (entered in the app or pushed via the /config endpoint).

package dev.shirazi.heytv.util

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

class Prefs(context: Context) {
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

    /** Voicebox profile: "Coach" (chatterbox_turbo). */
    var ttsProfileId: String
        get() = sp.getString("tts_profile_id", "b4305887-e690-4a54-b047-ba1bd10f2c06")!!
        set(v) = sp.edit().putString("tts_profile_id", v.trim()).apply()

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
}
