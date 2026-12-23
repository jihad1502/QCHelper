package com.qchelper.app

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TextLeaf(
    val text: String,
    val bounds: Rect,
    val viewId: String?,
    val className: String?
)

data class ParsedCardOnScreen(
    val item: QcItem,
    val bounds: Rect
)

object ScreenParser {

    // Menangkap kode rak TEPAT setelah "FFL" (mengabaikan kata seperti OFFLINE/WAFFLE dan berhenti sebelum newline)
    private val FFL_REGEX = Regex(
        """(?<![A-Za-z0-9])FFL[ \t:\-]+([A-Za-z0-9][A-Za-z0-9 \t\-/\.]*)""",
        RegexOption.IGNORE_CASE
    )

    private val ID_REGEX = Regex(
        """\bID[ \t]*[:\uFF1A][ \t]*([0-9][0-9,\t ]*)""",
        RegexOption.IGNORE_CASE
    )

    private val SKU_LINE_REGEX = Regex("""^\d{6,}[ \t]*[-·•]""")
    private val STATUS_LINE_REGEX = Regex("""^(Open|Closed|In Progress|Pending|Done)\b.*""", RegexOption.IGNORE_CASE)
    private val QUEUED_REGEX = Regex("""^Queued\s+at\b""", RegexOption.IGNORE_CASE)
    private val TAG_HINT_REGEX = Regex(
        """(Regular Sampling|Overdue SKUs?|Complaints|Expiring Soon|Expired|NON FEFO)""",
        RegexOption.IGNORE_CASE
    )
    private val NEWLINE_REGEX = Regex("""\r?\n""")
    private val HORIZ_SPACE_REGEX = Regex("""[ \t]+""")

    private val EMPTY_RACK_MARKERS = setOf("-", "N/A", "NA", "NONE", "NULL", "KOSONG")

    fun extractRackAfterFfl(line: String): String? {
        val m = FFL_REGEX.find(line) ?: return null
        val cleaned = m.groupValues[1]
            .trim()
            .trimEnd(',', ';', '.')
            .replace(HORIZ_SPACE_REGEX, " ")
            .uppercase(Locale.ROOT)
        if (cleaned.isEmpty() || cleaned in EMPTY_RACK_MARKERS) return null
        return cleaned
    }

    fun extractVisibleCards(root: AccessibilityNodeInfo): List<ParsedCardOnScreen> {
        val cardNodes = mutableListOf<AccessibilityNodeInfo>()
        collectCardNodes(root, cardNodes, depth = 0)

        val results = mutableListOf<ParsedCardOnScreen>()
        var orderCounter = 0

        if (cardNodes.isNotEmpty()) {
            val nodeWithRect = cardNodes.mapNotNull { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() <= 0 || rect.height() <= 0) null else Pair(node, rect)
            }.sortedBy { it.second.top }

            for ((node, rect) in nodeWithRect) {
                val leaves = mutableListOf<TextLeaf>()
                collectLeaves(node, leaves, depth = 0)
                val lines = mergeLeavesToLines(leaves)
                val item = parseLinesToItem(lines, orderCounter++)
                if (item != null) {
                    results.add(ParsedCardOnScreen(item, rect))
                }
            }
        }

        // Fallback jika aplikasi meratakan semua teks (tanpa pembungkus per kartu)
        if (results.isEmpty()) {
            val allLeaves = mutableListOf<TextLeaf>()
            collectLeaves(root, allLeaves, depth = 0)
            results.addAll(parseFlatLeavesToCards(allLeaves))
        }

