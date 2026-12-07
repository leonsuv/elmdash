package com.elmdash.ui.widgets

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.elmdash.ui.engine.DashboardTheme

internal object WidgetCardDrawer {

    fun drawCardBackground(
        canvas: Canvas,
        bounds: RectF,
        theme: DashboardTheme,
        fillPaint: Paint,
        borderPaint: Paint
    ) {
        val refDim = minOf(
            canvas.width.takeIf { it > 0 } ?: 1280,
            canvas.height.takeIf { it > 0 } ?: 720
        )
        val scale = (refDim / 720f).coerceIn(0.6f, 2.2f)
        val radius = (13f * scale).coerceIn(6f, minOf(bounds.width(), bounds.height()) * 0.22f)

        fillPaint.style = Paint.Style.FILL
        fillPaint.color = theme.cardBackground
        canvas.drawRoundRect(bounds, radius, radius, fillPaint)

        borderPaint.style = Paint.Style.STROKE
        borderPaint.strokeWidth = (1.4f * scale).coerceAtLeast(1f)
        borderPaint.color = theme.cardBorder
        canvas.drawRoundRect(bounds, radius, radius, borderPaint)
    }

    fun applyStaleAlpha(paint: Paint, isStale: Boolean, theme: DashboardTheme) {
        paint.alpha = if (isStale) theme.staleAlpha else 255
    }

    fun labelPaint(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    fun valuePaint(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
}
