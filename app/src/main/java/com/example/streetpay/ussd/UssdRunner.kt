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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs one [UssdProcedure] at a time. Holds the session only in memory (nothing about it, and
 * certainly not the PIN, is written to storage). The accessibility service feeds it screens.
 */
object UssdRunner {
    private const val TAG = "UssdRunner"
    /** How long the PIN screen may wait for the paired phone's fingerprint approval. */
    const val PIN_WAIT_MS = 60_000L

    /** Where the PIN comes from for one run. It is never stored by the runner. */
    sealed class PinSource {
        /** Already unlocked on this phone (fingerprint); wiped when the run ends. */
        class InMemory(val pin: CharArray) : PinSource()
        /**
         * Asked for at the PIN screen (Server mode: from the paired phone). [ask] gets the fee
         * and must call back once with the PIN, or null and a reason.
         */
        class Remote(val ask: (feePesewas: Long, deliver: (CharArray?, String?) -> Unit) -> Unit) : PinSource()
    }

    sealed class State {
        object Idle : State()
        data class AwaitingPin(val procedureId: String) : State()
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
        val pinSource: PinSource,
        var waitingForPin: Boolean = false,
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
    fun start(
        context: Context,
        procedure: UssdProcedure,
        phoneAccount: PhoneAccountHandle?,
        pinSource: PinSource,
        onFinished: (State) -> Unit
    ): Boolean {
        if (session != null) {
            (pinSource as? PinSource.InMemory)?.pin?.fill('0')
            return false
        }
        val app = context.applicationContext
        val s = Session(procedure, app, pinSource = pinSource, onFinished = onFinished)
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
                now - s.startedAt > s.procedure.totalTimeoutMs + (if (s.pinSource is PinSource.Remote) PIN_WAIT_MS else 0) ->
                    abort("It took too long. Nothing was changed.", null)
                s.waitingForPin && now - s.screenSince > PIN_WAIT_MS ->
                    abort("The PIN wasn't given in time. Nothing was paid.", null)
                !s.waitingForPin && now - s.screenSince > s.procedure.screenTimeoutMs ->
                    abort("MTN didn't answer in time.", null)
                else -> scheduleTimeoutCheck()
            }
        }, 1_000)
    }

    /** Called by the accessibility service for every screen of the phone's USSD dialog. */
    fun onScreen(service: TransPayUssdService, screen: UssdScreen) {
        val s = session ?: return
        if (s.waitingForPin) return
        val signature = screen.normalized
        // Don't react to our own answer still being on screen.
        if (signature == s.lastAnsweredSignature) return

        when (val d = UssdEngine.decide(s.procedure, s.stepIndex, screen)) {
            UssdDecision.Wait -> Unit
            is UssdDecision.Respond -> {
                if (!d.pin) {
                    send(s, service, d.text.orEmpty(), signature, d.next)
                    return
                }
                when (val source = s.pinSource) {
                    is PinSource.InMemory -> send(s, service, String(source.pin), signature, d.next)
                    is PinSource.Remote -> {
                        s.waitingForPin = true
                        s.screenSince = SystemClock.elapsedRealtime()
                        _state.value = State.AwaitingPin(s.procedure.id)
                        val fee = UssdEngine.amountAfter("Fee is", screen.text) ?: 0L
                        source.ask(fee) { pin, reason ->
                            handler.post {
                                if (session !== s || !s.waitingForPin) { pin?.fill('0'); return@post }
                                s.waitingForPin = false
                                val svc = TransPayUssdService.instance
                                if (pin == null || svc == null) {
                                    svc?.cancelDialog()
                                    finish(State.Failed(s.procedure.id, reason ?: "Not approved on the paired phone.", false, System.currentTimeMillis()), svc)
                                } else {
                                    send(s, svc, String(pin), signature, d.next)
                                    pin.fill('0')
                                }
                            }
                        }
                    }
                }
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

    private fun send(s: Session, service: TransPayUssdService, text: String, signature: String, next: Int) {
        if (text.isEmpty() || !service.answer(text)) {
            service.cancelDialog()
            finish(State.Failed(s.procedure.id, "Couldn't type into the MTN box.", false, System.currentTimeMillis()), service)
            return
        }
        s.lastAnsweredSignature = signature
        s.stepIndex = next
        s.screenSince = SystemClock.elapsedRealtime()
        _state.value = State.Running(s.procedure.id, s.procedure.steps.getOrNull(next)?.name ?: "Finishing")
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
        (s.pinSource as? PinSource.InMemory)?.pin?.fill('0') // wipe the PIN as soon as the run ends
        _state.value = result
        Log.i(TAG, "${s.procedure.id} finished: ${result::class.simpleName}") // never logs screen text or amounts
        s.onFinished(result)
    }
}
