package com.elmdash.ui.engine

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.elmdash.core.telemetry.ConnectionState
import com.elmdash.core.telemetry.TelemetrySnapshot
import com.elmdash.core.telemetry.TripTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware-accelerated Android Auto Surface renderer with dirty-flag throttling (up to 60 FPS).
 * - Places the compact tab pills + live connection pill in the top header strip (left of the
 *   single compact Android Auto ActionStrip pill), reclaiming ~10% screen height for the 12x6 grid.
 * - Keeps all telemetry widgets strictly inside Android Auto's stableArea.
 * - Supports live layout hot-reload and Phone Companion 16:9 preview rendering.
 */
class SurfaceRenderer(
    private val gridEngine: GridLayoutEngine = GridLayoutEngine(),
    initialPages: List<DashboardPage>,
    private val telemetryFlow: StateFlow<TelemetrySnapshot>,
    private val isDarkModeProvider: () -> Boolean
) {
    private val surfaceLock = Any()
    private val dirty = AtomicBoolean(true)

    @Volatile
    private var pages: List<DashboardPage> = initialPages

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var surfaceWidth: Int = 0

    @Volatile
    private var surfaceHeight: Int = 0

    @Volatile
    private var surfaceDpi: Int = 160

    @Volatile
    private var visibleArea: Rect = Rect()

    @Volatile
    private var stableArea: Rect = Rect()

    @Volatile
    private var activePageIndex: Int = 0

    @Volatile
    private var endlessScrollMode: Boolean = false

    @Volatile
    private var endlessScrollX: Float = 0f

    @Volatile
    private var swipeAccumX: Float = 0f

    @Volatile
    private var tabHitRects: List<Pair<Int, RectF>> = emptyList()

    @Volatile
    private var widgetHitRects: List<Pair<WidgetSlotConfig, RectF>> = emptyList()

    @Volatile
    private var lastGridArea: RectF = RectF()

    @Volatile
    private var dragGhostGridRect: RectF? = null

    private var renderJob: Job? = null
    private var collectJob: Job? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val tabTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillRect = RectF()

    val currentPageIndex: Int
        get() = activePageIndex

    fun updatePages(newPages: List<DashboardPage>) {
        pages = newPages
        if (pages.isNotEmpty() && activePageIndex > pages.lastIndex) {
            activePageIndex = 0
        }
        markDirty()
    }

    private fun currentDensity(): Float = (surfaceDpi.takeIf { it > 0 } ?: 160) / 160f

    private fun currentGridWidth(): Float =
        lastGridArea.width().takeIf { it > 10f } ?: surfaceWidth.toFloat().coerceAtLeast(1f)

    private fun endlessPageStride(gridWidth: Float, density: Float): Float =
        gridWidth + (GUTTER_DP * density) * 2f

    fun setEndlessScrollMode(enabled: Boolean) {
        if (endlessScrollMode != enabled) {
            endlessScrollMode = enabled
            val pageW = endlessPageStride(currentGridWidth(), currentDensity())
            endlessScrollX = activePageIndex * pageW
            markDirty()
        }
    }

    fun setPage(index: Int) {
        if (pages.isEmpty()) return
        activePageIndex = index.coerceIn(0, pages.lastIndex)
        val pageW = endlessPageStride(currentGridWidth(), currentDensity())
        endlessScrollX = activePageIndex * pageW
        markDirty()
    }

    fun nextPage(): Int {
        if (pages.isEmpty()) return 0
        setPage((activePageIndex + 1) % pages.size)
        return activePageIndex
    }

    fun prevPage(): Int {
        if (pages.isEmpty()) return 0
        setPage((activePageIndex - 1 + pages.size) % pages.size)
        return activePageIndex
    }

    /**
     * Handles horizontal touch scroll from Android Auto SurfaceCallback.onScroll.
     * - In Endless Mode: seamlessly pans across all dashboards stitched horizontally with wrap-around.
     * - In Standard Mode: accumulates swipe distance and snaps to next/prev tab cleanly.
     */
    fun handleScroll(distanceX: Float): Boolean {
        if (pages.size <= 1) return false
        val gridW = currentGridWidth()
        val pageW = endlessPageStride(gridW, currentDensity())
        if (endlessScrollMode) {
            val totalW = pageW * pages.size
            var nextX = (endlessScrollX + distanceX) % totalW
            if (nextX < 0f) nextX += totalW
            endlessScrollX = nextX
            activePageIndex = ((nextX + pageW * 0.5f) / pageW).toInt() % pages.size
            markDirty()
            return true
        } else {
            swipeAccumX += distanceX
            val threshold = (gridW * 0.16f).coerceAtLeast(80f)
            if (swipeAccumX > threshold) {
                swipeAccumX = 0f
                nextPage()
                return true
            } else if (swipeAccumX < -threshold) {
                swipeAccumX = 0f
                prevPage()
                return true
            }
            return false
        }
    }

    fun handleFling(velocityX: Float): Boolean {
        if (pages.size <= 1) return false
        swipeAccumX = 0f
        if (endlessScrollMode) {
            // Smooth momentum nudge in endless mode
            handleScroll(-velocityX * 0.08f)
            return true
        }
        return when {
            velocityX < -300f -> { nextPage(); true }
            velocityX > 300f -> { prevPage(); true }
            else -> false
        }
    }

    /**
     * Handles a direct touch tap (from Android Auto SurfaceCallback.onClick or Phone preview)
     * against the rendered tab pills. Returns the newly selected page index, or null if no tab was hit.
     */
    fun handleTabTap(x: Float, y: Float): Int? {
        val density = currentDensity()
        val padX = 3f * density
        val padY = 8f * density
        for ((idx, rect) in tabHitRects) {
            if (x >= rect.left - padX && x <= rect.right + padX && y >= rect.top - padY && y <= rect.bottom + padY) {
                setPage(idx)
                return idx
            }
        }
        return null
    }

    fun hitTestWidget(x: Float, y: Float): WidgetSlotConfig? {
        for ((slot, rect) in widgetHitRects.asReversed()) {
            if (rect.contains(x, y)) return slot
        }
        return null
    }

    fun pixelToGridCell(x: Float, y: Float): Pair<Int, Int>? {
        val area = lastGridArea
        if (area.width() <= 1f || area.height() <= 1f) return null
        val col = (((x - area.left) / area.width()) * gridEngine.columns).toInt().coerceIn(0, gridEngine.columns - 1)
        val row = (((y - area.top) / area.height()) * gridEngine.rows).toInt().coerceIn(0, gridEngine.rows - 1)
        return col to row
    }

    fun setDragGhost(col: Int, row: Int, colSpan: Int, rowSpan: Int, dpi: Int) {
        val area = lastGridArea
        if (area.width() <= 1f || area.height() <= 1f) return
        val density = (dpi.takeIf { it > 0 } ?: 160) / 160f
        dragGhostGridRect = gridEngine.computeWidgetBounds(col, row, colSpan, rowSpan, area, GUTTER_DP * density)
    }

    fun clearDragGhost() {
        dragGhostGridRect = null
    }

    fun attachSurface(surface: Surface?, width: Int, height: Int, dpi: Int) {
        synchronized(surfaceLock) {
            this.surface = surface
            this.surfaceWidth = width
            this.surfaceHeight = height
            this.surfaceDpi = dpi.takeIf { it > 0 } ?: 160
        }
        markDirty()
    }

    fun updateVisibleArea(area: Rect) {
        this.visibleArea = Rect(area)
        markDirty()
    }

    fun updateStableArea(area: Rect) {
        this.stableArea = Rect(area)
        markDirty()
    }

    fun detachSurface() {
        synchronized(surfaceLock) {
            this.surface = null
        }
    }

    fun markDirty() {
        dirty.set(true)
    }

    fun start(scope: CoroutineScope) {
        stop()
        collectJob = scope.launch(Dispatchers.Default) {
            telemetryFlow.collect {
                markDirty()
            }
        }
        renderJob = scope.launch(Dispatchers.Default) {
            var lastDarkMode = isDarkModeProvider()
            var lastDrawMs = 0L
            while (isActive) {
                val nowDark = isDarkModeProvider()
                if (nowDark != lastDarkMode) {
                    lastDarkMode = nowDark
                    markDirty()
                }
                val now = SystemClock.elapsedRealtime()
                if (dirty.getAndSet(false) || (now - lastDrawMs) >= 500L) {
                    drawOnce(telemetryFlow.value, nowDark)
                    lastDrawMs = SystemClock.elapsedRealtime()
                }
                delay(FRAME_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        renderJob?.cancel()
        renderJob = null
        collectJob?.cancel()
        collectJob = null
    }

    /**
     * Direct canvas rendering helper used by the Phone Companion 16:9 Live Preview.
     */
    fun renderPreview(
        canvas: Canvas,
        width: Int,
        height: Int,
        dpi: Int,
        snapshot: TelemetrySnapshot,
        isDark: Boolean
    ) {
        val full = Rect(0, 0, width, height)
        val density = (dpi.takeIf { it > 0 } ?: 160) / 160f
        val topBarPx = (PREVIEW_TOP_BAR_DP * density).toInt()
        val previewStable = Rect(0, topBarPx, width, height)
        renderScene(
            canvas = canvas,
            width = width,
            height = height,
            dpi = dpi,
            visible = full,
            stable = previewStable,
            snapshot = snapshot,
            isDark = isDark,
            hasHostActionOverlay = false
        )
    }

    /**
     * Renders an Android Auto car surface frame with explicit host visible/stable areas.
     */
    fun renderCarFrame(
        canvas: Canvas,
        width: Int,
        height: Int,
        dpi: Int,
        visible: Rect,
        stable: Rect,
        snapshot: TelemetrySnapshot,
        isDark: Boolean,
        hasHostActionOverlay: Boolean = true
    ) {
        renderScene(
            canvas = canvas,
            width = width,
            height = height,
            dpi = dpi,
            visible = visible,
            stable = stable,
            snapshot = snapshot,
            isDark = isDark,
            hasHostActionOverlay = hasHostActionOverlay
        )
    }

    private fun drawOnce(snapshot: TelemetrySnapshot, isDark: Boolean) {
        synchronized(surfaceLock) {
            val s = surface ?: return
            if (!s.isValid || surfaceWidth <= 0 || surfaceHeight <= 0) return

            val canvas = try {
                // Use lockCanvas(null) to avoid HWUI/EGL surface-API contention when
                // CarAppService VirtualDisplay and MainActivity Compose RenderThread run in the same process.
                s.lockCanvas(null)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to lock canvas", e)
                return
            }

            try {
                renderScene(
                    canvas = canvas,
                    width = surfaceWidth,
                    height = surfaceHeight,
                    dpi = surfaceDpi,
                    visible = visibleArea,
                    stable = stableArea,
                    snapshot = snapshot,
                    isDark = isDark,
                    hasHostActionOverlay = true
                )
            } finally {
                try {
                    s.unlockCanvasAndPost(canvas)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Surface released during unlockCanvasAndPost", e)
                }
            }
        }
    }

    private fun renderScene(
        canvas: Canvas,
        width: Int,
        height: Int,
        dpi: Int,
        visible: Rect,
        stable: Rect,
        snapshot: TelemetrySnapshot,
        isDark: Boolean,
        hasHostActionOverlay: Boolean
    ) {
        val theme = DashboardTheme.forDarkMode(isDark)
        val density = (dpi.takeIf { it > 0 } ?: 160) / 160f

        bgPaint.color = theme.background
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val baseRect = when {
            stable.width() > 0 && stable.height() > 0 -> stable
            visible.width() > 0 && visible.height() > 0 -> visible
            else -> Rect(0, 0, width, height)
        }
        val minEdgePx = (MIN_EDGE_MARGIN_DP * density).toInt()
        val applyHorizontalFloor = width >= minEdgePx * 4
        val applyVerticalFloor = height >= minEdgePx * 4
        val safeLeft = if (applyHorizontalFloor) maxOf(baseRect.left, minEdgePx) else baseRect.left
        val safeRight = (if (applyHorizontalFloor) minOf(baseRect.right, width - minEdgePx) else baseRect.right)
            .coerceAtLeast(safeLeft + 1)
        val safeBottom = (if (applyVerticalFloor) minOf(baseRect.bottom, height - minEdgePx) else baseRect.bottom)
            .coerceAtLeast(1)

        val rawTopInset = when {
            stable.height() > 0 && stable.top > 0 -> stable.top.toFloat()
            visible.height() > 0 && visible.top > 0 -> visible.top.toFloat()
            else -> 0f
        }
        val headerTop: Float
        val headerHeight: Float
        val gridTop: Float
        if (rawTopInset >= MIN_TOP_INSET_FOR_INLINE_HEADER_DP * density) {
            headerTop = 0f
            headerHeight = rawTopInset.coerceAtMost(MAX_INLINE_HEADER_HEIGHT_DP * density)
            gridTop = maxOf(headerHeight, rawTopInset)
        } else {
            headerTop = rawTopInset
            headerHeight = FALLBACK_HEADER_HEIGHT_DP * density
            gridTop = headerTop + headerHeight
        }

        val gridContainer = Rect(
            safeLeft,
            gridTop.toInt(),
            safeRight,
            maxOf(safeBottom, gridTop.toInt() + 1)
        )
        val gridArea = gridEngine.computeGridArea(gridContainer, density, statusHeaderDp = 0f)
        lastGridArea = RectF(gridArea)

        val headerMaxRight = if (hasHostActionOverlay) {
            minOf(gridArea.right, width - ACTION_STRIP_CLEARANCE_DP * density)
        } else {
            gridArea.right
        }.coerceAtLeast(gridArea.left + 1f)

        drawTopHeaderStrip(
            canvas = canvas,
            left = gridArea.left,
            top = headerTop,
            height = headerHeight,
            maxRight = headerMaxRight,
            density = density,
            snapshot = snapshot,
            theme = theme
        )

        val page = pages.getOrNull(activePageIndex) ?: return
        val gutterPx = GUTTER_DP * density

        if (endlessScrollMode && pages.size > 1) {
            // Seamless endless horizontal ribbon stitching all enabled dashboards side-by-side
            val pageW = endlessPageStride(gridArea.width(), density)
            val totalW = pageW * pages.size
            var normOffset = endlessScrollX % totalW
            if (normOffset < 0f) normOffset += totalW

            canvas.save()
            canvas.clipRect(gridArea)
            for (idx in pages.indices) {
                // Draw each page and its wrapped copy if near seam
                for (wrapShift in listOf(-totalW, 0f, totalW)) {
                    val offsetX = idx * pageW - normOffset + wrapShift
                    if (offsetX + pageW < -10f || offsetX > gridArea.width() + 10f) continue
                    val shiftedArea = RectF(
                        gridArea.left + offsetX,
                        gridArea.top,
                        gridArea.right + offsetX,
                        gridArea.bottom
                    )
                    for (bound in pages[idx].widgets) {
                        val slot = bound.slot
                        val bounds = gridEngine.computeWidgetBounds(
                            col = slot.col,
                            row = slot.row,
                            colSpan = slot.colSpan,
                            rowSpan = slot.rowSpan,
                            gridArea = shiftedArea,
                            gutterPx = gutterPx
                        )
                        bound.widget.draw(canvas, bounds, snapshot, theme)
                    }
                }
            }
            canvas.restore()
            widgetHitRects = emptyList()
            return
        }

        val hitList = ArrayList<Pair<WidgetSlotConfig, RectF>>(page.widgets.size)
        for (bound in page.widgets) {
            val slot = bound.slot
            val bounds = gridEngine.computeWidgetBounds(
                col = slot.col,
                row = slot.row,
                colSpan = slot.colSpan,
                rowSpan = slot.rowSpan,
                gridArea = gridArea,
                gutterPx = gutterPx
            )
            hitList.add(slot to RectF(bounds))
            bound.widget.draw(canvas, bounds, snapshot, theme)
        }
        widgetHitRects = hitList

        // Optional drag-and-drop snap preview highlight (used in Phone interactive editor)
        dragGhostGridRect?.let { ghost ->
            pillBgPaint.color = Color.argb(60, Color.red(theme.accent), Color.green(theme.accent), Color.blue(theme.accent))
            canvas.drawRoundRect(ghost, 12f, 12f, pillBgPaint)
            pillBorderPaint.color = theme.accent
            pillBorderPaint.strokeWidth = 3f
            canvas.drawRoundRect(ghost, 12f, 12f, pillBorderPaint)
            pillBorderPaint.strokeWidth = 1.5f
        }
    }

    private fun drawTopHeaderStrip(
        canvas: Canvas,
        left: Float,
        top: Float,
        height: Float,
        maxRight: Float,
        density: Float,
        snapshot: TelemetrySnapshot,
        theme: DashboardTheme
    ) {
        val cy = top + height * 0.5f
        var cursorX = left

        // Larger, touch-friendly tappable tab pills
        tabTextPaint.textSize = 15f * density
        val pillH = (34f * density).coerceAtMost(height - 6f * density).coerceAtLeast(24f * density)
        val pillGap = 8f * density

        // Compute right-aligned status capsule metrics first so tab placement reserves its exact width
        val (statusColor, statusLabel) = when (snapshot.connectionState) {
            ConnectionState.LIVE -> theme.regenGreen to String.format(Locale.US, "LIVE %.0f Hz", snapshot.pollRateHz)
            ConnectionState.CONNECTING -> theme.accent to "CONNECTING"
            ConnectionState.RECONNECTING -> theme.warningAmber to "CACHE"
            ConnectionState.ERROR -> theme.criticalRed to "ERROR"
            ConnectionState.DISCONNECTED -> theme.textSecondary to "OFFLINE"
        }
        statusPaint.textSize = 12.5f * density
        val dotRadius = 4f * density
        val statusPadLeft = 11f * density
        val statusDotGap = 7f * density
        val statusPadRight = 12f * density
        val statusPillW = statusPadLeft + dotRadius * 2f + statusDotGap + statusPaint.measureText(statusLabel) + statusPadRight
        val statusPillLeft = maxRight - statusPillW

        val newTabHits = ArrayList<Pair<Int, RectF>>(pages.size)
        pages.forEachIndexed { idx, page ->
            val label = page.title.uppercase(Locale.US)
            val textW = tabTextPaint.measureText(label)
            val pillW = textW + 26f * density
            if (cursorX + pillW > statusPillLeft - pillGap) return@forEachIndexed

            pillRect.set(cursorX, cy - pillH / 2f, cursorX + pillW, cy + pillH / 2f)
            newTabHits.add(idx to RectF(pillRect))

            val isActive = idx == activePageIndex
            pillBgPaint.color = if (isActive) {
                Color.argb(if (theme.isDark) 68 else 38, Color.red(theme.accent), Color.green(theme.accent), Color.blue(theme.accent))
            } else {
                theme.cardBackground
            }
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)

            pillBorderPaint.color = if (isActive) theme.accent else theme.cardBorder
            pillBorderPaint.strokeWidth = if (isActive) 2.2f * density else 1.4f * density
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorderPaint)

            tabTextPaint.color = if (isActive) theme.accent else theme.textSecondary
            canvas.drawText(label, pillRect.centerX(), tabTextPaint.centeredBaseline(cy), tabTextPaint)

            cursorX += pillW + pillGap
        }
        tabHitRects = newTabHits

        // Compact right-aligned quick-HUD summary capsule just left of the status capsule when space permits
        val hudSummary = buildQuickHudSummary(snapshot)
        if (hudSummary.isNotEmpty() && statusPillLeft >= left) {
            hudTextPaint.textSize = 12.5f * density
            val hudPillW = hudTextPaint.measureText(hudSummary) + 22f * density
            if (statusPillLeft - cursorX > hudPillW + 16f * density) {
                val hudRight = statusPillLeft - pillGap
                val hudLeft = hudRight - hudPillW
                pillRect.set(hudLeft, cy - pillH / 2f, hudRight, cy + pillH / 2f)

                pillBgPaint.color = theme.cardBackground
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)

                pillBorderPaint.color = theme.cardBorder
                pillBorderPaint.strokeWidth = 1.4f * density
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorderPaint)

                hudTextPaint.color = theme.textPrimary
                hudTextPaint.alpha = if (snapshot.isStale) theme.staleAlpha else 255
                canvas.drawText(hudSummary, pillRect.centerX(), hudTextPaint.centeredBaseline(cy), hudTextPaint)
            }
        }

        // Right-aligned live connection status capsule ending at maxRight
        if (statusPillLeft >= left) {
            pillRect.set(statusPillLeft, cy - pillH / 2f, maxRight, cy + pillH / 2f)
            val sr = Color.red(statusColor)
            val sg = Color.green(statusColor)
            val sb = Color.blue(statusColor)

            pillBgPaint.color = Color.argb(if (theme.isDark) 36 else 24, sr, sg, sb)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)

            pillBorderPaint.color = Color.argb(if (theme.isDark) 120 else 95, sr, sg, sb)
            pillBorderPaint.strokeWidth = 1.4f * density
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorderPaint)

            dotPaint.color = statusColor
            canvas.drawCircle(statusPillLeft + statusPadLeft + dotRadius, cy, dotRadius, dotPaint)

            statusPaint.color = statusColor
            val statusTextX = statusPillLeft + statusPadLeft + dotRadius * 2f + statusDotGap
            canvas.drawText(statusLabel, statusTextX, statusPaint.centeredBaseline(cy), statusPaint)
        }
    }

    private fun buildQuickHudSummary(snapshot: TelemetrySnapshot): String {
        val parts = ArrayList<String>(3)
        val soc = snapshot.getValue("soc") ?: snapshot.getValue("soc_raw")
        if (soc != null) {
            parts.add(String.format(Locale.US, "%.0f%%", soc))
        }

        val hvPower = snapshot.getValue(TripTracker.PID_HV_POWER)
        val speedKmh = snapshot.getValue("speed")
        val cablePlugged = (snapshot.getValue("charge_cable_state") ?: 0.0) >= 0.5
        val isNotMoving = speedKmh == null || speedKmh < 1.5
        if (hvPower != null && hvPower < -0.8 && (cablePlugged || isNotMoving)) {
            parts.add(String.format(Locale.US, "%.1f kW", -hvPower))
        } else {
            val estRange = snapshot.getValue(TripTracker.PID_EST_RANGE)
            if (estRange != null) {
                parts.add(String.format(Locale.US, "%.0f km", estRange))
            }
        }

        val batteryTemp = snapshot.getValue("battery_temp")
        if (batteryTemp != null) {
            parts.add(String.format(Locale.US, "%.0f °C", batteryTemp))
        }
        return parts.joinToString(" · ")
    }

    private fun Paint.centeredBaseline(cy: Float): Float =
        cy - (fontMetrics.ascent + fontMetrics.descent) * 0.5f

    companion object {
        private const val TAG = "SurfaceRenderer"
        private const val FRAME_INTERVAL_MS = 16L
        private const val GUTTER_DP = 6f
        private const val MIN_EDGE_MARGIN_DP = 8f
        private const val PREVIEW_TOP_BAR_DP = 48f
        private const val MIN_TOP_INSET_FOR_INLINE_HEADER_DP = 36f
        private const val MAX_INLINE_HEADER_HEIGHT_DP = 96f
        private const val FALLBACK_HEADER_HEIGHT_DP = 52f
        private const val ACTION_STRIP_CLEARANCE_DP = 80f
    }
}
