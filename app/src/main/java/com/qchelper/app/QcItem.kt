package com.qchelper.app

data class QcItem(
    val key: String,
    val ticketId: String?,
    val rackAfterFfl: String?,
    val productName: String,
    val skuLine: String? = null,
    val warehouseZone: String? = null,
    val tags: String? = null,
    val status: String? = null,
    val scanOrderIndex: Int = 0,
    val isPartial: Boolean = false,
    val isDone: Boolean = false
) {
    val isEmptyRack: Boolean
        get() = rackAfterFfl.isNullOrBlank()
}
