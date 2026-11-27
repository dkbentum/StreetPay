package com.example.streetpay

import com.example.streetpay.actions.ActionInput
import com.example.streetpay.actions.ActionRegistry
import com.example.streetpay.actions.CashOutAction
import com.example.streetpay.actions.Fields
import com.example.streetpay.actions.NotConfiguredUssdExecutor
import com.example.streetpay.actions.SendCashAction
import com.example.streetpay.actions.Validation
import com.example.streetpay.actions.ValidationResult
import com.example.streetpay.auth.AuthChannel
import com.example.streetpay.auth.AuthDecision
import com.example.streetpay.auth.AuthStore
import com.example.streetpay.auth.AuthorizationCore
import com.example.streetpay.auth.AuthorizationEntity
import com.example.streetpay.auth.DecideResult
import com.example.streetpay.contacts.ContactEntity
import com.example.streetpay.contacts.ContactKind
import com.example.streetpay.contacts.ContactRules
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionsTest {

    // ---------------- Validation ----------------

    @Test
    fun amounts() {
        assertEquals(5000L, Validation.amountToPesewas("50"))
        assertEquals(5050L, Validation.amountToPesewas("50.5"))
        assertEquals(5005L, Validation.amountToPesewas("50.05"))
        assertEquals(125000L, Validation.amountToPesewas("1,250.00"))
        assertNull(Validation.amountToPesewas("0"))
        assertNull(Validation.amountToPesewas("0.00"))
        assertNull(Validation.amountToPesewas("-5"))
        assertNull(Validation.amountToPesewas("5.123"))
        assertNull(Validation.amountToPesewas("abc"))
        assertNull(Validation.amountToPesewas(""))
        assertEquals("GHS 50.05", Validation.formatAmount(5005))
    }

    @Test
    fun phones_areNormalisedToLocalForm() {
        assertEquals("0241234567", Validation.normalizePhone("0241234567"))
        assertEquals("0241234567", Validation.normalizePhone("024 123 4567"))
        assertEquals("0241234567", Validation.normalizePhone("+233 24 123 4567"))
        assertEquals("0241234567", Validation.normalizePhone("233241234567"))
        assertEquals("0551234567", Validation.normalizePhone("551234567"))
        assertEquals("233241234567", Validation.toInternational("0241234567"))
    }

    @Test
    fun phones_rejectNonMobileOrMalformed() {
        assertNull(Validation.normalizePhone("0302123456"))   // landline
        assertNull(Validation.normalizePhone("02412345"))      // too short
        assertNull(Validation.normalizePhone("024123456789"))  // too long
        assertNull(Validation.normalizePhone("02412345a7"))
        assertNull(Validation.normalizePhone(""))
    }

    private fun input(phone: String = "0241234567", network: String? = "MTN", amount: String = "20", ref: String? = null, name: String = "Kofi Mensah") =
        ActionInput(name, phone, network, buildMap { put(Fields.AMOUNT, amount); ref?.let { put(Fields.REFERENCE, it) } })

    @Test
    fun sendCash_validInput() {
        val r = SendCashAction.validate(input(phone = "+233241234567", ref = "Rent"))
        assertTrue(r is ValidationResult.Valid)
        val v = (r as ValidationResult.Valid).action
        assertEquals("0241234567", v.phone)
        assertEquals(2000L, v.amountPesewas)
        assertEquals("Rent", v.reference)
    }

    @Test
    fun sendCash_reportsEachBadField() {
        val r = SendCashAction.validate(input(phone = "123", network = null, amount = "0", name = ""))
        val errors = (r as ValidationResult.Invalid).errors
        assertTrue(errors.containsKey(Fields.PHONE))
        assertTrue(errors.containsKey(Fields.NETWORK))
        assertTrue(errors.containsKey(Fields.AMOUNT))
        assertTrue(errors.containsKey(Fields.NAME))
    }

    @Test
    fun reference_lengthAndCharacters() {
        assertTrue(SendCashAction.validate(input(ref = "x".repeat(31))) is ValidationResult.Invalid)
        assertTrue(SendCashAction.validate(input(ref = "rent*#")) is ValidationResult.Invalid) // no USSD control chars
        assertTrue(SendCashAction.validate(input(ref = "  ")) is ValidationResult.Valid)        // blank = no reference
    }

    @Test
    fun unknownNetwork_isRejected() {
        assertTrue(SendCashAction.validate(input(network = "Glo")) is ValidationResult.Invalid)
    }

    @Test
    fun cashOut_hasAgentAndNoReference() {
        val r = CashOutAction.validate(ActionInput("Ama Shop", "0551234567", "MTN", mapOf(Fields.AMOUNT to "100", Fields.AGENT_CODE to "AG123")))
        val v = (r as ValidationResult.Valid).action
        assertEquals("AG123", v.agentCode)
        assertNull(v.reference)
        assertEquals(ContactKind.AGENT, CashOutAction.contactKind)
        assertEquals(ContactKind.RECIPIENT, SendCashAction.contactKind)
    }

    // ---------------- Registry and hooks ----------------

    @Test
    fun registry_findsActionsById() {
        assertEquals(SendCashAction, ActionRegistry.get("send_cash"))
        assertEquals(CashOutAction, ActionRegistry.get("cash_out"))
        assertNull(ActionRegistry.get("airtime"))
        assertEquals(ActionRegistry.all.size, ActionRegistry.all.map { it.id }.toSet().size)
        assertEquals("send_cash:MTN", SendCashAction.procedureKey("MTN"))
    }

    @Test
    fun noUssdProcedureIsConfiguredYet() {
        ActionRegistry.all.forEach { a ->
            Validation.NETWORKS.forEach { n -> assertFalse(NotConfiguredUssdExecutor.isConfigured(a.procedureKey(n))) }
        }
    }

    // ---------------- Contacts ----------------

    private fun contact(id: Long, kind: ContactKind, phone: String) =
        ContactEntity(id = id, kind = kind.name, name = "C$id", phone = phone, network = "MTN")

    @Test
    fun duplicatePhone_sameKindOnly() {
        val saved = listOf(contact(1, ContactKind.RECIPIENT, "0241234567"))
        assertNotNull(ContactRules.duplicateOf("+233 24 123 4567", ContactKind.RECIPIENT, saved))
        assertNull(ContactRules.duplicateOf("0241234567", ContactKind.AGENT, saved))       // agents are a separate list
        assertNull(ContactRules.duplicateOf("0241234567", ContactKind.RECIPIENT, saved, editingId = 1)) // editing itself
        assertNull(ContactRules.duplicateOf("0551234567", ContactKind.RECIPIENT, saved))
    }

    // ---------------- Authorization ----------------

    private class MemStore : AuthStore {
        val rows = mutableMapOf<String, AuthorizationEntity>()
        override suspend fun insert(auth: AuthorizationEntity) { rows[auth.id] = auth }
        override suspend fun get(id: String) = rows[id]
        override suspend fun decideIfPending(id: String, decision: AuthDecision, at: Long, by: String, reason: String?): Boolean {
            val r = rows[id] ?: return false
            if (r.authDecision != AuthDecision.PENDING) return false
            rows[id] = r.copy(decision = decision.name, decidedAt = at, decidedBy = by, reason = reason)
            return true
        }
    }

    private var now = 1_000L
    private val store = MemStore()
    private val core = AuthorizationCore(store) { now }

    @Test
    fun approve() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.LOCAL, 90_000)
        assertEquals(DecideResult.APPROVED, core.decide(a.id, "run1", a.nonce, true, "this phone"))
        assertEquals(AuthDecision.APPROVED, store.rows[a.id]!!.authDecision)
    }

    @Test
    fun reject() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.LOCAL, 90_000)
        assertEquals(DecideResult.REJECTED, core.decide(a.id, "run1", a.nonce, false, "this phone"))
    }

    @Test
    fun lateApproval_isExpiredNotApproved() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.LOCAL, 90_000)
        now += 90_000
        assertEquals(DecideResult.EXPIRED, core.decide(a.id, "run1", a.nonce, true, "this phone"))
        assertEquals(AuthDecision.EXPIRED, store.rows[a.id]!!.authDecision)
    }

    @Test
    fun timeout_expiresPendingRequest() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.LOCAL, 90_000)
        assertTrue(core.expire(a.id))
        assertEquals(DecideResult.ALREADY_DECIDED, core.decide(a.id, "run1", a.nonce, true, "x"))
    }

    @Test
    fun wrongNonceOrRun_isRefusedAndChangesNothing() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.PAIRED_DEVICE, 90_000)
        assertEquals(DecideResult.MISMATCH, core.decide(a.id, "run1", "0".repeat(32), true, "paired phone"))
        assertEquals(DecideResult.MISMATCH, core.decide(a.id, "run2", a.nonce, true, "paired phone"))
        assertEquals(AuthDecision.PENDING, store.rows[a.id]!!.authDecision)
        assertEquals(DecideResult.UNKNOWN_REQUEST, core.decide("nope", "run1", a.nonce, true, "paired phone"))
    }

    @Test
    fun replayedAnswer_isRefused() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.PAIRED_DEVICE, 90_000)
        assertEquals(DecideResult.REJECTED, core.decide(a.id, "run1", a.nonce, false, "paired phone"))
        // Replaying the same answer as an approval later must not flip it
        assertEquals(DecideResult.ALREADY_DECIDED, core.decide(a.id, "run1", a.nonce, true, "paired phone"))
        assertEquals(AuthDecision.REJECTED, store.rows[a.id]!!.authDecision)
    }

    @Test
    fun answerForOneRequest_cannotApproveAnother() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.LOCAL, 90_000)
        val b = core.create("run2", "BEFORE_START", AuthChannel.LOCAL, 90_000)
        assertEquals(DecideResult.MISMATCH, core.decide(b.id, "run2", a.nonce, true, "x"))
        assertEquals(DecideResult.MISMATCH, core.decide(b.id, "run1", a.nonce, true, "x"))
        assertEquals(AuthDecision.PENDING, store.rows[b.id]!!.authDecision)
    }

    @Test
    fun noPairedPhone_isRejectedWithReason() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.PAIRED_DEVICE, 90_000)
        assertTrue(core.reject(a.id, "Paired phone not connected"))
        assertEquals(AuthDecision.REJECTED, store.rows[a.id]!!.authDecision)
        assertEquals("Paired phone not connected", store.rows[a.id]!!.reason)
        assertEquals(DecideResult.ALREADY_DECIDED, core.decide(a.id, "run1", a.nonce, true, "paired phone"))
    }

    @Test
    fun eachRequestHasItsOwnNonce() = runBlocking {
        val a = core.create("run1", "BEFORE_START", AuthChannel.LOCAL, 90_000)
        val b = core.create("run1", "BEFORE_START", AuthChannel.LOCAL, 90_000)
        assertTrue(a.id != b.id && a.nonce != b.nonce)
    }
}
