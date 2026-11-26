package com.example.streetpay

import android.os.SystemClock

data class UssdPromptSnapshot(
    val message: String,
    val hasInputField: Boolean,
    val positiveButtonLabel: String?,
    val packageName: String?,
    val className: String?
) {
    val normalizedMessage: String = normalizeForMatch(message)
    val signature: String = buildString {
        append(normalizedMessage)
        append("|input=")
        append(hasInputField)
        append("|button=")
        append(normalizeForMatch(positiveButtonLabel.orEmpty()))
        append("|package=")
        append(packageName.orEmpty())
    }
}

sealed class UssdAction {
    data class Submit(val value: String) : UssdAction()
    data class RequestRecipientApproval(val recipientName: String, val prompt: String) : UssdAction()
    data class TapPositive(val finalMessage: String?) : UssdAction()
    data class Complete(val finalMessage: String?) : UssdAction()
    data class Fail(val reason: String) : UssdAction()
    object None : UssdAction()
}

object UssdFlowEngine {
    private const val ACTION_THROTTLE_MS = 900L

    fun nextAction(session: UssdSession, snapshot: UssdPromptSnapshot): UssdAction {
        if (!session.isActive) {
            return UssdAction.None
        }

        val now = SystemClock.elapsedRealtime()
        if (session.lastActionAt > 0L && now - session.lastActionAt < ACTION_THROTTLE_MS) {
            return UssdAction.None
        }

        if (session.awaitingPromptChange && snapshot.signature == session.lastPromptSignature) {
            return UssdAction.None
        }

        if (looksLikeFailure(snapshot.normalizedMessage)) {
            return UssdAction.Fail(snapshot.message.ifBlank { "USSD session failed." })
        }

        return when (session.state) {
            UssdSessionState.LAUNCHING,
            UssdSessionState.WAITING_MAIN_MENU -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, MAIN_MENU_MARKERS)) {
                    UssdAction.Submit("1")
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_TRANSFER_DESTINATION -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, TRANSFER_DESTINATION_MARKERS)) {
                    UssdAction.Submit("1")
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_RECIPIENT_NUMBER -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, RECIPIENT_NUMBER_MARKERS)) {
                    UssdAction.Submit(session.request.number)
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_RECIPIENT_NUMBER_CONFIRMATION -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, RECIPIENT_NUMBER_CONFIRMATION_MARKERS)) {
                    UssdAction.Submit(session.request.number)
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_AMOUNT -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, AMOUNT_MARKERS)) {
                    UssdAction.Submit(session.request.amount)
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_REFERENCE -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, REFERENCE_MARKERS)) {
                    UssdAction.Submit(session.request.reference)
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_TRANSFER_SUMMARY -> {
                val recipientName = extractRecipientName(snapshot.message)
                if (recipientName != null && matchesAny(snapshot.normalizedMessage, TRANSFER_SUMMARY_MARKERS)) {
                    UssdAction.RequestRecipientApproval(recipientName, snapshot.message)
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_RECIPIENT_APPROVAL -> UssdAction.None

            UssdSessionState.WAITING_TRANSFER_SUMMARY_CONTINUE -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, TRANSFER_SUMMARY_MARKERS)) {
                    UssdAction.Submit("#")
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_PIN -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, PIN_MARKERS)) {
                    UssdAction.Submit(session.request.pin)
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_CONFIRMATION -> {
                if (snapshot.hasInputField && matchesAny(snapshot.normalizedMessage, CONFIRMATION_MARKERS)) {
                    UssdAction.Submit("1")
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.WAITING_FINAL_RESULT -> {
                if (snapshot.hasInputField) {
                    UssdAction.None
                } else if (looksLikeSuccess(snapshot.normalizedMessage)) {
                    if (!snapshot.positiveButtonLabel.isNullOrBlank()) {
                        UssdAction.TapPositive(snapshot.message)
                    } else {
                        UssdAction.Complete(snapshot.message)
                    }
                } else if (!snapshot.positiveButtonLabel.isNullOrBlank() && snapshot.message.isNotBlank()) {
                    UssdAction.TapPositive(snapshot.message)
                } else {
                    UssdAction.None
                }
            }

            UssdSessionState.COMPLETED,
            UssdSessionState.FAILED -> UssdAction.None
        }
    }

    fun advanceState(current: UssdSessionState): UssdSessionState =
        when (current) {
            UssdSessionState.LAUNCHING,
            UssdSessionState.WAITING_MAIN_MENU -> UssdSessionState.WAITING_TRANSFER_DESTINATION
            UssdSessionState.WAITING_TRANSFER_DESTINATION -> UssdSessionState.WAITING_RECIPIENT_NUMBER
            UssdSessionState.WAITING_RECIPIENT_NUMBER -> UssdSessionState.WAITING_RECIPIENT_NUMBER_CONFIRMATION
            UssdSessionState.WAITING_RECIPIENT_NUMBER_CONFIRMATION -> UssdSessionState.WAITING_AMOUNT
            UssdSessionState.WAITING_AMOUNT -> UssdSessionState.WAITING_REFERENCE
            UssdSessionState.WAITING_REFERENCE -> UssdSessionState.WAITING_TRANSFER_SUMMARY
            UssdSessionState.WAITING_TRANSFER_SUMMARY -> UssdSessionState.WAITING_RECIPIENT_APPROVAL
            UssdSessionState.WAITING_RECIPIENT_APPROVAL -> UssdSessionState.WAITING_TRANSFER_SUMMARY_CONTINUE
            UssdSessionState.WAITING_TRANSFER_SUMMARY_CONTINUE -> UssdSessionState.WAITING_PIN
            UssdSessionState.WAITING_PIN -> UssdSessionState.WAITING_CONFIRMATION
            UssdSessionState.WAITING_CONFIRMATION -> UssdSessionState.WAITING_FINAL_RESULT
            UssdSessionState.WAITING_FINAL_RESULT -> UssdSessionState.COMPLETED
            UssdSessionState.COMPLETED,
            UssdSessionState.FAILED -> current
        }

    fun statusText(state: UssdSessionState, request: PaymentRequest): String =
        when (state) {
            UssdSessionState.LAUNCHING,
            UssdSessionState.WAITING_MAIN_MENU -> "Opening MTN MoMo menu..."
            UssdSessionState.WAITING_TRANSFER_DESTINATION -> "Selecting MoMo user transfer..."
            UssdSessionState.WAITING_RECIPIENT_NUMBER -> "Entering recipient number ${request.number}"
            UssdSessionState.WAITING_RECIPIENT_NUMBER_CONFIRMATION -> "Confirm student number ${request.number}"
            UssdSessionState.WAITING_AMOUNT -> "Entering amount GHS ${request.amount}"
            UssdSessionState.WAITING_REFERENCE -> "Entering reference ${request.reference}"
            UssdSessionState.WAITING_TRANSFER_SUMMARY -> "Reading recipient summary..."
            UssdSessionState.WAITING_RECIPIENT_APPROVAL -> "Waiting for your approval to continue."
            UssdSessionState.WAITING_TRANSFER_SUMMARY_CONTINUE -> "Proceeding with recipient summary..."
            UssdSessionState.WAITING_PIN -> "Entering wallet PIN..."
            UssdSessionState.WAITING_CONFIRMATION -> "Confirming the payment..."
            UssdSessionState.WAITING_FINAL_RESULT -> "Waiting for MTN response..."
            UssdSessionState.COMPLETED -> "Payment flow finished."
            UssdSessionState.FAILED -> "Payment flow failed."
        }

    fun progressLabel(state: UssdSessionState): String =
        when (state) {
            UssdSessionState.LAUNCHING,
            UssdSessionState.WAITING_MAIN_MENU -> "Step 1 of 10"
            UssdSessionState.WAITING_TRANSFER_DESTINATION -> "Step 2 of 10"
            UssdSessionState.WAITING_RECIPIENT_NUMBER -> "Step 3 of 10"
            UssdSessionState.WAITING_RECIPIENT_NUMBER_CONFIRMATION -> "Step 4 of 10"
            UssdSessionState.WAITING_AMOUNT -> "Step 5 of 10"
            UssdSessionState.WAITING_REFERENCE -> "Step 6 of 10"
            UssdSessionState.WAITING_TRANSFER_SUMMARY -> "Step 7 of 10"
            UssdSessionState.WAITING_RECIPIENT_APPROVAL -> "Step 7 of 10"
            UssdSessionState.WAITING_TRANSFER_SUMMARY_CONTINUE -> "Step 7 of 10"
            UssdSessionState.WAITING_PIN -> "Step 8 of 10"
            UssdSessionState.WAITING_CONFIRMATION -> "Step 9 of 10"
            UssdSessionState.WAITING_FINAL_RESULT -> "Step 10 of 10"
            UssdSessionState.COMPLETED -> "Completed"
            UssdSessionState.FAILED -> "Stopped"
        }

    private fun looksLikeSuccess(message: String): Boolean =
        matchesAny(message, SUCCESS_MARKERS)

    private fun looksLikeFailure(message: String): Boolean =
        matchesAny(message, FAILURE_MARKERS)

    private fun matchesAny(text: String, markers: List<String>): Boolean =
        text.isNotBlank() && markers.any(text::contains)

    private val MAIN_MENU_MARKERS = listOf(
        "transfer money",
        "send money",
        "financial services",
        "momo user",
        "my wallet",
        "cash out"
    )

    private val TRANSFER_DESTINATION_MARKERS = listOf(
        "momo user",
        "other network",
        "bank account",
        "favorite",
        "favourite"
    )

    private val RECIPIENT_NUMBER_MARKERS = listOf(
        "enter number",
        "phone number",
        "mobile number",
        "recipient number",
        "momo number",
        "account number"
    )

    private val RECIPIENT_NUMBER_CONFIRMATION_MARKERS = listOf(
        "confirm number",
        "re-enter number",
        "enter number again",
        "confirm recipient number",
        "confirm momo number",
        "confirm account number"
    )

    private val AMOUNT_MARKERS = listOf(
        "enter amount",
        "amount",
        "how much"
    )

    private val REFERENCE_MARKERS = listOf(
        "reference",
        "reason",
        "remark",
        "description"
    )

    private val TRANSFER_SUMMARY_MARKERS = listOf(
        "transfer to",
        "for ghs",
        "enter # for next",
        "with reference"
    )

    private val PIN_MARKERS = listOf(
        "enter pin",
        "wallet pin",
        "momo pin",
        "pin"
    )

    private val CONFIRMATION_MARKERS = listOf(
        "confirm",
        "press 1 to confirm",
        "are you sure",
        "fee",
        "charges",
        "send to"
    )

    private val SUCCESS_MARKERS = listOf(
        "successful",
        "success",
        "completed",
        "processing",
        "transaction id",
        "approved"
    )

    private val FAILURE_MARKERS = listOf(
        "failed",
        "failure",
        "cancelled",
        "declined",
        "invalid",
        "timed out",
        "not allowed",
        "insufficient"
    )
}

fun extractRecipientName(message: String): String? {
    val match = Regex(
        pattern = """transfer to\s+(.+?)\s+for\s+ghs\b""",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    ).find(message)

    return match?.groupValues?.getOrNull(1)?.trim()?.takeIf(String::isNotBlank)
}

fun normalizeForMatch(value: String): String =
    value
        .lowercase()
        .replace(Regex("\\s+"), " ")
        .trim()
