package com.example.streetpay.safety

import com.example.streetpay.data.AppMode

/** What happens when an action is above its limit. Changing it needs the admin PIN. */
enum class OverLimitPolicy(val title: String, val description: String) {
    BLOCK("Block it", "The action can't continue"),
    REQUIRE_ADMIN_PIN("Ask for the admin PIN", "An extra admin PIN step before approval"),
    WARN("Warn me", "Show a warning that must be acknowledged");

    companion object {
        val DEFAULT = REQUIRE_ADMIN_PIN

        /** Unknown or damaged values fall back to the strictest policy, never to a weaker one. */
        fun parse(value: String?): OverLimitPolicy = when (value) {
            null -> DEFAULT
            else -> entries.firstOrNull { it.name == value } ?: BLOCK
        }
    }
}

/** How trustee alerts are sent. */
enum class AlertChannel(val title: String) {
    SMS_AUTOMATIC("Send SMS automatically"),
    SMS_MANUAL("Prepare SMS for me to send");

    companion object {
        fun parse(value: String?) = entries.firstOrNull { it.name == value } ?: SMS_AUTOMATIC

        /** Automatic sending needs the SEND_SMS permission; without it alerts are prepared instead. */
        fun effective(setting: AlertChannel, smsPermissionGranted: Boolean) =
            if (setting == SMS_AUTOMATIC && !smsPermissionGranted) SMS_MANUAL else setting
    }
}

/**
 * Per-transaction limits in pesewas. null = no limit. A per-action limit, when set, replaces the
 * general one for that action. Daily / cumulative limits are not implemented; a
 * CumulativeLimitCheck would sit next to [LimitRules] and use the action history.
 */
data class LimitSettings(
    val generalLimit: Long? = null,
    val perAction: Map<String, Long> = emptyMap(),
    val policy: OverLimitPolicy = OverLimitPolicy.DEFAULT
)

/** Result of checking one action against the limits. */
sealed class LimitDecision {
    object WithinLimit : LimitDecision()

    sealed class OverLimit(val limitPesewas: Long, val amountPesewas: Long) : LimitDecision() {
        class Blocked(limit: Long, amount: Long) : OverLimit(limit, amount)
        /** [onPairedPhone]: in Server mode the PIN is entered on the paired phone with the approval. */
        class NeedsAdminPin(limit: Long, amount: Long, val onPairedPhone: Boolean) : OverLimit(limit, amount)
        class NeedsAcknowledgement(limit: Long, amount: Long) : OverLimit(limit, amount)
    }
}

object LimitRules {

    fun effectiveLimit(settings: LimitSettings, actionId: String): Long? =
        settings.perAction[actionId]?.takeIf { it > 0 } ?: settings.generalLimit?.takeIf { it > 0 }

    /** Equal to the limit is allowed; strictly above it is over. */
    fun isOver(amountPesewas: Long, limitPesewas: Long?) = limitPesewas != null && amountPesewas > limitPesewas

    fun evaluate(settings: LimitSettings, actionId: String, amountPesewas: Long, mode: AppMode): LimitDecision {
        val limit = effectiveLimit(settings, actionId)
        if (!isOver(amountPesewas, limit)) return LimitDecision.WithinLimit
        return when (settings.policy) {
            OverLimitPolicy.BLOCK -> LimitDecision.OverLimit.Blocked(limit!!, amountPesewas)
            OverLimitPolicy.REQUIRE_ADMIN_PIN ->
                LimitDecision.OverLimit.NeedsAdminPin(limit!!, amountPesewas, onPairedPhone = mode == AppMode.SERVER)
            OverLimitPolicy.WARN -> LimitDecision.OverLimit.NeedsAcknowledgement(limit!!, amountPesewas)
        }
    }

    fun overLimitReason(limitPesewas: Long) = "Over your limit of ${formatGhs(limitPesewas)}"

    fun formatGhs(pesewas: Long) = "GHS %d.%02d".format(pesewas / 100, pesewas % 100)
}
