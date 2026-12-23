package com.qchelper.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

enum class FilterMode {
    ALL, EMPTY_ONLY, RACK_ONLY
}

interface OverlayCallbacks {
    fun onScanAllClicked()
    fun onScanPageClicked()
    fun onDumpTestClicked()
    fun onClearListClicked()
    fun onItemClicked(item: QcItem)
    fun onItemToggleDone(item: QcItem)
    fun onCancelRunningJob()
}

class OverlayManager(
    private val context: Context,
    private val callbacks: OverlayCallbacks
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inflater = LayoutInflater.from(context)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private var highlightView: View? = null
    private var hideHighlightRunnable: Runnable? = null

    private var isBubbleVisible = false
    private var isPanelExpanded = false
    private var isJobRunning = false
    private var currentFilter = FilterMode.ALL
    private var latestAllItems: List<QcItem> = emptyList()

    private val adapter = QcMiniAdapter(
        onRowClick = { item -> callbacks.onItemClicked(item) },
        onDoneClick = { item -> callbacks.onItemToggleDone(item) }
    )

    private var tvBubbleLabel: TextView? = null
    private var tvSummaryCount: TextView? = null
    private var tvPanelMessage: TextView? = null
    private var btnFilterToggle: TextView? = null
    private var btnScanAll: TextView? = null

    fun showBubble() {
        mainHandler.post {
            if (isBubbleVisible) return@post
            ensureViewsCreated()
            try {
                wm.addView(bubbleView, bubbleParams)
                isBubbleVisible = true
            } catch (_: Exception) {
            }
        }
    }

    fun hideAll() {
        mainHandler.post {
            collapsePanelImmediate()
            removeHighlightImmediate()
            try {
                if (bubbleView != null && bubbleView?.windowToken != null) {
                    wm.removeView(bubbleView)
                }
            } catch (_: Exception) {
            }
            isBubbleVisible = false
        }
    }

    fun toggleBubble() {
        mainHandler.post {
            if (isBubbleVisible) hideAll() else showBubble()
        }
    }

    fun expandPanel() {
        mainHandler.post {
            ensureViewsCreated()
            if (!isBubbleVisible) {
                try {
                    wm.addView(bubbleView, bubbleParams)
                    isBubbleVisible = true
                } catch (_: Exception) {
                }
            }
            if (isPanelExpanded) return@post
            try {
                wm.addView(panelView, panelParams)
                isPanelExpanded = true
                bubbleView?.visibility = View.GONE
            } catch (_: Exception) {
            }
        }
    }

    fun collapsePanel() {
        mainHandler.post {
            collapsePanelImmediate()
        }
    }

    private fun collapsePanelImmediate() {
        try {
            if (panelView != null && panelView?.windowToken != null) {
                wm.removeView(panelView)
            }
        } catch (_: Exception) {
        }
        isPanelExpanded = false
        bubbleView?.visibility = View.VISIBLE
    }

    fun setBubbleStatusText(text: String) {
        mainHandler.post {
            tvBubbleLabel?.text = text
        }
    }

    fun setPanelMessage(text: String) {
        mainHandler.post {
            tvPanelMessage?.text = text
        }
    }

    fun setJobRunning(running: Boolean, bubbleText: String = "QC") {
        mainHandler.post {
            isJobRunning = running
            tvBubbleLabel?.text = if (running) bubbleText else "QC"
            btnScanAll?.text = if (running) "Stop" else "Scan Semua"
            if (running && isPanelExpanded) {
                moveBubbleToTopRight()
                collapsePanelImmediate()
            }
        }
    }

    fun updateItems(sortedItems: List<QcItem>) {
        mainHandler.post {
            latestAllItems = sortedItems
            applyFilterAndCounts()
        }
    }

    fun showHighlight(rect: Rect, durationMs: Long = 2600L) {
        mainHandler.post {
            removeHighlightImmediate()

            val hv = View(context).apply {
                background = ContextCompat.getDrawable(context, R.drawable.bg_highlight_box)
            }
            val w = rect.width().coerceAtLeast(36)
            val h = rect.height().coerceAtLeast(36)
            val lp = WindowManager.LayoutParams(
                w,
                h,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = rect.left.coerceAtLeast(0)
                y = rect.top.coerceAtLeast(0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            try {
                wm.addView(hv, lp)
                highlightView = hv
                val r = Runnable { removeHighlightImmediate() }
                hideHighlightRunnable = r
                mainHandler.postDelayed(r, durationMs)
            } catch (_: Exception) {
            }
        }
    }

    private fun removeHighlightImmediate() {
        hideHighlightRunnable?.let { mainHandler.removeCallbacks(it) }
        hideHighlightRunnable = null
        try {
            if (highlightView != null && highlightView?.windowToken != null) {
                wm.removeView(highlightView)
            }
        } catch (_: Exception) {
        }
        highlightView = null
    }

    private fun applyFilterAndCounts() {
        val emptyCount = latestAllItems.count { it.isEmptyRack }
        val total = latestAllItems.size
        val doneCount = latestAllItems.count { it.isDone }
        tvSummaryCount?.text = if (doneCount > 0) {
            "Total: $total | Kosong: $emptyCount | Cek: $doneCount"
        } else {
            "Total: $total | Kosong: $emptyCount"
        }

        val filtered = when (currentFilter) {
            FilterMode.ALL -> latestAllItems
            FilterMode.EMPTY_ONLY -> latestAllItems.filter { it.isEmptyRack }
            FilterMode.RACK_ONLY -> latestAllItems.filter { !it.isEmptyRack }
        }
        adapter.submitList(filtered)
        btnFilterToggle?.text = when (currentFilter) {
            FilterMode.ALL -> "Filter: Semua"
            FilterMode.EMPTY_ONLY -> "Filter: Kosong"
            FilterMode.RACK_ONLY -> "Filter: Ada Rak"
        }
    }

    private fun moveBubbleToTopRight() {
        val bp = bubbleParams ?: return
        val dm = context.resources.displayMetrics
        bp.x = (dm.widthPixels - dp(120)).coerceAtLeast(16)
        bp.y = dp(46)
        try {
            if (bubbleView?.windowToken != null) {
                wm.updateViewLayout(bubbleView, bp)
            }
        } catch (_: Exception) {
        }
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun ensureViewsCreated() {
        val dm = context.resources.displayMetrics

        if (bubbleView == null) {
            val bv = inflater.inflate(R.layout.overlay_bubble, null)
            tvBubbleLabel = bv.findViewById(R.id.tvBubbleLabel)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dm.widthPixels - dp(76)
                y = dp(180)
            }
            attachDragListener(bv, bv, lp) {
                if (isJobRunning) {
                    callbacks.onCancelRunningJob()
                } else {
                    expandPanel()
                }
            }
            bubbleView = bv
            bubbleParams = lp
        }

        if (panelView == null) {
            val pv = inflater.inflate(R.layout.overlay_panel, null)
            val header = pv.findViewById<View>(R.id.panelHeader)
            val btnMin = pv.findViewById<View>(R.id.btnMinimizePanel)
            btnScanAll = pv.findViewById(R.id.btnScanAll)
            val btnScanPage = pv.findViewById<View>(R.id.btnScanPage)
            val btnDumpTest = pv.findViewById<View>(R.id.btnDumpTest)
            val btnClear = pv.findViewById<View>(R.id.btnClearList)
            btnFilterToggle = pv.findViewById(R.id.btnFilterToggle)
            tvSummaryCount = pv.findViewById(R.id.tvSummaryCount)
            tvPanelMessage = pv.findViewById(R.id.tvPanelMessage)
            val rv = pv.findViewById<RecyclerView>(R.id.rvItems)

            rv.layoutManager = LinearLayoutManager(context)
            rv.adapter = adapter

            val lp = WindowManager.LayoutParams(
                dp(304),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = ((dm.widthPixels - dp(304)) / 2).coerceAtLeast(8)
                y = dp(90)
            }

            attachDragListener(header, pv, lp, onClick = null)

            btnMin.setOnClickListener { collapsePanel() }
            btnScanAll?.setOnClickListener {
                if (isJobRunning) callbacks.onCancelRunningJob() else callbacks.onScanAllClicked()
            }
            btnScanPage.setOnClickListener { callbacks.onScanPageClicked() }
            btnDumpTest.setOnClickListener { callbacks.onDumpTestClicked() }
            btnClear.setOnClickListener { callbacks.onClearListClicked() }
            btnFilterToggle?.setOnClickListener {
                currentFilter = when (currentFilter) {
                    FilterMode.ALL -> FilterMode.EMPTY_ONLY
                    FilterMode.EMPTY_ONLY -> FilterMode.RACK_ONLY
                    FilterMode.RACK_ONLY -> FilterMode.ALL
                }
                applyFilterAndCounts()
            }

            panelView = pv
            panelParams = lp
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        handleView: View,
        moveTarget: View,
        params: WindowManager.LayoutParams,
        onClick: (() -> Unit)?
    ) {
        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragging = false

        handleView.setOnTouchListener { _, event ->
            val dm = context.resources.displayMetrics
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxX = (dm.widthPixels - moveTarget.width.coerceAtLeast(48)).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - moveTarget.height.coerceAtLeast(48)).coerceAtLeast(dp(24))
                        params.x = (startX + dx).coerceIn(0, maxX)
                        params.y = (startY + dy).coerceIn(dp(24), maxY)
                        try {
                            if (moveTarget.windowToken != null) {
                                wm.updateViewLayout(moveTarget, params)
                            }
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        onClick?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun dp(value: Int): Int {
        return (value * context.resources.displayMetrics.density).toInt()
    }

    private class QcMiniAdapter(
        private val onRowClick: (QcItem) -> Unit,
        private val onDoneClick: (QcItem) -> Unit
    ) : RecyclerView.Adapter<QcMiniAdapter.VH>() {

        private var items: List<QcItem> = emptyList()

        fun submitList(newList: List<QcItem>) {
            items = newList
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_qc_row, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val ctx = holder.itemView.context

            holder.itemRoot.alpha = if (item.isDone) 0.48f else 1.0f

            if (item.isEmptyRack) {
                holder.tvRackBadge.text = "KOSONG"
                holder.tvRackBadge.background = ContextCompat.getDrawable(ctx, R.drawable.bg_badge_empty)
                holder.tvRackBadge.setTextColor(ContextCompat.getColor(ctx, R.color.badge_empty_text))
            } else {
                holder.tvRackBadge.text = item.rackAfterFfl
                holder.tvRackBadge.background = ContextCompat.getDrawable(ctx, R.drawable.bg_badge_rack)
                holder.tvRackBadge.setTextColor(ContextCompat.getColor(ctx, R.color.badge_rack_text))
            }

            holder.tvTicketId.text = if (!item.ticketId.isNullOrBlank()) "ID: ${item.ticketId}" else "ID: -"
            holder.tvProductName.text = item.productName

            val meta = listOfNotNull(item.warehouseZone, item.tags).joinToString(" | ")
            holder.tvMetaLine.text = meta
            holder.tvMetaLine.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE

            holder.btnToggleDone.text = if (item.isDone) "\u21BA" else "\u2713"
            holder.btnToggleDone.setTextColor(
                ContextCompat.getColor(ctx, if (item.isDone) R.color.brand_green else R.color.text_secondary)
            )

            holder.itemRoot.setOnClickListener { onRowClick(item) }
            holder.btnToggleDone.setOnClickListener { onDoneClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val itemRoot: View = view.findViewById(R.id.itemRoot)
            val tvRackBadge: TextView = view.findViewById(R.id.tvRackBadge)
            val tvTicketId: TextView = view.findViewById(R.id.tvTicketId)
            val tvProductName: TextView = view.findViewById(R.id.tvProductName)
            val tvMetaLine: TextView = view.findViewById(R.id.tvMetaLine)
            val btnToggleDone: TextView = view.findViewById(R.id.btnToggleDone)
        }
    }
}
