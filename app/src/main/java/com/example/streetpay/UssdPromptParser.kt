package com.example.streetpay

import android.view.accessibility.AccessibilityNodeInfo

object UssdPromptParser {
    fun parse(rootNode: AccessibilityNodeInfo, packageName: String?, className: String?): UssdPromptSnapshot {
        val messageText = findNodeByViewId(rootNode, "android:id/message")?.text?.toString()
            ?: collectVisibleText(rootNode)

        return UssdPromptSnapshot(
            message = messageText.orEmpty(),
            hasInputField = findInputNode(rootNode) != null,
            positiveButtonLabel = findPositiveButton(rootNode)?.text?.toString(),
            packageName = packageName,
            className = className
        )
    }

    fun findInputNode(rootNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val idNode = findNodeByViewId(rootNode, "android:id/edit")
        if (idNode != null) {
            return idNode
        }

        return breadthFirst(rootNode).firstOrNull { node ->
            node.isEditable || node.className?.toString()?.contains("EditText", ignoreCase = true) == true
        }
    }

    fun findPositiveButton(rootNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val idNode = findNodeByViewId(rootNode, "android:id/button1")
        if (idNode != null) {
            return idNode
        }

        return breadthFirst(rootNode).firstOrNull { node ->
            val label = normalizeForMatch(node.text?.toString().orEmpty())
            node.isClickable && label in setOf("send", "ok", "yes", "reply", "next")
        }
    }

    private fun findNodeByViewId(rootNode: AccessibilityNodeInfo, viewId: String): AccessibilityNodeInfo? =
        runCatching { rootNode.findAccessibilityNodeInfosByViewId(viewId).firstOrNull() }.getOrNull()

    private fun collectVisibleText(rootNode: AccessibilityNodeInfo): String {
        val texts = linkedSetOf<String>()
        breadthFirst(rootNode).forEach { node ->
            node.text?.toString()?.trim()?.takeIf(String::isNotBlank)?.let(texts::add)
        }
        return texts.joinToString("\n")
    }

    private fun breadthFirst(rootNode: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        queue.add(rootNode)

        while (queue.isNotEmpty() && nodes.size < 100) {
            val node = queue.removeFirst()
            nodes.add(node)
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let(queue::add)
            }
        }

        return nodes
    }
}

