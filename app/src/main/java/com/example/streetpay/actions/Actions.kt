package com.example.streetpay.actions

import com.example.streetpay.contacts.ContactKind

/** One input on an action form, beyond the contact (name, phone, network) every action has. */
data class ActionField(
    val key: String,
    val label: String,
    val required: Boolean,
    val numeric: Boolean = false,
    val maxLength: Int = 30,
    val hint: String? = null
)

/** What the person entered on an action form. */
data class ActionInput(
    val name: String,
    val phone: String,
    val network: String?,
    val values: Map<String, String>
)

/** Input after validation and normalisation, ready to become a run. */
data class ValidAction(
    val name: String,
    val phone: String,
    val network: String,
    val amountPesewas: Long,
    val reference: String?,
    val agentCode: String?
)

sealed class ValidationResult {
    data class Valid(val action: ValidAction) : ValidationResult()
    /** Field key -> short message to show under that field. */
    data class Invalid(val errors: Map<String, String>) : ValidationResult()
}

/**
 * A financial operation offered under Actions. To add one: implement this, then add it to
 * [ActionRegistry.all]. The USSD steps live separately (see UssdProcedures, Phase 5), looked up by
 * [procedureKey], so an action can exist before its steps are set up.
 */
interface ActionDefinition {
    val id: String
    val title: String
    /** Short description for the Actions list. */
    val subtitle: String
    /** Which kind of saved contact this action is sent to. */
    val contactKind: ContactKind
    /** Label for the contact on the form, e.g. "Recipient" or "Agent". */
    val contactLabel: String
    val fields: List<ActionField>
    fun validate(input: ActionInput): ValidationResult
    fun procedureKey(network: String): String = "$id:$network"
}

object Fields {
    const val NAME = "name"
    const val PHONE = "phone"
    const val NETWORK = "network"
    const val AMOUNT = "amount"
    const val REFERENCE = "reference"
    const val AGENT_CODE = "agentCode"
}

/** Shared validation rules (Ghana mobile money). */
object Validation {
    val NETWORKS = listOf("MTN", "Telecel", "AirtelTigo")
    const val MAX_NAME = 50
    const val MAX_REFERENCE = 30

    private val AMOUNT = Regex("""^\d{1,9}(\.\d{1,2})?$""")
    private val LOCAL_MOBILE = Regex("""^0[25]\d{8}$""")
    private val SAFE_TEXT = Regex("""^[A-Za-z0-9 .,'_-]*$""")

    /** "50", "50.5", "1,250.00" -> pesewas. Null if not a positive amount with at most 2 decimals. */
    fun amountToPesewas(text: String): Long? {
        val cleaned = text.trim().replace(",", "")
        if (!AMOUNT.matches(cleaned)) return null
        val parts = cleaned.split(".")
        val cedis = parts[0].toLong()
        val pesewas = parts.getOrNull(1)?.padEnd(2, '0')?.toLong() ?: 0
        val total = cedis * 100 + pesewas
        return total.takeIf { it > 0 }
    }

    /**
     * Ghana mobile numbers to local 10-digit form: "+233 24 123 4567", "233241234567",
     * "0241234567" and "241234567" all become "0241234567". Null if it isn't a mobile number.
     */
    fun normalizePhone(text: String): String? {
        val digits = text.trim().removePrefix("+").filter { it.isDigit() }
        if (text.any { !it.isDigit() && it !in " +-()" }) return null
        val local = when {
            digits.length == 12 && digits.startsWith("233") -> "0" + digits.substring(3)
            digits.length == 10 && digits.startsWith("0") -> digits
            digits.length == 9 && !digits.startsWith("0") -> "0$digits"
            else -> return null
        }
        return local.takeIf { LOCAL_MOBILE.matches(it) }
    }

    /** International form for display or dialling: 0241234567 -> 233241234567. */
    fun toInternational(localPhone: String) = "233" + localPhone.removePrefix("0")

