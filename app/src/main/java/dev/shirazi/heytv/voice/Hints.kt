// Words to prime Whisper with: the titles and names this household actually says (from the
// Player's memory), so an accent or a fast "Grumpier Old Men" lands on the right words.
// Cached for 10 minutes; refreshed in the background so a turn never waits for it.

package dev.shirazi.heytv.voice

import android.content.Context
import dev.shirazi.heytv.memory.Memory
import dev.shirazi.heytv.remote.RemoteClient
import dev.shirazi.heytv.remote.Targets
import dev.shirazi.heytv.util.Prefs
import java.util.concurrent.Executors

object Hints {
    @Volatile private var words: List<String> = emptyList()
    @Volatile private var fetchedAt = 0L
    @Volatile private var forTarget = ""
    private val exec = Executors.newSingleThreadExecutor()

    /** Whisper prompt: the usual command examples plus this household's titles and names. */
    fun prompt(ctx: Context, prefs: Prefs): String {
        refreshIfStale(ctx, prefs)
        val w = words
        return if (w.isEmpty()) WhisperClient.PROMPT else WhisperClient.PROMPT + " " + w.joinToString(", ") + "."
    }

    fun refreshIfStale(ctx: Context, prefs: Prefs) {
        val key = if (prefs.isRemote) Targets.selected(prefs)?.key.orEmpty() else "local"
        if (key == forTarget && System.currentTimeMillis() - fetchedAt < 600_000) return
        fetchedAt = System.currentTimeMillis(); forTarget = key
        exec.execute {
            words = if (prefs.isRemote) Targets.selected(prefs)?.let { RemoteClient(it).hints() }.orEmpty()
                else Memory.get(ctx).hints()
        }
    }
}
