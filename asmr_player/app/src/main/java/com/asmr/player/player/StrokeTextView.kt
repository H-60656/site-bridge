package com.asmr.player.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.TextView

class StrokeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextView(context, attrs) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
    }

    var strokeColor: Int = Color.BLACK
        set(value) {
            field = value
            strokePaint.color = value
            invalidate()
        }

    var strokeWidthPx: Float = 4f
        set(value) {
            field = value
            invalidate()
        }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val layout = layout ?: return super.onDraw(canvas)
        strokePaint.textSize = textSize
        strokePaint.typeface = typeface
        strokePaint.strokeWidth = strokeWidthPx
        for (line in 0 until layout.lineCount) {
            val start = layout.getLineStart(line)
            val end = layout.getLineEnd(line)
            if (end <= start) continue
            canvas.drawText(
                text,
                start,
                end,
                layout.getLineLeft(line),
                layout.getLineBaseline(line).toFloat(),
                strokePaint,
            )
        }
        super.onDraw(canvas)
    }
}
