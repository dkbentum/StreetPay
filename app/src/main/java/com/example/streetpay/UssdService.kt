package com.example.streetpay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

class UssdService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var lastVisibleSignature: String = ""
    private var lastLoggedStatus: String = ""
    private var windowManager: WindowManager? = null
    private var approvalOverlayView: View? = null
    private var approvalNameTextView: TextView? = null
    private var approvalPromptTextView: TextView? = null

    companion object {
        fun stop(context: Context) {
            UssdSessionStore.clear(context)
            Log.d("UssdService", "Payment stopped")
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        Log.d("UssdService", "Service Connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        val eventPackage = event.packageName?.toString().orEmpty()
        if (eventPackage == packageName) {
            return
        }

        val session = UssdSessionStore.get(this)
        if (session == null || !session.isActive) {
            return
        }

        val nodeInfo = rootInActiveWindow ?: return
        val rootPackage = nodeInfo.packageName?.toString().orEmpty()
        if (rootPackage == packageName) {
            return
        }

        val snapshot = UssdPromptParser.parse(
            rootNode = nodeInfo,
            packageName = eventPackage.ifBlank { rootPackage },
            className = event.className?.toString()
        )

        processSnapshot(nodeInfo, snapshot, session)
    }

    private fun processSnapshot(
        nodeInfo: AccessibilityNodeInfo,
        snapshot: UssdPromptSnapshot,
        session: UssdSession
    ) {
        if (snapshot.signature == lastVisibleSignature && session.awaitingPromptChange) {
            return
        }

        logProgress(snapshot, session)

        lastVisibleSignature = snapshot.signature

        when (val action = UssdFlowEngine.nextAction(session, snapshot)) {
            is UssdAction.Submit -> {
                if (submitResponse(nodeInfo, action.value)) {
                    val updated = session.copy(
                        state = UssdFlowEngine.advanceState(session.state),
                        awaitingPromptChange = true,
                        lastPromptSignature = snapshot.signature,
                        lastActionAt = SystemClock.elapsedRealtime(),
                        failureReason = null
                    )
                    UssdSessionStore.save(this, updated)
                    if (updated.state != UssdSessionState.WAITING_RECIPIENT_APPROVAL) {
                        removeApprovalOverlay()
                    }
                    logProgress(snapshot, updated)
                } else {
                    failSession("Unable to send USSD response for ${session.state.name.lowercase()}.")
                }
            }

            is UssdAction.RequestRecipientApproval -> {
                val updated = session.copy(
                    state = UssdSessionState.WAITING_RECIPIENT_APPROVAL,
                    recipientName = action.recipientName,
                    resultMessage = action.prompt,
                    awaitingPromptChange = false,
                    lastPromptSignature = snapshot.signature,
                    failureReason = null
                )
                UssdSessionStore.save(this, updated)
                showApprovalOverlay(
                    recipientName = action.recipientName,
                    prompt = action.prompt
                )
                logProgress(snapshot, updated)
            }

            is UssdAction.TapPositive -> {
                if (tapPositiveButton(nodeInfo)) {
                    completeSession(action.finalMessage)
                } else {
                    completeSession(action.finalMessage)
                }
            }

            is UssdAction.Complete -> completeSession(action.finalMessage)
            is UssdAction.Fail -> failSession(action.reason)
            UssdAction.None -> {
                if (session.state != UssdSessionState.WAITING_RECIPIENT_APPROVAL) {
                    removeApprovalOverlay()
                }
                if (session.awaitingPromptChange && snapshot.signature != session.lastPromptSignature) {
                    UssdSessionStore.save(
                        this,
                        session.copy(awaitingPromptChange = false)
                    )
                }
            }
        }
    }

    private fun logProgress(snapshot: UssdPromptSnapshot, session: UssdSession) {
        val status = UssdFlowEngine.statusText(session.state, session.request)
        val visiblePrompt = snapshot.message.ifBlank { "Waiting for MTN prompt..." }
        val logLine = "State=${session.state.name} Status=$status Prompt=$visiblePrompt"
        if (logLine != lastLoggedStatus) {
            Log.d("UssdService", logLine)
            lastLoggedStatus = logLine
        }
    }

    private fun showApprovalOverlay(recipientName: String, prompt: String) {
        if (approvalOverlayView == null) {
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }

            val container = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor("#CC000000"))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }

            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.WHITE)
                setPadding(64, 64, 64, 64)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }

            val title = TextView(this).apply {
                text = "Confirm Recipient"
                setTextColor(Color.BLACK)
                textSize = 28f
                gravity = Gravity.CENTER
            }

            approvalNameTextView = TextView(this).apply {
                setTextColor(Color.BLACK)
                textSize = 30f
                gravity = Gravity.CENTER
                setPadding(0, 32, 0, 24)
            }

            approvalPromptTextView = TextView(this).apply {
                setTextColor(Color.DKGRAY)
                textSize = 18f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 40)
            }

            val buttonRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }

            val cancelButton = Button(this).apply {
                text = "Cancel"
                textSize = 22f
                setPadding(40, 24, 40, 24)
                setOnClickListener { cancelAfterRecipientApproval() }
            }

            val proceedButton = Button(this).apply {
                text = "Proceed"
                textSize = 22f
                setPadding(40, 24, 40, 24)
                setOnClickListener { continueAfterRecipientApproval() }
            }

            val cancelParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = 24
            }

            val proceedParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )

            buttonRow.addView(cancelButton, cancelParams)
            buttonRow.addView(proceedButton, proceedParams)

            content.addView(title)
            content.addView(approvalNameTextView)
            content.addView(approvalPromptTextView)
            content.addView(buttonRow)
            container.addView(content)

            try {
                windowManager?.addView(container, params)
                approvalOverlayView = container
            } catch (error: Exception) {
                Log.e("UssdService", "Unable to show approval overlay", error)
            }
        }

        approvalNameTextView?.text = recipientName
        approvalPromptTextView?.text = prompt
    }

    private fun removeApprovalOverlay() {
        approvalOverlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (error: Exception) {
                Log.e("UssdService", "Unable to remove approval overlay", error)
            }
        }
        approvalOverlayView = null
        approvalNameTextView = null
        approvalPromptTextView = null
    }

    private fun continueAfterRecipientApproval() {
        val session = UssdSessionStore.get(this) ?: return
        if (session.state != UssdSessionState.WAITING_RECIPIENT_APPROVAL) {
            return
        }

        val updated = session.copy(
            state = UssdSessionState.WAITING_TRANSFER_SUMMARY_CONTINUE,
            awaitingPromptChange = false,
            lastActionAt = 0L
        )
        UssdSessionStore.save(this, updated)
        removeApprovalOverlay()

        handler.postDelayed({
            val nodeInfo = rootInActiveWindow ?: return@postDelayed
            val rootPackage = nodeInfo.packageName?.toString().orEmpty()
            if (rootPackage == packageName) {
                return@postDelayed
            }
            val snapshot = UssdPromptParser.parse(
                rootNode = nodeInfo,
                packageName = rootPackage,
                className = null
            )
            processSnapshot(nodeInfo, snapshot, updated)
        }, 200)
    }

    private fun cancelAfterRecipientApproval() {
        removeApprovalOverlay()
        stop(this)

        val nodeInfo = rootInActiveWindow
        val backedOut = dismissUssdDialog(nodeInfo)
        if (!backedOut) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            handler.postDelayed({
                performGlobalAction(GLOBAL_ACTION_BACK)
            }, 250)
        }
    }

    private fun dismissUssdDialog(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false

        val directDismissButton = rootNode.findAccessibilityNodeInfosByViewId("android:id/button2")
            .firstOrNull()
        if (clickNodeOrAncestor(directDismissButton)) {
            return true
        }

        val dismissLabels = setOf("cancel", "dismiss", "close", "no", "exit", "end")
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(rootNode)

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val label = node.text?.toString()?.trim()?.lowercase().orEmpty()
            if (label in dismissLabels && clickNodeOrAncestor(node)) {
                return true
            }
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let(queue::add)
            }
        }

        return false
    }

    private fun submitResponse(rootNode: AccessibilityNodeInfo, value: String): Boolean {
        val inputNode = UssdPromptParser.findInputNode(rootNode) ?: return false
        val sendButton = UssdPromptParser.findPositiveButton(rootNode) ?: return false

        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }

        val textSet = inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        if (!textSet) {
            inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                return false
            }
        }

        return handler.run {
            postDelayed({
                clickNodeOrAncestor(sendButton)
            }, 350)
            true
        }
    }

    private fun tapPositiveButton(rootNode: AccessibilityNodeInfo): Boolean {
        val button = UssdPromptParser.findPositiveButton(rootNode) ?: return false
        return clickNodeOrAncestor(button)
    }

    private fun clickNodeOrAncestor(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        repeat(6) {
            if (current == null) return false
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
        }
        return false
    }

    private fun completeSession(message: String?) {
        val session = UssdSessionStore.get(this) ?: return
        UssdSessionStore.save(
            this,
            session.copy(
                state = UssdSessionState.COMPLETED,
                isActive = true,
                awaitingPromptChange = false,
                recipientName = session.recipientName,
                resultMessage = message,
                failureReason = null
            )
        )
        removeApprovalOverlay()
        Log.d("UssdService", "Process complete: ${message ?: "MTN returned a final response."}")
        handler.postDelayed({
            stop(this)
        }, 3500)
    }

    private fun failSession(reason: String) {
        val session = UssdSessionStore.get(this) ?: return
        val failedSession = session.copy(
            state = UssdSessionState.FAILED,
            isActive = true,
            awaitingPromptChange = false,
            recipientName = session.recipientName,
            failureReason = reason
        )
        UssdSessionStore.save(this, failedSession)
        removeApprovalOverlay()
        Log.e("UssdService", "Payment failed: $reason")
        handler.postDelayed({
            stop(this)
        }, 4000)
    }

    override fun onInterrupt() {
        stop(this)
        removeApprovalOverlay()
    }

    override fun onDestroy() {
        super.onDestroy()
        stop(this)
        removeApprovalOverlay()
    }
}
