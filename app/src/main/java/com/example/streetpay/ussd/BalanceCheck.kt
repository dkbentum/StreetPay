package com.example.streetpay.ussd

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.example.streetpay.SecurePinStore
import com.example.streetpay.data.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** "Check Balance" from the Analytics tab: runs the MTN procedure and keeps the latest result. */
object BalanceCheck {
    private const val KEY_CURRENT = "ussd_balance_current"
    private const val KEY_AVAILABLE = "ussd_balance_available"
    private const val KEY_AT = "ussd_balance_at"
    private const val KEY_LOG = "ussd_balance_log"
    private const val KEY_SIM = "momo_sim_account"

    data class Saved(val currentPesewas: Long, val availablePesewas: Long?, val at: Long)

    /** Why a check can't start yet; the UI resolves these one by one. */
    enum class Blocker { NO_PIN, NO_CALL_PERMISSION, SERVICE_OFF, ALREADY_RUNNING }

    private val _saved = MutableStateFlow<Saved?>(null)
    val saved: StateFlow<Saved?> = _saved.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun load(context: Context): Saved? {
        val p = AppPrefs.prefs(context)
        val at = p.getLong(KEY_AT, 0)
        val s = if (at > 0) Saved(p.getLong(KEY_CURRENT, 0), p.getLong(KEY_AVAILABLE, -1).takeIf { it >= 0 }, at) else null
        _saved.value = s
        return s
    }

    fun blocker(context: Context): Blocker? = when {
        UssdRunner.isActive -> Blocker.ALREADY_RUNNING
        SecurePinStore.getPin(context) == null -> Blocker.NO_PIN
        ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED -> Blocker.NO_CALL_PERMISSION
        !UssdRunner.isServiceEnabled(context) -> Blocker.SERVICE_OFF
        else -> null
    }

    /** Starts the check. Returns false if it couldn't start (see [blocker]). */
    fun start(context: Context): Boolean {
        if (blocker(context) != null) return false
        _lastError.value = null
        val app = context.applicationContext
        return UssdRunner.start(app, MtnProcedures.checkBalance, chosenSim(app)) { result ->
            when (result) {
                is UssdRunner.State.Done -> {
                    val current = result.result[MtnProcedures.KEY_CURRENT]?.toLongOrNull()
                    val available = result.result[MtnProcedures.KEY_AVAILABLE]?.toLongOrNull()
                    if (current != null) save(app, Saved(current, available, result.at))
                    log(app, result.at, ok = true, note = null)
                }
                is UssdRunner.State.Failed -> {
                    _lastError.value = result.reason
                    log(app, result.at, ok = false, note = result.reason)
                }
                else -> Unit
            }
        }
    }

    private fun save(context: Context, s: Saved) {
        AppPrefs.prefs(context).edit()
            .putLong(KEY_CURRENT, s.currentPesewas)
            .putLong(KEY_AVAILABLE, s.availablePesewas ?: -1)
            .putLong(KEY_AT, s.at)
            .apply()
        _saved.value = s
    }

    /** Last 20 checks (time, ok, reason) for troubleshooting; never contains amounts or the PIN. */
    private fun log(context: Context, at: Long, ok: Boolean, note: String?) {
        val p = AppPrefs.prefs(context)
        val arr = runCatching { JSONArray(p.getString(KEY_LOG, "[]")) }.getOrDefault(JSONArray())
        arr.put(JSONObject().put("at", at).put("ok", ok).put("note", note ?: JSONObject.NULL))
        val trimmed = JSONArray().apply { for (i in maxOf(0, arr.length() - 20) until arr.length()) put(arr.get(i)) }
        p.edit().putString(KEY_LOG, trimmed.toString()).apply()
    }

    // ---------------- SIM choice (dual-SIM phones) ----------------

    data class Sim(val id: String, val label: String, val handle: PhoneAccountHandle)

    @SuppressLint("MissingPermission")
    fun sims(context: Context): List<Sim> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        return runCatching {
            telecom.callCapablePhoneAccounts.mapIndexed { i, h ->
                val label = telecom.getPhoneAccount(h)?.label?.toString()?.takeIf { it.isNotBlank() } ?: "SIM ${i + 1}"
                Sim(h.id, label, h)
            }
        }.getOrDefault(emptyList())
    }

    fun chosenSimId(context: Context): String? = AppPrefs.prefs(context).getString(KEY_SIM, null)

    fun chooseSim(context: Context, id: String?) {
        AppPrefs.prefs(context).edit().putString(KEY_SIM, id).apply()
    }

    private fun chosenSim(context: Context): PhoneAccountHandle? {
        val id = chosenSimId(context) ?: return null
        return sims(context).firstOrNull { it.id == id }?.handle
    }
}
