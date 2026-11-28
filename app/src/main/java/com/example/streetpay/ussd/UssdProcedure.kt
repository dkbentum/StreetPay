package com.example.streetpay.ussd

/**
 * A USSD procedure described as data: what to dial, then for each expected screen how to
 * recognise it and what to answer. The runner never answers a screen it doesn't recognise.
 */
data class UssdProcedure(
    val id: String,
    val title: String,
    val dialCode: String,
    val steps: List<UssdStep>,
    val totalTimeoutMs: Long = 45_000,
    val screenTimeoutMs: Long = 15_000
)

data class UssdStep(
    val name: String,
    /** True when [UssdScreen.normalized] is this step's screen. */
    val matches: (UssdScreen) -> Boolean,
    val reply: UssdReply,
    /** Optional safety check; returns a reason to stop, or null to continue. */
    val guard: ((UssdScreen) -> String?)? = null
)

sealed class UssdReply {
    /** Type this text and press Send. */
    data class Enter(val text: String) : UssdReply()
    /** Type the stored MoMo PIN and press Send (the PIN only exists in memory at that moment). */
    object EnterPin : UssdReply()
    /** Read the result from this screen, then close the dialog. */
    data class Finish(val read: (UssdScreen) -> Map<String, String>?) : UssdReply()
}

/** What the USSD dialog shows right now. */
data class UssdScreen(val text: String, val hasInput: Boolean) {
    /** Lower case, "&" spaced out, all whitespace collapsed: tolerant of layout differences. */
    val normalized: String = text.lowercase().replace("&", " & ").replace(Regex("\\s+"), " ").trim()

    fun has(vararg phrases: String) = phrases.all { normalized.contains(it.lowercase()) }
    fun hasAny(vararg phrases: String) = phrases.any { normalized.contains(it.lowercase()) }
}

sealed class UssdDecision {
    /** Answer and move to step [next]. [pin] = type the stored PIN instead of [text]. */
    data class Respond(val text: String?, val pin: Boolean, val next: Int) : UssdDecision()
    data class Finish(val result: Map<String, String>) : UssdDecision()
    /** Stop, close the dialog, report [reason]. [wrongPin] = never retry automatically. */
    data class Fail(val reason: String, val wrongPin: Boolean = false) : UssdDecision()
    /** Nothing to do yet (loading screen, or our previous answer is still on screen). */
    object Wait : UssdDecision()
}

object UssdEngine {

    private val WRONG_PIN = listOf("wrong pin", "incorrect pin", "invalid pin", "pin is incorrect", "pin entered is", "wrong mm pin")
    private val FAILURE = listOf(
        "connection problem", "invalid mmi", "mmi code", "unknown application", "not allowed",
        "service unavailable", "temporarily unavailable", "try again later", "failed", "error", "invalid"
    )
    private val LOADING = listOf("ussd code running", "running ussd", "please wait", "sending", "loading")

    /**
     * Decides what to do with [screen] while waiting for step [stepIndex] of [procedure].
     * Unknown screens that ask for input stop the procedure: we never send a guessed answer.
     */
    fun decide(procedure: UssdProcedure, stepIndex: Int, screen: UssdScreen): UssdDecision {
        if (screen.normalized.isEmpty()) return UssdDecision.Wait
        if (WRONG_PIN.any { screen.normalized.contains(it) }) {
            return UssdDecision.Fail("MTN says the PIN is wrong. Update the MoMo PIN in Settings before trying again.", wrongPin = true)
        }
        val step = procedure.steps.getOrNull(stepIndex)
            ?: return UssdDecision.Fail("Unexpected extra screen")

        if (step.matches(screen)) {
            step.guard?.invoke(screen)?.let { return UssdDecision.Fail(it) }
            return when (val reply = step.reply) {
                is UssdReply.Enter -> if (screen.hasInput) UssdDecision.Respond(reply.text, pin = false, next = stepIndex + 1) else UssdDecision.Wait
                UssdReply.EnterPin -> if (screen.hasInput) UssdDecision.Respond(null, pin = true, next = stepIndex + 1) else UssdDecision.Wait
                is UssdReply.Finish -> reply.read(screen)?.let { UssdDecision.Finish(it) }
                    ?: UssdDecision.Fail("Couldn't read the result")
            }
        }

        // Our previous answer may still be showing while the next screen loads.
        val previous = procedure.steps.getOrNull(stepIndex - 1)
        if (previous != null && previous.matches(screen)) return UssdDecision.Wait
        if (LOADING.any { screen.normalized.contains(it) } && !screen.hasInput) return UssdDecision.Wait
        if (FAILURE.any { screen.normalized.contains(it) }) return UssdDecision.Fail("MTN replied: ${screen.text.trim().take(120)}")
        return UssdDecision.Fail("The MTN menu looked different from expected, so TransPay stopped without choosing anything.")
    }

