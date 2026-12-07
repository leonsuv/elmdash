package com.elmdash.ui.widgets

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import com.elmdash.core.telemetry.ConnectionState
import com.elmdash.core.telemetry.TelemetrySnapshot
import com.elmdash.ui.engine.DashboardTheme
import com.elmdash.ui.engine.DashboardWidget
import java.util.Locale

/**
 * Renders either a smooth gradient-filled rolling time-series sparkline
 * or a high-density 108s cell-voltage bar spectrum with min/max highlighting.
 */
class SparklineWidget(
    override val id: String,
    private val pid: String,
    private val label: String,
    private val unit: String,
    private val minHint: Double = 0.0,
    private val maxHint: Double = 100.0,
    private val arrayMode: Boolean = false,
    private val autoScale: Boolean = false
) : DashboardWidget {

    override val requiredPids: Set<String> = setOf(pid)

    private val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPathPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val zeroLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = WidgetCardDrawer.labelPaint().apply { textAlign = Paint.Align.LEFT }
    private val metaPaint = WidgetCardDrawer.valuePaint().apply { textAlign = Paint.Align.RIGHT }
    private val axisPaint = WidgetCardDrawer.valuePaint().apply { textAlign = Paint.Align.LEFT }
    private val emptyHintPaint = WidgetCardDrawer.labelPaint().apply { textAlign = Paint.Align.CENTER }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val linePath = Path()
    private val fillPath = Path()

    override fun draw(canvas: Canvas, bounds: RectF, state: TelemetrySnapshot, theme: DashboardTheme) {
        WidgetCardDrawer.drawCardBackground(canvas, bounds, theme, cardFillPaint, cardBorderPaint)

        val padX = (bounds.width() * 0.032f).coerceIn(10f, 18f)
        val padY = (bounds.height() * 0.11f).coerceIn(8f, 14f)
        val headerSize = (bounds.height() * 0.14f).coerceIn(11f, 16f)

        labelPaint.textSize = headerSize
        labelPaint.color = theme.textSecondary
        canvas.drawText(label.uppercase(Locale.US), bounds.left + padX, bounds.top + padY + headerSize * 0.82f, labelPaint)

        val isArray = arrayMode || state.getArray(pid) != null || pid in ARRAY_PIDS
        val samples = if (isArray) {
            state.getArray(pid).orEmpty()
        } else {
            state.getHistory(pid)
        }

        val speedKmh = state.getValue("speed")
        val cablePlugged = (state.getValue("charge_cable_state") ?: 0.0) >= 0.5
        val isNotMoving = speedKmh == null || speedKmh < 1.5
        val isChargingPower = !isArray && pid == "hv_power" && samples.isNotEmpty() &&
            samples.last() < -0.8 && (cablePlugged || isNotMoving)
        val isRegenPower = !isArray && pid == "hv_power" && samples.isNotEmpty() &&
            !isChargingPower && samples.last() < -0.5

        metaPaint.textSize = headerSize * 1.05f
        metaPaint.color = when {
            isChargingPower -> theme.accent
            isRegenPower -> theme.regenGreen
            else -> theme.textPrimary
        }
        WidgetCardDrawer.applyStaleAlpha(metaPaint, state.isStale, theme)
        val metaText = if (samples.isEmpty()) {
            "--"
        } else if (isArray) {
            when (pid) {
                "cell_soh" -> String.format(Locale.US, "%d Zellen • Min %.1f%%", samples.size, samples.min())
                "temp_probes" -> String.format(Locale.US, "%d Fühler • %.0f–%.0f °C", samples.size, samples.min(), samples.max())
                else -> {
                    val spreadMv = (samples.max() - samples.min()) * 1000.0
                    String.format(Locale.US, "%d Zellen • Δ%.0f mV", samples.size, spreadMv)
                }
            }
        } else {
            String.format(Locale.US, "%+.1f %s", samples.last(), unit)
        }
        canvas.drawText(metaText, bounds.right - padX, bounds.top + padY + headerSize * 0.82f, metaPaint)

        val plotTop = bounds.top + padY + headerSize * 1.6f
        val plotBottom = bounds.bottom - padY
        val plotLeft = bounds.left + padX
        val plotRight = bounds.right - padX
        val plotH = (plotBottom - plotTop).coerceAtLeast(10f)

        gridPaint.color = theme.gridLineColor

        if (samples.isEmpty()) {
            for (i in 1..2) {
                val gy = plotTop + plotH * (i / 3f)
                canvas.drawLine(plotLeft, gy, plotRight, gy, gridPaint)
            }
            if (isArray) {
                val hint = if (state.connectionState == ConnectionState.LIVE) {
                    "Lade 108 Zellen (ISO-TP)…"
                } else {
                    "Keine Zell-Daten"
                }
                emptyHintPaint.textSize = (headerSize * 0.95f).coerceIn(11f, 15f)
                emptyHintPaint.color = theme.textSecondary
                canvas.drawText(
                    hint,
                    (plotLeft + plotRight) * 0.5f,
                    (plotTop + plotBottom) * 0.5f + emptyHintPaint.textSize * 0.35f,
                    emptyHintPaint
                )
            }
            return
        }

        val dataMin = samples.min()
        val dataMax = samples.max()

        if (isArray) {
            val isVoltageArray = pid == "cell_voltages" || unit.equals("V", ignoreCase = true)
            val spread = (dataMax - dataMin).coerceAtLeast(if (isVoltageArray) 0.002 else 0.2)
            val yMin = dataMin - (spread * 0.22).coerceAtLeast(if (isVoltageArray) 0.003 else 0.3)
            val yMax = dataMax + (spread * 0.06).coerceAtLeast(if (isVoltageArray) 0.001 else 0.1)
            val yRange = (yMax - yMin).coerceAtLeast(1e-4)

            // Actual min/max Y-axis labels on the left matching ZELLE MIN / ZELLE MAX, with dedicated gutter
            axisPaint.textSize = (headerSize * 0.78f).coerceIn(9f, 12f)
            axisPaint.color = theme.textSecondary
            val yMaxLabel = if (isVoltageArray) String.format(Locale.US, "%.3f V", dataMax) else String.format(Locale.US, "%.1f", dataMax)
            val yMinLabel = if (isVoltageArray) String.format(Locale.US, "%.3f V", dataMin) else String.format(Locale.US, "%.1f", dataMin)
            canvas.drawText(yMaxLabel, plotLeft, plotTop + axisPaint.textSize, axisPaint)
            canvas.drawText(yMinLabel, plotLeft, plotBottom - 2f, axisPaint)

            val axisGutter = maxOf(axisPaint.measureText(yMaxLabel), axisPaint.measureText(yMinLabel)) + 6f
            val barPlotLeft = (plotLeft + axisGutter).coerceAtMost(plotRight - 20f)
            val barPlotW = (plotRight - barPlotLeft).coerceAtLeast(10f)

            for (i in 1..2) {
                val gy = plotTop + plotH * (i / 3f)
                canvas.drawLine(barPlotLeft, gy, plotRight, gy, gridPaint)
            }

            val count = samples.size
            val step = barPlotW / count.toFloat()
            val gap = when {
                step >= 4.5f -> 1.2f
                step >= 2.5f -> 0.6f
                else -> 0f
            }
            val barW = (step - gap).coerceAtLeast(0.8f)
            val radius = if (barW >= 6f) 3f else 1f
            var minIdx = 0
            var maxIdx = 0
            for (i in samples.indices) {
                if (samples[i] < samples[minIdx]) minIdx = i
                if (samples[i] > samples[maxIdx]) maxIdx = i
            }

            canvas.save()
            canvas.clipRect(barPlotLeft, plotTop, plotRight, plotBottom)
            for (i in samples.indices) {
                val frac = ((samples[i] - yMin) / yRange).toFloat().coerceIn(0.08f, 1f)
                val x = barPlotLeft + i * step
                val top = plotBottom - frac * plotH
                barPaint.color = when (i) {
                    minIdx -> theme.warningAmber
                    maxIdx -> theme.regenGreen
                    else -> theme.accent
                }
                WidgetCardDrawer.applyStaleAlpha(barPaint, state.isStale, theme)
                canvas.drawRoundRect(x, top, x + barW, plotBottom, radius, radius, barPaint)
            }
            canvas.restore()
            return
        }

        val autoPad = ((dataMax - dataMin) * 0.12).coerceAtLeast(1.0)
        val yMin = if (autoScale) dataMin - autoPad else minOf(minHint, dataMin)
        val yMax = if (autoScale) dataMax + autoPad else maxOf(maxHint, dataMax)
        val yRange = (yMax - yMin).coerceAtLeast(1e-3)
        val isBipolar = yMin < 0.0 && yMax > 0.0

        // Dedicated left Y-axis gutter and right endpoint-dot clearance
        axisPaint.textSize = (headerSize * 0.78f).coerceIn(9f, 12f)
        axisPaint.color = theme.textSecondary
        val yMaxLabel = String.format(Locale.US, "%.0f", yMax)
        val yMinLabel = String.format(Locale.US, "%.0f", yMin)
        val zeroLabelW = if (isBipolar) axisPaint.measureText("0") else 0f
        val axisGutter = maxOf(
            axisPaint.measureText(yMaxLabel),
            axisPaint.measureText(yMinLabel),
            zeroLabelW
        ) + 8f
        val chartLeft = (plotLeft + axisGutter).coerceAtMost(plotRight - 20f)
        val chartRight = (plotRight - 5f).coerceAtLeast(chartLeft + 10f)
        val chartW = (chartRight - chartLeft).coerceAtLeast(10f)

        for (i in 1..2) {
            val gy = plotTop + plotH * (i / 3f)
            canvas.drawLine(chartLeft, gy, chartRight, gy, gridPaint)
        }

        canvas.drawText(yMaxLabel, plotLeft, plotTop + axisPaint.textSize, axisPaint)
        canvas.drawText(yMinLabel, plotLeft, plotBottom - 2f, axisPaint)

        if (isBipolar) {
            val zeroY = plotBottom - ((0.0 - yMin) / yRange).toFloat() * plotH
            zeroLinePaint.color = theme.cardBorder
            canvas.drawLine(chartLeft, zeroY, chartRight, zeroY, zeroLinePaint)

            val topLabelCenterY = plotTop + axisPaint.textSize * 0.5f
            val bottomLabelCenterY = plotBottom - 2f - axisPaint.textSize * 0.4f
            val minClearance = axisPaint.textSize * 1.2f
            if (zeroY - topLabelCenterY >= minClearance && bottomLabelCenterY - zeroY >= minClearance) {
                val zeroFm = axisPaint.fontMetrics
                val zeroTextY = zeroY - (zeroFm.ascent + zeroFm.descent) * 0.5f
                canvas.drawText("0", plotLeft, zeroTextY, axisPaint)
            }
        }

        if (samples.size < 2) return

        linePath.reset()
        fillPath.reset()

        val stepX = chartW / (samples.size - 1).coerceAtLeast(1)
        var lastX = chartLeft
        var lastY = plotBottom
        for (i in samples.indices) {
            val x = chartLeft + i * stepX
            val frac = ((samples[i] - yMin) / yRange).toFloat().coerceIn(0f, 1f)
            val y = plotBottom - frac * plotH
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, plotBottom)
                fillPath.lineTo(x, y)
            } else {
                val midX = (lastX + x) * 0.5f
                linePath.cubicTo(midX, lastY, midX, y, x, y)
                fillPath.cubicTo(midX, lastY, midX, y, x, y)
            }
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, plotBottom)
        fillPath.close()

        val baseColor = when {
            isChargingPower -> theme.accent
            samples.last() < -0.5 -> theme.regenGreen
            else -> theme.accent
        }
        fillPathPaint.shader = LinearGradient(
            0f, plotTop, 0f, plotBottom,
            Color.argb(if (state.isStale) 35 else 95, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor)),
            Color.argb(0, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor)),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(fillPath, fillPathPaint)

        linePaint.color = baseColor
        WidgetCardDrawer.applyStaleAlpha(linePaint, state.isStale, theme)
        canvas.drawPath(linePath, linePaint)

        // Glowing live endpoint dot
        dotPaint.color = baseColor
        WidgetCardDrawer.applyStaleAlpha(dotPaint, state.isStale, theme)
        canvas.drawCircle(lastX, lastY, 4.5f, dotPaint)
    }

    companion object {
        private val ARRAY_PIDS = setOf("cell_voltages", "cell_soh", "temp_probes")
    }
}