    fun formatAmount(pesewas: Long): String = "GHS %d.%02d".format(pesewas / 100, pesewas % 100)

    /** Common checks for every action: name, phone, network, amount. */
    fun common(input: ActionInput, errors: MutableMap<String, String>): Triple<String, String, Long>? {
        val name = input.name.trim()
        if (name.isEmpty()) errors[Fields.NAME] = "Enter a name"
        else if (name.length > MAX_NAME) errors[Fields.NAME] = "Use at most $MAX_NAME characters"
        else if (!SAFE_TEXT.matches(name)) errors[Fields.NAME] = "Use letters, numbers and spaces only"

        val phone = normalizePhone(input.phone)
        if (phone == null) errors[Fields.PHONE] = "Enter a 10-digit mobile number, e.g. 024 123 4567"

        if (input.network !in NETWORKS) errors[Fields.NETWORK] = "Choose the network"

        val amountText = input.values[Fields.AMOUNT].orEmpty()
        val amount = amountToPesewas(amountText)
        if (amount == null) errors[Fields.AMOUNT] = "Enter an amount above 0 with at most 2 decimals"

        return if (phone != null && amount != null && !errors.containsKey(Fields.NAME)) Triple(name, phone, amount) else null
    }

    fun optionalText(value: String?, key: String, max: Int, errors: MutableMap<String, String>): String? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.length > max) errors[key] = "Use at most $max characters"
        else if (!SAFE_TEXT.matches(text)) errors[key] = "Use letters, numbers and spaces only"
        return text
    }
}

object SendCashAction : ActionDefinition {
    override val id = "send_cash"
    override val title = "Send Cash"
    override val subtitle = "Send mobile money to a saved or new recipient"
    override val contactKind = ContactKind.RECIPIENT
    override val contactLabel = "Recipient"
    override val fields = listOf(
        ActionField(Fields.AMOUNT, "Amount (GHS)", required = true, numeric = true, maxLength = 12),
        ActionField(Fields.REFERENCE, "Reference (optional)", required = false, maxLength = Validation.MAX_REFERENCE)
    )

    override fun validate(input: ActionInput): ValidationResult {
        val errors = mutableMapOf<String, String>()
        val common = Validation.common(input, errors)
        val reference = Validation.optionalText(input.values[Fields.REFERENCE], Fields.REFERENCE, Validation.MAX_REFERENCE, errors)
        if (errors.isNotEmpty() || common == null) return ValidationResult.Invalid(errors)
        val (name, phone, amount) = common
        return ValidationResult.Valid(ValidAction(name, phone, input.network!!, amount, reference, agentCode = null))
    }
}

object CashOutAction : ActionDefinition {
    override val id = "cash_out"
    override val title = "Cash Out"
    override val subtitle = "Withdraw cash from a trusted agent"
    override val contactKind = ContactKind.AGENT
    override val contactLabel = "Agent"
    override val fields = listOf(
        ActionField(Fields.AMOUNT, "Amount (GHS)", required = true, numeric = true, maxLength = 12),
        ActionField(Fields.AGENT_CODE, "Agent ID (optional)", required = false, maxLength = 20, hint = "As shown by the agent")
    )

    override fun validate(input: ActionInput): ValidationResult {
        val errors = mutableMapOf<String, String>()
        val common = Validation.common(input, errors)
        val agentCode = Validation.optionalText(input.values[Fields.AGENT_CODE], Fields.AGENT_CODE, 20, errors)
        if (errors.isNotEmpty() || common == null) return ValidationResult.Invalid(errors)
        val (name, phone, amount) = common
        return ValidationResult.Valid(ValidAction(name, phone, input.network!!, amount, reference = null, agentCode = agentCode))
    }
}

object ActionRegistry {
    /** Every action offered under Actions, in display order. */
    val all: List<ActionDefinition> = listOf(SendCashAction, CashOutAction)

    fun get(id: String): ActionDefinition? = all.firstOrNull { it.id == id }
}
