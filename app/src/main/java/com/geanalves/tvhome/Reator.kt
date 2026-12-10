package com.geanalves.tvhome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min
import kotlin.math.sin

/** O "reator" azul do Homem de Ferro do Jarvis, que gira e pulsa conforme o Jarvis ouve, pensa ou fala. */
class Reator(context: Context) : View(context) {
    enum class Mode { OFF, IDLE, LISTENING, THINKING, SPEAKING }

    var mode: Mode = Mode.OFF
        set(v) { field = v; invalidate() }

    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 4000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val oval = RectF()
    private val tri = Path()

    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    private fun color(): Int = when (mode) {
        Mode.OFF -> Color.rgb(70, 84, 104)
        Mode.IDLE -> Color.rgb(90, 216, 255)
        Mode.LISTENING -> Color.rgb(120, 235, 255)
        Mode.THINKING -> Color.rgb(231, 178, 60)
        Mode.SPEAKING -> Color.rgb(160, 240, 255)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f * 0.9f
        val c = color()
        val phase = (t * 2 * Math.PI).toFloat()
        val pulse = when (mode) {
            Mode.LISTENING -> 0.5f + 0.5f * sin(phase * 6)
            Mode.SPEAKING -> 0.5f + 0.5f * sin(phase * 10)
            Mode.THINKING -> 0.5f + 0.5f * sin(phase * 3)
            Mode.IDLE -> 0.5f + 0.5f * sin(phase)
            Mode.OFF -> 0f
        }

        // Brilho por trás.
        fill.color = c
        fill.alpha = (30 + 50 * pulse).toInt()
        canvas.drawCircle(cx, cy, r, fill)

        // Anel de fora, em segmentos girando.
        stroke.color = c
        stroke.strokeWidth = r * 0.06f
        stroke.alpha = 255
        oval.set(cx - r * 0.92f, cy - r * 0.92f, cx + r * 0.92f, cy + r * 0.92f)
        val spin = if (mode == Mode.OFF) 0f else t * 360f * if (mode == Mode.THINKING) 3 else 1
        for (i in 0 until 10) canvas.drawArc(oval, spin + i * 36f, 24f, false, stroke)

        // Anel do meio, girando ao contrário.
        stroke.strokeWidth = r * 0.12f
        stroke.alpha = 150
        oval.set(cx - r * 0.66f, cy - r * 0.66f, cx + r * 0.66f, cy + r * 0.66f)
        for (i in 0 until 3) canvas.drawArc(oval, -spin * 1.5f + i * 120f, 90f, false, stroke)

        // Triângulo e núcleo.
        val k = r * 0.34f
        tri.reset()
        tri.moveTo(cx, cy - k)
        tri.lineTo(cx + k * 0.87f, cy + k * 0.5f)
        tri.lineTo(cx - k * 0.87f, cy + k * 0.5f)
        tri.close()
        fill.alpha = 255
        canvas.drawPath(tri, fill)
        fill.color = Color.rgb(230, 244, 255)
        fill.alpha = if (mode == Mode.OFF) 120 else (170 + 85 * pulse).toInt()
        canvas.drawCircle(cx, cy, r * (0.15f + 0.05f * pulse), fill)
    }
}
