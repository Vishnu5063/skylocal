package com.skylocal.s24

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

data class UiNode(
    val id: Int,
    val label: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val isPassword: Boolean,
    val className: String
)

class SkyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: SkyAccessibilityService? = null

        private val SENSITIVE_PACKAGES = listOf(
            "bitwarden", "1password", "keepass", "lastpass", "dashlane",
            "samsungpass", "authenticator", "authy", "bank", "paytm", "phonepe", "gpay"
        )

        private val RISKY_LABEL_WORDS = listOf(
            "pay ", "pay now", "buy ", "checkout", "place order", "confirm order",
            "delete", "remove", "send", "transfer", "sign in", "log in",
            "uninstall", "factory reset", "clear data", "password", "otp", "pin"
        )

        fun isSensitivePackage(pkg: String): Boolean {
            val low = pkg.lowercase()
            return SENSITIVE_PACKAGES.any { low.contains(it) }
        }

        fun isRiskyLabel(label: String, isPassword: Boolean = false): Boolean {
            if (isPassword) return true
            val low = label.lowercase().trim()
            if (low == "pay" || low == "buy" || low == "send" || low == "delete") return true
            return RISKY_LABEL_WORDS.any { low.contains(it) }
        }
    }

    @Volatile
    var currentPackage: String = ""
        private set

    private var lastNodes: List<UiNode> = emptyList()
    private var lastNodeRefs: Map<Int, AccessibilityNodeInfo> = emptyMap()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.packageName?.toString()?.let {
            if (it != packageName) currentPackage = it
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    fun snapshotUi(maxNodes: Int = 45): List<UiNode> {
        val root = rootInActiveWindow ?: return emptyList()
        val nodes = mutableListOf<UiNode>()
        val refs = mutableMapOf<Int, AccessibilityNodeInfo>()
        var nextId = 1

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || nextId > maxNodes) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = when {
                text.isNotEmpty() -> text
                desc.isNotEmpty() -> desc
                else -> ""
            }
            val interactive = node.isClickable || node.isEditable || node.isCheckable
            val visible = !rect.isEmpty && rect.width() >= 18 && rect.height() >= 18 && node.isVisibleToUser

            if (visible && (interactive || label.isNotEmpty())) {
                val display = when {
                    label.isNotEmpty() -> label.take(42)
                    node.isEditable -> "Text field"
                    else -> node.className?.toString()?.substringAfterLast('.') ?: "Button"
                }
                if (interactive || label.length >= 2) {
                    val id = nextId++
                    nodes.add(
                        UiNode(
                            id = id,
                            label = display,
                            bounds = Rect(rect),
                            clickable = node.isClickable || interactive,
                            editable = node.isEditable,
                            isPassword = node.isPassword,
                            className = node.className?.toString().orEmpty()
                        )
                    )
                    refs[id] = node
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }

        walk(root)
        lastNodes = nodes
        lastNodeRefs = refs
        return nodes
    }

    fun getLastNodes(): List<UiNode> = lastNodes

    fun findNodeById(id: Int): UiNode? = lastNodes.firstOrNull { it.id == id }

    fun findNodeByLabel(query: String): UiNode? {
        val nodes = snapshotUi(60)
        val q = query.lowercase().trim()
        return nodes.firstOrNull { it.label.lowercase() == q && it.clickable }
            ?: nodes.firstOrNull { it.label.lowercase().contains(q) && it.clickable }
            ?: nodes.firstOrNull { it.label.lowercase().contains(q) }
    }

    fun clickNode(id: Int): Boolean {
        val ref = lastNodeRefs[id]
        val meta = findNodeById(id)
        if (ref != null) {
            if (ref.isClickable && ref.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            var parent = ref.parent
            var depth = 0
            while (parent != null && depth < 3) {
                if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                parent = parent.parent
                depth++
            }
        }
        return if (meta != null) tapPoint(meta.bounds.centerX().toFloat(), meta.bounds.centerY().toFloat()) else false
    }

    fun tapPoint(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 55)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun swipe(direction: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "down" -> listOf(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f)
            "up" -> listOf(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.72f)
            "left" -> listOf(w * 0.85f, h * 0.5f, w * 0.15f, h * 0.5f)
            "right" -> listOf(w * 0.15f, h * 0.5f, w * 0.85f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f)
        }
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 260)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun typeText(text: String, nodeId: Int? = null): Boolean {
        val target = when {
            nodeId != null -> lastNodeRefs[nodeId]
            else -> {
                val root = rootInActiveWindow ?: return false
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: run {
                    snapshotUi(60)
                    lastNodes.firstOrNull { it.editable }?.let { lastNodeRefs[it.id] }
                }
            }
        } ?: return false

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun globalHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun globalBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun globalRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun globalNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun globalQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
    fun globalScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else false
    }
}
