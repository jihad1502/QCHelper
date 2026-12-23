package com.qchelper.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.lang.ref.WeakReference

class QcHelperAccessibilityService : AccessibilityService(), OverlayCallbacks {

    private enum class JumpMode {
        FAST,
        MEDIUM,
        FINE
    }

    companion object {
        // Scan (tetap memakai batas aman untuk 300-400+ item)
        private const val SCAN_MAX_STEPS = 450
        private const val SCAN_UNCHANGED_LIMIT = 5
        private const val SCAN_SETTLE_DELAY_MS = 750L
        private const val SCAN_SWIPE_DURATION_MS = 460L

        // Pencarian item (Jump) adaptif untuk 300-400+ item di Flutter ScrollView
        private const val JUMP_MAX_STEPS = 500
        private const val JUMP_MAX_TOTAL_ATTEMPTS = 900
        private const val JUMP_DEAD_END_LIMIT = 5
        private const val JUMP_FAST_DISTANCE_THRESHOLD = 22
        private const val JUMP_MEDIUM_AFTER_OVERSHOOT_DIST = 26
        private const val JUMP_MAX_OVERSHOOT_FLIPS = 4

        private const val JUMP_FAST_SWIPE_MS = 280L
        private const val JUMP_FAST_SETTLE_MS = 600L
        private const val JUMP_MEDIUM_SWIPE_MS = 420L
        private const val JUMP_MEDIUM_DWELL_MS = 120L
        private const val JUMP_MEDIUM_SETTLE_MS = 560L
        private const val JUMP_FINE_SWIPE_MS = 420L
        private const val JUMP_FINE_DWELL_MS = 140L
        private const val JUMP_FINE_SETTLE_MS = 580L

        private const val NULL_ROOT_MAX_RETRIES = 3
        private const val PANEL_COLLAPSE_DELAY_MS = 220L
    }

