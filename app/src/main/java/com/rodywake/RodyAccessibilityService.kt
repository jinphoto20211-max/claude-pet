package com.rodywake

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class RodyAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: RodyAccessibilityService? = null
        @Volatile var step = 0 // 0=idle, 1=click call, 2=click maximize
        @Volatile var deadline = 0L

        fun triggerAutoCallAndMaximize() {
            step = 1
            deadline = System.currentTimeMillis() + 14000L
            instance?.scheduleCheck(700L)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val checkRunnable = Runnable { processWindow() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (step == 0) return
        if (System.currentTimeMillis() > deadline) {
            step = 0
            return
        }
        if (event?.packageName?.toString() == "com.facebook.aura") {
            scheduleCheck(350L)
        }
    }

    private fun scheduleCheck(delayMs: Long) {
        handler.removeCallbacks(checkRunnable)
        handler.postDelayed(checkRunnable, delayMs)
    }

    private fun processWindow() {
        if (step == 0) return
        if (System.currentTimeMillis() > deadline) {
            step = 0
            sendStatus("자동 터치 시간 초과 (버튼 못 찾음)")
            return
        }

        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != "com.facebook.aura") {
            scheduleCheck(500L)
            return
        }

        val nodes = collectClickableNodes(root)

        if (step == 1) {
            val callNode = findMatchingNode(
                nodes,
                include = listOf("call", "전화", "통화"),
                exclude = listOf("end", "hang", "mute", "mic", "dictat", "input", "record", "종료", "끊기", "음소거", "마이크", "입력", "녹음")
            )
            if (callNode != null) {
                callNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                step = 2
                sendStatus("📞 통화 버튼 클릭! 최대화 찾는 중...")
                scheduleCheck(1500L)
                return
            }
            val dump = nodes.mapNotNull { n ->
                val lbl = listOfNotNull(n.contentDescription, n.text, n.viewIdResourceName?.substringAfterLast("/"))
                    .joinToString("|").trim()
                if (lbl.isBlank()) null else lbl
            }.distinct().take(10).joinToString(", ")
            if (dump.isNotBlank()) sendStatus("통화 버튼 탐색 중... [$dump]")
            scheduleCheck(600L)
        } else if (step == 2) {
            val maxNode = findMatchingNode(
                nodes,
                include = listOf("expand", "maximize", "full", "fullscreen", "enlarge", "최대화", "전체", "확대", "크게"),
                exclude = listOf("minimize", "collapse", "shrink", "축소", "최소화")
            )
            if (maxNode != null) {
                maxNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                step = 0
                sendStatus("✅ 통화 + 최대화 완료!")
                return
            }
            scheduleCheck(600L)
        }
    }

    private fun collectClickableNodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        if (node.isClickable) list.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            list.addAll(collectClickableNodes(child))
        }
        return list
    }

    private fun findMatchingNode(
        nodes: List<AccessibilityNodeInfo>,
        include: List<String>,
        exclude: List<String>
    ): AccessibilityNodeInfo? {
        for (n in nodes) {
            val combined = buildString {
                append(n.contentDescription ?: "").append(" ")
                append(n.text ?: "").append(" ")
                append(n.viewIdResourceName ?: "")
            }.lowercase()
            if (combined.isBlank()) continue
            if (exclude.any { combined.contains(it) }) continue
            if (include.any { combined.contains(it) }) return n
        }
        return null
    }

    private fun sendStatus(msg: String) {
        sendBroadcast(Intent(WakeService.ACTION_STATUS).putExtra("msg", msg).setPackage(packageName))
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacks(checkRunnable)
        instance = null
        super.onDestroy()
    }
}
