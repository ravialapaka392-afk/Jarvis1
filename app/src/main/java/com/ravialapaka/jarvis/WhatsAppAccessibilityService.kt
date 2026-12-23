package com.ravialapaka.jarvis

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class WhatsAppAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() != JarvisService.WHATSAPP_PACKAGE) return
        val settings = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!settings.getBoolean(KEY_ARMED, false)) return

        if (System.currentTimeMillis() > settings.getLong(KEY_EXPIRES_AT, 0L)) {
            clearArmedMessage()
            reportSendResult(false)
            return
        }

        val expectedText = settings.getString(KEY_EXPECTED_TEXT, null) ?: return
        val window = rootInActiveWindow ?: return
        val messageField = findMessageField(window, expectedText) ?: return
        val sendButton = findSendButton(window) ?: return
        if (messageField.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
            messageField.isFocused
        ) {
            if (sendButton.isEnabled &&
                (sendButton.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                    sendButton.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            ) {
                clearArmedMessage()
                reportSendResult(true)
            }
        }
    }

    private fun findMessageField(
        root: AccessibilityNodeInfo,
        expectedText: String
    ): AccessibilityNodeInfo? {
        val editableNodes = mutableListOf<AccessibilityNodeInfo>()
        collectEditableNodes(root, editableNodes)
        return editableNodes.firstOrNull {
            it.text?.toString()?.trim() == expectedText.trim()
        }
    }

    private fun collectEditableNodes(
        node: AccessibilityNodeInfo,
        found: MutableList<AccessibilityNodeInfo>
    ) {
        if (node.isEditable) found += node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { child ->
                collectEditableNodes(child, found)
            }
        }
    }

    private fun findSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val byId = root.findAccessibilityNodeInfosByViewId(
            "$WHATSAPP_PACKAGE:id/send"
        )?.firstOrNull { it.isVisibleToUser }
        if (byId != null) return byId

        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, candidates)
        return candidates.firstOrNull { node ->
            node.isVisibleToUser &&
                node.isClickable &&
                node.contentDescription?.toString()?.contains("send", ignoreCase = true) == true
        }
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        found: MutableList<AccessibilityNodeInfo>
    ) {
        found += node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { child ->
                collectNodes(child, found)
            }
        }
    }

    private fun clearArmedMessage() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(KEY_ARMED, false)
            .remove(KEY_PENDING)
            .remove(KEY_EXPECTED_TEXT)
            .remove(KEY_EXPIRES_AT)
            .apply()
    }

    private fun reportSendResult(success: Boolean) {
        sendBroadcast(
            Intent(JarvisService.ACTION_SEND_RESULT)
                .setPackage(packageName)
                .putExtra(JarvisService.EXTRA_SEND_SUCCEEDED, success)
        )
    }

    override fun onInterrupt() = Unit

    companion object {
        const val PREFS_NAME = "whatsapp_send_confirmation"
        const val KEY_PENDING = "pending_confirmation"
        const val KEY_ARMED = "send_armed"
        const val KEY_EXPECTED_TEXT = "expected_message_text"
        const val KEY_EXPIRES_AT = "send_expires_at"
        const val SEND_TIMEOUT_MS = 120_000L
        private const val WHATSAPP_PACKAGE = "com.whatsapp"
    }
}