    // ---------------- helpers used by procedures ----------------

    private val AMOUNT = "([\\d,]+\\.\\d{2})"

    /** Amount in pesewas after [label] ("Current Balance: GHS 1,234.56" -> 123456). */
    fun amountAfter(label: String, text: String): Long? {
        // Words of the label may be split across lines ("Available\n\nBalance").
        val labelPattern = label.trim().split(Regex("\\s+")).joinToString("\\s+") { Regex.escape(it) }
        val m = Regex("$labelPattern\\s*:?\\s*GHS\\s*$AMOUNT", RegexOption.IGNORE_CASE).find(text) ?: return null
        val cleaned = m.groupValues[1].replace(",", "")
        val (cedis, pesewas) = cleaned.split(".")
        return cedis.toLong() * 100 + pesewas.toLong()
    }
}

/** MTN Ghana procedures, exactly as supplied by the owner. */
object MtnProcedures {
    const val KEY_CURRENT = "currentPesewas"
    const val KEY_AVAILABLE = "availablePesewas"

    val checkBalance = UssdProcedure(
        id = "check_balance:MTN",
        title = "Check Balance",
        dialCode = "*170#",
        steps = listOf(
            // "Unlock more deals... 1) Transfer Money 2) MoMoPay&Pay Bill 3) Airtime&Bundles 4) Allow Cash Out 5) Financial # for next"
            UssdStep(
                name = "Main menu",
                matches = { it.has("transfer money", "momopay", "financial") },
                reply = UssdReply.Enter("6") // 6 = My Wallet (not shown on the first page)
            ),
            // "Download your statement on MoMo App now 1) Check Balance 2) Allow Cash Out 3) My Approvals ..."
            UssdStep(
                name = "My Wallet",
                matches = { it.has("check balance") && it.hasAny("my approvals", "statements") },
                reply = UssdReply.Enter("1")
            ),
            // "Fee is GHS 0.00. Enter MM PIN"
            UssdStep(
                name = "PIN",
                matches = { it.has("enter mm pin") },
                reply = UssdReply.EnterPin,
                guard = { screen ->
                    val fee = UssdEngine.amountAfter("Fee is", screen.text)
                    when {
                        fee == null -> "Couldn't read the fee, so TransPay stopped."
                        fee != 0L -> "MTN wants a fee of GHS %d.%02d for this check. TransPay stopped without paying.".format(fee / 100, fee % 100)
                        else -> null
                    }
                }
            ),
            // "Current Balance: GHS 0.02, Available Balance: GHS 0.03 Recents"
            UssdStep(
                name = "Balance",
                matches = { it.has("current balance") },
                reply = UssdReply.Finish { screen ->
                    val current = UssdEngine.amountAfter("Current Balance", screen.text) ?: return@Finish null
                    val available = UssdEngine.amountAfter("Available Balance", screen.text)
                    buildMap {
                        put(KEY_CURRENT, current.toString())
                        available?.let { put(KEY_AVAILABLE, it.toString()) }
                    }
                }
            )
        )
    )
}
