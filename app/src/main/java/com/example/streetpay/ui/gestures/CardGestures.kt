package com.example.streetpay.ui.gestures

/**
 * Counts full swipes on one card. [required] swipes within [windowMs] (measured from the first
 * swipe) complete the gesture. Too slow and counting starts again from this swipe. Pure logic so
 * it can be unit tested.
 *
 * Cards use two of these: unseen -> seen needs 2 swipes in 3 s; seen -> unseen needs 4 in 5 s.
 */
class SwipeCounter(private val required: Int, private val windowMs: Long) {
    private var firstSwipeAt = 0L
    var count = 0
        private set

    /** Call when one swipe passes the threshold. Returns true on the swipe that completes it. */
    fun onSwipe(now: Long): Boolean {
        if (count == 0 || now - firstSwipeAt > windowMs) {
            firstSwipeAt = now
            count = 1
        } else {
            count++
        }
        if (count >= required) {
            reset()
            return true
        }
        return false
    }

    /** Swipes counted so far, or 0 if the window has run out. */
    fun progress(now: Long): Int = if (count > 0 && now - firstSwipeAt <= windowMs) count else 0

    fun reset() {
        count = 0
        firstSwipeAt = 0
    }

    companion object {
        const val TO_SEEN = 2
        const val TO_SEEN_WINDOW_MS = 3_000L
        const val TO_UNSEEN = 4
        const val TO_UNSEEN_WINDOW_MS = 5_000L

        /** The counter for a card in this state. */
        fun forCard(isSeen: Boolean) =
            if (isSeen) SwipeCounter(TO_UNSEEN, TO_UNSEEN_WINDOW_MS) else SwipeCounter(TO_SEEN, TO_SEEN_WINDOW_MS)
    }
}

/** Kept for older callers: two swipes within [windowMs]. */
class DoubleSwipeDetector(windowMs: Long = SwipeCounter.TO_SEEN_WINDOW_MS) {
    private val counter = SwipeCounter(SwipeCounter.TO_SEEN, windowMs)
    fun onSwipe(now: Long): Boolean = counter.onSwipe(now)
    fun reset() = counter.reset()
}
