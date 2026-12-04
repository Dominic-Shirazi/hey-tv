// Hey TV's own (invisible) keyboard. A keyboard always gets a direct connection to whichever
// text box has focus, so when it's the selected keyboard the driver can type into fields that
// ignore injected text (CinemaHQ's Compose search box on Samsung DeX). Same idea as ADBKeyBoard
// and Mobilerun's Portal keyboard. Only needed on phone players; it shows no keys of its own.

package dev.shirazi.heytv.input

import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.inputmethod.EditorInfo
import dev.shirazi.heytv.util.HeyLog

class HeyTvIme : InputMethodService() {
    override fun onCreate() { super.onCreate(); instance = this }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    /** No on-screen keys: nobody types on a TV box. */
    override fun onCreateInputView(): View? = null
    override fun onEvaluateFullscreenMode() = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editing = attribute?.packageName
    }

    override fun onFinishInput() { editing = null; super.onFinishInput() }

    companion object {
        @Volatile var instance: HeyTvIme? = null
            private set
        /** Package of the app whose text box is being edited right now (null = none). */
        @Volatile var editing: String? = null
            private set

        /** Replaces the focused text box's contents with [text]. False if no box is connected. */
        fun type(text: String): Boolean {
            val ic = instance?.currentInputConnection ?: return false
            ic.beginBatchEdit()
            ic.performContextMenuAction(android.R.id.selectAll)
            ic.commitText(text, 1)
            ic.endBatchEdit()
            HeyLog.i("keyboard: typed '$text' into $editing")
            return true
        }
    }
}
