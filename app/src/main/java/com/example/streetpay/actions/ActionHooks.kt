package com.example.streetpay.actions

/**
 * Safety checks run on every action BEFORE anyone is asked to approve it. A blocked check stops
 * the run with a reason. Later phases plug in here; today both checks always pass.
 */
interface PreflightCheck {
    val name: String
    suspend fun check(run: ActionRunEntity): PreflightResult
}

sealed class PreflightResult {
    object Pass : PreflightResult()
    data class Block(val reason: String) : PreflightResult()
}

/** Phase 6: per-transaction amount limit (and trustee notification). Not configured yet: passes. */
object LimitCheck : PreflightCheck {
    override val name = "Transaction limit"
    override suspend fun check(run: ActionRunEntity): PreflightResult = PreflightResult.Pass // TODO(Phase 6)
}

/** Phase 7: Back Box fraud-list lookup of the destination number. Not available yet: passes. */
object BackBoxCheck : PreflightCheck {
    override val name = "Back Box"
    override suspend fun check(run: ActionRunEntity): PreflightResult = PreflightResult.Pass // TODO(Phase 7)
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
