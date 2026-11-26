package com.example.streetpay.sms

import android.content.Context
import android.provider.Telephony
import com.example.streetpay.data.TransactionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object SmsScanner {
    /**
     * Scans the inbox (newest first, optionally only the latest [limit] messages) and stores any
     * payment not seen before. Returns the newly stored transactions, newest first.
     * The inbox already holds multi-part messages joined together.
     */
    suspend fun scanInbox(context: Context, limit: Int = 0): List<TransactionEntity> =
        withContext(Dispatchers.IO) {
            val added = mutableListOf<TransactionEntity>()
            val sortOrder = if (limit > 0) {
                "${Telephony.Sms.Inbox.DATE} DESC LIMIT $limit"
            } else {
                "${Telephony.Sms.Inbox.DATE} DESC"
            }

            val cursor = runCatching {
                context.contentResolver.query(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    arrayOf(Telephony.Sms.Inbox.BODY, Telephony.Sms.Inbox.ADDRESS, Telephony.Sms.Inbox.DATE),
                    null,
                    null,
                    sortOrder
                )
            }.getOrNull() // SecurityException when READ_SMS isn't granted yet

            cursor?.use {
                val bodyIdx = it.getColumnIndex(Telephony.Sms.Inbox.BODY)
                val addrIdx = it.getColumnIndex(Telephony.Sms.Inbox.ADDRESS)
                val dateIdx = it.getColumnIndex(Telephony.Sms.Inbox.DATE)
                while (it.moveToNext()) {
                    val body = it.getString(bodyIdx) ?: continue
                    val address = it.getString(addrIdx).orEmpty()
                    val date = it.getLong(dateIdx)
                    // A full inbox scan is a bulk import: the paired phone should not read these out.
                    TransactionIngestor.ingest(context, body, date, address, quiet = limit == 0)?.let(added::add)
                }
            }
            added
        }
}
