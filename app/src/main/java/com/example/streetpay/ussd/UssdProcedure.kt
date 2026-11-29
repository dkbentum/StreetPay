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
    val screenTimeoutMs: Long = 15_000,
    /** Headline on the screen that covers the MTN dialog ("Sending GHS 5.00 to 024..."). */
    val coverTitle: String = title
)

data class UssdStep(
    val name: String,
    /** True when [UssdScreen.normalized] is this step's screen. */
    val matches: (UssdScreen) -> Boolean,
    val reply: UssdReply,
    /** Optional safety check; returns a reason to stop, or null to continue. */
    val guard: ((UssdScreen) -> String?)? = null,
    /** The network sometimes skips this screen; then the next step's screen is accepted. */
    val optional: Boolean = false,
    /** Values to keep from this screen (e.g. the success message's details). */
    val capture: ((UssdScreen) -> Map<String, String>?)? = null,
    /**
     * Reaching this screen means the money has moved. After it, any problem still ends as a
     * success (with what was read), never as "failed".
     */
    val commits: Boolean = false
)

sealed class UssdReply {
    /** Type this text and press Send. */
    data class Enter(val text: String) : UssdReply()
    /** Type the stored MoMo PIN and press Send (the PIN only exists in memory at that moment). */
    object EnterPin : UssdReply()
    /** Read the result from this screen, then close the dialog. */
    data class Finish(val read: (UssdScreen) -> Map<String, String>?) : UssdReply()
    /**
     * Pause: show what [read] found (e.g. the recipient's name from MTN) to a person. Only if they
     * approve is [answer] typed; otherwise the session is cancelled.
     */
    data class Confirm(val read: (UssdScreen) -> Map<String, String>?, val answer: String) : UssdReply()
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
    data class Respond(
        val text: String?,
        val pin: Boolean,
        val next: Int,
        val captured: Map<String, String> = emptyMap(),
        val commits: Boolean = false
    ) : UssdDecision()
    /** Ask a person to approve [data]; on approval type [answer] and go to [next]. */
    data class Confirm(val data: Map<String, String>, val answer: String, val next: Int) : UssdDecision()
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
            val captured = step.capture?.invoke(screen).orEmpty()
            return when (val reply = step.reply) {
                is UssdReply.Enter -> if (screen.hasInput) UssdDecision.Respond(reply.text, false, stepIndex + 1, captured, step.commits) else UssdDecision.Wait
                UssdReply.EnterPin -> if (screen.hasInput) UssdDecision.Respond(null, true, stepIndex + 1, captured, step.commits) else UssdDecision.Wait
                is UssdReply.Finish -> reply.read(screen)?.let { UssdDecision.Finish(captured + it) }
                    ?: UssdDecision.Fail("Couldn't read the result")
                is UssdReply.Confirm -> when {
                    !screen.hasInput -> UssdDecision.Wait
                    else -> reply.read(screen)?.let { UssdDecision.Confirm(captured + it, reply.answer, stepIndex + 1) }
                        ?: UssdDecision.Fail("Couldn't read the details on the MTN summary, so TransPay stopped.")
                }
            }
        }

        // An optional screen that didn't appear: try the next step instead.
        if (step.optional) {
            val next = procedure.steps.getOrNull(stepIndex + 1)
            if (next != null && next.matches(screen)) return decide(procedure, stepIndex + 1, screen)
        }

        // Our previous answer may still be showing while the next screen loads.
        val previous = procedure.steps.getOrNull(stepIndex - 1)
        if (previous != null && previous.matches(screen)) return UssdDecision.Wait
        if (LOADING.any { screen.normalized.contains(it) } && !screen.hasInput) return UssdDecision.Wait
        if (FAILURE.any { screen.normalized.contains(it) }) return UssdDecision.Fail("MTN replied: ${screen.text.trim().take(120)}")
        // The person can't see MTN's screen behind the cover: say what it was so it can be added.
        val shown = screen.text.replace(Regex("\\s+"), " ").trim().take(220)
        return UssdDecision.Fail("The MTN menu looked different from expected, so TransPay stopped without choosing anything. MTN showed: \"$shown\"")
    }

    // ---------------- helpers used by procedures ----------------

    // "1", "1.5", "1.50", "1,200.00"; currency written GHS, GHC, GH¢ or GH₵.
    private const val AMOUNT = """([\d,]*\d(?:\.\d{1,2})?)"""
    const val CURRENCY = """(?:GHS|GHC|GH\s*¢|GH₵|¢)"""

    /** Amount in pesewas after [label] ("Current Balance: GHS 1,234.56" -> 123456). */
    fun amountAfter(label: String, text: String): Long? {
        // Words of the label may be split across lines ("Available\n\nBalance").
        val labelPattern = label.trim().split(Regex("\\s+")).joinToString("\\s+") { Regex.escape(it) }
        val m = Regex("""$labelPattern\s*:?\s*$CURRENCY\s*$AMOUNT""", RegexOption.IGNORE_CASE).find(text) ?: return null
        val cleaned = m.groupValues[1].replace(",", "")
        val cedis = cleaned.substringBefore(".").toLongOrNull() ?: return null
        val pesewas = cleaned.substringAfter(".", "").padEnd(2, '0').toLong()
        return cedis * 100 + pesewas
    }
}

