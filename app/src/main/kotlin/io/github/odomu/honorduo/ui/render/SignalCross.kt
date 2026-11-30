package io.github.odomu.honorduo.ui.render

import android.graphics.Canvas
import android.graphics.Paint
import io.github.odomu.honorduo.model.Prefs
import io.github.odomu.honorduo.model.StatusState
import kotlin.math.abs

/**
 * The no-service cross shared by every signal row.
 *
 * A row keeps its outer marks and yields its middle position(s) to one translucent
 * cross, which is how the reference draws a card that is present but not in service.
 * A row with no card is not drawn at all, so it never gets a cross.
 */
internal object SignalCross {
    /** 55% ink: present enough to read as a state, not a full-strength signal mark. */
    private const val ALPHA = 140

    /** Stroke is half the arm, so the two lines meet as one heavy mark. */
    private const val STROKE_RATIO = 0.5f
    private const val MIN_STROKE_PX = 1f

    /**
     * How close a slot must be to the row's centre to make way for the cross.
     * Under one slot, this replaces one middle bead for odd columns and two for even.
     */
    private const val MIDDLE_SLOT_DISTANCE = 0.75f

    /** Cross width as a multiple of a bead radius. */
    private const val SIZE_PER_RADIUS = 1.65f

    /**
     * The dot row of the out-of-ring reading ends exactly at the view edge; this
     * smaller cross keeps its stroke inside that edge while using the same centre.
     */
    private const val DOT_ROW_SIZE_PER_RADIUS = 1.24f

    fun sizeFor(radius: Float): Float = radius * SIZE_PER_RADIUS
    fun dotRowSizeFor(radius: Float): Float = radius * DOT_ROW_SIZE_PER_RADIUS

    /** True when dot [index] is the middle position the cross replaces. */
    fun replaces(index: Int, columns: Int): Boolean {
        val mid = (columns - 1) * 0.5f
        return abs(index - mid) < MIDDLE_SLOT_DISTANCE
    }

    /** A placed card that exists but has no service; no card never gets a cross. */
    fun noService(slot: Int): Boolean =
        slot in 0..1 && StatusState.slotEnabled(slot) &&
            !StatusState.sSlotInService.getOrElse(slot) { true }

    /** The slot a signal row names; the aggregate row follows the data card. */
    fun slotOf(part: Int, dataSlot: Int): Int = when (part) {
        Prefs.PART_SIM_1 -> 0
        Prefs.PART_SIM_2 -> 1
        else -> dataSlot
    }

    fun noService(part: Int, dataSlot: Int): Boolean = noService(slotOf(part, dataSlot))

    /** Cross of [size] design units centred on ([cx], [cy]); restores [paint]'s fill style. */
    fun draw(c: Canvas, cx: Float, cy: Float, size: Float, fg: Int, paint: Paint) {
        if (size <= 0f) return
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = maxOf(MIN_STROKE_PX, size * STROKE_RATIO)
        paint.color = fg
        paint.alpha = ALPHA
        val h = size * 0.5f
        c.drawLine(cx - h, cy - h, cx + h, cy + h, paint)
        c.drawLine(cx - h, cy + h, cx + h, cy - h, paint)
        paint.alpha = 255
        paint.style = Paint.Style.FILL
    }
}
