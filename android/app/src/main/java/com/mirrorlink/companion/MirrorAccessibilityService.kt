package com.mirrorlink.companion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class MirrorAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastFocusedEditable: AccessibilityNodeInfo? = null

    companion object {
        var instance: MirrorAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            val src = event.source
            if (src != null && src.isEditable) {
                lastFocusedEditable = src
            }
        }
    }

    override fun onInterrupt() {}

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.maximumWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    fun performTap(normX: Float, normY: Float) {
        val (w, h) = getRealScreenSize()
        val x = normX.coerceIn(0f, 1f) * w
        val y = normY.coerceIn(0f, 1f) * h
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 55)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val (w, h) = getRealScreenSize()
        val path = Path().apply {
            moveTo(x1.coerceIn(0f, 1f) * w, y1.coerceIn(0f, 1f) * h)
            lineTo(x2.coerceIn(0f, 1f) * w, y2.coerceIn(0f, 1f) * h)
        }
        val dur = durationMs.coerceIn(60L, 800L)
        val stroke = GestureDescription.StrokeDescription(path, 0, dur)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun setSoftKeyboardHidden(hidden: Boolean) {
        mainHandler.post {
            if (Build.VERSION.SDK_INT >= 24) {
                try {
                    softKeyboardController.showMode = if (hidden) {
                        SHOW_MODE_HIDDEN
                    } else {
                        SHOW_MODE_AUTO
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun findEditableFocus(): AccessibilityNodeInfo? {
        // 1. Check cached focused node first (fast + works even when IME is hidden)
        lastFocusedEditable?.let { cached ->
            try {
                if (cached.refresh() && cached.isEditable && cached.isFocused) {
                    return cached
                }
            } catch (_: Exception) {}
        }

        // 2. Scan active window + all interactive windows
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            rootInActiveWindow?.let { roots.add(it) }
        } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                windows?.forEach { w ->
                    w.root?.let { if (!roots.contains(it)) roots.add(it) }
                }
            } catch (_: Exception) {}
        }

        for (root in roots) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                lastFocusedEditable = focused
                return focused
            }
        }
        for (root in roots) {
            findFocusedEditable(root)?.let {
                lastFocusedEditable = it
                return it
            }
        }
        for (root in roots) {
            findVisibleEditable(root)?.let {
                lastFocusedEditable = it
                return it
            }
        }
        return null
    }

    private fun findFocusedEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            findFocusedEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    private fun findVisibleEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            findVisibleEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    fun inputText(append: String) {
        if (append.isEmpty()) return
        mainHandler.post {
            val node = findEditableFocus() ?: return@post
            try { node.refresh() } catch (_: Exception) {}
            val current = if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) {
                ""
            } else {
                node.text?.toString() ?: ""
            }
            val next = current + append
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) {
                val sel = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, next.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next.length)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
            } else {
                // Reliable fallback for WebViews / custom inputs (Chrome, WhatsApp, Instagram)
                try {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("MirrorLink", append))
                    node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                } catch (_: Exception) {}
            }
        }
    }

    fun pressBackspace() {
        mainHandler.post {
            val node = findEditableFocus() ?: return@post
            try { node.refresh() } catch (_: Exception) {}
            val current = if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) {
                return@post
            } else {
                node.text?.toString() ?: ""
            }
            if (current.isEmpty()) return@post
            val next = current.dropLast(1)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) {
                val sel = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, next.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next.length)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
            }
        }
    }

    fun pressEnter() {
        mainHandler.post {
            val node = findEditableFocus() ?: return@post
            if (Build.VERSION.SDK_INT >= 30) {
                val ok = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                if (ok) return@post
            }
            inputText("\n")
        }
    }

    fun pressBack() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun pressHome() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun pressRecents() = performGlobalAction(GLOBAL_ACTION_RECENTS)
}
