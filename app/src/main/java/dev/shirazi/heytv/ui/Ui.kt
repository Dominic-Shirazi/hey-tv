// Small view kit for the Hey TV screens: one dark palette, rounded surfaces, pill tabs, round
// control buttons and the big mic button. Everything focusable gets a visible focus ring so the
// screens work with a TV remote's D-pad as well as touch.

package dev.shirazi.heytv.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

object Palette {
    const val BG = 0xFF0E1015.toInt()
    const val SURFACE = 0xFF181B22.toInt()
    const val SURFACE_2 = 0xFF222631.toInt()
    const val LINE = 0xFF2C3140.toInt()
    const val TEXT = 0xFFF3F5F9.toInt()
    const val MUTED = 0xFF98A1B3.toInt()
    const val ACCENT = 0xFF5B8CFF.toInt()
    const val ACCENT_2 = 0xFF9A6BFF.toInt()
    const val OK = 0xFF3DDC97.toInt()
    const val WARN = 0xFFFFB44C.toInt()
    const val BAD = 0xFFFF6B6B.toInt()
}

class Ui(val ctx: Context) {
    fun dp(v: Number): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    fun shape(color: Int, radiusDp: Number, strokeColor: Int? = null, strokeDp: Number = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            strokeColor?.let { setStroke(dp(strokeDp), it) }
        }

    /** Background with a pressed ripple and an accent ring when focused (D-pad). */
    fun pressable(color: Int, radiusDp: Number, strokeColor: Int? = null): Drawable {
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(color, radiusDp, Palette.ACCENT, 3))
            addState(intArrayOf(), shape(color, radiusDp, strokeColor))
        }
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), states, shape(Color.WHITE, radiusDp))
    }

    fun column(padDp: Number = 0) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp))
    }

    fun row(gravity: Int = Gravity.CENTER_VERTICAL) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
    }

    fun text(t: CharSequence, sizeSp: Float = 15f, color: Int = Palette.TEXT, bold: Boolean = false) = TextView(ctx).apply {
        text = t
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(0f, 1.1f)
    }

    fun caps(t: String) = text(t.uppercase(), 12f, Palette.MUTED, bold = true).apply { letterSpacing = 0.08f }

    fun card(padDp: Number = 18) = column(padDp).apply { background = shape(Palette.SURFACE, 20) }

    fun primaryButton(label: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = label
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(20), dp(14), dp(20), dp(14))
        background = pressable(Palette.ACCENT, 14)
        isFocusable = true; isClickable = true
        setOnClickListener { onClick() }
    }

    fun secondaryButton(label: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(Palette.TEXT)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        background = pressable(Palette.SURFACE_2, 14)
        isFocusable = true; isClickable = true
        setOnClickListener { onClick() }
    }

    fun linkButton(label: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(Palette.ACCENT)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = pressable(Color.TRANSPARENT, 12)
        isFocusable = true; isClickable = true
        setOnClickListener { onClick() }
    }

    /** Pill tab (the TV picker). */
    fun chip(label: String, selected: Boolean, onClick: () -> Unit) = TextView(ctx).apply {
        text = label
        textSize = 15f
        setTextColor(if (selected) Color.WHITE else Palette.TEXT)
        if (selected) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(18), dp(10), dp(18), dp(10))
        background = pressable(if (selected) Palette.ACCENT else Palette.SURFACE, 22, if (selected) null else Palette.LINE)
        isFocusable = true; isClickable = true
        setOnClickListener { onClick() }
    }

    /** A drawn icon on a pressable background. */
    fun iconButton(icon: Icon, bg: Int, radiusDp: Number, iconDp: Number, desc: String, iconColor: Int = Palette.TEXT, onClick: () -> Unit) =
        android.widget.ImageView(ctx).apply {
            setImageDrawable(IconDrawable(icon, iconColor, dp(iconDp)))
            scaleType = android.widget.ImageView.ScaleType.CENTER
            background = pressable(bg, radiusDp)
            isFocusable = true; isClickable = true
            contentDescription = desc
            setOnClickListener { onClick() }
        }

    /** Round control button with an icon and a small caption under it. */
    fun roundControl(icon: Icon, caption: String, onClick: () -> Unit): LinearLayout = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(iconButton(icon, Palette.SURFACE_2, 32, 24, caption, onClick = onClick), LinearLayout.LayoutParams(dp(60), dp(60)))
        addView(text(caption, 12f, Palette.MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    fun input(hint: String, value: String = "", password: Boolean = false, number: Boolean = false) = EditText(ctx).apply {
        this.hint = hint
        setText(value)
        setSingleLine()
        textSize = 15f
        setTextColor(Palette.TEXT)
        setHintTextColor(0xFF6B7385.toInt())
        setPadding(dp(16), dp(13), dp(16), dp(13))
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(Palette.SURFACE_2, 14, Palette.ACCENT, 2))
            addState(intArrayOf(), shape(Palette.SURFACE_2, 14, Palette.LINE))
        }
        inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            number -> InputType.TYPE_CLASS_NUMBER
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
    }

    fun toggle(label: String, sub: String?, on: Boolean, onChange: (Boolean) -> Unit): LinearLayout = row().apply {
        setPadding(0, dp(10), 0, dp(10))
        val texts = column().apply {
            addView(text(label, 15f))
            sub?.let { addView(text(it, 13f, Palette.MUTED)) }
        }
        addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        @Suppress("UseSwitchCompatOrMaterialCode")
        addView(Switch(ctx).apply {
            isChecked = on
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Color.WHITE, 0xFFB8BFCC.toInt()))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Palette.ACCENT, Palette.LINE))
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
    }

    /** A status line: coloured dot, text, optional action on the right. */
    fun statusRow(ok: Boolean, label: String, action: String? = null, onAction: (() -> Unit)? = null): LinearLayout = row().apply {
        setPadding(0, dp(8), 0, dp(8))
        addView(View(ctx).apply { background = shape(if (ok) Palette.OK else Palette.WARN, 6) }, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(12) })
        addView(text(label, 15f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (action != null && onAction != null) addView(linkButton(action, onAction))
    }

    fun divider() = View(ctx).apply { setBackgroundColor(Palette.LINE) }.also {
        it.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = dp(8); bottomMargin = dp(8) }
    }

    fun space(hDp: Number) = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, dp(hDp)) }

    fun lp(w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, top: Number = 0, bottom: Number = 0) =
        LinearLayout.LayoutParams(w, h).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
}

