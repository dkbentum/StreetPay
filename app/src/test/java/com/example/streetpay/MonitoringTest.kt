package com.example.streetpay

import com.example.streetpay.alerts.NewPaymentAlerts
import com.example.streetpay.data.TransactionDao
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.sms.SenderPolicy
import com.example.streetpay.sms.SmsAssembler
import com.example.streetpay.sms.SmsParser
import com.example.streetpay.sms.SmsPart
import com.example.streetpay.sms.TransactionIngestor
import com.example.streetpay.ui.gestures.DoubleSwipeDetector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitoringTest {

    private val mtnSms = "Payment received for GHS 1.00 from MARTIN AFFUL  Current Balance: GHS 180.53 . " +
        "Available Balance: GHS 180.53. Reference: A. Transaction ID: 83782557326. TRANSACTION FEE: 0.00"
    private val allow = SenderPolicy.DEFAULT_SENDERS

    // ---- Sender policy ----

    @Test
    fun officialSenders_matchIgnoringCaseAndSeparators() {
        assertTrue(SenderPolicy.isOfficial("MobileMoney", allow))
        assertTrue(SenderPolicy.isOfficial("MOBILEMONEY", allow))
        assertTrue(SenderPolicy.isOfficial("Momo", allow))
        assertTrue(SenderPolicy.isOfficial("T-CASH", allow))
        assertTrue(SenderPolicy.isOfficial("t_cash", allow))
    }

    @Test
    fun phoneNumbersAndLookalikes_areNotOfficial() {
        assertFalse(SenderPolicy.isOfficial("+233241234567", allow))
        assertFalse(SenderPolicy.isOfficial("0241234567", allow))
        assertFalse(SenderPolicy.isOfficial("MobileMoneyy", allow))
        assertFalse(SenderPolicy.isOfficial("", allow))
        assertFalse(SenderPolicy.isOfficial(null, allow))
    }

    @Test
    fun allowlistedSender_isStoredAsNormalPayment() {
        val tx = TransactionIngestor.classify(mtnSms, 1L, "MobileMoney", allow, now = 5L)
        assertNotNull(tx)
        assertFalse(tx!!.suspicious)
        assertNull(tx.suspiciousReason)
        assertEquals(5L, tx.updatedAt)
    }

    @Test
    fun spoofedSender_isStoredAsSuspicious() {
        val tx = TransactionIngestor.classify(mtnSms, 1L, "+233241234567", allow)
        assertNotNull(tx)
        assertTrue(tx!!.suspicious)
        assertEquals(SenderPolicy.SUSPICIOUS_REASON, tx.suspiciousReason)
        // Parsed details are still kept so the user can see what the scam claimed.
        assertEquals(1.0, tx.amount, 0.0)
        assertEquals("MARTIN AFFUL", tx.name)
    }

    @Test
    fun nonPaymentSms_isIgnored() {
        assertNull(TransactionIngestor.classify("Hello, your bundle is active.", 1L, "MobileMoney", allow))
    }

    // ---- Validation ----

    @Test
    fun zeroAmount_isRejected() {
        val zero = mtnSms.replace("GHS 1.00 from", "GHS 0.00 from")
        assertNull(SmsParser.parse(zero, 1L, "MobileMoney"))
    }

    // ---- Multi-part SMS ----

    @Test
    fun multiPartMessage_isJoinedInOrderPerSender() {
        val parts = listOf(
            SmsPart("MobileMoney", mtnSms.substring(0, 70), 200),
            SmsPart("0241111111", "Hi", 150),
            SmsPart("MobileMoney", mtnSms.substring(70), 210)
        )
        val joined = SmsAssembler.join(parts)
        assertEquals(2, joined.size)
        val momo = joined.first { it.address == "MobileMoney" }
        assertEquals(mtnSms, momo.body)
        assertEquals(200L, momo.timestamp)
        assertNotNull(SmsParser.parse(momo.body, momo.timestamp, momo.address))
    }

    @Test
    fun splitMessage_doesNotParseUntilJoined() {
        assertNull(SmsParser.parse(mtnSms.substring(0, 70), 1L, "MobileMoney"))
    }

    // ---- Duplicates ----

    @Test
    fun sameTransactionTwice_isStoredOnce() = runBlocking {
        val dao = FakeDao()
        val tx = TransactionIngestor.classify(mtnSms, 1L, "MobileMoney", allow)!!
        assertNotNull(TransactionIngestor.store(dao, tx))
        assertNull(TransactionIngestor.store(dao, tx))
        assertEquals(1, dao.rows.size)
    }

    @Test
    fun genuineMessage_replacesEarlierSpoofWithSameId() = runBlocking {
        val dao = FakeDao()
        val spoof = TransactionIngestor.classify(mtnSms, 1L, "0241234567", allow)!!
        val real = TransactionIngestor.classify(mtnSms, 2L, "MobileMoney", allow)!!
        TransactionIngestor.store(dao, spoof)
        assertNotNull(TransactionIngestor.store(dao, real))
        assertEquals(1, dao.rows.size)
        assertFalse(dao.rows.single().suspicious)
    }

    @Test
    fun spoofOfStoredGenuineId_isIgnored() = runBlocking {
        val dao = FakeDao()
        TransactionIngestor.store(dao, TransactionIngestor.classify(mtnSms, 1L, "MobileMoney", allow)!!)
        assertNull(TransactionIngestor.store(dao, TransactionIngestor.classify(mtnSms, 2L, "0241234567", allow)!!))
        assertFalse(dao.rows.single().suspicious)
    }

    // ---- Alerts de-duplication ----

    @Test
    fun alertIsClaimedOncePerTransaction() {
        assertTrue(NewPaymentAlerts.claim("TX-claim-1", now = 1_000))
        assertFalse(NewPaymentAlerts.claim("TX-claim-1", now = 2_000))
        assertTrue(NewPaymentAlerts.claim("TX-claim-1", now = 1_000 + 61_000))
    }

    // ---- Double swipe ----

    @Test
    fun twoSwipesWithinWindow_marksSeen() {
        val d = DoubleSwipeDetector(windowMs = 3_000)
        assertFalse(d.onSwipe(0))
        assertTrue(d.onSwipe(2_500))
    }

    @Test
    fun twoSwipesTooFarApart_doNothing() {
        val d = DoubleSwipeDetector(windowMs = 3_000)
        assertFalse(d.onSwipe(0))
        assertFalse(d.onSwipe(3_500)) // starts a new pair instead
        assertTrue(d.onSwipe(4_000))
    }

    @Test
    fun thirdSwipe_startsNewPair() {
        val d = DoubleSwipeDetector(windowMs = 3_000)
        d.onSwipe(0)
        assertTrue(d.onSwipe(100))
        assertFalse(d.onSwipe(200))
    }

    // ---- 2 swipes to seen, 4 swipes to unseen ----

    @Test
    fun unseenCard_twoSwipesWithinThreeSecondsMarkSeen() {
        val c = com.example.streetpay.ui.gestures.SwipeCounter.forCard(isSeen = false)
        assertFalse(c.onSwipe(0))
        assertTrue(c.onSwipe(2_900))
    }

    @Test
    fun seenCard_needsFourSwipesWithinFiveSeconds() {
        val c = com.example.streetpay.ui.gestures.SwipeCounter.forCard(isSeen = true)
        assertFalse(c.onSwipe(0))
        assertFalse(c.onSwipe(1_000))
        assertFalse(c.onSwipe(2_000)) // 3 swipes are not enough
        assertTrue(c.onSwipe(4_500))
    }

    @Test
    fun lapsedWindowStartsCountingAgain() {
        val c = com.example.streetpay.ui.gestures.SwipeCounter.forCard(isSeen = true)
        c.onSwipe(0); c.onSwipe(1_000); c.onSwipe(2_000)
        assertFalse(c.onSwipe(6_000)) // too late: this is swipe 1 of a new count
        assertEquals(1, c.count)
        c.onSwipe(6_500); c.onSwipe(7_000)
        assertTrue(c.onSwipe(7_500))
    }

    @Test
    fun extraSwipesDontToggleTwice() {
        val c = com.example.streetpay.ui.gestures.SwipeCounter.forCard(isSeen = false)
        c.onSwipe(0)
        assertTrue(c.onSwipe(100))   // completes once
        assertFalse(c.onSwipe(200))  // the next swipe starts a fresh count
        assertEquals(1, c.count)
    }

    @Test
    fun progressShowsOnlyInsideTheWindow() {
        val c = com.example.streetpay.ui.gestures.SwipeCounter.forCard(isSeen = true)
        c.onSwipe(1_000)
        assertEquals(1, c.progress(2_000))
        assertEquals(0, c.progress(7_000))
    }

    /** In-memory DAO with the same unique-transactionId behaviour as Room's IGNORE insert. */
    private class FakeDao : TransactionDao {
        val rows = mutableListOf<TransactionEntity>()
        private var nextId = 1L

        override fun getAllTransactions(): Flow<List<TransactionEntity>> = flowOf(rows.toList())
        override fun getTransactionsByType(type: String): Flow<List<TransactionEntity>> = flowOf(rows.filter { it.transactionType == type })
        override fun getTransactionsByDateRange(start: Long, end: Long): Flow<List<TransactionEntity>> = flowOf(rows.filter { it.timestamp in start..end })
        override suspend fun getAllOnce() = rows.toList()
        override suspend fun getByDateRangeOnce(start: Long, end: Long) = rows.filter { it.timestamp in start..end }
        override suspend fun insert(transaction: TransactionEntity): Long {
            if (rows.any { it.transactionId == transaction.transactionId }) return -1
            val row = transaction.copy(id = nextId++)
            rows += row
            return row.id
        }
        override suspend fun update(transaction: TransactionEntity) {
            rows.replaceAll { if (it.id == transaction.id) transaction else it }
        }
        override suspend fun deleteAll() = rows.clear()
        override fun latestWithBalance(): Flow<TransactionEntity?> =
            flowOf(rows.filter { !it.suspicious && it.balance != null }.maxByOrNull { it.timestamp })
        override suspend fun deleteByOrigin(origin: String) {
            rows.removeAll { it.origin == origin }
        }
        override suspend fun findByTransactionId(transactionId: String) = rows.firstOrNull { it.transactionId == transactionId }
        override suspend fun setSeen(id: Long, seen: Boolean, seenAt: Long?, updatedAt: Long) {
            rows.replaceAll { if (it.id == id) it.copy(isSeen = seen, seenAt = seenAt, updatedAt = updatedAt) else it }
        }
        override suspend fun exists(transactionId: String) = rows.any { it.transactionId == transactionId }
        override suspend fun findSimilar(name: String, amount: Double, timestamp: Long) =
            rows.firstOrNull { it.name == name && it.amount == amount && it.timestamp == timestamp }
        override suspend fun delete(transaction: TransactionEntity) {
            rows.removeAll { it.id == transaction.id }
        }
    }
}
