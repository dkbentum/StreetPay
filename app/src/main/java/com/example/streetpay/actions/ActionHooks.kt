package com.example.streetpay.actions

import android.content.Context
import com.example.streetpay.data.AppMode
import com.example.streetpay.safety.LimitDecision
import com.example.streetpay.safety.LimitRules
import com.example.streetpay.safety.SafetySettings

/**
 * Safety checks run on every action BEFORE anyone is asked to approve it, and again right before
 * execution. A Block stops the run; an Escalate adds an extra step to the approval.
 */
interface PreflightCheck {
    val name: String
    suspend fun check(context: Context, run: ActionRunEntity): PreflightResult
}

sealed class PreflightResult {
    object Pass : PreflightResult()
    data class Block(val reason: String) : PreflightResult()
    /** Over the limit, but the policy allows continuing with an extra step. */
    data class Escalate(val decision: LimitDecision.OverLimit) : PreflightResult()
}

/** Per-transaction limit (Phase 6). Daily / cumulative limits would be a separate check. */
object LimitCheck : PreflightCheck {
    override val name = "Transaction limit"

    override suspend fun check(context: Context, run: ActionRunEntity): PreflightResult {
        val state = SafetySettings.load(context)
        if (state.damaged) {
            return PreflightResult.Block("Safety settings couldn't be read. Open Settings > Limits & trustees.")
        }
        return when (val d = LimitRules.evaluate(state.limits, run.actionId, run.amountPesewas, AppMode.fromName(run.mode))) {
            LimitDecision.WithinLimit -> PreflightResult.Pass
            is LimitDecision.OverLimit.Blocked -> PreflightResult.Escalate(d) // blocked after trustees are alerted
            is LimitDecision.OverLimit -> PreflightResult.Escalate(d)
        }
    }
}

/** Phase 7: Back Box fraud-list lookup of the destination number. Not available yet: passes. */
object BackBoxCheck : PreflightCheck {
    override val name = "Back Box"
    override suspend fun check(context: Context, run: ActionRunEntity): PreflightResult = PreflightResult.Pass // TODO(Phase 7)
}

/**
 * Runs the approved action on the phone (USSD). Phase 5 supplies the real implementation once the
 * actual USSD steps for each action and network are provided.
 */
interface UssdExecutor {
    /** Whether real steps exist for this action on this network. */
    fun isConfigured(procedureKey: String): Boolean

    /** A plain sentence for the person when [isConfigured] is false. */
    fun notConfiguredMessage(action: ActionDefinition, network: String): String
}

/** Today: no USSD procedures are configured, so nothing is ever dialled. */
object NotConfiguredUssdExecutor : UssdExecutor {
    override fun isConfigured(procedureKey: String) = false // TODO(Phase 5): real procedures

    override fun notConfiguredMessage(action: ActionDefinition, network: String) =
        "USSD automation for ${action.title} on $network isn't set up yet. Nothing has been sent."
}
