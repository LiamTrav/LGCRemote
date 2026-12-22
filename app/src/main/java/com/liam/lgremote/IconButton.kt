package com.liam.lgremote

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View

/** A button that draws a simple glyph (power, play, volume...) so it looks the same on every phone. */
class IconButton(ctx: Context, private val kind: Int, bg: Int) : View(ctx) {

    companion object {
        const val POWER = 0
        const val PLAY = 1
        const val PAUSE = 2
        const val STOP = 3
        const val REW = 4
        const val FF = 5
        const val VOL_UP = 6
        const val VOL_DOWN = 7
        const val MUTE = 8
        const val SETTINGS = 9
        const val ANTENNA = 10
        const val HEADPHONES = 11
        const val KEYBOARD = 12
        const val BACK = 13
        const val INPUT = 14
        const val HOME = 15
        const val INFO = 16
        const val SUBS = 17
        const val EXIT = 18
        const val GUIDE = 19
        const val CH_UP = 20
        const val CH_DOWN = 21
        const val UP = 22
        const val RIGHT = 23
        const val DOWN = 24
        const val LEFT = 25
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    /** Icons drawn from vector files; the other kinds are drawn by hand in onDraw. */
    private val icon: Drawable? = when (kind) {
        SETTINGS -> R.drawable.ic_settings
        ANTENNA -> R.drawable.ic_antenna
        BACK -> R.drawable.ic_back
        INPUT -> R.drawable.ic_input
        HOME -> R.drawable.ic_home
        INFO -> R.drawable.ic_info
        SUBS -> R.drawable.ic_subs
        EXIT -> R.drawable.ic_exit
        GUIDE -> R.drawable.ic_guide
        else -> 0
    }.let { if (it != 0) ctx.getDrawable(it)?.mutate() else null }
    private val oval = RectF()

    init {
        val shape = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = 10f * resources.displayMetrics.density
        }
        background = RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), shape, null)
        isClickable = true
    }

    private fun tri(c: Canvas, x: Float, cy: Float, s: Float, right: Boolean) {
        path.reset()
        path.moveTo(x, cy - s)
        path.lineTo(x, cy + s)
        path.lineTo(if (right) x + s * 1.5f else x - s * 1.5f, cy)
        path.close()
        c.drawPath(path, fill)
    }

    /** Speaker shape; the symbol (+, - or x) is drawn to its right. */
    private fun speaker(c: Canvas, cx: Float, cy: Float, s: Float, symbol: Int) {
        val x = cx - s * 0.1f
        path.reset()
        path.moveTo(x - 1.4f * s, cy - 0.5f * s)
        path.lineTo(x - 0.6f * s, cy - 0.5f * s)
        path.lineTo(x + 0.3f * s, cy - 1.1f * s)
        path.lineTo(x + 0.3f * s, cy + 1.1f * s)
        path.lineTo(x - 0.6f * s, cy + 0.5f * s)
        path.lineTo(x - 1.4f * s, cy + 0.5f * s)
        path.close()
        stroke.strokeWidth = s * 0.16f
        c.drawPath(path, if (symbol == 2) stroke else fill)
        val sx = x + 1.25f * s
        val a = s * 0.45f
        if (symbol != 2) c.drawLine(sx - a, cy, sx + a, cy, stroke)
        if (symbol == 0) c.drawLine(sx, cy - a, sx, cy + a, stroke)
        if (symbol == 2) {
            c.drawLine(sx - a, cy - a, sx + a, cy + a, stroke)
            c.drawLine(sx - a, cy + a, sx + a, cy - a, stroke)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val ic = icon
        if (ic != null) {
            val sz = (minOf(width, height) * (if (kind == SUBS) 0.76f else 0.58f)).toInt()
            val w = if (ic.intrinsicHeight > 0) sz * ic.intrinsicWidth / ic.intrinsicHeight else sz
            val l = (width - w) / 2
            val t = (height - sz) / 2
            ic.setBounds(l, t, l + w, t + sz)
            ic.draw(canvas)
            return
        }
        val s = minOf(width, height) * 0.22f
        if (kind >= UP) {
            canvas.save()
            canvas.rotate((kind - UP) * 90f, cx, cy)
            path.reset()
            path.moveTo(cx, cy - s * 0.7f)
            path.lineTo(cx + s, cy + s * 0.6f)
            path.lineTo(cx - s, cy + s * 0.6f)
            path.close()
            canvas.drawPath(path, fill)
            canvas.restore()
            return
        }
        if (kind == CH_UP || kind == CH_DOWN) {
            val d = if (kind == CH_UP) -1f else 1f
            fill.textSize = s * 1.4f
            fill.textAlign = Paint.Align.CENTER
            canvas.drawText("Ch", cx, cy + s * 0.5f, fill)
            stroke.strokeWidth = s * 0.2f
            path.reset()
            path.moveTo(cx - s * 0.7f, cy + d * s * 1.3f)
            path.lineTo(cx, cy + d * s * 1.9f)
            path.lineTo(cx + s * 0.7f, cy + d * s * 1.3f)
            canvas.drawPath(path, stroke)
            return
        }
        when (kind) {
            PLAY -> tri(canvas, cx - s * 0.6f, cy, s, true)
            PAUSE -> {
                canvas.drawRect(cx - s * 0.9f, cy - s, cx - s * 0.25f, cy + s, fill)
                canvas.drawRect(cx + s * 0.25f, cy - s, cx + s * 0.9f, cy + s, fill)
            }
            STOP -> canvas.drawRect(cx - s, cy - s, cx + s, cy + s, fill)
            REW -> {
                tri(canvas, cx, cy, s, false)
                tri(canvas, cx + s * 1.5f, cy, s, false)
            }
            FF -> {
                tri(canvas, cx - s * 1.5f, cy, s, true)
                tri(canvas, cx, cy, s, true)
            }
            POWER -> {
                stroke.strokeWidth = s * 0.35f
                oval.set(cx - s * 1.1f, cy - s * 1.1f, cx + s * 1.1f, cy + s * 1.1f)
                canvas.drawArc(oval, -60f, 300f, false, stroke)
                canvas.drawLine(cx, cy - s * 1.3f, cx, cy, stroke)
            }
            VOL_UP -> speaker(canvas, cx, cy, s, 0)
            VOL_DOWN -> speaker(canvas, cx, cy, s, 1)
            MUTE -> speaker(canvas, cx, cy, s, 2)
            HEADPHONES -> {
                stroke.strokeWidth = s * 0.3f
                oval.set(cx - s * 1.2f, cy - s * 1.3f, cx + s * 1.2f, cy + s * 1.1f)
                canvas.drawArc(oval, 180f, 180f, false, stroke)
                canvas.drawRoundRect(cx - s * 1.5f, cy - s * 0.1f, cx - s * 0.85f, cy + s * 0.95f, s * 0.2f, s * 0.2f, fill)
                canvas.drawRoundRect(cx + s * 0.85f, cy - s * 0.1f, cx + s * 1.5f, cy + s * 0.95f, s * 0.2f, s * 0.2f, fill)
            }
            KEYBOARD -> {
                stroke.strokeWidth = s * 0.24f
                oval.set(cx - s * 1.5f, cy - s * 0.95f, cx + s * 1.5f, cy + s * 0.95f)
                canvas.drawRoundRect(oval, s * 0.25f, s * 0.25f, stroke)
                for (i in -1..1) for (j in -1..0) {
                    canvas.drawCircle(cx + i * s * 0.75f, cy + j * s * 0.5f, s * 0.12f, fill)
                }
                canvas.drawLine(cx - s * 0.7f, cy + s * 0.5f, cx + s * 0.7f, cy + s * 0.5f, stroke)
            }
        }
    }
}
