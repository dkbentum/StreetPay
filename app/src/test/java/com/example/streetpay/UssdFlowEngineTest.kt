package com.example.streetpay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UssdFlowEngineTest {
    private val request = PaymentRequest(
        number = "0551234567",
        amount = "10",
        reference = "StreetPay",
        pin = "1234"
    )

    @Test
    fun mainMenuPrompt_submitsTransferMoneyOption() {
        val session = UssdSession(
            request = request,
            state = UssdSessionState.WAITING_MAIN_MENU,
            isActive = true,
            awaitingPromptChange = false,
            lastPromptSignature = "",
            lastActionAt = 0L,
            recipientName = null,
            resultMessage = null,
            failureReason = null
        )

        val action = UssdFlowEngine.nextAction(
            session,
            UssdPromptSnapshot(
                message = "Welcome to MTN MoMo\n1 Transfer Money\n2 Cash Out",
                hasInputField = true,
                positiveButtonLabel = "Send",
                packageName = "com.android.phone",
                className = "android.app.AlertDialog"
            )
        )

        assertEquals(UssdAction.Submit("1"), action)
    }

    @Test
    fun failedPrompt_returnsFailureAction() {
        val session = UssdSession(
            request = request,
            state = UssdSessionState.WAITING_FINAL_RESULT,
            isActive = true,
            awaitingPromptChange = false,
            lastPromptSignature = "",
            lastActionAt = 0L,
            recipientName = null,
            resultMessage = null,
            failureReason = null
        )

        val action = UssdFlowEngine.nextAction(
            session,
            UssdPromptSnapshot(
                message = "Transaction failed due to insufficient balance.",
                hasInputField = false,
                positiveButtonLabel = "OK",
                packageName = "com.android.phone",
                className = "android.app.AlertDialog"
            )
        )

        assertTrue(action is UssdAction.Fail)
    }

    @Test
    fun recipientConfirmationPrompt_submitsRecipientNumberAgain() {
        val session = UssdSession(
            request = request,
            state = UssdSessionState.WAITING_RECIPIENT_NUMBER_CONFIRMATION,
            isActive = true,
            awaitingPromptChange = false,
            lastPromptSignature = "",
            lastActionAt = 0L,
            recipientName = null,
            resultMessage = null,
            failureReason = null
        )

        val action = UssdFlowEngine.nextAction(
            session,
            UssdPromptSnapshot(
                message = "Please confirm number by entering it again",
                hasInputField = true,
                positiveButtonLabel = "Send",
                packageName = "com.android.phone",
                className = "android.app.AlertDialog"
            )
        )

        assertEquals(UssdAction.Submit("0551234567"), action)
    }

    @Test
    fun transferSummaryPrompt_extractsRecipientAndRequestsApproval() {
        val session = UssdSession(
            request = request,
            state = UssdSessionState.WAITING_TRANSFER_SUMMARY,
            isActive = true,
            awaitingPromptChange = false,
            lastPromptSignature = "",
            lastActionAt = 0L,
            recipientName = null,
            resultMessage = null,
            failureReason = null
        )

        val prompt = "Transfer to MARTIN AFFUL for GHS 1 with Reference: StreetPay. Fee is GHS 0.00, Tax amount is GHS 0.00. Total Amount is GHS 1.00. Enter # for next"
        val action = UssdFlowEngine.nextAction(
            session,
            UssdPromptSnapshot(
                message = prompt,
                hasInputField = true,
                positiveButtonLabel = "Send",
                packageName = "com.android.phone",
                className = "android.app.AlertDialog"
            )
        )

        assertEquals(
            UssdAction.RequestRecipientApproval("MARTIN AFFUL", prompt),
            action
        )
    }

    @Test
    fun extractRecipientName_readsNameFromTransferSummary() {
        val prompt = "Transfer to MARTIN AFFUL for GHS 1 with Reference: StreetPay. Fee is GHS 0.00, Tax amount is GHS 0.00. Total Amount is GHS 1.00. Enter # for next"
        assertEquals("MARTIN AFFUL", extractRecipientName(prompt))
    }
}
