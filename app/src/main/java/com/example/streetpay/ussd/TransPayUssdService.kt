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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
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
        val stepLabel: TextView,
        val progress: GlowProgressView,
        val cancel: TextView,
        /** Everything about progress; hidden while the name is being confirmed. */
        val progressGroup: List<View>,
        val confirmPanel: LinearLayout,
        val confirmName: TextView,
        val confirmMoney: TextView,
        val confirmMtn: TextView,
        var onCancel: () -> Unit = {},
        var onConfirm: ((Boolean) -> Unit)? = null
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
                c.stepLabel.text = "Step ${info.stepNumber} of ${info.totalSteps}"
                c.progress.setProgress(info.stepNumber.toFloat() / info.totalSteps)
            }
            c.cancel.isEnabled = info.canCancel
            c.cancel.alpha = if (info.canCancel) 1f else 0.35f
            if (c.onConfirm == null) setConfirmVisible(c, false)
        }
    }

    /**
     * Shows MTN's recipient name on the cover itself with Cancel / Yes, send. Returns false when
     * there's no cover (then the small box is used). [onResult] is called once.
     */
    fun showCoverConfirm(data: Map<String, String>, onResult: (Boolean) -> Unit): Boolean {
        val c = cover ?: return false
        handler.post {
            fun money(key: String) = data[key]?.toLongOrNull()?.let { "GHS %d.%02d".format(it / 100, it % 100) }
            c.confirmName.text = data[MtnProcedures.KEY_CONFIRM_NAME] ?: "Unknown name"
            c.confirmMoney.text = listOfNotNull(
                money(MtnProcedures.KEY_CONFIRM_AMOUNT),
                money(MtnProcedures.KEY_FEE)?.let { "fee $it" },
                money(MtnProcedures.KEY_TAX)?.takeIf { data[MtnProcedures.KEY_TAX] != "0" }?.let { "tax $it" },
                money(MtnProcedures.KEY_TOTAL)?.let { "total $it" }
            ).joinToString("  \u00b7  ")
            val mtn = data[MtnProcedures.KEY_SUMMARY_TEXT]
            c.confirmMtn.text = mtn?.let { "MTN: $it" }.orEmpty()
            c.confirmMtn.visibility = if (mtn.isNullOrEmpty()) View.GONE else View.VISIBLE
            c.onConfirm = onResult
            setConfirmVisible(c, true)
        }
        return true
    }

    private fun answerConfirm(c: Cover, ok: Boolean) {
        val cb = c.onConfirm ?: return
        c.onConfirm = null
        setConfirmVisible(c, false)
        cb(ok)
    }

    private fun setConfirmVisible(c: Cover, show: Boolean) {
        c.confirmPanel.visibility = if (show) View.VISIBLE else View.GONE
        c.progressGroup.forEach { it.visibility = if (show) View.GONE else View.VISIBLE }
        if (show) { c.confirmPanel.alpha = 0f; c.confirmPanel.animate().alpha(1f).setDuration(200).start() }
    }

    private fun createCover(simple: Boolean): Cover? {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val match = FrameLayout.LayoutParams.MATCH_PARENT
        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT

        val root = FrameLayout(this).apply { isClickable = true } // swallow touches meant for the dialog
        root.addView(CoverBackgroundView(this), FrameLayout.LayoutParams(match, match))

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(32), dp(48), dp(32), dp(40))
        }
        root.addView(column, FrameLayout.LayoutParams(match, match))

        // Top: brand name.
        column.addView(TextView(this).apply {
            text = "TransPay"
            textSize = 18f
            letterSpacing = 0.12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CoverColors.TEXT_MUTED)
            gravity = Gravity.CENTER
        })
        column.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        // Centre: logo with a breathing glow behind it.
        val logoBox = FrameLayout(this)
        logoBox.addView(GlowView(this), FrameLayout.LayoutParams(dp(260), dp(260), Gravity.CENTER))
        logoBox.addView(ImageView(this).apply {
            setImageResource(com.example.streetpay.R.drawable.ic_app_logo)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = dp(32).toFloat(); setColor(Color.TRANSPARENT) }
            clipToOutline = true
            elevation = dp(10).toFloat()
        }, FrameLayout.LayoutParams(dp(120), dp(120), Gravity.CENTER))
        column.addView(logoBox, LinearLayout.LayoutParams(dp(260), dp(260)))

        val title = TextView(this).apply {
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CoverColors.TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(24))
        }
        column.addView(title)

        val progress = GlowProgressView(this, indeterminate = simple)
        column.addView(progress, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(18)))

        val stepLabel = TextView(this).apply {
            textSize = 13f
            letterSpacing = 0.06f
            setTextColor(CoverColors.GOLD_LIGHT)
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
            visibility = if (simple) View.GONE else View.VISIBLE
        }
        column.addView(stepLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap))

        val detail = TextView(this).apply {
            textSize = 17f
            setTextColor(CoverColors.TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(6))
        }
        column.addView(detail)
        val dontTouch = TextView(this).apply {
            text = UssdCover.DONT_TOUCH
            textSize = 14f
            setTextColor(CoverColors.TEXT_MUTED)
            gravity = Gravity.CENTER
            visibility = if (simple) View.GONE else View.VISIBLE
        }
        column.addView(dontTouch)

        // Name confirmation, shown in place of the progress at the MTN summary step.
        val confirmPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        confirmPanel.addView(TextView(this).apply {
            text = "SENDING TO"
            textSize = 13f
            letterSpacing = 0.15f
            setTextColor(CoverColors.GOLD_LIGHT)
            gravity = Gravity.CENTER
        })
        val confirmName = TextView(this).apply {
            textSize = 28f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CoverColors.TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(8))
        }
        confirmPanel.addView(confirmName)
        val confirmMoney = TextView(this).apply {
            textSize = 16f
            setTextColor(CoverColors.TEXT)
            gravity = Gravity.CENTER
        }
        confirmPanel.addView(confirmMoney)
        val confirmMtn = TextView(this).apply {
            textSize = 12f
            setTextColor(CoverColors.TEXT_MUTED)
            gravity = Gravity.CENTER
            maxLines = 4
            setPadding(0, dp(12), 0, 0)
        }
        confirmPanel.addView(confirmMtn)
        confirmPanel.addView(TextView(this).apply {
            text = "Is this the right person? Only send if the name is correct."
            textSize = 15f
            setTextColor(CoverColors.TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(16))
        })
        fun pill(label: String, filled: Boolean) = TextView(this).apply {
            text = label
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (filled) Color.rgb(0x1B, 0x1B, 0x1F) else CoverColors.TEXT)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(14), dp(12), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                if (filled) setColor(CoverColors.GOLD)
                else { setColor(Color.argb(0x1A, 0xFF, 0xFF, 0xFF)); setStroke(dp(1), Color.argb(0x99, 0xFF, 0xFF, 0xFF)) }
            }
            isClickable = true
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val confirmNo = pill("Cancel", filled = false)
        val confirmYes = pill("Yes, send", filled = true)
        buttons.addView(confirmNo, LinearLayout.LayoutParams(0, wrap, 1f).apply { marginEnd = dp(8) })
        buttons.addView(confirmYes, LinearLayout.LayoutParams(0, wrap, 1f).apply { marginStart = dp(8) })
        confirmPanel.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap))
        column.addView(confirmPanel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap))

        column.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        // Bottom: pill-shaped outline Cancel.
        lateinit var created: Cover
        val cancel = TextView(this).apply {
            text = "Cancel"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CoverColors.TEXT)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(Color.argb(0x1A, 0xFF, 0xFF, 0xFF))
                setStroke(dp(1), Color.argb(0x99, 0xFF, 0xFF, 0xFF))
            }
            isClickable = true
            setOnClickListener { if (isEnabled) created.onCancel() }
        }
        column.addView(cancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap))
        val progressGroup = listOfNotNull(title, progress, stepLabel.takeIf { !simple }, detail, dontTouch.takeIf { !simple }, cancel)
        created = Cover(root, title, detail, stepLabel, progress, cancel, progressGroup,
            confirmPanel, confirmName, confirmMoney, confirmMtn)
        confirmNo.setOnClickListener { answerConfirm(created, false) }
        confirmYes.setOnClickListener { answerConfirm(created, true) }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        )
        return try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(root, params)
            root.alpha = 0f
            root.animate().alpha(1f).setDuration(220).start()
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
            c.onConfirm = null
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
