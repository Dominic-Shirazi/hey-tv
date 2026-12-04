// HeyTV talking to its own box over network ADB (localhost:5555, already on for the Shields).
// Android 11 doesn't let an accessibility service press remote-control keys or force-stop
// another app; ADB's shell can. Used for: real OK/arrow key presses (Al Jazeera's React Native
// buttons only react to those), and fully stopping the previous media app when switching.
//
// The first connection makes the TV ask "Allow USB debugging?" for HeyTV's key: someone accepts
// it once (tick "Always allow"). Only fixed commands are ever sent (input keyevent, am force-stop).

package dev.shirazi.heytv.util

import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File

object SelfAdb {
    @Volatile private var lastFail = 0L
    @Volatile var ok: Boolean? = null
        private set

    private fun keys(ctx: Context): AdbKeyPair {
        val dir = File(ctx.applicationContext.filesDir, "adb").apply { mkdirs() }
        val priv = File(dir, "adbkey"); val pub = File(dir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        return AdbKeyPair.read(priv, pub)
    }

    /** Runs [cmd] on this device's own ADB shell; null if ADB isn't reachable/authorised. */
    @Synchronized fun shell(ctx: Context, cmd: String): String? {
        // After a failure, don't keep knocking (and don't re-pop the TV prompt) for 30 s.
        if (System.currentTimeMillis() - lastFail < 30_000) return null
        return runCatching {
            Dadb.create("localhost", 5555, keys(ctx)).use { it.shell(cmd).allOutput }
        }.onSuccess { ok = true }.onFailure {
            ok = false; lastFail = System.currentTimeMillis()
            HeyLog.w("self-adb: '$cmd' failed (${it.javaClass.simpleName}: ${it.message})")
        }.getOrNull()
    }

    fun key(ctx: Context, keycode: Int): Boolean = shell(ctx, "input keyevent $keycode") != null

    fun forceStop(ctx: Context, pkg: String): Boolean = shell(ctx, "am force-stop $pkg") != null
}
