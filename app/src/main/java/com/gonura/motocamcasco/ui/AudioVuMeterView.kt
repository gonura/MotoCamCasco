package com.gonura.motocamcasco.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

class AudioVuMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#243044")
    }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
    }

    private val rect = RectF()
    private var currentNorm = 0f
    private var peakNorm = 0f

    fun updateLevel(db: Float) {
        val norm = ((db + 60f) / 60f).coerceIn(0f, 1f)
        currentNorm = if (norm > currentNorm) {
            norm
        } else {
            currentNorm * 0.72f + norm * 0.28f
        }
        peakNorm = if (currentNorm > peakNorm) {
            currentNorm
        } else {
            (peakNorm - 0.015f).coerceAtLeast(currentNorm)
        }
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            levelPaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(
                    Color.parseColor("#10B981"),
                    Color.parseColor("#00C2FF"),
                    Color.parseColor("#F59E0B"),
                    Color.parseColor("#EF4444")
                ),
                floatArrayOf(0f, 0.55f, 0.80f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f

        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)

        val fillW = w * currentNorm
        if (fillW > 1f) {
            rect.set(0f, 0f, fillW, h)
            canvas.drawRoundRect(rect, r, r, levelPaint)
        }

        if (peakNorm > 0.03f) {
            val peakX = (w * peakNorm).coerceIn(2f, w - 2f)
            canvas.drawRect(peakX - 1.5f, 0f, peakX + 1.5f, h, peakPaint)
        }
    }
}
