// Where a spoken or typed command goes: the CinemaHQ driver on this device (a Player), or a
// paired Player over the network (this device is a Remote). Voice and the UI only see this.

package dev.shirazi.heytv.command

interface CommandSink {
    /** Runs [text] end to end. [ack] hears the acknowledgement to speak while the work runs. */
    suspend fun handleText(text: String, ack: ((String) -> Unit)? = null): CommandResult
}
