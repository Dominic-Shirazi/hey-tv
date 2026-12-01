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