/** MTN Ghana procedures, exactly as supplied by the owner. */
object MtnProcedures {
    const val KEY_CURRENT = "currentPesewas"
    const val KEY_AVAILABLE = "availablePesewas"

    val checkBalance = UssdProcedure(
        id = "check_balance:MTN",
        title = "Check Balance",
        coverTitle = "Checking your MTN balance",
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

    // ---------------- Send Cash (MTN to MTN) ----------------

    const val KEY_CONFIRM_NAME = "confirmName"
    const val KEY_CONFIRM_AMOUNT = "confirmAmountPesewas"
    const val KEY_FEE = "feePesewas"
    const val KEY_TAX = "taxPesewas"
    const val KEY_TOTAL = "totalPesewas"
    const val KEY_SENT_NAME = "sentName"
    const val KEY_SENT_AMOUNT = "sentAmountPesewas"
    const val KEY_BALANCE = "balancePesewas"
    const val KEY_TRANSACTION_ID = "transactionId"
    /** MTN's own summary text, shown in the confirm box because the MTN dialog is covered. */
    const val KEY_SUMMARY_TEXT = "summaryText"

    /** Typed when the person left the reference empty but MTN asks for one. */
    const val DEFAULT_REFERENCE = "Payment"

    private val SUMMARY_NAME = Regex("""Transfer\s+to\s+(.+?)\s+for\s+${UssdEngine.CURRENCY}""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SENT_NAME = Regex("""sent\s+${UssdEngine.CURRENCY}\s*[\d,]*\d(?:\.\d{1,2})?\s+to\s+(.+?)\s*\.\s*Fee""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TRANSACTION_ID = Regex("""Trans(?:action)?\s*ID\s*[:#.]?\s*([A-Za-z0-9.]*\d[A-Za-z0-9.]*)""", RegexOption.IGNORE_CASE)
    private val LONG_NUMBER = Regex("""\b\d{8,}\b""")
    private val SPACES = Regex("""\s+""")

    /** "50" for GHS 50.00, "50.50" for GHS 50.50: what a person would type. */
    fun amountText(pesewas: Long): String =
        if (pesewas % 100 == 0L) (pesewas / 100).toString() else "%d.%02d".format(pesewas / 100, pesewas % 100)

    /** The name MTN shows on the summary ("Transfer to ABIGAIL BENTUM GHUNNEY for GHS 0.01 ..."). */
    fun summaryName(text: String): String? =
        SUMMARY_NAME.find(text)?.groupValues?.get(1)?.replace(SPACES, " ")?.trim()?.takeIf { it.isNotEmpty() }

    /** The name in the success message ("You have sent GHS 0.01 to SANDRA ESSANDOH BENTUM. Fee: ..."). */
    fun sentName(text: String): String? =
        SENT_NAME.find(text)?.groupValues?.get(1)?.replace(SPACES, " ")?.trim()?.takeIf { it.isNotEmpty() }

    fun transactionId(text: String): String? =
        TRANSACTION_ID.find(text)?.groupValues?.get(1)?.trimEnd('.') ?: LONG_NUMBER.find(text)?.value

    private fun isLoading(s: UssdScreen) = s.hasAny("ussd code running", "running ussd", "please wait", "loading")

    /**
     * Send Cash to an MTN number, exactly as the owner walked through it:
     *  1 main menu -> "1" Transfer Money, 2 -> "1" MoMo User, 3 number, 4 number again,
     *  5 amount, 6 reference (may not appear), 7 summary with the recipient's name: a person must
     *  confirm it, then "#", 8 PIN, 9 "You have sent ..." (money has moved) -> "#",
     *  10 the page with the Transaction ID -> close.
     * [rxNumber] must already be checked as an MTN number (0XXXXXXXXX).
     */
    fun sendCash(rxNumber: String, amountPesewas: Long, reference: String?): UssdProcedure {
        val ref = reference?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_REFERENCE
        return UssdProcedure(
            id = "send_cash:MTN",
            title = "Send Cash",
            coverTitle = "Sending GHS %d.%02d to %s".format(amountPesewas / 100, amountPesewas % 100, rxNumber),
            dialCode = "*170#",
            totalTimeoutMs = 180_000,
            screenTimeoutMs = 20_000,
            steps = listOf(
                // "Unlock more deals... 1. Transfer Money 2. MoMoPay&Pay Bill ... 5. Financial"
                UssdStep("Main menu", { it.has("transfer money", "momopay", "financial") }, UssdReply.Enter("1")),
                // "1) MoMo User 2) Non MoMo User 3) Send with Care 4) Favorite 5) Other Networks ..."
                UssdStep("Transfer Money", { it.has("momo user", "other networks") }, UssdReply.Enter("1")),
                // "Enter mobile number"
                UssdStep("Recipient number", { it.has("enter mobile number") && !it.has("confirm") }, UssdReply.Enter(rxNumber)),
                // "Confirm Number"
                UssdStep("Confirm number", { it.has("confirm") && it.has("number") }, UssdReply.Enter(rxNumber)),
                // "Enter amount"
                UssdStep(
                    "Amount",
                    { it.has("amount") && !it.hasAny("transfer to", "total amount", "reference", "number") },
                    UssdReply.Enter(amountText(amountPesewas))
                ),
                // "Enter reference" (MTN may skip it)
                UssdStep("Reference", { it.has("reference") && !it.has("transfer to") }, UssdReply.Enter(ref), optional = true),
                // "Transfer to ABIGAIL BENTUM GHUNNEY for GHS 0.01 with Reference: ref. Fee is GHS 0.00,
                //  Tax amount is GHS 0.00. Total Amount is GHS 0.01. # for next"
                UssdStep(
                    name = "Confirm recipient",
                    matches = { it.has("transfer to") && it.hasAny("total amount", "fee is") },
                    guard = { screen ->
                        val shown = UssdEngine.amountAfter("for", screen.text)
                        when {
                            shown == null -> "Couldn't read the amount on the MTN summary, so TransPay stopped. Nothing was sent. MTN showed: \"${screen.text.replace(SPACES, " ").trim().take(220)}\""
                            shown != amountPesewas -> "MTN shows a different amount (GHS %d.%02d), so TransPay stopped. Nothing was sent.".format(shown / 100, shown % 100)
                            else -> null
                        }
                    },
                    reply = UssdReply.Confirm(read = { screen ->
                        val name = summaryName(screen.text) ?: return@Confirm null
                        buildMap {
                            put(KEY_CONFIRM_NAME, name)
                            put(KEY_CONFIRM_AMOUNT, amountPesewas.toString())
                            put(KEY_SUMMARY_TEXT, screen.text.replace(SPACES, " ").trim().take(300))
                            UssdEngine.amountAfter("Fee is", screen.text)?.let { put(KEY_FEE, it.toString()) }
                            UssdEngine.amountAfter("Tax amount is", screen.text)?.let { put(KEY_TAX, it.toString()) }
                            UssdEngine.amountAfter("Total Amount is", screen.text)?.let { put(KEY_TOTAL, it.toString()) }
                        }
                    }, answer = "#")
                ),
                // "Enter MM PIN or 2 to cancel"
                // Longer summaries can run onto a second page ("... Total Amount is GHS 50.00. # for next").
                // "#" only turns the page; nothing moves without the PIN.
                UssdStep(
                    "Summary page 2",
                    { it.has("for next") && it.hasAny("fee", "tax", "total amount", "reference", "e-levy", "levy") && !it.has("mm pin") && !it.has("transfer to") },
                    UssdReply.Enter("#"),
                    optional = true
                ),
                // "Enter MM PIN or 2 to cancel" (the TECNO reads it as "MM PIN or 2 to cancel.")
                UssdStep("PIN", { it.has("enter mm pin") || it.has("mm pin", "2 to cancel") }, UssdReply.EnterPin),
                // "You have sent GHS 0.01 to SANDRA ESSANDOH BENTUM. Fee: GHS 0.00. Tax: GHS 0.00.
                //  Message test. Your Balance is GHS 0.03. Transaction ID # for next"
                UssdStep(
                    name = "Sent",
                    matches = { it.has("you have sent") },
                    reply = UssdReply.Enter("#"),
                    commits = true,
                    capture = { screen ->
                        buildMap {
                            sentName(screen.text)?.let { put(KEY_SENT_NAME, it) }
                            UssdEngine.amountAfter("sent", screen.text)?.let { put(KEY_SENT_AMOUNT, it.toString()) }
                            UssdEngine.amountAfter("Your Balance is", screen.text)?.let { put(KEY_BALANCE, it.toString()) }
                            transactionId(screen.text)?.let { put(KEY_TRANSACTION_ID, it) }
                        }
                    }
                ),
                // The next page carries the Transaction ID; then press Send to end the session.
                UssdStep(
                    name = "Transaction ID",
                    matches = { it.normalized.isNotEmpty() && !isLoading(it) && !it.has("you have sent") },
                    reply = UssdReply.Finish { screen -> transactionId(screen.text)?.let { mapOf(KEY_TRANSACTION_ID to it) } ?: emptyMap() }
                )
            )
        )
    }

    /** What the person sees before "#" is pressed on the summary. */
    fun confirmLines(data: Map<String, String>): List<String> {
        fun money(key: String) = data[key]?.toLongOrNull()?.let { "GHS %d.%02d".format(it / 100, it % 100) }
        return listOfNotNull(
            data[KEY_CONFIRM_NAME]?.let { "MTN name: $it" },
            money(KEY_CONFIRM_AMOUNT)?.let { "Amount: $it" },
            money(KEY_FEE)?.let { "Fee: $it" },
            money(KEY_TAX)?.let { "Tax: $it" },
            money(KEY_TOTAL)?.let { "Total: $it" },
            data[KEY_SUMMARY_TEXT]?.let { "MTN says: $it" }
        )
    }
}
