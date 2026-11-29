package com.example.streetpay.ussd

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.example.streetpay.data.AppMode
import com.example.streetpay.data.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Check Balance" from the Analytics tab. On this phone: fingerprint unlocks the saved MoMo PIN,
 * then the MTN steps run. On a paired Standard phone: the Server phone runs the steps and asks
 * this phone for the PIN at the PIN screen. Keeps the latest checked balance.
 */
object BalanceCheck {
    private const val KEY_CURRENT = "ussd_balance_current"
    private const val KEY_AVAILABLE = "ussd_balance_available"
    private const val KEY_AT = "ussd_balance_at"
    private const val KEY_LOG = "ussd_balance_log"
    private const val KEY_SIM = "momo_sim_account"

    data class Saved(val currentPesewas: Long, val availablePesewas: Long?, val at: Long, val viaServer: Boolean = false)

    /** Why a check can't start yet; the UI resolves these one by one. */
    enum class Blocker { NO_PIN, NO_LOCK, PIN_NEEDS_RESAVE, NO_CALL_PERMISSION, SERVICE_OFF, ALREADY_RUNNING, SERVER_USE_PAIRED_PHONE }

    private val _saved = MutableStateFlow<Saved?>(null)
    val saved: StateFlow<Saved?> = _saved.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun load(context: Context): Saved? {
        // The first test build kept the PIN without a fingerprint lock: remove it (save it again with fingerprint).
        if (com.example.streetpay.SecurePinStore.getPin(context) != null) com.example.streetpay.SecurePinStore.clearPin(context)
        val p = AppPrefs.prefs(context)
        val at = p.getLong(KEY_AT, 0)
        val s = if (at > 0) Saved(p.getLong(KEY_CURRENT, 0), p.getLong(KEY_AVAILABLE, -1).takeIf { it >= 0 }, at,
            p.getBoolean("ussd_balance_via_server", false)) else null
        _saved.value = s
        return s
    }

    /** True when this phone should ask its paired Server phone instead of dialling itself. */
    fun usesServer(context: Context) =
        AppPrefs.appMode(context) == AppMode.STANDARD && RemoteBalanceClient.canUse(context)

    fun blocker(context: Context): Blocker? {
        if (UssdRunner.isActive || RemoteBalanceClient.running.value) return Blocker.ALREADY_RUNNING
        if (usesServer(context)) {
            return when (MoMoPinVault.status(context)) {
                MoMoPinVault.Status.READY, MoMoPinVault.Status.NOT_SAVED -> null // can type it if not saved
                MoMoPinVault.Status.NEEDS_RESAVE -> Blocker.PIN_NEEDS_RESAVE
                MoMoPinVault.Status.NO_LOCK_SET_UP -> null
            }
        }
        when (MoMoPinVault.status(context)) {
            MoMoPinVault.Status.READY -> Unit
            MoMoPinVault.Status.NOT_SAVED ->
                return if (AppPrefs.appMode(context) == AppMode.SERVER) Blocker.SERVER_USE_PAIRED_PHONE else Blocker.NO_PIN
            MoMoPinVault.Status.NEEDS_RESAVE -> return Blocker.PIN_NEEDS_RESAVE
            MoMoPinVault.Status.NO_LOCK_SET_UP -> return Blocker.NO_LOCK
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return Blocker.NO_CALL_PERMISSION
        if (!UssdRunner.isServiceEnabled(context)) return Blocker.SERVICE_OFF
        return null
    }

    /** Starts the check (call only when [blocker] is null). */
    fun start(activity: FragmentActivity) {
        _lastError.value = null
        if (usesServer(activity)) {
            if (!RemoteBalanceClient.start(activity)) _lastError.value = "Not connected to the server phone."
            return
        }
        MoMoPinVault.unlock(activity, "Check MoMo balance", "Confirm it's you to use your saved MoMo PIN") { pin, problem ->
            if (pin == null) {
                problem?.let { _lastError.value = it }
                return@unlock
            }
            val app = activity.applicationContext
            val ok = UssdRunner.start(app, MtnProcedures.checkBalance, chosenSimHandle(app), UssdRunner.PinSource.InMemory(pin)) { recordResult(app, it) }
            if (!ok && _lastError.value == null) _lastError.value = "A check is already running."
        }
    }

    fun recordResult(context: Context, result: UssdRunner.State) {
        when (result) {
            is UssdRunner.State.Done -> {
                val current = result.result[MtnProcedures.KEY_CURRENT]?.toLongOrNull()
                val available = result.result[MtnProcedures.KEY_AVAILABLE]?.toLongOrNull()
                if (current != null) save(context, Saved(current, available, result.at))
                log(context, result.at, ok = true, note = null)
            }
            is UssdRunner.State.Failed -> {
                _lastError.value = result.reason
                log(context, result.at, ok = false, note = result.reason)
            }
            else -> Unit
        }
    }

    fun saveFromServer(context: Context, current: Long, available: Long?, at: Long) {
        save(context, Saved(current, available, at, viaServer = true))
        log(context, at, ok = true, note = "via server phone")
    }

    /** The balance MTN showed after a payment (e.g. Send Cash's "Your Balance is GHS ..."). */
    fun recordBalanceFromUssd(context: Context, currentPesewas: Long, at: Long) {
        save(context, Saved(currentPesewas, null, at))
    }

    fun setError(reason: String) { _lastError.value = reason }
    fun clearError() { _lastError.value = null }

    private fun save(context: Context, s: Saved) {
        AppPrefs.prefs(context).edit()
            .putLong(KEY_CURRENT, s.currentPesewas)
            .putLong(KEY_AVAILABLE, s.availablePesewas ?: -1)
            .putLong(KEY_AT, s.at)
            .putBoolean("ussd_balance_via_server", s.viaServer)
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

    fun chosenSimHandle(context: Context): PhoneAccountHandle? {
        val id = chosenSimId(context) ?: return null
        return sims(context).firstOrNull { it.id == id }?.handle
    }
}
