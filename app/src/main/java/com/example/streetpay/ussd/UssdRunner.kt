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

/** Shows the data to a person and calls back once: true = go on, false = cancel. */
typealias Confirmer = (data: Map<String, String>, decide: (Boolean) -> Unit) -> Unit

/**
 * Runs one [UssdProcedure] at a time. Holds the session only in memory (nothing about it, and
 * certainly not the PIN, is written to storage). The accessibility service feeds it screens.
 */
object UssdRunner {
    private const val TAG = "UssdRunner"
    /** How long the PIN screen may wait for the paired phone's fingerprint approval. */
    const val PIN_WAIT_MS = 60_000L
    /** How long a person has to confirm the recipient's name shown by the network. */
    const val CONFIRM_WAIT_MS = 60_000L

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
        data class AwaitingConfirm(val procedureId: String, val data: Map<String, String>) : State()
        data class Running(val procedureId: String, val step: String) : State()
        /** [result] includes everything captured on the way. */
        data class Done(val procedureId: String, val result: Map<String, String>, val at: Long) : State()
        /**
         * [uncertain] = the PIN was already typed for a money-moving procedure, so TransPay can't
         * say nothing was sent: the person must check the MTN SMS / balance.
         */
        data class Failed(val procedureId: String, val reason: String, val wrongPin: Boolean, val at: Long, val uncertain: Boolean = false) : State()
    }

    /** Set on [State.Done] when the money moved but a later screen (e.g. the ID page) wasn't read. */
    const val KEY_INCOMPLETE = "incomplete"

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
        val confirmer: Confirmer?,
        var waitingForPin: Boolean = false,
        var waitingForConfirm: Boolean = false,
        var pinSent: Boolean = false,
        var committed: Boolean = false,
        /** False until *170# has actually been dialled (a leftover dialog may be closed first). */
        var dialed: Boolean = false,
        val captured: MutableMap<String, String> = mutableMapOf(),
        /** Cover the MTN dialog with a TransPay screen (Settings > "Show MTN screens" off). */
        val cover: Boolean,
        val serverMode: Boolean,
        val onFinished: (State) -> Unit
    ) {
        val movesMoney: Boolean get() = procedure.steps.any { it.commits }
    }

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
     * [confirmer] handles confirm steps; by default a box is shown over the USSD dialog.
     */
    @Synchronized
    fun start(
        context: Context,
        procedure: UssdProcedure,
        phoneAccount: PhoneAccountHandle?,
        pinSource: PinSource,
        confirmer: Confirmer? = null,
        onFinished: (State) -> Unit
    ): Boolean {
        if (session != null) {
            (pinSource as? PinSource.InMemory)?.pin?.fill('0')
            return false
        }
        val app = context.applicationContext
        val s = Session(
            procedure, app, pinSource = pinSource, confirmer = confirmer,
            cover = !com.example.streetpay.data.AppPrefs.showUssdScreens(app),
            serverMode = com.example.streetpay.data.AppPrefs.appMode(app) == com.example.streetpay.data.AppMode.SERVER,
            onFinished = onFinished
        )
        session = s
        _state.value = State.Running(procedure.id, procedure.steps.first().name)
        refreshCover(s) // up before the dialog appears, so it never flashes
        scheduleTimeoutCheck()
        // An MTN dialog left open by an earlier session would be mistaken for the new one's
        // screens: close it first, ignore its text, and dial a moment later.
        val svc = TransPayUssdService.instance
        val leftover = svc?.currentScreen()?.takeIf { it.normalized.isNotEmpty() }
        if (leftover != null && svc != null) {
            Log.i(TAG, "Closing a leftover USSD dialog before dialling")
            s.lastAnsweredSignature = leftover.normalized
            svc.cancelDialog()
            handler.postDelayed({ if (session === s) dial(s, phoneAccount) }, LEFTOVER_CLOSE_MS)
            return true
        }
        return dial(s, phoneAccount)
    }

    private const val LEFTOVER_CLOSE_MS = 1_500L

    private fun dial(s: Session, phoneAccount: PhoneAccountHandle?): Boolean = try {
        val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(s.procedure.dialCode)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        phoneAccount?.let { intent.putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
        s.appContext.startActivity(intent)
        s.dialed = true
        s.screenSince = SystemClock.elapsedRealtime()
        true
    } catch (e: Exception) {
        Log.w(TAG, "Could not dial: ${e.javaClass.simpleName}")
        finish(State.Failed(s.procedure.id, "Couldn't dial ${s.procedure.dialCode}. Allow TransPay to make calls.", false, System.currentTimeMillis()), null)
        false
    }

    private fun scheduleTimeoutCheck() {
        handler.postDelayed({
            val s = session ?: return@postDelayed
            val now = SystemClock.elapsedRealtime()
            val humanWait = (if (s.pinSource is PinSource.Remote) PIN_WAIT_MS else 0) + (if (s.movesMoney) CONFIRM_WAIT_MS else 0)
            when {
                now - s.startedAt > s.procedure.totalTimeoutMs + humanWait ->
                    abort("It took too long.", null)
                s.waitingForPin && now - s.screenSince > PIN_WAIT_MS ->
                    abort("The PIN wasn't given in time.", null)
                s.waitingForConfirm && now - s.screenSince > CONFIRM_WAIT_MS ->
                    abort("The recipient wasn't confirmed in time.", null)
                !s.waitingForPin && !s.waitingForConfirm && now - s.screenSince > s.procedure.screenTimeoutMs ->
                    abort("MTN didn't answer in time.", null)
                else -> scheduleTimeoutCheck()
            }
        }, 1_000)
    }

    /** Called by the accessibility service for every screen of the phone's USSD dialog. */
    fun onScreen(service: TransPayUssdService, screen: UssdScreen) {
        val s = session ?: return
        if (!s.dialed || s.waitingForPin || s.waitingForConfirm) return
        val signature = screen.normalized
        // Don't react to our own answer still being on screen.
        if (signature == s.lastAnsweredSignature) return

        when (val d = UssdEngine.decide(s.procedure, s.stepIndex, screen)) {
            UssdDecision.Wait -> Unit
            is UssdDecision.Respond -> {
                s.captured.putAll(d.captured)
                if (d.commits) s.committed = true // the money has moved: from now on this run is a success
                if (!d.pin) {
                    send(s, service, d.text.orEmpty(), signature, d.next)
                    return
                }
                when (val source = s.pinSource) {
                    is PinSource.InMemory -> { s.pinSent = true; send(s, service, String(source.pin), signature, d.next) }
                    is PinSource.Remote -> {
                        s.waitingForPin = true
                        s.screenSince = SystemClock.elapsedRealtime()
                        _state.value = State.AwaitingPin(s.procedure.id)
                        refreshCover(s)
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
                                    s.pinSent = true
                                    send(s, svc, String(pin), signature, d.next)
                                    pin.fill('0')
                                }
                            }
                        }
                    }
                }
            }
            is UssdDecision.Confirm -> {
                s.captured.putAll(d.data)
                s.waitingForConfirm = true
                s.screenSince = SystemClock.elapsedRealtime()
                _state.value = State.AwaitingConfirm(s.procedure.id, d.data)
                refreshCover(s)
                val confirmer: Confirmer = s.confirmer ?: { data, decide ->
                    val svc = TransPayUssdService.instance
                    if (svc == null) decide(false)
                    // With the cover up, the name appears on the cover itself; otherwise a small box.
                    else if (s.cover && svc.showCoverConfirm(data, decide)) Unit
                    else svc.showConfirm("Confirm before sending", MtnProcedures.confirmLines(data), "Yes, continue", decide)
                }
                confirmer(d.data) { ok ->
                    handler.post {
                        if (session !== s || !s.waitingForConfirm) return@post
                        s.waitingForConfirm = false
                        val svc = TransPayUssdService.instance
                        // The MTN session may have ended while the person was deciding: only answer
                        // if the same summary is still on screen.
                        // Same summary screen still up (its text may have been re-read slightly differently).
                        val stillThere = svc?.currentScreen()?.let { cur ->
                            cur.normalized == signature || (cur.hasInput && s.procedure.steps.getOrNull(s.stepIndex)?.matches?.invoke(cur) == true)
                        } == true
                        when {
                            !ok -> {
                                svc?.cancelDialog()
                                finish(State.Failed(s.procedure.id, "Cancelled: the recipient wasn't confirmed. Nothing was sent.", false, System.currentTimeMillis()), svc)
                            }
                            svc == null || !stillThere -> {
                                svc?.cancelDialog()
                                finish(State.Failed(s.procedure.id, "The MTN screen changed while waiting for your answer. Nothing was sent.", false, System.currentTimeMillis()), svc)
                            }
                            else -> send(s, svc, d.answer, signature, d.next)
                        }
                    }
                }
            }
            is UssdDecision.Finish -> {
                service.closeDialog()
                finish(State.Done(s.procedure.id, s.captured + d.result, System.currentTimeMillis()), service)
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
        refreshCover(s)
    }

    private fun refreshCover(s: Session) {
        if (!s.cover) return
        val info = UssdCover.build(s.procedure, s.stepIndex, s.pinSent, s.waitingForConfirm, s.waitingForPin, s.serverMode)
        TransPayUssdService.instance?.showCover(info) { userCancel() }
    }

    /** Cancel on the cover. Only before the PIN is typed: after that, the run must finish. */
    fun userCancel() {
        val s = session ?: return
        if (s.pinSent || s.committed) return
        abort("Cancelled by you.", null)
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
        TransPayUssdService.instance?.let { it.hideConfirm(); it.hideCover() }
        val final = outcome(result, s.committed, s.pinSent, s.movesMoney, s.captured)
        _state.value = final
        // MTN sometimes shows one more message after the session is closed: dismiss it so it can't
        // be mistaken for the next session's first screen.
        handler.postDelayed({
            if (session == null) TransPayUssdService.instance?.let { svc ->
                svc.currentScreen()?.takeIf { it.normalized.isNotEmpty() && !it.hasInput }?.let { svc.closeDialog() }
            }
        }, 2_500)
        Log.i(TAG, "${s.procedure.id} finished: ${final::class.simpleName}") // never logs screen text or amounts
        s.onFinished(final)
    }

    /**
     * What a run really ended as. Once the network said the money moved, it's a success whatever
     * happens next. After the PIN was typed but before that message, a failure is "uncertain":
     * never reported as "nothing was sent".
     */
    internal fun outcome(result: State, committed: Boolean, pinSent: Boolean, movesMoney: Boolean, captured: Map<String, String>): State {
        if (result !is State.Failed) return result
        if (committed) return State.Done(result.procedureId, captured + (KEY_INCOMPLETE to "1"), result.at)
        if (movesMoney && pinSent && !result.wrongPin) {
            val why = result.reason.removeSuffix(".").removeSuffix(". Nothing was sent")
            return result.copy(
                reason = "TransPay couldn't confirm if the money was sent ($why). Check the MTN SMS and your balance before trying again.",
                uncertain = true
            )
        }
        if (movesMoney && !result.reason.contains("Nothing was sent")) {
            return result.copy(reason = result.reason.trimEnd() + " Nothing was sent.")
        }
        return result
    }
}
