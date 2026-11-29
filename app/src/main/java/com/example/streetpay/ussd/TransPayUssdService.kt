package com.example.streetpay.ussd

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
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
        hideConfirm()
        cover?.let { c -> cover = null; runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(c.root) } }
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

    /** The USSD dialog's current text, or null if it isn't showing. */
    fun currentScreen(): UssdScreen? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        if (!isUssdPackage(pkg)) return null
        val snapshot = UssdPromptParser.parse(root, pkg, null)
        return UssdScreen(snapshot.message, snapshot.hasInputField)
    }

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

    // ---------------- confirm box over the USSD dialog ----------------

    private var overlay: View? = null

    /**
     * Shows [title] and [lines] above the USSD dialog with Cancel / [yesLabel]. [onResult] is
     * called once. The box can't take focus, so the USSD dialog stays the active window.
     */
    fun showConfirm(title: String, lines: List<String>, yesLabel: String, onResult: (Boolean) -> Unit) {
        handler.post {
            hideConfirm()
            var answered = false
            fun done(ok: Boolean) {
                if (answered) return
                answered = true
                hideConfirm()
                onResult(ok)
            }
            val density = resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            val dark = Color.rgb(0x1B, 0x1B, 0x1F)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(18), dp(20), dp(12))
                background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(16).toFloat() }
                elevation = dp(12).toFloat()
            }
            box.addView(TextView(this).apply {
                text = title
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(dark)
            })
            lines.forEachIndexed { i, line ->
                box.addView(TextView(this).apply {
                    text = line
                    textSize = if (i == 0) 19f else 16f
                    if (i == 0) setTypeface(typeface, Typeface.BOLD)
                    setTextColor(dark)
                    setPadding(0, dp(if (i == 0) 10 else 2), 0, 0)
                })
            }
            box.addView(TextView(this).apply {
                text = "Is this the right person? Only continue if the name is correct."
                textSize = 14f
                setTextColor(Color.rgb(0x5F, 0x5E, 0x66))
                setPadding(0, dp(10), 0, dp(4))
            })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            row.addView(Button(this).apply { text = "Cancel"; setOnClickListener { done(false) } })
            row.addView(Button(this).apply { text = yesLabel; setOnClickListener { done(true) } })
            box.addView(row)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP
                y = dp(48)
                horizontalMargin = 0.04f
            }
            try {
                (getSystemService(WINDOW_SERVICE) as WindowManager).addView(box, params)
                overlay = box
            } catch (e: Exception) {
                done(false) // couldn't show it: never continue without a person's yes
            }
        }
    }

    // ---------------- cover over the whole USSD dialog ----------------

    private class Cover(
        val root: View,
        val title: TextView,
        val detail: TextView,
        val progress: ProgressBar,
        val cancel: Button,
        var onCancel: () -> Unit = {}
    )

    private var cover: Cover? = null

    /**
     * Shows (or updates) a full-screen TransPay panel over the MTN dialog. It takes touches, so
     * nobody taps the dialog by mistake; it can't take focus, so the dialog stays readable.
     */
    fun showCover(info: CoverInfo, onCancel: () -> Unit) {
        handler.post {
            val c = cover ?: createCover(info.simple) ?: return@post
            c.onCancel = onCancel
            c.title.text = info.title
            c.detail.text = info.detail
            if (!info.simple) {
                c.progress.max = info.totalSteps
                c.progress.progress = info.stepNumber
            }
            c.cancel.isEnabled = info.canCancel
            c.cancel.alpha = if (info.canCancel) 1f else 0.4f
        }
    }

    private fun createCover(simple: Boolean): Cover? {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val dark = Color.rgb(0x1B, 0x1B, 0x1F)
        val muted = Color.rgb(0x5F, 0x5E, 0x66)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            setBackgroundColor(Color.rgb(0xF6, 0xF6, 0xFA))
            isClickable = true // swallow touches meant for the dialog underneath
        }
        root.addView(TextView(this).apply {
            text = "TransPay"
            textSize = 16f
            setTextColor(muted)
            gravity = Gravity.CENTER
        })
        val title = TextView(this).apply {
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(dark)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(20))
        }
        root.addView(title)
        val progress = if (simple) ProgressBar(this).apply { isIndeterminate = true }
        else ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = false }
        root.addView(progress, LinearLayout.LayoutParams(if (simple) dp(56) else LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val detail = TextView(this).apply {
            textSize = 17f
            setTextColor(dark)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(8))
        }
        root.addView(detail)
        if (!simple) root.addView(TextView(this).apply {
            text = UssdCover.DONT_TOUCH
            textSize = 15f
            setTextColor(muted)
            gravity = Gravity.CENTER
        })
        lateinit var created: Cover
        val cancel = Button(this).apply {
            text = "Cancel"
            setOnClickListener { if (isEnabled) created.onCancel() }
        }
        root.addView(cancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(32) })
        created = Cover(root, title, detail, progress, cancel)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        )
        return try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(root, params)
            cover = created
            created
        } catch (e: Exception) {
            null // no cover: the run still works, the MTN screens just stay visible
        }
    }

    fun hideCover() {
        handler.post {
            val c = cover ?: return@post
            cover = null
            runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(c.root) }
        }
    }

    fun hideConfirm() {
        val v = overlay ?: return
        overlay = null
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) }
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
