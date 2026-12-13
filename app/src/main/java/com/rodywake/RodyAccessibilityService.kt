package com.rodywake

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class RodyAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: RodyAccessibilityService? = null
        @Volatile var active = false
        @Volatile var deadline = 0L
        @Volatile var callClickCount = 0
        @Volatile var monitoringCallEnd = false
        @Volatile var callConfirmed = false

        fun triggerAutoCallAndMaximize() {
            active = true
            callClickCount = 0
            monitoringCallEnd = true
            callConfirmed = false
            deadline = System.currentTimeMillis() + 18000L
            // Muse 앱 로딩에 1.8~2초 걸리므로 첫 체크는 1.8초 뒤에 실행
            instance?.scheduleCheck(1800L)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val checkRunnable = Runnable { processWindow() }
    private val callEndRunnable = Runnable { checkCallEnded() }
    private var chatReturnCount = 0
    private var nonAuraCount = 0
    private var sawAudioInCall = false
    private var lastMuseDisplayId = Display.DEFAULT_DISPLAY
    private var lastMaximizeClickAt = 0L

    private fun isAudioInCall(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_IN_CALL
    }

    private fun getMuseRootAndDisplay(): Pair<AccessibilityNodeInfo, Int>? {
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val allWins = windowsOnAllDisplays
            for (i in 0 until allWins.size()) {
                val dId = allWins.keyAt(i)
                val winList = allWins.valueAt(i) ?: continue
                for (w in winList) {
                    val r = w.root ?: continue
                    if (r.packageName?.toString() == "com.facebook.aura") {
                        candidates.add(Pair(r, dId))
                    }
                }
            }
        }
        val r = rootInActiveWindow
        if (r != null && r.packageName?.toString() == "com.facebook.aura") {
            val dId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                r.window?.displayId ?: Display.DEFAULT_DISPLAY
            } else {
                Display.DEFAULT_DISPLAY
            }
            candidates.add(Pair(r, dId))
        }
        if (candidates.isEmpty()) return null

        // 통화 중이면 '통화 종료' 노드가 있는 창을, 아니면 켜져 있는 디스플레이의 창을 우선!
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val inCall = isAudioInCall()
        var best: Pair<AccessibilityNodeInfo, Int>? = null
        var bestScore = -1
        for (c in candidates) {
            var score = 0
            if (inCall && findEndCallIn(c.first)) score += 100
            val state = dm?.getDisplay(c.second)?.state
            if (state == Display.STATE_ON) score += 10
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        best?.let { lastMuseDisplayId = it.second }
        return best
    }

    private fun findEndCallIn(node: AccessibilityNodeInfo): Boolean {
        if (node.isVisibleToUser) {
            val combined = buildString {
                append(node.contentDescription ?: "").append(" ")
                append(node.text ?: "").append(" ")
                append(node.viewIdResourceName ?: "")
            }.lowercase()
            if (combined.contains("end call") || combined.contains("end_call") || combined.contains("hang up") ||
                combined.contains("hangup") || combined.contains("통화 종료") || combined.contains("전화 끊기") ||
                combined.contains("끊기")) return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findEndCallIn(child)) return true
        }
        return false
    }

    private fun resolveTargetDisplayId(): Int {
        getMuseRootAndDisplay()?.let { return it.second }
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        if (dm != null) {
            val defaultDisplay = dm.getDisplay(Display.DEFAULT_DISPLAY)
            val defaultOff = defaultDisplay == null || defaultDisplay.state != Display.STATE_ON
            for (d in dm.displays) {
                if (d.displayId != Display.DEFAULT_DISPLAY && d.state == Display.STATE_ON) {
                    if (defaultOff || d.displayId == lastMuseDisplayId) {
                        return d.displayId
                    }
                }
            }
        }
        return lastMuseDisplayId
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (active) {
            if (System.currentTimeMillis() > deadline) {
                active = false
            } else if (event?.packageName?.toString() == "com.facebook.aura") {
                scheduleCheck(400L)
            }
            return
        }
        if (monitoringCallEnd && callConfirmed && event?.packageName?.toString() == "com.facebook.aura") {
            scheduleCallEndCheck(700L)
        }
    }

    private fun scheduleCheck(delayMs: Long) {
        handler.removeCallbacks(checkRunnable)
        handler.postDelayed(checkRunnable, delayMs)
    }

    private fun scheduleCallEndCheck(delayMs: Long) {
        handler.removeCallbacks(callEndRunnable)
        handler.postDelayed(callEndRunnable, delayMs)
    }

    private fun processWindow() {
        if (!active) return
        if (System.currentTimeMillis() > deadline) {
            active = false
            if (callConfirmed && monitoringCallEnd) {
                scheduleCallEndCheck(1200L)
            } else {
                monitoringCallEnd = false
            }
            sendStatus("자동 터치 시간 초과 (버튼 못 찾음)")
            return
        }

        val root = getMuseRootAndDisplay()?.first
        if (root == null) {
            scheduleCheck(500L)
            return
        }

        val inCall = isAudioInCall()
        val nodes = collectClickableNodes(root)

        // 1. 최대화 버튼이 이미 보이면 즉시 클릭하고 완료!
        val maxNode = findMatchingNode(
            nodes,
            include = listOf("expand", "maximize", "fullscreen", "enlarge", "최대화", "전체화면", "확대", "크게"),
            exclude = listOf("minimize", "collapse", "shrink", "축소", "최소화")
        )
        if (maxNode != null) {
            maxNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            active = false
            callConfirmed = true
            chatReturnCount = 0
            nonAuraCount = 0
            sawAudioInCall = inCall
            lastMaximizeClickAt = System.currentTimeMillis()
            sendStatus("✅ 통화 + 최대화 완료!")
            if (monitoringCallEnd) scheduleCallEndCheck(2000L)
            return
        }

        // 통화 중이거나 이미 통화가 시작됐으면 '통화' 버튼은 절대 다시 누르지 않는다!
        if (inCall || callConfirmed) {
            scheduleCheck(600L)
            return
        }

        // 2. 아직 통화 버튼이 보이면 통화 전 상태 -> 클릭 후 1초마다 재시도!
        val callNode = findMatchingNode(
            nodes,
            include = listOf("call", "전화", "통화"),
            exclude = listOf("end", "hang", "mute", "mic", "dictat", "input", "record", "종료", "끊기", "음소거", "마이크", "입력", "녹음")
        )
        if (callNode != null) {
            callNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            callClickCount++
            sendStatus("📞 통화 버튼 클릭 ($callClickCount 회)...")
            scheduleCheck(1000L)
            return
        }

        // 통화 버튼을 누른 뒤 통화 버튼이 사라졌으면 통화 진입으로 간주
        if (callClickCount > 0) {
            callConfirmed = true
        }

        // 3. 통화 종료 버튼이 보이면 통화 중 -> 최대화 버튼 대기 ("send"와 겹치지 않게 정확한 단어만!)
        val inCallNode = findMatchingNode(
            nodes,
            include = listOf("end call", "end_call", "hang up", "hangup", "통화 종료", "전화 끊기", "끊기"),
            exclude = emptyList()
        )
        if (inCallNode != null) {
            callConfirmed = true
            scheduleCheck(500L)
            return
        }

        scheduleCheck(600L)
    }

    private fun checkCallEnded() {
        if (!monitoringCallEnd || !callConfirmed) return

        // 1. 안드로이드 오디오가 통화 중(MODE_IN_COMMUNICATION / MODE_IN_CALL)이면 절대 펫 화면으로 넘어가지 않음!
        if (isAudioInCall()) {
            sawAudioInCall = true
            chatReturnCount = 0
            nonAuraCount = 0
            keepMaximized()
            scheduleCallEndCheck(1000L)
            return
        }

        // 2. 통화 오디오가 실제로 켜졌었다가 MODE_NORMAL로 돌아온 경우 → 커버/메인 화면 상관없이 잠시 뒤 바로 펫 화면 복귀!
        if (sawAudioInCall) {
            chatReturnCount++
            if (chatReturnCount >= 2) {
                monitoringCallEnd = false
                callConfirmed = false
                sawAudioInCall = false
                returnToPetScreen()
                return
            }
            scheduleCallEndCheck(600L)
            return
        }

        val root = getMuseRootAndDisplay()?.first
        if (root == null) {
            val activePkg = rootInActiveWindow?.packageName?.toString()
            if (activePkg == "com.android.chrome" || activePkg == "com.sec.android.app.sbrowser") {
                monitoringCallEnd = false
                callConfirmed = false
                return
            }
            nonAuraCount++
            if (nonAuraCount >= 10) {
                monitoringCallEnd = false
                callConfirmed = false
                return
            }
            scheduleCallEndCheck(1000L)
            return
        }
        nonAuraCount = 0

        // 오디오 모드를 안 쓰는 경우 대비: 화면에 실제로 보이는(isVisibleToUser) 노드만 검사
        val clickableNodes = collectClickableNodes(root)
        val allNodes = collectAllNodes(root)
        val inCallNode = findMatchingNode(
            allNodes,
            include = listOf("end call", "end_call", "hang up", "hangup", "통화 종료", "전화 끊기", "끊기"),
            exclude = emptyList()
        )
        val maxNode = findMatchingNode(
            clickableNodes,
            include = listOf("expand", "maximize", "fullscreen", "enlarge", "최대화", "전체화면", "확대", "크게"),
            exclude = listOf("minimize", "collapse", "shrink", "축소", "최소화")
        )
        if (inCallNode != null || maxNode != null) {
            chatReturnCount = 0
            scheduleCallEndCheck(1200L)
            return
        }

        val callNode = findMatchingNode(
            allNodes,
            include = listOf("call", "전화", "통화"),
            exclude = listOf("end", "hang", "mute", "mic", "dictat", "input", "record", "종료", "끊기", "음소거", "마이크", "입력", "녹음")
        )
        val hasChatInput = hasEditText(root)
        if (callNode != null || hasChatInput) {
            chatReturnCount++
            if (chatReturnCount >= 2) {
                monitoringCallEnd = false
                callConfirmed = false
                returnToPetScreen()
                return
            }
            scheduleCallEndCheck(700L)
            return
        }

        chatReturnCount = 0
        scheduleCallEndCheck(1200L)
    }

    private fun keepMaximized() {
        // 통화 중에 채팅창(최소화된 통화)으로 되돌아가는 현상 방지 — 3초 쿨다운으로 다시 최대화!
        val now = System.currentTimeMillis()
        if (now - lastMaximizeClickAt < 3000L) return
        val root = getMuseRootAndDisplay()?.first ?: return
        if (!findEndCallIn(root)) return
        val maxNode = findMatchingNode(
            collectClickableNodes(root),
            include = listOf("expand", "maximize", "fullscreen", "enlarge", "최대화", "전체화면", "확대", "크게"),
            exclude = listOf("minimize", "collapse", "shrink", "축소", "최소화")
        ) ?: return
        maxNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        lastMaximizeClickAt = now
        sendStatus("🔎 통화 화면 다시 최대화!")
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        if (node.isVisibleToUser) list.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            list.addAll(collectAllNodes(child))
        }
        return list
    }

    private fun hasEditText(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser) return false
        if (node.isEditable) return true
        val cls = node.className?.toString() ?: ""
        if (cls.contains("EditText", ignoreCase = true)) return true
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (hasEditText(child)) return true
        }
        return false
    }

    private fun returnToPetScreen() {
        try {
            val targetDisplayId = resolveTargetDisplayId()
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://jinphoto20211-max.github.io/claude-pet/?v=58"))
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            if (targetDisplayId != Display.DEFAULT_DISPLAY) {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(targetDisplayId).toBundle()
                startActivity(intent, opts)
            } else {
                startActivity(intent)
            }
            sendStatus("🐾 통화 종료 → 펫 화면 복귀 (display $targetDisplayId)!")
        } catch (e: Exception) {
            sendStatus("펫 화면 복귀 실패: ${e.message}")
        }
    }

    private fun collectClickableNodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        if (node.isVisibleToUser && node.isClickable) list.add(node)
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
        handler.removeCallbacks(callEndRunnable)
        instance = null
        super.onDestroy()
    }
}
