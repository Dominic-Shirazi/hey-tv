// In-memory ring-buffer log shared by the driver, the command router and the server, so the app
// screen and the /log endpoint can show what the last command actually did.

package dev.shirazi.heytv.util

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object HeyLog {
    private const val TAG = "HeyTV"
    private const val MAX = 400
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val listeners = mutableListOf<() -> Unit>()

    @Synchronized
    fun i(msg: String) {
        Log.i(TAG, msg)
        lines.addLast("${fmt.format(Date())} $msg")
        while (lines.size > MAX) lines.removeFirst()
        listeners.toList().forEach { runCatching { it() } }
    }

    fun w(msg: String, t: Throwable? = null) {
        Log.w(TAG, msg, t)
        i("WARN $msg${t?.let { ": ${it.javaClass.simpleName}: ${it.message}" } ?: ""}")
    }

    @Synchronized
    fun tail(n: Int = 80): List<String> = lines.toList().takeLast(n)

    @Synchronized
    fun addListener(l: () -> Unit) { listeners += l }

    @Synchronized
    fun removeListener(l: () -> Unit) { listeners -= l }
}
