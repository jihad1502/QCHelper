package com.qchelper.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.lang.ref.WeakReference

class QcHelperAccessibilityService : AccessibilityService(), OverlayCallbacks {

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
            val preferred = winList
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .firstOrNull { win ->
                    val r = win.root
                    val pkg = r?.packageName?.toString()
                    pkg != null && pkg != packageName && !isIgnoredPackage(pkg)
                }
            val prefRoot = preferred?.root
            if (prefRoot != null) {
                lastTargetPackage = prefRoot.packageName?.toString()
                return prefRoot
            }
        }

        val active = rootInActiveWindow
        if (active != null) {
            val pkg = active.packageName?.toString()
            if (pkg != null && pkg != packageName && !isIgnoredPackage(pkg)) {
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
        overlay.setJobRunning(false)
        overlay.setPanelMessage("Proses dihentikan.")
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
        overlay.setJobRunning(true, "Stop")
        overlay.setPanelMessage("Memindai otomatis ke bawah...")

        captureCurrentScreen(root)
        refreshOverlayList()

        runScanStep(
            jobId = jobId,
            step = 0,
            maxSteps = 40,
            unchangedCount = 0,
            lastFingerprint = ScreenParser.screenFingerprint(root)
        )
    }

    private fun runScanStep(
        jobId: Int,
        step: Int,
        maxSteps: Int,
        unchangedCount: Int,
        lastFingerprint: String
    ) {
        if (jobId != activeJobId) return
        if (step >= maxSteps) {
            finishScan("Batas scan tercapai. Terkumpul ${collectedItems.size} item.")
            return
        }

        val root = getTargetRoot()
        if (root == null) {
            finishScan("Aplikasi kerja tidak terdeteksi. Terkumpul ${collectedItems.size} item.")
            return
        }

        overlay.setBubbleStatusText("Scan ${collectedItems.size}")

        performScroll(
            root = root,
            forward = true,
            onDone = {
                mainHandler.postDelayed({
                    if (jobId != activeJobId) return@postDelayed
                    val afterRoot = getTargetRoot()
                    if (afterRoot == null) {
                        finishScan("Scan selesai (${collectedItems.size} item).")
                        return@postDelayed
                    }
                    captureCurrentScreen(afterRoot)
                    val newFp = ScreenParser.screenFingerprint(afterRoot)
                    if (newFp == lastFingerprint) {
                        val nextUnchanged = unchangedCount + 1
                        if (nextUnchanged >= 2) {
                            finishScan("Scan selesai! Total ${collectedItems.size} item (${collectedItems.values.count { it.isEmptyRack }} kosong).")
                        } else {
                            performSwipeGesture(forward = true) {
                                mainHandler.postDelayed({
                                    if (jobId != activeJobId) return@postDelayed
                                    val retryRoot = getTargetRoot() ?: run {
                                        finishScan("Scan selesai (${collectedItems.size} item).")
                                        return@postDelayed
                                    }
                                    captureCurrentScreen(retryRoot)
                                    val retryFp = ScreenParser.screenFingerprint(retryRoot)
                                    if (retryFp == lastFingerprint) {
                                        finishScan("Scan selesai (ujung daftar). Total ${collectedItems.size} item.")
                                    } else {
                                        runScanStep(jobId, step + 1, maxSteps, 0, retryFp)
                                    }
                                }, 600L)
                            }
                        }
                    } else {
                        runScanStep(jobId, step + 1, maxSteps, 0, newFp)
                    }
                }, 600L)
            }
        )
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

        val nowHit = findMatchingCardOnScreen(root, item)
        if (nowHit != null) {
            overlay.collapsePanel()
            overlay.showHighlight(nowHit.bounds)
            toast("Ketemu: ${item.productName}")
            return
        }

        val visibleOrderIndices = ScreenParser.extractVisibleCards(root)
            .mapNotNull { collectedItems[it.item.key]?.scanOrderIndex }
        val initialForward = when {
            visibleOrderIndices.isEmpty() -> true
            item.scanOrderIndex < visibleOrderIndices.min() -> false
            else -> true
        }

        val jobId = ++activeJobId
        overlay.setJobRunning(true, "Batal")
        toast("Mencari: ${item.productName}...")

        runJumpStep(
            jobId = jobId,
            target = item,
            forward = initialForward,
            reversedOnce = false,
            step = 0,
            maxSteps = 35,
            unchangedCount = 0,
            lastFingerprint = ScreenParser.screenFingerprint(root)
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
        lastFingerprint: String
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

        val hit = findMatchingCardOnScreen(root, target)
        if (hit != null) {
            overlay.setJobRunning(false)
            overlay.showHighlight(hit.bounds)
            toast("Ditemukan: ${target.rackAfterFfl ?: "KOSONG"} - ${target.productName}")
            return
        }

        performScroll(
            root = root,
            forward = forward,
            onDone = {
                mainHandler.postDelayed({
                    if (jobId != activeJobId) return@postDelayed
                    val afterRoot = getTargetRoot()
                    if (afterRoot == null) {
                        overlay.setJobRunning(false)
                        overlay.expandPanel()
                        return@postDelayed
                    }
                    val found = findMatchingCardOnScreen(afterRoot, target)
                    if (found != null) {
                        overlay.setJobRunning(false)
                        overlay.showHighlight(found.bounds)
                        toast("Ditemukan: ${target.rackAfterFfl ?: "KOSONG"} - ${target.productName}")
                        return@postDelayed
                    }

                    val newFp = ScreenParser.screenFingerprint(afterRoot)
                    if (newFp == lastFingerprint) {
                        if (unchangedCount == 0) {
                            performSwipeGesture(forward = forward) {
                                mainHandler.postDelayed({
                                    if (jobId != activeJobId) return@postDelayed
                                    val r2 = getTargetRoot() ?: return@postDelayed
                                    val f2 = findMatchingCardOnScreen(r2, target)
                                    if (f2 != null) {
                                        overlay.setJobRunning(false)
                                        overlay.showHighlight(f2.bounds)
                                        toast("Ditemukan: ${target.rackAfterFfl ?: "KOSONG"} - ${target.productName}")
                                        return@postDelayed
                                    }
                                    val fp2 = ScreenParser.screenFingerprint(r2)
                                    if (fp2 == lastFingerprint) {
                                        handleDeadEnd(jobId, target, forward, reversedOnce, step, maxSteps, fp2)
                                    } else {
                                        runJumpStep(jobId, target, forward, reversedOnce, step + 1, maxSteps, 0, fp2)
                                    }
                                }, 550L)
                            }
                        } else {
                            handleDeadEnd(jobId, target, forward, reversedOnce, step, maxSteps, newFp)
                        }
                    } else {
                        runJumpStep(jobId, target, forward, reversedOnce, step + 1, maxSteps, 0, newFp)
                    }
                }, 520L)
            }
        )
    }

    private fun handleDeadEnd(
        jobId: Int,
        target: QcItem,
        currentForward: Boolean,
        reversedOnce: Boolean,
        step: Int,
        maxSteps: Int,
        fingerprint: String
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
                lastFingerprint = fingerprint
            )
        } else {
            overlay.setJobRunning(false)
            overlay.setPanelMessage("Tidak ditemukan: ${target.productName} (mungkin sudah selesai/keluar antrean).")
            overlay.expandPanel()
            toast("Item tidak ditemukan di daftar")
        }
    }

    private fun findMatchingCardOnScreen(root: AccessibilityNodeInfo, target: QcItem): ParsedCardOnScreen? {
        val visible = ScreenParser.extractVisibleCards(root)
        return visible.firstOrNull { card ->
            card.item.key == target.key ||
                (!target.ticketId.isNullOrBlank() && card.item.ticketId == target.ticketId) ||
                card.item.productName.equals(target.productName, ignoreCase = true)
        }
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

    private fun performScroll(
        root: AccessibilityNodeInfo,
        forward: Boolean,
        onDone: () -> Unit
    ) {
        val scrollable = ScreenParser.findScrollableNode(root)
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        val ok = scrollable?.performAction(action) == true
        if (ok) {
            onDone()
        } else {
            performSwipeGesture(forward = forward, onDone = onDone)
        }
    }

    private fun performSwipeGesture(forward: Boolean, onDone: () -> Unit) {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val startY = if (forward) dm.heightPixels * 0.76f else dm.heightPixels * 0.30f
        val endY = if (forward) dm.heightPixels * 0.28f else dm.heightPixels * 0.76f

        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 320L))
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
