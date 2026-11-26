package com.example.streetpay.ui.gestures

/**
 * Two full swipes on the same card within [windowMs] count as "mark seen".
 * A single swipe, or two swipes far apart, does nothing. Pure logic so it can be unit tested.
 */
class DoubleSwipeDetector(private val windowMs: Long = 3_000L) {
    private var firstSwipeAt: Long? = null

    /** Call when one swipe passes the threshold. Returns true when it completes a double swipe. */
    fun onSwipe(now: Long): Boolean {
        val first = firstSwipeAt
        return if (first != null && now - first <= windowMs) {
            firstSwipeAt = null
            true
        } else {
            firstSwipeAt = now
            false
        }
    }

    fun reset() {
        firstSwipeAt = null
    }
}
