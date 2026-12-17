package com.intercom.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.sin

class VoiceVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = 28
    private val barHeights = FloatArray(barCount) { 0.08f }
    private val barRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var targetLevel = 0f
    private var voiceConfidence = 0f
    private var isTx = false
    private var isRx = false
    private var isSelfTest = false
    private var phase = 0f

    fun updateAudioState(
        micLevel: Int,
        voiceProb: Int,
        txActive: Boolean,
        rxActive: Boolean,
        selfTestActive: Boolean
    ) {
        targetLevel = (micLevel / 100f).coerceIn(0f, 1f)
        voiceConfidence = (voiceProb / 100f).coerceIn(0f, 1f)
        isTx = txActive
        isRx = rxActive
        isSelfTest = selfTestActive
        phase += 0.42f

        val activeAmp = when {
            selfTestActive -> (0.14f + targetLevel * 0.86f)
            txActive -> (0.16f + targetLevel * 0.84f)
            rxActive -> 0.58f
            else -> (0.06f + targetLevel * 0.25f)
        }

        val center = (barCount - 1) / 2f
        for (i in 0 until barCount) {
            val dist = abs(i - center) / center
            val bell = 1f - (dist * dist * 0.72f)
            val wave = 0.65f + 0.35f * sin(phase + i * 0.55f).toFloat()
            val desired = (activeAmp * bell * wave).coerceIn(0.06f, 1f)
            barHeights[i] = barHeights[i] * 0.52f + desired * 0.48f
        }
        invalidate()
    }

    fun resetIdle() {
        updateAudioState(0, 0, txActive = false, rxActive = false, selfTestActive = false)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val topColor = when {
            isSelfTest -> 0xFFC084FC.toInt() // Purple for Helmet Mic Check
            isTx -> 0xFF00E676.toInt()       // Neon Green for Live TX
            isRx -> 0xFF38BDF8.toInt()       // Cyan for Incoming RX
            else -> 0xFF334155.toInt()       // Subtle Slate Standby
        }
        val bottomColor = when {
            isSelfTest -> 0xFF38BDF8.toInt()
            isTx -> 0xFF38BDF8.toInt()
            isRx -> 0xFF818CF8.toInt()
            else -> 0xFF1E293B.toInt()
        }

        paint.shader = LinearGradient(0f, 0f, 0f, h, topColor, bottomColor, Shader.TileMode.CLAMP)
        glowPaint.color = topColor
        glowPaint.alpha = if (isTx || isRx || isSelfTest) 36 else 14

        val totalSlot = w / barCount
        val barWidth = totalSlot * 0.52f
        val corner = barWidth / 2f
        val midY = h / 2f

        for (i in 0 until barCount) {
            val halfH = (barHeights[i] * h * 0.46f).coerceAtLeast(4f)
            val left = i * totalSlot + (totalSlot - barWidth) / 2f
            val right = left + barWidth

            // Subtle ambient glow
            barRect.set(left - 2f, midY - halfH - 2f, right + 2f, midY + halfH + 2f)
            canvas.drawRoundRect(barRect, corner + 2f, corner + 2f, glowPaint)

            // Crisp center bar
            barRect.set(left, midY - halfH, right, midY + halfH)
            canvas.drawRoundRect(barRect, corner, corner, paint)
        }
    }
}