        return results.sortedBy { it.bounds.top }
    }

    private fun collectCardNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ): Boolean {
        if (depth > 28) return false

        var childMatched = false
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (collectCardNodes(child, out, depth + 1)) {
                childMatched = true
            }
        }

        if (childMatched) return true

        val cls = node.className?.toString().orEmpty()
        if (cls.contains("RecyclerView") || cls.contains("ListView") || cls.contains("ScrollView")) {
            return false
        }

        val summary = collectQuickText(node, limit = 1400)
        val hasId = ID_REGEX.containsMatchIn(summary)
        val hasQueued = summary.contains("Queued at", ignoreCase = true)
        val hasFfl = FFL_REGEX.containsMatchIn(summary)
        val hasWh = summary.contains("WH ", ignoreCase = true)

        if (hasId && (hasQueued || hasFfl || hasWh || summary.length >= 40)) {
            out.add(node)
            return true
        }
        return false
    }

    private fun collectQuickText(node: AccessibilityNodeInfo, limit: Int): String {
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 14 || sb.length >= limit) return
            val t = n.text?.toString()?.trim()
            if (!t.isNullOrEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(t)
            }
            val cd = n.contentDescription?.toString()?.trim()
            if (!cd.isNullOrEmpty() && cd != t) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(cd)
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c, d + 1)
            }
        }
        walk(node, 0)
        return sb.toString()
    }

    private fun collectLeaves(
        node: AccessibilityNodeInfo,
        out: MutableList<TextLeaf>,
        depth: Int
    ) {
        if (depth > 32) return
        val rect = Rect()
        node.getBoundsInScreen(rect)

        val rawText = node.text?.toString()?.trim()
        val rawDesc = node.contentDescription?.toString()?.trim()

        if (!rawText.isNullOrEmpty()) {
            val splitLines = rawText.split(NEWLINE_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
            for (line in splitLines) {
                out.add(TextLeaf(line, Rect(rect), node.viewIdResourceName, node.className?.toString()))
            }
        }
        if (!rawDesc.isNullOrEmpty() && rawDesc != rawText) {
            val splitDesc = rawDesc.split(NEWLINE_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
            for (line in splitDesc) {
                out.add(TextLeaf(line, Rect(rect), node.viewIdResourceName, node.className?.toString()))
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectLeaves(child, out, depth + 1)
        }
    }

    private fun mergeLeavesToLines(leaves: List<TextLeaf>): List<String> {
        val sorted = leaves.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        val lines = mutableListOf<String>()
        for (leaf in sorted) {
            val cleaned = leaf.text.trim()
            if (cleaned.isEmpty()) continue
            if (lines.lastOrNull() == cleaned) continue
            lines.add(cleaned)
        }
        return lines
    }

    private fun parseFlatLeavesToCards(allLeaves: List<TextLeaf>): List<ParsedCardOnScreen> {
        val sorted = allLeaves.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        val groups = mutableListOf<MutableList<TextLeaf>>()
        var current = mutableListOf<TextLeaf>()
        var currentHasId = false

        for (leaf in sorted) {
            val text = leaf.text
            val isId = ID_REGEX.containsMatchIn(text)
            val isQueued = QUEUED_REGEX.containsMatchIn(text)
            val isTopBadge = TAG_HINT_REGEX.containsMatchIn(text)

            if ((isId && currentHasId) || (isTopBadge && currentHasId)) {
                if (current.isNotEmpty()) {
                    groups.add(current)
                    current = mutableListOf()
                    currentHasId = false
                }
            }

            current.add(leaf)
            if (isId) currentHasId = true

            if (isQueued && currentHasId) {
                groups.add(current)
                current = mutableListOf()
                currentHasId = false
            }
        }
        if (current.isNotEmpty() && currentHasId) {
            groups.add(current)
        }

        val parsed = mutableListOf<ParsedCardOnScreen>()
        groups.forEachIndexed { idx, group ->
            val union = Rect(group.first().bounds)
            group.forEach { union.union(it.bounds) }
            val lines = group.map { it.text }.distinct()
            val item = parseLinesToItem(lines, idx)
            if (item != null) {
                parsed.add(ParsedCardOnScreen(item, union))
            }
        }
        return parsed
    }

    fun parseLinesToItem(rawLines: List<String>, orderIndex: Int): QcItem? {
        val lines = rawLines.map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        var ticketId: String? = null
        var rackAfterFfl: String? = null
        var skuLine: String? = null
        var warehouseZone: String? = null
        var status: String? = null
        var hasQueued = false
        val tagParts = mutableListOf<String>()
        val productCandidates = mutableListOf<String>()

        for (line in lines) {
            val idMatch = ID_REGEX.find(line)
            if (idMatch != null && ticketId == null) {
                ticketId = idMatch.groupValues[1]
                    .replace(HORIZ_SPACE_REGEX, " ")
                    .trim()
                    .trimEnd(',')
                continue
            }

            val fflFound = extractRackAfterFfl(line)
            if (fflFound != null && rackAfterFfl == null) {
                rackAfterFfl = fflFound
                continue
            }

            if (QUEUED_REGEX.containsMatchIn(line)) {
                hasQueued = true
                continue
            }

            if (STATUS_LINE_REGEX.matches(line) && status == null) {
                status = line
                continue
            }

            if (SKU_LINE_REGEX.containsMatchIn(line) && skuLine == null) {
                skuLine = line
                continue
            }

            if (line.contains("WH ", ignoreCase = true) && warehouseZone == null) {
                warehouseZone = line
                continue
            }

            if (TAG_HINT_REGEX.containsMatchIn(line) && line.length <= 60) {
                tagParts.add(line)
                continue
            }

            // Abaikan simbol pin/ikon tunggal yang tidak bermakna
            if (line.length <= 1 || line.all { !it.isLetterOrDigit() }) continue

            productCandidates.add(line)
        }

        // Abaikan blok yang bukan kartu produk (misal header aplikasi "Quality Control")
        if (ticketId == null && skuLine == null && rackAfterFfl == null) return null

        val productName = productCandidates.firstOrNull { cand ->
            !cand.equals("Quality Control", ignoreCase = true)
        } ?: skuLine ?: ticketId?.let { "Ticket $it" } ?: "Tanpa Nama"

        val normalizedKey = if (!ticketId.isNullOrBlank()) {
            "ID:" + ticketId.replace(" ", "")
        } else {
            "NAME:" + productName.lowercase(Locale.ROOT).trim() + "|" + skuLine.orEmpty()
        }

        val isPartial = ticketId == null || !hasQueued

        return QcItem(
            key = normalizedKey,
            ticketId = ticketId,
            rackAfterFfl = rackAfterFfl,
            productName = productName,
            skuLine = skuLine,
            warehouseZone = warehouseZone,
            tags = tagParts.takeIf { it.isNotEmpty() }?.joinToString(", "),
            status = status,
            scanOrderIndex = orderIndex,
            isPartial = isPartial
        )
    }

    fun dumpAccessibilityTree(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        val pkg = root.packageName?.toString().orEmpty()
        sb.appendLine("=== QC RACK HELPER DUMP ===")
        sb.appendLine("Package: $pkg")
        sb.appendLine("Time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())}")
        sb.appendLine()

        var nodeCount = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 30 || nodeCount > 1200) return
            nodeCount++

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val cls = node.className?.toString()?.substringAfterLast('.').orEmpty()
            val text = node.text?.toString()?.replace("\n", "\\n")?.trim()
            val desc = node.contentDescription?.toString()?.replace("\n", "\\n")?.trim()
            val vid = node.viewIdResourceName?.substringAfterLast('/')
            val scroll = if (node.isScrollable) " [SCROLLABLE]" else ""
            val click = if (node.isClickable) " [CLICK]" else ""

            val shouldPrint = !text.isNullOrEmpty() || !desc.isNullOrEmpty() || node.isScrollable || depth <= 4
            if (shouldPrint) {
                val indent = "  ".repeat(depth.coerceAtMost(12))
                sb.append("$indent$cls$scroll$click bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}]")
                if (!vid.isNullOrEmpty()) sb.append(" id=$vid")
                if (!text.isNullOrEmpty()) sb.append(" text=\"$text\"")
                if (!desc.isNullOrEmpty() && desc != text) sb.append(" desc=\"$desc\"")
                sb.appendLine()
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)

        sb.appendLine()
        sb.appendLine("=== PARSED PREVIEW ===")
        val cards = extractVisibleCards(root)
        sb.appendLine("Terdeteksi ${cards.size} kartu pada layar ini:")
        cards.forEachIndexed { i, c ->
            val rack = c.item.rackAfterFfl ?: "(KOSONG/TANPA FFL)"
            sb.appendLine("${i + 1}. [$rack] ${c.item.productName} | ID=${c.item.ticketId ?: "-"} | partial=${c.item.isPartial}")
        }
        return sb.toString()
    }

    fun screenFingerprint(root: AccessibilityNodeInfo): String {
        val parts = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 24 || parts.size >= 80) return
            val t = node.contentDescription?.toString()?.trim()?.ifEmpty { null }
            ?: node.text?.toString()?.trim()
            if (!t.isNullOrEmpty()) parts.add(t)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return parts.joinToString("|")
    }

    fun findScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 20) return
            if (node.isScrollable) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val area = rect.width() * rect.height()
                if (rect.height() >= rect.width() / 2 && area > bestArea) {
                    best = node
                    bestArea = area
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return best
    }
}
