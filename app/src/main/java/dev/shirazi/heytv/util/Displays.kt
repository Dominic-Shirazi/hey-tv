// Samsung DeX: a phone Player shows its apps on the TV through a separate "Desktop" display
// (display 2 on the S21), not on its own screen. When DeX is up, Hey TV opens apps there,
// maximised, reads their windows there and aims its taps there. Without DeX (Shields, or a phone
// that's just mirroring) everything stays on the default display.

package dev.shirazi.heytv.util

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo

object Displays {
    /** The DeX desktop display, or null when DeX isn't running. */
    fun dex(ctx: Context): Int? {
        // Apps aren't shown DeX's "Desktop" display, but the accessibility service sees its
        // windows (the DeX launcher, taskbar, apps): take the display they're on.
        val svc = (ctx as? AccessibilityService) ?: dev.shirazi.heytv.driver.CinemaAccessibilityService.instance
        if (svc != null && Build.VERSION.SDK_INT >= 30) {
            runCatching {
                val all = svc.windowsOnAllDisplays
                for (i in 0 until all.size()) {
                    val id = all.keyAt(i)
                    if (id == Display.DEFAULT_DISPLAY) continue
                    if (all.valueAt(i).any { w -> runCatching { w.root?.packageName?.toString() }.getOrNull()?.contains("desktoplauncher") == true }) return id
                }
            }
        }
        return runCatching {
            ctx.getSystemService(DisplayManager::class.java).displays
                .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.name.equals("Desktop", true) }?.displayId
        }.getOrNull()
    }

    /** Test hook: force gestures to a given display (null = automatic). */
    @Volatile var gestureOverride: Int? = null

    /** Where apps should open and taps should land: DeX when it's up, else the default display. */
    fun target(ctx: Context): Int = gestureOverride ?: dex(ctx) ?: Display.DEFAULT_DISPLAY

    /** Starts [intent] on the target display; on DeX, maximised (full screen, not a window). */
    fun start(ctx: Context, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val d = dex(ctx)
        HeyLog.i("launch ${intent.component?.packageName ?: intent.`package`} on display ${d ?: 0}; displays: " +
            runCatching { ctx.getSystemService(DisplayManager::class.java).displays.joinToString { "${it.displayId}=${it.name}" } }.getOrDefault("?"))
        if (d == null) { ctx.startActivity(intent); return }
        val opts = ActivityOptions.makeBasic().setLaunchDisplayId(d)
        ctx.startActivity(intent, opts.toBundle())
        // DeX opens a window; press its title bar's "Maximize window" button so it fills the TV.
        val pkg = intent.component?.packageName ?: intent.`package`
        val svc = (ctx as? AccessibilityService) ?: dev.shirazi.heytv.driver.CinemaAccessibilityService.instance
        if (svc != null) Thread { maximize(svc, d, pkg) }.start()
    }

    /** Waits up to ~8 s for [pkg]'s DeX window and presses its Maximize button (once). */
    fun maximize(svc: AccessibilityService, display: Int, pkg: String?) {
        val end = System.currentTimeMillis() + 8000
        while (System.currentTimeMillis() < end) {
            val ws = windows(svc).filter { it.displayId == display }
            val app = ws.firstOrNull { w -> runCatching { w.root?.packageName?.toString() }.getOrNull() == pkg }
            if (app != null) {
                val bounds = android.graphics.Rect().also { app.getBoundsInScreen(it) }
                // Already full screen (DeX remembers): nothing to do.
                val full = ws.mapNotNull { w -> android.graphics.Rect().also { w.getBoundsInScreen(it) } }.maxByOrNull { it.width() * it.height() }
                if (full != null && bounds.width() >= full.width() - 4 && bounds.height() >= full.height() - 80) return
                val btn = ws.asSequence().mapNotNull { runCatching { it.root }.getOrNull() }
                    .flatMap { r -> r.findAccessibilityNodeInfosByViewId("com.android.systemui:id/maximize_window").asSequence() }
                    .firstOrNull { b -> android.graphics.Rect().also { b.getBoundsInScreen(it) }.let { r -> r.centerX() in bounds.left..bounds.right && r.centerY() in (bounds.top - 60)..(bounds.top + 60) } }
                if (btn != null) {
                    btn.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                    HeyLog.i("DeX: maximised $pkg"); return
                }
            }
            Thread.sleep(400)
        }
        HeyLog.w("DeX: couldn't maximise $pkg")
    }

    /** Application windows on every display, the target display's first. */
    fun windows(svc: AccessibilityService): List<AccessibilityWindowInfo> {
        val target = target(svc)
        if (Build.VERSION.SDK_INT >= 30) {
            val all = runCatching { svc.windowsOnAllDisplays }.getOrNull()
            if (all != null) {
                val out = ArrayList<AccessibilityWindowInfo>()
                all.get(target)?.let { out += it }
                for (i in 0 until all.size()) if (all.keyAt(i) != target) out += all.valueAt(i)
                return out
            }
        }
        return runCatching { svc.windows }.getOrDefault(emptyList())
    }
}
