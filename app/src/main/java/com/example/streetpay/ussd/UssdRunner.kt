package com.example.streetpay.ussd

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import com.example.streetpay.SecurePinStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs one [UssdProcedure] at a time. Holds the session only in memory (nothing about it, and
 * certainly not the PIN, is written to storage). The accessibility service feeds it screens.
 */
object UssdRunner {
    private const val TAG = "UssdRunner"

    sealed class State {
        object Idle : State()
        data class Running(val procedureId: String, val step: String) : State()
        data class Done(val procedureId: String, val result: Map<String, String>, val at: Long) : State()
        data class Failed(val procedureId: String, val reason: String, val wrongPin: Boolean, val at: Long) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private class Session(
        val procedure: UssdProcedure,
        val appContext: Context,
        var stepIndex: Int = 0,
        var lastAnsweredSignature: String? = null,
        val startedAt: Long = SystemClock.elapsedRealtime(),
        var screenSince: Long = SystemClock.elapsedRealtime(),
        val onFinished: (State) -> Unit
    )

    @Volatile private var session: Session? = null
    private val handler = Handler(Looper.getMainLooper())

    val isActive: Boolean get() = session != null

    fun isServiceEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(context, TransPayUssdService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    /**
     * Dials the procedure's code and starts following the screens. Returns false if a run is
     * already going, or the call couldn't be placed. [phoneAccount] picks the SIM on dual-SIM phones.
     */
    @Synchronized
    fun start(context: Context, procedure: UssdProcedure, phoneAccount: PhoneAccountHandle?, onFinished: (State) -> Unit): Boolean {
        if (session != null) return false
        val app = context.applicationContext
        val s = Session(procedure, app, onFinished = onFinished)
        session = s
        _state.value = State.Running(procedure.id, procedure.steps.first().name)
        return try {
            val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(procedure.dialCode)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            phoneAccount?.let { intent.putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
            app.startActivity(intent)
            scheduleTimeoutCheck()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not dial: ${e.javaClass.simpleName}")
            finish(State.Failed(procedure.id, "Couldn't dial ${procedure.dialCode}. Allow TransPay to make calls.", false, System.currentTimeMillis()), null)
            false
        }
    }

    private fun scheduleTimeoutCheck() {
        handler.postDelayed({
            val s = session ?: return@postDelayed
            val now = SystemClock.elapsedRealtime()
            when {
                now - s.startedAt > s.procedure.totalTimeoutMs ->
                    abort("It took too long. Nothing was changed.", null)
                now - s.screenSince > s.procedure.screenTimeoutMs ->
                    abort("MTN didn't answer in time.", null)
                else -> scheduleTimeoutCheck()
            }
        }, 1_000)
    }

    /** Called by the accessibility service for every screen of the phone's USSD dialog. */
    fun onScreen(service: TransPayUssdService, screen: UssdScreen) {
        val s = session ?: return
        val signature = screen.normalized
        // Don't react to our own answer still being on screen.
        if (signature == s.lastAnsweredSignature) return

        when (val d = UssdEngine.decide(s.procedure, s.stepIndex, screen)) {
            UssdDecision.Wait -> Unit
            is UssdDecision.Respond -> {
                val text = if (d.pin) SecurePinStore.getPin(s.appContext) else d.text
                if (text.isNullOrEmpty()) {
                    service.cancelDialog()
                    finish(State.Failed(s.procedure.id, "No MoMo PIN saved. Set it in Settings > Security.", false, System.currentTimeMillis()), service)
                    return
                }
                val sent = service.answer(text)
                if (!sent) {
                    service.cancelDialog()
                    finish(State.Failed(s.procedure.id, "Couldn't type into the MTN box.", false, System.currentTimeMillis()), service)
                    return
                }
                s.lastAnsweredSignature = signature
                s.stepIndex = d.next
                s.screenSince = SystemClock.elapsedRealtime()
                _state.value = State.Running(s.procedure.id, s.procedure.steps.getOrNull(d.next)?.name ?: "Finishing")
            }
            is UssdDecision.Finish -> {
                service.closeDialog()
                finish(State.Done(s.procedure.id, d.result, System.currentTimeMillis()), service)
            }
            is UssdDecision.Fail -> {
                service.cancelDialog()
                finish(State.Failed(s.procedure.id, d.reason, d.wrongPin, System.currentTimeMillis()), service)
            }
        }
    }

    /** Stops the run from outside (timeout, user cancel). */
    fun abort(reason: String, service: TransPayUssdService?) {
        val s = session ?: return
        (service ?: TransPayUssdService.instance)?.cancelDialog()
        finish(State.Failed(s.procedure.id, reason, false, System.currentTimeMillis()), service)
    }

    @Synchronized
    private fun finish(result: State, service: TransPayUssdService?) {
        val s = session ?: return
        session = null
        handler.removeCallbacksAndMessages(null)
        _state.value = result
        Log.i(TAG, "${s.procedure.id} finished: ${result::class.simpleName}") // never logs screen text or amounts
        s.onFinished(result)
    }
}
