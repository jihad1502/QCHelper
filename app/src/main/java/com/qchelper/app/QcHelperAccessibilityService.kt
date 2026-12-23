package com.qchelper.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.lang.ref.WeakReference

class QcHelperAccessibilityService : AccessibilityService(), OverlayCallbacks {

    companion object {
        private const val SCAN_MAX_STEPS = 400
        private const val SCAN_UNCHANGED_LIMIT = 5
        private const val SCAN_SETTLE_DELAY_MS = 750L

        private const val JUMP_MAX_STEPS = 450
        private const val JUMP_DEAD_END_LIMIT = 4
        private const val JUMP_SETTLE_DELAY_MS = 650L

        private const val SWIPE_DURATION_MS = 460L
    }

    private lateinit var overlay: OverlayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val collectedItems = LinkedHashMap<String, QcItem>()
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

        runScanStep(
            jobId = jobId,
            step = 0,
            maxSteps = SCAN_MAX_STEPS,
            unchangedCount = 0,
            lastFingerprint = ScreenParser.screenFingerprint(root),
            preferSwipe = false
        )
    }

    private fun runScanStep(
        jobId: Int,
        step: Int,
        maxSteps: Int,
        unchangedCount: Int,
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

        performScrollOrSwipe(
            root = root,
            forward = true,
            preferSwipe = preferSwipe
        ) { usedSwipe ->
            mainHandler.postDelayed({
                if (jobId != activeJobId) return@postDelayed
                val afterRoot = getTargetRoot()
                if (afterRoot == null) {
                    finishScan("Scan selesai (${collectedItems.size} item).")
                    return@postDelayed
                }

                val newlyAdded = captureCurrentScreen(afterRoot)
                val newFp = ScreenParser.screenFingerprint(afterRoot)

                if (newFp != lastFingerprint || newlyAdded > 0) {
                    runScanStep(
                        jobId = jobId,
                        step = step + 1,
                        maxSteps = maxSteps,
                        unchangedCount = 0,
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
            overlay.collapsePanel()
            overlay.showHighlight(nowHit)
            toast("Ketemu: ${item.productName}")
            return
        }

        val visibleOrderIndices = ScreenParser.extractVisibleCards(root)
            .mapNotNull { collectedItems[it.item.key]?.scanOrderIndex }
        val initialForward = when {
            visibleOrderIndices.isEmpty() -> true
            item.scanOrderIndex < visibleOrderIndices.min() -> false
            item.scanOrderIndex > visibleOrderIndices.max() -> true
            else -> true
        }

        val jobId = ++activeJobId
        overlay.collapsePanel()
        overlay.setJobRunning(true, "Batal")
        toast("Mencari: ${item.productName}...")

        runJumpStep(
            jobId = jobId,
            target = item,
            forward = initialForward,
            reversedOnce = false,
            step = 0,
            maxSteps = JUMP_MAX_STEPS,
            unchangedCount = 0,
            lastFingerprint = ScreenParser.screenFingerprint(root),
            preferSwipe = false
        )
    }

    private fun runJumpStep(
        jobId: Int,
        target: QcItem,
        forward: Boolean,
        reversedOnce: Boolean,
        step: Int,
        maxSteps: Int,
        unchangedCount: Int,
        lastFingerprint: String,
        preferSwipe: Boolean
    ) {
        if (jobId != activeJobId) return
        if (step >= maxSteps) {
            overlay.setJobRunning(false)
            overlay.setPanelMessage("Item tidak ditemukan setelah $maxSteps scroll.")
            overlay.expandPanel()
            toast("Item tidak ditemukan (mungkin sudah selesai)")
            return
        }

        val root = getTargetRoot()
        if (root == null) {
            overlay.setJobRunning(false)
            overlay.expandPanel()
            return
        }

        val arrow = if (forward) "↓" else "↑"
        overlay.setBubbleStatusText("Cari $arrow #${step + 1}")

        val delayAfter = if (unchangedCount == 0) {
            JUMP_SETTLE_DELAY_MS
        } else {
            800L + (unchangedCount * 300L)
        }

        performScrollOrSwipe(
            root = root,
            forward = forward,
            preferSwipe = preferSwipe
        ) { usedSwipe ->
            mainHandler.postDelayed({
                if (jobId != activeJobId) return@postDelayed
                val afterRoot = getTargetRoot()
                if (afterRoot == null) {
                    overlay.setJobRunning(false)
                    overlay.expandPanel()
                    return@postDelayed
                }

                val found = findMatchingBoundsOnScreen(afterRoot, target)
                if (found != null) {
                    overlay.setJobRunning(false)
                    overlay.collapsePanel()
                    overlay.showHighlight(found)
                    toast("Ditemukan: ${target.rackAfterFfl ?: "KOSONG"} - ${target.productName}")
                    return@postDelayed
                }

                val newFp = ScreenParser.screenFingerprint(afterRoot)
                if (newFp != lastFingerprint) {
                    runJumpStep(
                        jobId = jobId,
                        target = target,
                        forward = forward,
                        reversedOnce = reversedOnce,
                        step = step + 1,
                        maxSteps = maxSteps,
                        unchangedCount = 0,
                        lastFingerprint = newFp,
                        preferSwipe = usedSwipe
                    )
                } else {
                    val nextUnchanged = unchangedCount + 1
                    if (nextUnchanged >= JUMP_DEAD_END_LIMIT) {
                        handleDeadEnd(
                            jobId = jobId,
                            target = target,
                            currentForward = forward,
                            reversedOnce = reversedOnce,
                            step = step,
                            maxSteps = maxSteps,
                            fingerprint = newFp,
                            preferSwipe = true
                        )
                    } else {
                        runJumpStep(
                            jobId = jobId,
                            target = target,
                            forward = forward,
                            reversedOnce = reversedOnce,
                            step = step + 1,
                            maxSteps = maxSteps,
                            unchangedCount = nextUnchanged,
                            lastFingerprint = lastFingerprint,
                            preferSwipe = true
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
        reversedOnce: Boolean,
        step: Int,
        maxSteps: Int,
        fingerprint: String,
        preferSwipe: Boolean
    ) {
        if (!reversedOnce) {
            runJumpStep(
                jobId = jobId,
                target = target,
                forward = !currentForward,
                reversedOnce = true,
                step = step + 1,
                maxSteps = maxSteps,
                unchangedCount = 0,
                lastFingerprint = fingerprint,
                preferSwipe = preferSwipe
            )
        } else {
            overlay.setJobRunning(false)
            overlay.setPanelMessage("Tidak ditemukan: ${target.productName} (mungkin sudah selesai/keluar antrean).")
            overlay.expandPanel()
            toast("Item tidak ditemukan di daftar")
        }
    }

    private fun findMatchingBoundsOnScreen(root: AccessibilityNodeInfo, target: QcItem): Rect? {
        val visible = ScreenParser.extractVisibleCards(root)
        val targetTicket = target.ticketId?.trim().orEmpty()

        val byKey = visible.firstOrNull { it.item.key == target.key }
        if (byKey != null) return byKey.bounds

        if (targetTicket.isNotEmpty()) {
            val byTicket = visible.firstOrNull {
                it.item.ticketId?.trim() == targetTicket
            }
            if (byTicket != null) return byTicket.bounds

            val byRawNode = findCardBoundsByTicketId(root, targetTicket)
            if (byRawNode != null) return byRawNode
        }

        val targetName = target.productName.trim()
        if (targetName.isNotEmpty()) {
            val byName = visible.firstOrNull { card ->
                val cardTicket = card.item.ticketId?.trim().orEmpty()
                val ticketCompatible = targetTicket.isEmpty() || cardTicket.isEmpty() || cardTicket == targetTicket
                ticketCompatible && card.item.productName.trim().equals(targetName, ignoreCase = true)
            }
            if (byName != null) return byName.bounds
        }

        return null
    }

    private fun findCardBoundsByTicketId(root: AccessibilityNodeInfo, ticketId: String): Rect? {
        val matches = try {
            root.findAccessibilityNodeInfosByText(ticketId)
        } catch (_: Exception) {
            null
        } ?: return null

        val dm = resources.displayMetrics
        val minCardWidth = (dm.widthPixels * 0.6f).toInt()
        val minCardHeight = (dm.heightPixels * 0.08f).toInt()
        val maxCardHeight = (dm.heightPixels * 0.40f).toInt()

        for (node in matches) {
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (!text.contains(ticketId) && !desc.contains(ticketId)) continue

            val fallbackRect = Rect()
            node.getBoundsInScreen(fallbackRect)

            var current: AccessibilityNodeInfo? = node.parent
            var depth = 0
            while (current != null && depth < 5) {
                val candidate = Rect()
                current.getBoundsInScreen(candidate)
                if (candidate.width() >= minCardWidth &&
                    candidate.height() in minCardHeight..maxCardHeight &&
                    candidate.bottom > 0 && candidate.top < dm.heightPixels
                ) {
                    return candidate
                }
                current = current.parent
                depth++
            }

            if (!fallbackRect.isEmpty && fallbackRect.bottom > 0 && fallbackRect.top < dm.heightPixels) {
                return fallbackRect
            }
        }
        return null
    }

    private fun captureCurrentScreen(root: AccessibilityNodeInfo): Int {
        val cards = ScreenParser.extractVisibleCards(root)
        var changed = 0
        for (card in cards) {
            val incoming = card.item
            val existing = collectedItems[incoming.key]
            if (existing == null) {
                collectedItems[incoming.key] = incoming.copy(scanOrderIndex = nextScanOrder++)
                changed++
            } else {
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

    private fun performScrollOrSwipe(
        root: AccessibilityNodeInfo,
        forward: Boolean,
        preferSwipe: Boolean,
        onDone: (usedSwipe: Boolean) -> Unit
    ) {
        if (!preferSwipe) {
            val scrollable = ScreenParser.findScrollableNode(root)
            val action = if (forward) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (scrollable?.performAction(action) == true) {
                onDone(false)
                return
            }
        }
        performSwipeGesture(forward = forward) {
            onDone(true)
        }
    }

    private fun performSwipeGesture(forward: Boolean, onDone: () -> Unit) {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val startY = if (forward) dm.heightPixels * 0.80f else dm.heightPixels * 0.30f
        val endY = if (forward) dm.heightPixels * 0.22f else dm.heightPixels * 0.82f

        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, SWIPE_DURATION_MS))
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

    private fun toast(msg: String) {
        mainHandler.post {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
