package dev.freefall.android

import kotlin.math.roundToInt

/** Normalized travel keeps the chosen edge when the panel folds or the phone rotates. */
data class PanelPosition(val x: Float, val y: Float) {
    fun place(travel: Point) = Point(
        (travel.x * x.coerceIn(0f, 1f)).roundToInt(),
        (travel.y * y.coerceIn(0f, 1f)).roundToInt()
    )

    companion object {
        fun travel(available: Point, size: Point) = Point(
            (available.x - size.x).coerceAtLeast(0),
            (available.y - size.y).coerceAtLeast(0)
        )

        fun capture(topLeft: Point, travel: Point): PanelPosition {
            fun fraction(value: Int, limit: Int) = if (limit == 0) 0f else value.coerceIn(0, limit).toFloat() / limit
            return PanelPosition(fraction(topLeft.x, travel.x), fraction(topLeft.y, travel.y))
        }
    }
}
