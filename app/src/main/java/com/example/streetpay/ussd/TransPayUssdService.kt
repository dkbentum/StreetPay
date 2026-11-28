package com.example.streetpay.ussd

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.streetpay.UssdPromptParser

/**
 * Reads and answers the phone's USSD dialog, but only while [UssdRunner] has a run going and only
 * in the phone/USSD dialog windows. Everything else is ignored.
 */
class TransPayUssdService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!UssdRunner.isActive) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val pkg = event.packageName?.toString().orEmpty()
        if (!isUssdPackage(pkg)) return
        val root = rootInActiveWindow ?: return
        if (!isUssdPackage(root.packageName?.toString().orEmpty())) return

        val snapshot = UssdPromptParser.parse(root, pkg, event.className?.toString())
        UssdRunner.onScreen(this, UssdScreen(snapshot.message, snapshot.hasInputField))
    }

    /** The system phone app shows USSD dialogs (names vary a little by phone maker). */
    private fun isUssdPackage(pkg: String): Boolean =
        pkg != packageName && (pkg == "com.android.phone" || pkg.contains("telephony") ||
            pkg.contains("telecom") || pkg.endsWith(".phone") || pkg.contains("ussd") || pkg.contains("mmi"))

    /** Types [value] into the dialog's box and presses Send. */
    fun answer(value: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val input = UssdPromptParser.findInputNode(root) ?: return false
        val send = UssdPromptParser.findPositiveButton(root) ?: return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        }
        handler.postDelayed({ click(send) }, 350)
        return true
    }

    /** Presses OK on a final message. */
    fun closeDialog() {
        val root = rootInActiveWindow ?: return
        val ok = UssdPromptParser.findPositiveButton(root)
        if (ok == null || !click(ok)) cancelDialog()
    }

    /** Presses Cancel (or goes back) so the USSD session ends without sending anything more. */
    fun cancelDialog() {
        val root = rootInActiveWindow
        val cancel = root?.findAccessibilityNodeInfosByViewId("android:id/button2")?.firstOrNull()
            ?: root?.let { findByLabel(it, setOf("cancel", "dismiss", "close", "exit", "end")) }
        if (cancel == null || !click(cancel)) performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun findByLabel(root: AccessibilityNodeInfo, labels: Set<String>): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var seen = 0
        while (queue.isNotEmpty() && seen++ < 100) {
            val n = queue.removeFirst()
            if (n.text?.toString()?.trim()?.lowercase() in labels) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return null
    }

    private fun click(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        repeat(6) {
            val c = current ?: return false
            if (c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = c.parent
        }
        return false
    }

    companion object {
        @Volatile var instance: TransPayUssdService? = null
    }
}