    private lateinit var overlay: OverlayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val collectedItems = LinkedHashMap<String, QcItem>()
    private val ticketToOrderIndex = HashMap<String, Int>()
    private var nextScanOrder = 0
    private var activeJobId = 0
    private var lastTargetPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = OverlayManager(this, this)
        AppState.serviceRef = WeakReference(this)
        AppState.onServiceStatusChanged?.invoke(true)
        overlay.showBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != packageName && !isIgnoredPackage(pkg)) {
            lastTargetPackage = pkg
        }
    }

    override fun onInterrupt() {
        cancelRunningJob()
    }

    override fun onDestroy() {
        cancelRunningJob()
        if (::overlay.isInitialized) {
            overlay.hideAll()
        }
        AppState.serviceRef = null
        AppState.onServiceStatusChanged?.invoke(false)
        super.onDestroy()
    }

    fun toggleBubble() {
        if (::overlay.isInitialized) {
            overlay.toggleBubble()
        }
    }

    private fun isIgnoredPackage(pkg: String): Boolean {
        return pkg.startsWith("com.android.systemui") ||
            pkg.startsWith("com.google.android.inputmethod") ||
            pkg.contains("launcher", ignoreCase = true) ||
            pkg == "com.miui.home"
    }

    private fun getTargetRoot(): AccessibilityNodeInfo? {
        val winList = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!winList.isNullOrEmpty()) {
            val appWindows = winList.filter { win ->
                win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    win.root?.packageName?.toString()?.let { pkg ->
                        pkg != packageName && !isIgnoredPackage(pkg)
                    } == true
            }
            val preferred = appWindows.firstOrNull { win ->
                win.isActive || win.isFocused
            } ?: appWindows.firstOrNull { win ->
                win.root?.packageName?.toString() == lastTargetPackage
            } ?: appWindows.firstOrNull()

            val prefRoot = preferred?.root
            if (prefRoot != null) {
                try {
                    prefRoot.refresh()
                } catch (_: Exception) {
                }
                lastTargetPackage = prefRoot.packageName?.toString()
                return prefRoot
            }
        }

        val active = rootInActiveWindow
        if (active != null) {
            val pkg = active.packageName?.toString()
            if (pkg != null && pkg != packageName && !isIgnoredPackage(pkg)) {
                try {
                    active.refresh()
                } catch (_: Exception) {
                }
                lastTargetPackage = pkg
                return active
            }
        }
        return null
    }

    /**
     * Fingerprint yang kompatibel dengan aplikasi Flutter (membaca contentDescription & text)
     * plus posisi vertikal kartu agar perubahan layar selalu terdeteksi.
     */
    private fun buildScreenFingerprint(root: AccessibilityNodeInfo): String {
        val scope = ScreenParser.findScrollableNode(root) ?: root
        val parts = ArrayList<String>(24)
        val tmpRect = Rect()

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 12 || parts.size >= 40) return
            val desc = node.contentDescription?.toString()?.trim()
            val text = node.text?.toString()?.trim()
            val label = when {
                !desc.isNullOrEmpty() -> desc
                !text.isNullOrEmpty() -> text
                else -> null
            }
            if (label != null) {
                if (label.contains("ID :")) {
                    node.getBoundsInScreen(tmpRect)
                    parts.add("${label.take(100)}@${tmpRect.top / 80}")
                } else if (depth <= 2) {
                    parts.add(label.take(80))
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }

        walk(scope, 0)
        return parts.joinToString("|")
    }

    override fun onScanPageClicked() {
        val root = getTargetRoot()
        if (root == null) {
            overlay.setPanelMessage("Tidak ada aplikasi kerja di layar. Buka aplikasi kerja dulu.")
            return
        }
        val added = captureCurrentScreen(root)
        refreshOverlayList()
        overlay.setPanelMessage("+$added kartu baru/diperbarui dari layar ini (total ${collectedItems.size}).")
    }

    override fun onDumpTestClicked() {
        val root = getTargetRoot()
        if (root == null) {
            overlay.setPanelMessage("Gagal dump: pastikan halaman aplikasi kerja sedang terbuka.")
            return
        }
        val dumpText = ScreenParser.dumpAccessibilityTree(root)
        AppState.saveLastDump(this, dumpText)

        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("QC Dump", dumpText))

        val previewCards = ScreenParser.extractVisibleCards(root)
        overlay.setPanelMessage(
            "Dump disalin! Terbaca ${previewCards.size} kartu. Buka QC Rack Helper untuk lihat/bagikan teks."
        )
        toast("Hasil Tes Dump disalin ke clipboard (${previewCards.size} kartu)")
    }

    override fun onClearListClicked() {
        cancelRunningJob()
        collectedItems.clear()
        ticketToOrderIndex.clear()
        nextScanOrder = 0
        refreshOverlayList()
        overlay.setPanelMessage("Daftar dikosongkan. Siap scan ulang.")
    }

    override fun onItemToggleDone(item: QcItem) {
        val existing = collectedItems[item.key] ?: return
        collectedItems[item.key] = existing.copy(isDone = !existing.isDone)
        refreshOverlayList()
    }

    override fun onCancelRunningJob() {
        cancelRunningJob()
        refreshOverlayList()
        overlay.setJobRunning(false)
        overlay.setPanelMessage("Proses dihentikan. Terkumpul ${collectedItems.size} item.")
        overlay.expandPanel()
    }

    private fun cancelRunningJob() {
        activeJobId++
    }

    override fun onScanAllClicked() {
        val root = getTargetRoot()
        if (root == null) {
            overlay.setPanelMessage("Buka daftar Quality Control di aplikasi kerja dulu.")
            return
        }
        val jobId = ++activeJobId
        overlay.collapsePanel()
        overlay.setJobRunning(true, "Stop")
        overlay.setPanelMessage("Memindai otomatis ke bawah...")

        captureCurrentScreen(root)
        refreshOverlayList()

        val initialFp = buildScreenFingerprint(root)
        mainHandler.postDelayed({
            if (jobId != activeJobId) return@postDelayed
            runScanStep(
                jobId = jobId,
                step = 0,
                maxSteps = SCAN_MAX_STEPS,
                unchangedCount = 0,
                nullRootRetries = 0,
                lastFingerprint = initialFp,
                preferSwipe = false
            )
        }, 180L)
    }

    private fun runScanStep(
        jobId: Int,
        step: Int,
        maxSteps: Int,
        unchangedCount: Int,
        nullRootRetries: Int,
        lastFingerprint: String,
        preferSwipe: Boolean
    ) {
        if (jobId != activeJobId) return
        if (step >= maxSteps) {
            finishScan("Batas scan tercapai ($maxSteps langkah). Terkumpul ${collectedItems.size} item.")
            return
        }

        val root = getTargetRoot()
        if (root == null) {
            if (nullRootRetries < NULL_ROOT_MAX_RETRIES) {
                mainHandler.postDelayed({
                    runScanStep(jobId, step, maxSteps, unchangedCount, nullRootRetries + 1, lastFingerprint, preferSwipe)
                }, 600L)
                return
            }
            finishScan("Aplikasi kerja tidak terdeteksi. Terkumpul ${collectedItems.size} item.")
            return
        }

        val statusText = if (unchangedCount == 0) {
            "Scan ${collectedItems.size}"
        } else {
            "Cek $unchangedCount/$SCAN_UNCHANGED_LIMIT (${collectedItems.size})"
        }
        overlay.setBubbleStatusText(statusText)

        val delayAfter = if (unchangedCount == 0) {
            SCAN_SETTLE_DELAY_MS
        } else {
            900L + (unchangedCount * 300L)
        }

        performScrollOrSwipeScan(
            root = root,
            preferSwipe = preferSwipe
        ) { usedSwipe ->
            mainHandler.postDelayed({
                if (jobId != activeJobId) return@postDelayed
                val afterRoot = getTargetRoot()
                if (afterRoot == null) {
                    if (nullRootRetries < NULL_ROOT_MAX_RETRIES) {
                        runScanStep(jobId, step, maxSteps, unchangedCount, nullRootRetries + 1, lastFingerprint, usedSwipe)
                    } else {
                        finishScan("Scan selesai (${collectedItems.size} item).")
                    }
                    return@postDelayed
                }

                val newlyAdded = captureCurrentScreen(afterRoot)
                val newFp = buildScreenFingerprint(afterRoot)

                if (newFp != lastFingerprint || newlyAdded > 0) {
                    runScanStep(
                        jobId = jobId,
                        step = step + 1,
                        maxSteps = maxSteps,
                        unchangedCount = 0,
                        nullRootRetries = 0,
                        lastFingerprint = newFp,
                        preferSwipe = usedSwipe
                    )
                } else {
                    val nextUnchanged = unchangedCount + 1
                    if (nextUnchanged >= SCAN_UNCHANGED_LIMIT) {
                        val emptyCount = collectedItems.values.count { it.isEmptyRack }
                        finishScan("Scan selesai! Total ${collectedItems.size} item ($emptyCount kosong).")
                    } else {
                        runScanStep(
                            jobId = jobId,
                            step = step + 1,
                            maxSteps = maxSteps,
                            unchangedCount = nextUnchanged,
                            nullRootRetries = 0,
                            lastFingerprint = lastFingerprint,
                            preferSwipe = true
                        )
                    }
                }
            }, delayAfter)
        }
    }

    private fun finishScan(message: String) {
        refreshOverlayList()
        overlay.setJobRunning(false)
        overlay.setPanelMessage(message)
        overlay.expandPanel()
        toast(message)
    }

    override fun onItemClicked(item: QcItem) {
        val root = getTargetRoot()
        if (root == null) {
            overlay.setPanelMessage("Buka aplikasi kerja terlebih dahulu untuk auto-scroll.")
            return
        }

        val nowHit = findMatchingBoundsOnScreen(root, item)
        if (nowHit != null) {
            finishJumpFound(item, nowHit)
            return
        }

        val visibleRange = getVisibleOrderRange(root)
        val initialForward = when {
            visibleRange == null -> true
            item.scanOrderIndex < visibleRange.first -> false
            item.scanOrderIndex > visibleRange.second -> true
            else -> true
        }

        val jobId = ++activeJobId
        overlay.collapsePanel()
        overlay.setJobRunning(true, "Batal")
        toast("Mencari: ${item.productName}...")

        val initialFp = buildScreenFingerprint(root)
        mainHandler.postDelayed({
            if (jobId != activeJobId) return@postDelayed
            runJumpStep(
                jobId = jobId,
                target = item,
                forward = initialForward,
                guidedMode = true,
                overshootCount = 0,
                inRangeMissCount = 0,
                reversedOnce = false,
                step = 0,
                totalAttempts = 0,
                unchangedCount = 0,
                nullRootRetries = 0,
                lastFingerprint = initialFp,
                preferSwipe = false,
                forceFine = false
            )
        }, PANEL_COLLAPSE_DELAY_MS)
    }

    private fun finishJumpFound(target: QcItem, bounds: Rect) {
        overlay.setJobRunning(false)
        overlay.collapsePanel()
        overlay.showHighlight(bounds)
        toast("Ditemukan: ${target.rackAfterFfl ?: "KOSONG"} - ${target.productName}")
    }

    private fun finishJumpFailed(message: String, toastMsg: String) {
        overlay.setJobRunning(false)
        overlay.setPanelMessage(message)
        overlay.expandPanel()
        toast(toastMsg)
    }

    private fun runJumpStep(
        jobId: Int,
        target: QcItem,
        forward: Boolean,
        guidedMode: Boolean,
        overshootCount: Int,
        inRangeMissCount: Int,
        reversedOnce: Boolean,
        step: Int,
        totalAttempts: Int,
        unchangedCount: Int,
        nullRootRetries: Int,
        lastFingerprint: String,
        preferSwipe: Boolean,
        forceFine: Boolean
    ) {
        if (jobId != activeJobId) return
        if (step >= JUMP_MAX_STEPS || totalAttempts >= JUMP_MAX_TOTAL_ATTEMPTS) {
            finishJumpFailed(
                "Item tidak ditemukan setelah $step scroll (${target.productName}).",
                "Item tidak ditemukan (mungkin sudah selesai)"
            )
            return
        }

        val root = getTargetRoot()
        if (root == null) {
            if (nullRootRetries < NULL_ROOT_MAX_RETRIES) {
                mainHandler.postDelayed({
                    runJumpStep(
                        jobId, target, forward, guidedMode, overshootCount, inRangeMissCount,
                        reversedOnce, step, totalAttempts + 1, unchangedCount, nullRootRetries + 1,
                        lastFingerprint, preferSwipe, forceFine
                    )
                }, 600L)
                return
            }
            finishJumpFailed("Aplikasi kerja tidak terdeteksi saat mencari ${target.productName}.", "Pencarian terhenti")
            return
        }

        val immediateHit = findMatchingBoundsOnScreen(root, target)
        if (immediateHit != null) {
            finishJumpFound(target, immediateHit)
            return
        }

        val visibleRange = getVisibleOrderRange(root)
        var nextForward = forward
        var nextGuided = guidedMode
        var nextOvershoots = overshootCount
        var nextInRangeMiss = inRangeMissCount
        var nextUnchanged = unchangedCount
        var didReverseForOvershoot = false
        var mode = JumpMode.MEDIUM
        var currentPosText = "?"

        if (nextGuided && visibleRange != null) {
            val (minIdx, maxIdx) = visibleRange
            val midIdx = (minIdx + maxIdx) / 2
            currentPosText = "$midIdx"

            val desiredForward: Boolean
            val dist: Int
            when {
                target.scanOrderIndex < minIdx -> {
                    desiredForward = false
                    dist = minIdx - target.scanOrderIndex
                }
                target.scanOrderIndex > maxIdx -> {
                    desiredForward = true
                    dist = target.scanOrderIndex - maxIdx
                }
                else -> {
                    desiredForward = forward
                    dist = 0
                }
            }

            if (dist == 0) {
                nextInRangeMiss += 1
                mode = JumpMode.FINE
                if (nextInRangeMiss == 2) {
                    nextForward = !forward
                    nextUnchanged = 0
                    didReverseForOvershoot = true
                } else if (nextInRangeMiss >= 5) {
                    nextGuided = false
                    mode = JumpMode.MEDIUM
                }
            } else if (desiredForward != forward) {
                nextOvershoots += 1
                if (nextOvershoots >= JUMP_MAX_OVERSHOOT_FLIPS) {
                    nextGuided = false
                    mode = JumpMode.MEDIUM
                } else {
                    nextForward = desiredForward
                    nextUnchanged = 0
                    didReverseForOvershoot = true
                    mode = if (dist > JUMP_MEDIUM_AFTER_OVERSHOOT_DIST && nextOvershoots < 2) {
                        JumpMode.MEDIUM
                    } else {
                        JumpMode.FINE
                    }
                }
            } else {
                mode = when {
                    forceFine -> JumpMode.FINE
                    dist > JUMP_FAST_DISTANCE_THRESHOLD && nextOvershoots == 0 && nextUnchanged == 0 -> JumpMode.FAST
                    dist > JUMP_MEDIUM_AFTER_OVERSHOOT_DIST && nextOvershoots == 1 -> JumpMode.MEDIUM
                    dist <= JUMP_FAST_DISTANCE_THRESHOLD || nextOvershoots >= 2 -> JumpMode.FINE
                    else -> JumpMode.MEDIUM
                }
            }
        } else {
            mode = JumpMode.MEDIUM
        }

        val arrow = if (nextForward) "↓" else "↑"
        val label = when {
            didReverseForOvershoot -> "Balik $arrow #${target.scanOrderIndex} (~$currentPosText)"
            mode == JumpMode.FAST -> "Cepat $arrow #${target.scanOrderIndex} (~$currentPosText)"
            mode == JumpMode.FINE -> "Presisi $arrow #${target.scanOrderIndex} (~$currentPosText)"
            else -> "Cari $arrow #${step + 1}"
        }
        val bubbleText = if (nextUnchanged == 0) label else "Cek $nextUnchanged/$JUMP_DEAD_END_LIMIT $arrow"
        overlay.setBubbleStatusText(bubbleText)

        val baseDelay = when (mode) {
            JumpMode.FAST -> JUMP_FAST_SETTLE_MS
            JumpMode.MEDIUM -> JUMP_MEDIUM_SETTLE_MS
            JumpMode.FINE -> JUMP_FINE_SETTLE_MS
        }
        val delayAfter = if (nextUnchanged == 0) {
            baseDelay
        } else {
            baseDelay + 250L + (nextUnchanged * 320L)
        }

        val useSwipeFirst = when (mode) {
            JumpMode.FAST -> nextUnchanged == 0
            JumpMode.FINE -> nextUnchanged == 0
            JumpMode.MEDIUM -> preferSwipe || nextUnchanged > 0
        }

        performJumpScroll(
            root = root,
            forward = nextForward,
            mode = mode,
            preferSwipe = useSwipeFirst
        ) { usedSwipe ->
            mainHandler.postDelayed({
                if (jobId != activeJobId) return@postDelayed
                val afterRoot = getTargetRoot()
                if (afterRoot == null) {
                    runJumpStep(
                        jobId, target, nextForward, nextGuided, nextOvershoots, nextInRangeMiss,
                        reversedOnce, step, totalAttempts + 1, nextUnchanged, nullRootRetries + 1,
                        lastFingerprint, usedSwipe, forceFine
                    )
                    return@postDelayed
                }

                val found = findMatchingBoundsOnScreen(afterRoot, target)
                if (found != null) {
                    if (mode == JumpMode.FAST) {
                        mainHandler.postDelayed({
                            if (jobId != activeJobId) return@postDelayed
                            val settledRoot = getTargetRoot()
                            val settledHit = settledRoot?.let { findMatchingBoundsOnScreen(it, target) }
                            if (settledHit != null) {
                                finishJumpFound(target, settledHit)
                            } else {
                                runJumpStep(
                                    jobId = jobId,
                                    target = target,
                                    forward = nextForward,
                                    guidedMode = nextGuided,
                                    overshootCount = nextOvershoots,
                                    inRangeMissCount = nextInRangeMiss,
                                    reversedOnce = reversedOnce,
                                    step = step + 1,
                                    totalAttempts = totalAttempts + 1,
                                    unchangedCount = 0,
                                    nullRootRetries = 0,
                                    lastFingerprint = settledRoot?.let { buildScreenFingerprint(it) } ?: lastFingerprint,
                                    preferSwipe = true,
                                    forceFine = true
                                )
                            }
                        }, 450L)
                    } else {
                        finishJumpFound(target, found)
                    }
                    return@postDelayed
                }

                val newFp = buildScreenFingerprint(afterRoot)
                if (newFp != lastFingerprint) {
                    runJumpStep(
                        jobId = jobId,
                        target = target,
                        forward = nextForward,
                        guidedMode = nextGuided,
                        overshootCount = nextOvershoots,
                        inRangeMissCount = nextInRangeMiss,
                        reversedOnce = reversedOnce,
                        step = step + 1,
                        totalAttempts = totalAttempts + 1,
                        unchangedCount = 0,
                        nullRootRetries = 0,
                        lastFingerprint = newFp,
                        preferSwipe = usedSwipe,
                        forceFine = false
                    )
                } else {
                    val bumpedUnchanged = nextUnchanged + 1
                    if (bumpedUnchanged >= JUMP_DEAD_END_LIMIT) {
                        handleDeadEnd(
                            jobId = jobId,
                            target = target,
                            currentForward = nextForward,
                            overshootCount = nextOvershoots,
                            inRangeMissCount = nextInRangeMiss,
                            reversedOnce = reversedOnce,
                            step = step,
                            totalAttempts = totalAttempts + 1,
                            fingerprint = newFp,
                            preferSwipe = true
                        )
                    } else {
                        runJumpStep(
                            jobId = jobId,
                            target = target,
                            forward = nextForward,
                            guidedMode = nextGuided,
                            overshootCount = nextOvershoots,
                            inRangeMissCount = nextInRangeMiss,
                            reversedOnce = reversedOnce,
                            step = step,
                            totalAttempts = totalAttempts + 1,
                            unchangedCount = bumpedUnchanged,
                            nullRootRetries = 0,
                            lastFingerprint = lastFingerprint,
                            preferSwipe = !usedSwipe,
                            forceFine = forceFine
                        )
                    }
                }
            }, delayAfter)
        }
    }

    private fun handleDeadEnd(
        jobId: Int,
        target: QcItem,
        currentForward: Boolean,
        overshootCount: Int,
        inRangeMissCount: Int,
        reversedOnce: Boolean,
        step: Int,
        totalAttempts: Int,
        fingerprint: String,
        preferSwipe: Boolean
    ) {
        if (!reversedOnce) {
            runJumpStep(
                jobId = jobId,
                target = target,
                forward = !currentForward,
                guidedMode = false,
                overshootCount = overshootCount,
                inRangeMissCount = inRangeMissCount,
                reversedOnce = true,
                step = step + 1,
                totalAttempts = totalAttempts,
                unchangedCount = 0,
                nullRootRetries = 0,
                lastFingerprint = fingerprint,
                preferSwipe = preferSwipe,
                forceFine = false
            )
        } else {
            finishJumpFailed(
                "Tidak ditemukan: ${target.productName} (mungkin sudah selesai/keluar antrean).",
                "Item tidak ditemukan di daftar"
            )
        }
    }

    private fun splitTicketIds(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', ';', ' ', '\n')
            .map { it.trim() }
            .filter { it.length >= 5 && it.all { ch -> ch.isDigit() } }
    }

    private fun getVisibleOrderRange(root: AccessibilityNodeInfo): Pair<Int, Int>? {
        val indices = ScreenParser.extractVisibleCards(root).mapNotNull { card ->
            collectedItems[card.item.key]?.scanOrderIndex
                ?: splitTicketIds(card.item.ticketId).firstNotNullOfOrNull { ticketToOrderIndex[it] }
        }
        val minIdx = indices.minOrNull() ?: return null
        val maxIdx = indices.maxOrNull() ?: return null
        return minIdx to maxIdx
    }

    private fun findMatchingBoundsOnScreen(root: AccessibilityNodeInfo, target: QcItem): Rect? {
        val visible = ScreenParser.extractVisibleCards(root)
        val targetTickets = splitTicketIds(target.ticketId)

        val byKey = visible.firstOrNull { it.item.key == target.key }
        if (byKey != null) return byKey.bounds

        if (targetTickets.isNotEmpty()) {
            val byTicket = visible.firstOrNull { card ->
                val cardTickets = splitTicketIds(card.item.ticketId)
                cardTickets.any { it in targetTickets }
            }
            if (byTicket != null) return byTicket.bounds

            val byRawNode = findCardBoundsByTicketIds(root, targetTickets)
            if (byRawNode != null) return byRawNode
        }

        val targetName = target.productName.trim()
        if (targetName.isNotEmpty()) {
            val byName = visible.firstOrNull { card ->
                val cardTickets = splitTicketIds(card.item.ticketId)
                val ticketCompatible = targetTickets.isEmpty() ||
                    cardTickets.isEmpty() ||
                    cardTickets.any { it in targetTickets }
                ticketCompatible && card.item.productName.trim().equals(targetName, ignoreCase = true)
            }
            if (byName != null) return byName.bounds
        }

        return null
    }

    /**
     * Pencarian langsung di pohon node Flutter berdasarkan contentDescription maupun text,
     * karena findAccessibilityNodeInfosByText tidak selalu konsisten membaca desc multiline.
     */
    private fun findCardBoundsByTicketIds(root: AccessibilityNodeInfo, ticketIds: List<String>): Rect? {
        val scope = ScreenParser.findScrollableNode(root) ?: root
        val idRegexes = ticketIds.map { Regex("\\b${Regex.escape(it)}\\b") }

        val dm = resources.displayMetrics
        val minCardWidth = (dm.widthPixels * 0.6f).toInt()
        val minVisibleBottom = (dm.heightPixels * 0.10f).toInt()
        val maxVisibleTop = (dm.heightPixels * 0.97f).toInt()

        var foundRect: Rect? = null

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (foundRect != null || depth > 14) return
            val desc = node.contentDescription?.toString().orEmpty()
            val text = node.text?.toString().orEmpty()
            val combined = if (desc.isNotEmpty() && text.isNotEmpty()) "$desc\n$text" else desc.ifEmpty { text }

            if (combined.isNotEmpty() && idRegexes.any { it.containsMatchIn(combined) }) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() >= minCardWidth && r.height() >= 80 &&
                    r.bottom > minVisibleBottom && r.top < maxVisibleTop
                ) {
                    foundRect = r
                    return
                }
                var parent = node.parent
                var pDepth = 0
                while (parent != null && pDepth < 4) {
                    val pr = Rect()
                    parent.getBoundsInScreen(pr)
                    if (pr.width() >= minCardWidth && pr.height() >= 80 &&
                        pr.height() <= (dm.heightPixels * 0.40f).toInt() &&
                        pr.bottom > minVisibleBottom && pr.top < maxVisibleTop
                    ) {
                        foundRect = pr
                        return
                    }
                    parent = parent.parent
                    pDepth++
                }
                if (!r.isEmpty && r.bottom > minVisibleBottom && r.top < maxVisibleTop) {
                    foundRect = r
                    return
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
                if (foundRect != null) return
            }
        }

        walk(scope, 0)
        return foundRect
    }

    private fun captureCurrentScreen(root: AccessibilityNodeInfo): Int {
        val cards = ScreenParser.extractVisibleCards(root)
        var changed = 0
        for (card in cards) {
            val incoming = card.item
            val existing = collectedItems[incoming.key]
            if (existing == null) {
                val assignedOrder = nextScanOrder++
                collectedItems[incoming.key] = incoming.copy(scanOrderIndex = assignedOrder)
                for (tid in splitTicketIds(incoming.ticketId)) {
                    ticketToOrderIndex[tid] = assignedOrder
                }
                changed++
            } else {
                for (tid in splitTicketIds(incoming.ticketId)) {
                    if (!ticketToOrderIndex.containsKey(tid)) {
                        ticketToOrderIndex[tid] = existing.scanOrderIndex
                    }
                }
                val betterRack = if (existing.rackAfterFfl.isNullOrBlank() && !incoming.rackAfterFfl.isNullOrBlank()) {
                    incoming.rackAfterFfl
                } else {
                    existing.rackAfterFfl
                }
                val betterName = if (existing.isPartial && !incoming.isPartial) incoming.productName else existing.productName
                val betterZone = existing.warehouseZone ?: incoming.warehouseZone
                val betterTags = existing.tags ?: incoming.tags
                val betterSku = existing.skuLine ?: incoming.skuLine
                val betterPartial = existing.isPartial && incoming.isPartial

                val updated = existing.copy(
                    rackAfterFfl = betterRack,
                    productName = betterName,
                    warehouseZone = betterZone,
                    tags = betterTags,
                    skuLine = betterSku,
                    isPartial = betterPartial
                )
                if (updated != existing) {
                    collectedItems[incoming.key] = updated
                    changed++
                }
            }
        }
        return changed
    }

    private fun refreshOverlayList() {
        val sorted = RackSorter.sort(collectedItems.values)
        overlay.updateItems(sorted)
    }

    private fun performScrollOrSwipeScan(
        root: AccessibilityNodeInfo,
        preferSwipe: Boolean,
        onDone: (usedSwipe: Boolean) -> Unit
    ) {
        if (!preferSwipe && performActionScroll(root, forward = true)) {
            onDone(false)
            return
        }
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        performDwellSwipe(
            cx = cx,
            startY = dm.heightPixels * 0.80f,
            endY = dm.heightPixels * 0.22f,
            dragDurationMs = SCAN_SWIPE_DURATION_MS,
            dwellMs = 0L
        ) {
            onDone(true)
        }
    }

    private fun performJumpScroll(
        root: AccessibilityNodeInfo,
        forward: Boolean,
        mode: JumpMode,
        preferSwipe: Boolean,
        onDone: (usedSwipe: Boolean) -> Unit
    ) {
        if (!preferSwipe && performActionScroll(root, forward)) {
            onDone(false)
            return
        }

        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val (startY, endY, durationMs, dwellMs) = when (mode) {
            JumpMode.FAST -> {
                if (forward) {
                    SwipeParams(dm.heightPixels * 0.84f, dm.heightPixels * 0.18f, JUMP_FAST_SWIPE_MS, 0L)
                } else {
                    SwipeParams(dm.heightPixels * 0.24f, dm.heightPixels * 0.86f, JUMP_FAST_SWIPE_MS, 0L)
                }
            }
            JumpMode.MEDIUM -> {
                if (forward) {
                    SwipeParams(dm.heightPixels * 0.76f, dm.heightPixels * 0.28f, JUMP_MEDIUM_SWIPE_MS, JUMP_MEDIUM_DWELL_MS)
                } else {
                    SwipeParams(dm.heightPixels * 0.32f, dm.heightPixels * 0.78f, JUMP_MEDIUM_SWIPE_MS, JUMP_MEDIUM_DWELL_MS)
                }
            }
            JumpMode.FINE -> {
                if (forward) {
                    SwipeParams(dm.heightPixels * 0.68f, dm.heightPixels * 0.36f, JUMP_FINE_SWIPE_MS, JUMP_FINE_DWELL_MS)
                } else {
                    SwipeParams(dm.heightPixels * 0.38f, dm.heightPixels * 0.70f, JUMP_FINE_SWIPE_MS, JUMP_FINE_DWELL_MS)
                }
            }
        }

        performDwellSwipe(cx, startY, endY, durationMs, dwellMs) {
            onDone(true)
        }
    }

    private data class SwipeParams(
        val startY: Float,
        val endY: Float,
        val durationMs: Long,
        val dwellMs: Long
    )

    private fun performActionScroll(root: AccessibilityNodeInfo, forward: Boolean): Boolean {
        val scrollable = ScreenParser.findScrollableNode(root) ?: return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return scrollable.performAction(action)
    }

    private fun performDwellSwipe(
        cx: Float,
        startY: Float,
        endY: Float,
        dragDurationMs: Long,
        dwellMs: Long,
        onDone: () -> Unit
    ) {
        val dragPath = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && dwellMs > 0L) {
            val moveStroke = GestureDescription.StrokeDescription(dragPath, 0L, dragDurationMs, true)
            val moveGesture = GestureDescription.Builder().addStroke(moveStroke).build()

            val dispatched = dispatchGesture(
                moveGesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        try {
                            val holdPath = Path().apply {
                                moveTo(cx, endY)
                                lineTo(cx, endY + 0.5f)
                            }
                            val holdStroke = moveStroke.continueStroke(holdPath, 0L, dwellMs, false)
                            val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
                            val holdDispatched = dispatchGesture(
                                holdGesture,
                                object : GestureResultCallback() {
                                    override fun onCompleted(gestureDescription: GestureDescription?) {
                                        onDone()
                                    }

                                    override fun onCancelled(gestureDescription: GestureDescription?) {
                                        onDone()
                                    }
                                },
                                mainHandler
                            )
                            if (!holdDispatched) onDone()
                        } catch (_: Exception) {
                            onDone()
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onDone()
                    }
                },
                mainHandler
            )
            if (!dispatched) onDone()
        } else {
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(dragPath, 0L, dragDurationMs))
                .build()
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onDone()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onDone()
                    }
                },
                mainHandler
            )
            if (!dispatched) onDone()
        }
    }

    private fun toast(msg: String) {
        mainHandler.post {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
