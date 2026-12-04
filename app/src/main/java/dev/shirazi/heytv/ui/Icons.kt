// Simple drawn icons (no image assets; emoji glyphs render as coloured tiles on Samsung phones).
// Each is drawn in a 24x24 box scaled to the view, in the given colour.

package dev.shirazi.heytv.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

enum class Icon { BACK, PAUSE, PLAY, SOURCE, NEXT, SEND, MIC, GEAR, TV, PLUS, UP, DOWN, LEFT, RIGHT, HOME, STOP }

class IconDrawable(private val icon: Icon, color: Int, private val sizePx: Int) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; this.color = color
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = color }

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx

    override fun draw(c: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()) / 24f
        c.save()
        c.translate(b.exactCenterX() - 12 * s, b.exactCenterY() - 12 * s)
        c.scale(s, s)
        stroke.strokeWidth = 2.2f
        when (icon) {
            Icon.BACK -> c.drawPath(Path().apply {
                moveTo(9f, 6f); lineTo(4f, 11f); lineTo(9f, 16f)
                moveTo(4f, 11f); lineTo(14f, 11f); cubicTo(18f, 11f, 20f, 13.5f, 20f, 16f); lineTo(20f, 18f)
            }, stroke)
            Icon.PAUSE -> {
                c.drawRoundRect(RectF(6f, 5f, 10f, 19f), 1.5f, 1.5f, fill)
                c.drawRoundRect(RectF(14f, 5f, 18f, 19f), 1.5f, 1.5f, fill)
            }
            Icon.PLAY -> c.drawPath(Path().apply { moveTo(8f, 5f); lineTo(19f, 12f); lineTo(8f, 19f); close() }, fill.also { it.strokeJoin = Paint.Join.ROUND })
            Icon.SOURCE -> c.drawPath(Path().apply {
                // Swap arrows: "use a different source".
                moveTo(4f, 8f); lineTo(19f, 8f); moveTo(15.5f, 4.5f); lineTo(19f, 8f); lineTo(15.5f, 11.5f)
                moveTo(20f, 16f); lineTo(5f, 16f); moveTo(8.5f, 12.5f); lineTo(5f, 16f); lineTo(8.5f, 19.5f)
            }, stroke)
            Icon.NEXT -> {
                c.drawPath(Path().apply { moveTo(5f, 5f); lineTo(15f, 12f); lineTo(5f, 19f); close() }, fill)
                c.drawRoundRect(RectF(16f, 5f, 19f, 19f), 1.2f, 1.2f, fill)
            }
            Icon.SEND -> c.drawPath(Path().apply { moveTo(4f, 4.5f); lineTo(21f, 12f); lineTo(4f, 19.5f); lineTo(6.5f, 12f); close() }, fill)
            Icon.MIC -> {
                c.drawRoundRect(RectF(8.5f, 2.5f, 15.5f, 14.5f), 3.5f, 3.5f, fill)
                c.drawArc(RectF(5f, 6f, 19f, 17.5f), 0f, 180f, false, stroke)
                c.drawLine(12f, 17.5f, 12f, 21f, stroke)
                c.drawLine(8.5f, 21f, 15.5f, 21f, stroke)
            }
            Icon.GEAR -> {
                stroke.strokeWidth = 2f
                c.drawCircle(12f, 12f, 3f, stroke)
                for (i in 0 until 8) {
                    c.save(); c.rotate(i * 45f, 12f, 12f)
                    c.drawRoundRect(RectF(10.6f, 2.5f, 13.4f, 6f), 1f, 1f, fill)
                    c.restore()
                }
                c.drawCircle(12f, 12f, 6.8f, stroke)
            }
            Icon.TV -> {
                c.drawRoundRect(RectF(3f, 5f, 21f, 17f), 2.5f, 2.5f, stroke)
                c.drawLine(8f, 20.5f, 16f, 20.5f, stroke)
            }
            Icon.UP -> { stroke.strokeWidth = 2.6f; c.drawPath(Path().apply { moveTo(6f, 15f); lineTo(12f, 9f); lineTo(18f, 15f) }, stroke) }
            Icon.DOWN -> { stroke.strokeWidth = 2.6f; c.drawPath(Path().apply { moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f) }, stroke) }
            Icon.LEFT -> { stroke.strokeWidth = 2.6f; c.drawPath(Path().apply { moveTo(15f, 6f); lineTo(9f, 12f); lineTo(15f, 18f) }, stroke) }
            Icon.RIGHT -> { stroke.strokeWidth = 2.6f; c.drawPath(Path().apply { moveTo(9f, 6f); lineTo(15f, 12f); lineTo(9f, 18f) }, stroke) }
            Icon.HOME -> c.drawPath(Path().apply {
                moveTo(4f, 11f); lineTo(12f, 4f); lineTo(20f, 11f)
                moveTo(6.5f, 9.5f); lineTo(6.5f, 20f); lineTo(17.5f, 20f); lineTo(17.5f, 9.5f)
            }, stroke)
            Icon.STOP -> c.drawRoundRect(RectF(6.5f, 6.5f, 17.5f, 17.5f), 2f, 2f, fill)
            Icon.PLUS -> { c.drawLine(12f, 5f, 12f, 19f, stroke); c.drawLine(5f, 12f, 19f, 12f, stroke) }
        }
        c.restore()
    }

    override fun setAlpha(alpha: Int) { stroke.alpha = alpha; fill.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { stroke.colorFilter = cf; fill.colorFilter = cf }
    @Deprecated("Drawable API") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
