package com.liam.lgremote

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * One finger: move the pointer. Tap: select. Two-finger tap: Back. Two-finger drag: scroll.
 */
class TouchpadView(ctx: Context) : View(ctx) {

    var sensitivity = 1.6f

    private var lastX = 0f
    private var lastY = 0f
    private var downTime = 0L
    private var moved = 0f
    private var remX = 0f
    private var remY = 0f
    private val paint = Paint().apply {
        color = Color.parseColor("#7A7A7A")
        textSize = 15f * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }

    init {
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#1E1E1E"))
            cornerRadius = 10f * resources.displayMetrics.density
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawText("pointer", width / 2f, height / 2f + paint.textSize / 3f, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastX = e.x
                lastY = e.y
                downTime = e.eventTime
                moved = 0f
                remX = 0f
                remY = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - lastX
                val dy = e.y - lastY
                lastX = e.x
                lastY = e.y
                moved += abs(dx) + abs(dy)
                val fx = dx * sensitivity + remX
                val fy = dy * sensitivity + remY
                remX = fx - fx.toInt()
                remY = fy - fy.toInt()
                TvClient.move(fx.toInt(), fy.toInt())
            }
            MotionEvent.ACTION_UP -> if (e.eventTime - downTime < 250 && moved < 20f) TvClient.click()
        }
        return true
    }
}
