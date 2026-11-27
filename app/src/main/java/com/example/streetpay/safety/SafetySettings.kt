package com.example.streetpay.safety

import android.content.Context
import android.util.Log
import com.example.streetpay.actions.ActionRegistry
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.security.SecurePrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Limits, over-limit policy and alert settings, kept in encrypted storage. Every change is written
 * to the safety_audit table. Callers must have checked the admin PIN for limit/policy changes.
 */
object SafetySettings {
    private const val TAG = "SafetySettings"
    private const val PREFS = "streetpay_safety"
    private const val KEY_GENERAL = "limit_general"
    private const val KEY_ACTION_PREFIX = "limit_action_"
    private const val KEY_POLICY = "over_limit_policy"
    private const val KEY_CHANNEL = "alert_channel"
    private const val KEY_ALERT_NAME = "alert_name"

    data class State(
        val limits: LimitSettings = LimitSettings(),
        val channel: AlertChannel = AlertChannel.SMS_AUTOMATIC,
        val alertName: String? = null,
        /** True if stored settings couldn't be read: actions are then blocked, never let through. */
        val damaged: Boolean = false
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private fun prefs(context: Context) = SecurePrefs.get(context, PREFS)

    fun load(context: Context): State {
        val loaded = try {
            val p = prefs(context)
            val perAction = ActionRegistry.all.mapNotNull { a ->
                p.getLong(KEY_ACTION_PREFIX + a.id, -1).takeIf { it > 0 }?.let { a.id to it }
            }.toMap()
            State(
                limits = LimitSettings(
                    generalLimit = p.getLong(KEY_GENERAL, -1).takeIf { it > 0 },
                    perAction = perAction,
                    policy = OverLimitPolicy.parse(p.getString(KEY_POLICY, null))
                ),
                channel = AlertChannel.parse(p.getString(KEY_CHANNEL, null)),
                alertName = p.getString(KEY_ALERT_NAME, null)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Safety settings unreadable; failing closed", e)
            State(limits = LimitSettings(policy = OverLimitPolicy.BLOCK), damaged = true)
        }
        _state.value = loaded
        return loaded
    }

    suspend fun setGeneralLimit(context: Context, pesewas: Long?, confirmedBy: String) {
        prefs(context).edit().putLong(KEY_GENERAL, pesewas ?: -1).commit()
        audit(context, "General limit set to ${pesewas?.let(LimitRules::formatGhs) ?: "no limit"}", confirmedBy)
        load(context)
    }

    suspend fun setActionLimit(context: Context, actionId: String, pesewas: Long?, confirmedBy: String) {
        prefs(context).edit().putLong(KEY_ACTION_PREFIX + actionId, pesewas ?: -1).commit()
        val title = ActionRegistry.get(actionId)?.title ?: actionId
        audit(context, "$title limit set to ${pesewas?.let(LimitRules::formatGhs) ?: "general limit"}", confirmedBy)
        load(context)
    }

    suspend fun setPolicy(context: Context, policy: OverLimitPolicy, confirmedBy: String) {
        prefs(context).edit().putString(KEY_POLICY, policy.name).commit()
        audit(context, "Over-limit policy set to ${policy.title}", confirmedBy)
        load(context)
    }

    suspend fun setChannel(context: Context, channel: AlertChannel) {
        prefs(context).edit().putString(KEY_CHANNEL, channel.name).commit()
        audit(context, "Trustee alerts: ${channel.title}", "this phone")
        load(context)
    }

    suspend fun setAlertName(context: Context, name: String?) {
        val clean = name?.trim()?.take(30)?.takeIf { it.isNotEmpty() }
        prefs(context).edit().putString(KEY_ALERT_NAME, clean).commit()
        load(context)
    }

    suspend fun audit(context: Context, change: String, confirmedBy: String) {
        runCatching {
            AppDatabase.getDatabase(context).safetyAuditDao()
                .insert(SafetyAuditEntity(at = System.currentTimeMillis(), change = change, confirmedBy = confirmedBy))
        }
    }
}
