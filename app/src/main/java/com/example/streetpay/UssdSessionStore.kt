package com.example.streetpay

import android.content.Context

enum class UssdSessionState {
    LAUNCHING,
    WAITING_MAIN_MENU,
    WAITING_TRANSFER_DESTINATION,
    WAITING_RECIPIENT_NUMBER,
    WAITING_RECIPIENT_NUMBER_CONFIRMATION,
    WAITING_AMOUNT,
    WAITING_REFERENCE,
    WAITING_TRANSFER_SUMMARY,
    WAITING_RECIPIENT_APPROVAL,
    WAITING_TRANSFER_SUMMARY_CONTINUE,
    WAITING_PIN,
    WAITING_CONFIRMATION,
    WAITING_FINAL_RESULT,
    COMPLETED,
    FAILED
}

data class UssdSession(
    val request: PaymentRequest,
    val state: UssdSessionState,
    val isActive: Boolean,
    val awaitingPromptChange: Boolean,
    val lastPromptSignature: String,
    val lastActionAt: Long,
    val recipientName: String?,
    val resultMessage: String?,
    val failureReason: String?
)

/**
 * Prototype send-money session state. The MoMo PIN is never written to these (plain) preferences:
 * it is kept only in memory for the running session.
 */
object UssdSessionStore {
    @Volatile private var pinInMemory: String? = null

    private const val PREFS_NAME = "streetpay_ussd_session"
    private const val KEY_ACTIVE = "active"
    private const val KEY_NUMBER = "number"
    private const val KEY_AMOUNT = "amount"
    private const val KEY_REFERENCE = "reference"
    private const val KEY_PIN = "pin"
    private const val KEY_STATE = "state"
    private const val KEY_AWAITING_PROMPT_CHANGE = "awaiting_prompt_change"
    private const val KEY_LAST_PROMPT_SIGNATURE = "last_prompt_signature"
    private const val KEY_LAST_ACTION_AT = "last_action_at"
    private const val KEY_RECIPIENT_NAME = "recipient_name"
    private const val KEY_RESULT_MESSAGE = "result_message"
    private const val KEY_FAILURE_REASON = "failure_reason"

    fun start(context: Context, request: PaymentRequest) {
        save(
            context,
            UssdSession(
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
        )
    }

    fun get(context: Context): UssdSession? {
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_ACTIVE, false)) {
            return null
        }

        val number = prefs.getString(KEY_NUMBER, null) ?: return null
        val amount = prefs.getString(KEY_AMOUNT, null) ?: return null
        val reference = prefs.getString(KEY_REFERENCE, null) ?: return null
        val pin = pinInMemory ?: return null
        val stateName = prefs.getString(KEY_STATE, null) ?: return null
        val state = runCatching { UssdSessionState.valueOf(stateName) }.getOrNull() ?: return null

        return UssdSession(
            request = PaymentRequest(number, amount, reference, pin),
            state = state,
            isActive = true,
            awaitingPromptChange = prefs.getBoolean(KEY_AWAITING_PROMPT_CHANGE, false),
            lastPromptSignature = prefs.getString(KEY_LAST_PROMPT_SIGNATURE, "") ?: "",
            lastActionAt = prefs.getLong(KEY_LAST_ACTION_AT, 0L),
            recipientName = prefs.getString(KEY_RECIPIENT_NAME, null),
            resultMessage = prefs.getString(KEY_RESULT_MESSAGE, null),
            failureReason = prefs.getString(KEY_FAILURE_REASON, null)
        )
    }

    fun save(context: Context, session: UssdSession) {
        pinInMemory = session.request.pin
        prefs(context).edit()
            .remove(KEY_PIN) // older builds stored it here; make sure it's gone
            .putBoolean(KEY_ACTIVE, session.isActive)
            .putString(KEY_NUMBER, session.request.number)
            .putString(KEY_AMOUNT, session.request.amount)
            .putString(KEY_REFERENCE, session.request.reference)
            .putString(KEY_STATE, session.state.name)
            .putBoolean(KEY_AWAITING_PROMPT_CHANGE, session.awaitingPromptChange)
            .putString(KEY_LAST_PROMPT_SIGNATURE, session.lastPromptSignature)
            .putLong(KEY_LAST_ACTION_AT, session.lastActionAt)
            .putString(KEY_RECIPIENT_NAME, session.recipientName)
            .putString(KEY_RESULT_MESSAGE, session.resultMessage)
            .putString(KEY_FAILURE_REASON, session.failureReason)
            .apply()
    }

    fun clear(context: Context) {
        pinInMemory = null
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
