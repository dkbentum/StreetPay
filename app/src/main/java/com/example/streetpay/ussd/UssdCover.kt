package com.example.streetpay.ussd

/**
 * What the TransPay screen that covers the MTN dialog shows. The dialog keeps running underneath
 * (TransPay still reads and answers it); this only hides it. Pure, so it can be unit tested.
 */
data class CoverInfo(
    val title: String,
    val detail: String,
    val stepNumber: Int,
    val totalSteps: Int,
    /** Cancel is only offered until the PIN is typed: after that, stopping could leave doubt. */
    val canCancel: Boolean,
    /** Server mode (cashier): just "Sending... please wait". */
    val simple: Boolean
)

object UssdCover {
    const val DONT_TOUCH = "Don't touch the phone until it finishes."
    const val AFTER_PIN = "PIN sent. Waiting for MTN. This can't be cancelled now."

    fun build(
        procedure: UssdProcedure,
        stepIndex: Int,
        pinSent: Boolean,
        awaitingConfirm: Boolean,
        awaitingPin: Boolean,
        serverMode: Boolean
    ): CoverInfo {
        val total = procedure.steps.size
        val number = (stepIndex + 1).coerceIn(1, total)
        val stepName = procedure.steps.getOrNull(stepIndex)?.name ?: "Finishing"
        val detail = when {
            awaitingConfirm -> "Check the name MTN shows"
            awaitingPin -> "Waiting for the PIN from the paired phone"
            pinSent -> AFTER_PIN
            else -> "Step $number of $total: $stepName"
        }
        val movesMoney = procedure.steps.any { it.commits }
        val simpleTitle = if (movesMoney) "Sending… please wait" else "Checking… please wait"
        return CoverInfo(
            title = if (serverMode) simpleTitle else procedure.coverTitle,
            detail = if (serverMode && !awaitingConfirm) DONT_TOUCH else detail,
            stepNumber = number,
            totalSteps = total,
            canCancel = !pinSent,
            simple = serverMode
        )
    }
}
