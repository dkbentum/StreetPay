package com.example.streetpay.learnwarn

import com.example.streetpay.data.AppMode

/** Pure rules for Learn & Warn (unit tested). Limits match firebase/firestore.rules. */
object LearnWarnRules {
    const val MAX_TEXT = 1000
    const val MAX_AUDIO_SECONDS = 60
    const val MAX_AUDIO_BYTES = 300_000
    const val MAX_FIRST_NAME = 30
    const val MAX_AREA = 40
    const val MAX_POSTS_PER_DAY = 3
    const val DISCLAIMER = "Shared by a user, approved by TransPay. Not a confirmed fraud record."
    const val ANONYMOUS = "A TransPay user"

    /** Learn & Warn is for people; the Server phone has nobody using it. */
    fun isAvailable(mode: AppMode) = mode != AppMode.SERVER

    // Phone-number-like runs: optional +, then digits with spaces/dashes/dots between them.
    private val NUMBER_RUN = Regex("""\+?\d[\d\s.\-]{6,18}\d""")

    /**
     * Masks anything that looks like a phone number so a post never exposes someone's full
     * number: "+233 24 123 4567" and "0241234567" both become "024****567". Shorter digit runs
     * (amounts, dates, times) are left alone.
     */
    fun maskPhoneNumbers(text: String): String = NUMBER_RUN.replace(text) { m ->
        val digits = m.value.filter { it.isDigit() }
        val local = when {
            digits.length == 12 && digits.startsWith("233") -> "0" + digits.substring(3)
            digits.length == 9 -> "0$digits"
            else -> digits
        }
        if (digits.length in 9..13) local.take(3) + "****" + local.takeLast(3) else m.value
    }

    fun containsPhoneNumber(text: String) = maskPhoneNumbers(text) != text

    sealed class Check {
        object Ok : Check()
        data class Problem(val message: String) : Check()
    }

    fun validate(text: String, audioSeconds: Int?, audioBytes: Int?, firstName: String?, area: String?): Check {
        val t = text.trim()
        return when {
            t.isEmpty() && audioSeconds == null -> Check.Problem("Write your experience or record a voice message")
            t.length > MAX_TEXT -> Check.Problem("Use at most $MAX_TEXT characters")
            audioSeconds != null && audioSeconds > MAX_AUDIO_SECONDS -> Check.Problem("Voice messages can be up to $MAX_AUDIO_SECONDS seconds")
            audioBytes != null && audioBytes > MAX_AUDIO_BYTES -> Check.Problem("The recording is too large. Record a shorter message.")
            (firstName?.trim()?.length ?: 0) > MAX_FIRST_NAME -> Check.Problem("Name can be at most $MAX_FIRST_NAME characters")
            (area?.trim()?.length ?: 0) > MAX_AREA -> Check.Problem("Area can be at most $MAX_AREA characters")
            else -> Check.Ok
        }
    }

    /** Where a post on this phone is in its journey (queue + review). */
    enum class SendState { QUEUED, SENDING, SENT, FAILED }

    /** Status label shown in "My warnings". */
    fun statusLabel(state: SendState, remoteStatus: String?, rejectReason: String?, lastError: String?): String = when (state) {
        SendState.QUEUED -> "Waiting to send (needs internet)"
        SendState.SENDING -> "Sending..."
        SendState.FAILED -> "Not sent: ${lastError ?: "try again later"}"
        SendState.SENT -> when (remoteStatus) {
            "published" -> "Published"
            "rejected" -> "Not published" + (rejectReason?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
            "unpublished" -> "Removed after review"
            else -> "Waiting for review"
        }
    }

    /** Outcome of one attempt to send a queued post. */
    enum class SubmitResult { SUCCESS, NO_INTERNET, QUOTA_REACHED, REFUSED, NOT_SET_UP }

    /** What the queue does after an attempt: next state, whether to retry later, and the message. */
    data class Next(val state: SendState, val retry: Boolean, val error: String?)

    fun afterSubmit(result: SubmitResult): Next = when (result) {
        SubmitResult.SUCCESS -> Next(SendState.SENT, retry = false, error = null)
        SubmitResult.NO_INTERNET -> Next(SendState.QUEUED, retry = true, error = null)
        SubmitResult.QUOTA_REACHED -> Next(SendState.FAILED, retry = false,
            error = "You can share up to $MAX_POSTS_PER_DAY warnings a day. Try again tomorrow.")
        SubmitResult.REFUSED -> Next(SendState.FAILED, retry = false, error = "The server refused it. Check the length and try again.")
        SubmitResult.NOT_SET_UP -> Next(SendState.FAILED, retry = false, error = "Sharing isn't set up in this app version")
    }

    /** Display name for a post. */
    fun author(firstName: String?, area: String?): String =
        listOfNotNull(firstName?.trim()?.takeIf { it.isNotEmpty() } ?: ANONYMOUS, area?.trim()?.takeIf { it.isNotEmpty() })
            .joinToString(", ")
}
