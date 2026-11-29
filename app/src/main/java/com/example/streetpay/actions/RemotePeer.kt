package com.example.streetpay.actions

import com.example.streetpay.sync.server.ServerSyncHost

/**
 * Who asked the Server phone to do something (balance check, Send Cash): the paired Android phone
 * over Wi-Fi, or a linked browser through Firebase. Replies go back the same way.
 */
interface RemotePeer {
    /** Stable ID, used to check that answers come from the one who asked. */
    val id: String
    /** For messages to people: "the paired phone", "Ama's iPhone". */
    val label: String
    /** Sends one protocol message (JSON text). False if it couldn't be sent. */
    fun send(text: String): Boolean
}

object PairedPhonePeer : RemotePeer {
    override val id = "paired-phone"
    override val label = "the paired phone"
    override fun send(text: String) = ServerSyncHost.sendToPairedDevice(text)
}
