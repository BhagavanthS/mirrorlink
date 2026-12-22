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

    fun performLongPress(normX: Float, normY: Float, durationMs: Long = 650L) {
        val (w, h) = getRealScreenSize()
        val x = normX.coerceIn(0f, 1f) * w
        val y = normY.coerceIn(0f, 1f) * h
        val path = Path().apply { moveTo(x, y) }
        val dur = durationMs.coerceIn(450L, 1200L)
        val stroke = GestureDescription.StrokeDescription(path, 0, dur)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performPinch(normX: Float, normY: Float, zoomIn: Boolean) {
        val (w, h) = getRealScreenSize()
        val cx = normX.coerceIn(0.15f, 0.85f) * w
        val cy = normY.coerceIn(0.15f, 0.85f) * h
        val spanNear = minOf(w, h) * 0.08f
        val spanFar = minOf(w, h) * 0.24f
        val startOffset = if (zoomIn) spanNear else spanFar
        val endOffset = if (zoomIn) spanFar else spanNear

        val p1 = Path().apply {
            moveTo((cx - startOffset).coerceIn(20f, w - 20f), (cy - startOffset * 0.4f).coerceIn(20f, h - 20f))
            lineTo((cx - endOffset).coerceIn(20f, w - 20f), (cy - endOffset * 0.4f).coerceIn(20f, h - 20f))
        }
        val p2 = Path().apply {
            moveTo((cx + startOffset).coerceIn(20f, w - 20f), (cy + startOffset * 0.4f).coerceIn(20f, h - 20f))
            lineTo((cx + endOffset).coerceIn(20f, w - 20f), (cy + endOffset * 0.4f).coerceIn(20f, h - 20f))
        }
        val builder = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, 260))
            .addStroke(GestureDescription.StrokeDescription(p2, 0, 260))
        dispatchGesture(builder.build(), null, null)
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

    fun openNotifications() = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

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
        lastFocusedEditable?.let { cached ->
            try {
                if (cached.refresh() && cached.isEditable && cached.isFocused) {
                    return cached
                }
            } catch (_: Exception) {}
        }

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

    /**
     * Reads the real text inside an editable node, returning "" if the node is
     * currently showing placeholder/hint text (even on apps where isShowingHintText
     * falsely returns false).
     */
    private fun getCleanEditableText(node: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) return ""
        val raw = node.text?.toString() ?: return ""
        if (raw.isEmpty()) return ""
        if (Build.VERSION.SDK_INT >= 26) {
            val hint = node.hintText?.toString() ?: ""
            if (hint.isNotEmpty() && raw == hint) return ""
        }
        return raw
    }

    private fun getSelectionRange(node: AccessibilityNodeInfo, textLen: Int): Pair<Int, Int> {
        val rawStart = node.textSelectionStart
        val rawEnd = node.textSelectionEnd
        if (rawStart < 0 || rawEnd < 0) return Pair(textLen, textLen)
        val a = rawStart.coerceIn(0, textLen)
        val b = rawEnd.coerceIn(0, textLen)
        return Pair(minOf(a, b), maxOf(a, b))
    }

    private fun setSelection(node: AccessibilityNodeInfo, start: Int, end: Int = start) {
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
    }

    private fun commitText(node: AccessibilityNodeInfo, text: String, cursor: Int, fallbackPaste: String? = null) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            setSelection(node, cursor.coerceIn(0, text.length))
        } else if (!fallbackPaste.isNullOrEmpty()) {
            try {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MirrorLink", fallbackPaste))
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {}
        }
    }

    fun inputText(insert: String) {
        if (insert.isEmpty()) return
        mainHandler.post {
            val node = findEditableFocus() ?: return@post
            try { node.refresh() } catch (_: Exception) {}
            val current = getCleanEditableText(node)
            val (selStart, selEnd) = getSelectionRange(node, current.length)
            val next = current.substring(0, selStart) + insert + current.substring(selEnd)
            val nextCursor = selStart + insert.length
            commitText(node, next, nextCursor, fallbackPaste = insert)
        }
    }

    fun pressBackspace() {
        mainHandler.post {
            val node = findEditableFocus() ?: return@post
            try { node.refresh() } catch (_: Exception) {}
            val current = getCleanEditableText(node)
            if (current.isEmpty()) return@post
            val (selStart, selEnd) = getSelectionRange(node, current.length)
            val (delStart, delEnd) = if (selStart != selEnd) {
                Pair(selStart, selEnd)
            } else if (selStart > 0) {
                Pair(selStart - 1, selStart)
            } else {
                return@post
            }
            val next = current.substring(0, delStart) + current.substring(delEnd)
            commitText(node, next, delStart)
        }
    }

    fun pressForwardDelete() {
        mainHandler.post {
            val node = findEditableFocus() ?: return@post
            try { node.refresh() } catch (_: Exception) {}
            val current = getCleanEditableText(node)
            if (current.isEmpty()) return@post
            val (selStart, selEnd) = getSelectionRange(node, current.length)
            val (delStart, delEnd) = if (selStart != selEnd) {
                Pair(selStart, selEnd)
            } else if (selEnd < current.length) {
                Pair(selEnd, selEnd + 1)
            } else {
                return@post
            }
            val next = current.substring(0, delStart) + current.substring(delEnd)
            commitText(node, next, delStart)
        }
    }

    fun moveCursor(direction: String) {
        mainHandler.post {
            val node = findEditableFocus() ?: return@post
            try { node.refresh() } catch (_: Exception) {}
            val current = getCleanEditableText(node)
            val len = current.length
            val (selStart, selEnd) = getSelectionRange(node, len)

            val target = when (direction) {
                "arrow_left" -> if (selStart != selEnd) selStart else (selStart - 1).coerceAtLeast(0)
                "arrow_right" -> if (selStart != selEnd) selEnd else (selEnd + 1).coerceAtMost(len)
                "home" -> {
                    val prevNl = current.lastIndexOf('\n', (selStart - 1).coerceAtLeast(0))
                    if (prevNl >= 0 && selStart > 0) prevNl + 1 else 0
                }
                "end" -> {
                    val nextNl = current.indexOf('\n', selEnd)
                    if (nextNl >= 0) nextNl else len
                }
                "arrow_up" -> {
                    val curLineStart = if (selStart == 0) 0 else current.lastIndexOf('\n', selStart - 1) + 1
                    val col = selStart - curLineStart
                    if (curLineStart == 0) 0 else {
                        val prevLineEnd = curLineStart - 1
                        val prevLineStart = if (prevLineEnd == 0) 0 else current.lastIndexOf('\n', prevLineEnd - 1) + 1
                        val prevLen = prevLineEnd - prevLineStart
                        prevLineStart + col.coerceAtMost(prevLen)
                    }
                }
                "arrow_down" -> {
                    val curLineStart = if (selEnd == 0) 0 else current.lastIndexOf('\n', selEnd - 1) + 1
                    val col = selEnd - curLineStart
                    val curLineEnd = current.indexOf('\n', selEnd)
                    if (curLineEnd < 0) len else {
                        val nextLineStart = curLineEnd + 1
                        val nextLineEnd = current.indexOf('\n', nextLineStart).let { if (it < 0) len else it }
                        val nextLen = nextLineEnd - nextLineStart
                        nextLineStart + col.coerceAtMost(nextLen)
                    }
                }
                else -> return@post
            }
            setSelection(node, target)
        }
    }

    fun selectAll() {
        mainHandler.post {
            val node = findEditableFocus() ?: return@post
            try { node.refresh() } catch (_: Exception) {}
            val current = getCleanEditableText(node)
            if (current.isNotEmpty()) {
                setSelection(node, 0, current.length)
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