/** The big round talk button; [setState] switches label/colours and pulses while listening. */
class MicButton(ctx: Context, private val ui: Ui, sizeDp: Int = 168, onClick: () -> Unit) : FrameLayout(ctx) {
    private val ring = View(ctx)
    private val face = android.widget.ImageView(ctx)
    private var pulse: ObjectAnimator? = null

    init {
        val size = ui.dp(sizeDp)
        ring.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x335B8CFF) }
        addView(ring, LayoutParams(size, size, Gravity.CENTER))
        face.apply {
            setImageDrawable(IconDrawable(Icon.MIC, Color.WHITE, ui.dp(sizeDp * 0.32f)))
            scaleType = android.widget.ImageView.ScaleType.CENTER
            isFocusable = true; isClickable = true
            contentDescription = "Talk"
            setOnClickListener { onClick() }
        }
        addView(face, LayoutParams(ui.dp(sizeDp * 0.79f), ui.dp(sizeDp * 0.79f), Gravity.CENTER))
        setState(listening = false, busy = false)
        layoutParams = ViewGroup.LayoutParams(size, size)
    }

    fun setState(listening: Boolean, busy: Boolean) {
        val colors = when {
            listening -> intArrayOf(0xFFFF5C8A.toInt(), 0xFFFF8A5B.toInt())
            busy -> intArrayOf(Palette.SURFACE_2, Palette.SURFACE_2)
            else -> intArrayOf(Palette.ACCENT, Palette.ACCENT_2)
        }
        val g = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply { shape = GradientDrawable.OVAL }
        val focused = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply { shape = GradientDrawable.OVAL; setStroke(ui.dp(4), Color.WHITE) }
        face.background = RippleDrawable(ColorStateList.valueOf(0x44FFFFFF),
            StateListDrawable().apply { addState(intArrayOf(android.R.attr.state_focused), focused); addState(intArrayOf(), g) }, null)
        if (listening && pulse == null) {
            pulse = ObjectAnimator.ofFloat(ring, "alpha", 1f, 0.25f).apply {
                duration = 650; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
            }
            ring.animate().scaleX(1.08f).scaleY(1.08f).setDuration(300).start()
        } else if (!listening && pulse != null) {
            pulse?.cancel(); pulse = null
            ring.alpha = 1f
            ring.animate().scaleX(0.9f).scaleY(0.9f).setDuration(300).start()
        }
    }
}

/** A round TV-remote D-pad: four arrows around an OK button. [onKey] gets up/down/left/right/select. */
class DPad(ctx: Context, ui: Ui, sizeDp: Int = 236, onKey: (String) -> Unit) : FrameLayout(ctx) {
    init {
        val size = ui.dp(sizeDp)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.SURFACE); setStroke(ui.dp(1), Palette.LINE) }
        val arrow = ui.dp(sizeDp * 0.3f)
        fun add(icon: Icon, key: String, g: Int) = addView(ui.iconButton(icon, Color.TRANSPARENT, sizeDp * 0.15f, sizeDp * 0.14f, key) { onKey(key) },
            LayoutParams(arrow, arrow, g))
        add(Icon.UP, "up", Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        add(Icon.DOWN, "down", Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        add(Icon.LEFT, "left", Gravity.START or Gravity.CENTER_VERTICAL)
        add(Icon.RIGHT, "right", Gravity.END or Gravity.CENTER_VERTICAL)
        val ok = ui.dp(sizeDp * 0.38f)
        addView(TextView(ctx).apply {
            text = "OK"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Palette.TEXT)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = ui.pressable(Palette.SURFACE_2, sizeDp * 0.19f)
            isFocusable = true; isClickable = true; contentDescription = "OK"
            setOnClickListener { onKey("select") }
        }, LayoutParams(ok, ok, Gravity.CENTER))
        layoutParams = ViewGroup.LayoutParams(size, size)
    }
}
