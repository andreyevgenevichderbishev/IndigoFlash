package com.example.indigoflash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.sqrt

internal class FlashPageProgress(val geometry: FlashGeometry, byteRanges: List<IntRange>) {
    enum class State { OUTSIDE_PLAN, WAITING, ACTIVE, DONE }

    val pageCount = geometry.flashSize / geometry.pageSize
    private val packets = byteRanges.map { range -> range.first / geometry.pageSize..range.last / geometry.pageSize }
    private val remaining = IntArray(pageCount)
    private val planned = BooleanArray(pageCount)
    private val finished = BooleanArray(packets.size)
    private var active = IntRange.EMPTY

    init {
        for (packet in packets) for (page in packet) {
            remaining[page]++
            planned[page] = true
        }
    }

    fun begin(packet: Int) { active = packets[packet] }

    fun finish(packet: Int) {
        if (!finished[packet]) {
            finished[packet] = true
            for (page in packets[packet]) remaining[page]--
        }
        pause()
    }

    fun pause() { active = IntRange.EMPTY }

    fun state(page: Int): State = when {
        page in active -> State.ACTIVE
        remaining[page] > 0 -> State.WAITING
        planned[page] -> State.DONE
        else -> State.OUTSIDE_PLAN
    }
}

internal class FlashPageMap(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val colors = intArrayOf(
        color(R.color.flash_page_empty), color(R.color.flash_page_waiting), color(R.color.flash_page_active), color(R.color.flash_page_done),
    )
    private val legend = listOf(
        FlashPageProgress.State.DONE to R.string.flash_page_done,
        FlashPageProgress.State.ACTIVE to R.string.flash_page_active,
        FlashPageProgress.State.WAITING to R.string.flash_page_waiting,
    )
    private var plan: FlashPageProgress? = null
    private var addresses: List<String> = emptyList()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

    fun showPlan(geometry: FlashGeometry, byteRanges: List<IntRange>) {
        val state = FlashPageProgress(geometry, byteRanges)
        plan = state
        addresses = if (byteRanges.isEmpty()) emptyList()
        else List(state.pageCount) { "%04X".format(Locale.ROOT, it * geometry.pageSize) }
        refresh()
    }

    fun begin(packet: Int) {
        plan?.begin(packet)
        refresh()
    }

    fun finish(packet: Int) {
        plan?.finish(packet)
        refresh()
    }

    fun pause() {
        plan?.pause()
        refresh()
    }

    private fun refresh() {
        val state = plan ?: return
        if (addresses.isEmpty()) {
            contentDescription = context.getString(R.string.flash_map_empty, state.pageCount)
        } else {
            val counts = IntArray(colors.size)
            for (page in 0 until state.pageCount) counts[state.state(page).ordinal]++
            contentDescription = context.getString(R.string.flash_map_description, counts[FlashPageProgress.State.DONE.ordinal],
                counts[FlashPageProgress.State.ACTIVE.ordinal], counts[FlashPageProgress.State.WAITING.ordinal])
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val state = plan ?: return
        val columns = ceil(sqrt(state.pageCount.toDouble())).toInt()
        val rows = (state.pageCount + columns - 1) / columns
        val gap = 3 * density
        val keyHeight = 24 * density
        val cellWidth = (width - (columns - 1) * gap) / columns
        val cellHeight = (height - keyHeight - (rows - 1) * gap) / rows
        if (cellWidth <= 0 || cellHeight <= 0) return

        paint.typeface = Typeface.MONOSPACE
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = minOf(10 * density, cellHeight * .67f)
        val drawAddresses = addresses.isNotEmpty() && paint.measureText("0000") + 4 * density <= cellWidth && paint.textSize >= 7 * density
        val muted = color(R.color.muted)
        for (page in 0 until state.pageCount) {
            val x = (page % columns) * (cellWidth + gap)
            val y = (page / columns) * (cellHeight + gap)
            val pageState = state.state(page)
            paint.color = colors[pageState.ordinal]
            val radius = minOf(3 * density, cellHeight / 4)
            canvas.drawRoundRect(x, y, x + cellWidth, y + cellHeight, radius, radius, paint)
            if (drawAddresses) {
                paint.color = if (pageState == FlashPageProgress.State.OUTSIDE_PLAN) muted else Color.WHITE
                canvas.drawText(addresses[page], x + cellWidth / 2, textBaseline(y + cellHeight / 2), paint)
            }
        }

        if (addresses.isEmpty()) return

        paint.typeface = Typeface.DEFAULT
        paint.textAlign = Paint.Align.LEFT
        paint.textSize = 11 * density
        val keyY = height - keyHeight / 2 + 2 * density
        val marker = 9 * density
        for ((index, entry) in legend.withIndex()) {
            val x = width * index / legend.size.toFloat()
            paint.color = colors[entry.first.ordinal]
            canvas.drawRoundRect(x, keyY - marker / 2, x + marker, keyY + marker / 2, 2 * density, 2 * density, paint)
            paint.color = muted
            canvas.drawText(context.getString(entry.second), x + marker + 5 * density, textBaseline(keyY), paint)
        }
    }

    private fun textBaseline(center: Float): Float = center - (paint.ascent() + paint.descent()) / 2
    private fun color(id: Int) = ContextCompat.getColor(context, id)
}
