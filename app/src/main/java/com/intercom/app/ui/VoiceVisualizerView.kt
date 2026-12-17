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

    private val barCount = 26
    private val barHeights = FloatArray(barCount) { 0.08f }
    private val barRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var targetLevel = 0f
    private var isTx = false
    private var isRx = false
    private var isSelfTest = false
    private var isCmdAwake = false
    private var phase = 0f

    fun updateAudioState(
        micLevel: Int,
        txActive: Boolean,
        rxActive: Boolean,
        selfTestActive: Boolean,
        cmdAwake: Boolean = false
    ) {
        targetLevel = (micLevel / 100f).coerceIn(0f, 1f)
        isTx = txActive
        isRx = rxActive
        isSelfTest = selfTestActive
        isCmdAwake = cmdAwake
        phase += 0.40f

        val activeAmp = when {
            cmdAwake -> (0.25f + targetLevel * 0.75f)
            selfTestActive -> (0.14f + targetLevel * 0.86f)
            txActive -> (0.16f + targetLevel * 0.84f)
            rxActive -> 0.55f
            else -> (0.06f + targetLevel * 0.22f)
        }

        val center = (barCount - 1) / 2f
        for (i in 0 until barCount) {
            val dist = abs(i - center) / center
            val bell = 1f - (dist * dist * 0.72f)
            val wave = 0.68f + 0.32f * sin(phase + i * 0.55f).toFloat()
            val desired = (activeAmp * bell * wave).coerceIn(0.06f, 1f)
            barHeights[i] = barHeights[i] * 0.55f + desired * 0.45f
        }
        invalidate()
    }

    fun resetIdle() {
        updateAudioState(0, txActive = false, rxActive = false, selfTestActive = false, cmdAwake = false)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val topColor = when {
            isCmdAwake -> 0xFFFFB300.toInt()
            isSelfTest -> 0xFFC084FC.toInt()
            isTx -> 0xFF00E676.toInt()
            isRx -> 0xFF38BDF8.toInt()
            else -> 0xFF334155.toInt()
        }
        val bottomColor = when {
            isCmdAwake -> 0xFFFF3B5C.toInt()
            isSelfTest -> 0xFF38BDF8.toInt()
            isTx -> 0xFF38BDF8.toInt()
            isRx -> 0xFF818CF8.toInt()
            else -> 0xFF1E293B.toInt()
        }

        paint.shader = LinearGradient(0f, 0f, 0f, h, topColor, bottomColor, Shader.TileMode.CLAMP)
        glowPaint.color = topColor
        glowPaint.alpha = if (isTx || isRx || isSelfTest || isCmdAwake) 34 else 12

        val totalSlot = w / barCount
        val barWidth = totalSlot * 0.50f
        val corner = barWidth / 2f
        val midY = h / 2f

        for (i in 0 until barCount) {
            val halfH = (barHeights[i] * h * 0.45f).coerceAtLeast(4f)
            val left = i * totalSlot + (totalSlot - barWidth) / 2f
            val right = left + barWidth

            barRect.set(left - 2f, midY - halfH - 2f, right + 2f, midY + halfH + 2f)
            canvas.drawRoundRect(barRect, corner + 2f, corner + 2f, glowPaint)

            barRect.set(left, midY - halfH, right, midY + halfH)
            canvas.drawRoundRect(barRect, corner, corner, paint)
        }
    }
}
