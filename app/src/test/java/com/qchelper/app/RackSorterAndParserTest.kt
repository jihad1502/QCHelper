package com.qchelper.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RackSorterAndParserTest {

    @Test
    fun extractRackAfterFfl_handlesVariationsAndIgnoresNormalWords() {
        assertEquals("R R174C", ScreenParser.extractRackAfterFfl("\uD83D\uDCCD FFL R R174C"))
        assertEquals("P P005", ScreenParser.extractRackAfterFfl("FFL P P005"))
        assertEquals("H H005", ScreenParser.extractRackAfterFfl("ffl   h   h005"))
        assertEquals("R13202", ScreenParser.extractRackAfterFfl("FFL: R13202"))
        assertNull(ScreenParser.extractRackAfterFfl("Status OFFLINE sementara"))
        assertNull(ScreenParser.extractRackAfterFfl("FFL -"))
    }

    @Test
    fun sort_putsEmptyStockFirstByNameThenNaturalRackOrder() {
        val items = listOf(
            QcItem(key = "1", ticketId = "1", rackAfterFfl = "R R10", productName = "Item R10"),
            QcItem(key = "2", ticketId = "2", rackAfterFfl = null, productName = "Zebra Beras"),
            QcItem(key = "3", ticketId = "3", rackAfterFfl = "P P005", productName = "Rojolele"),
            QcItem(key = "4", ticketId = "4", rackAfterFfl = "", productName = "Apel Fuji"),
            QcItem(key = "5", ticketId = "5", rackAfterFfl = "R R2", productName = "Item R2"),
            QcItem(key = "6", ticketId = "6", rackAfterFfl = "H H005", productName = "Tani Putih"),
            QcItem(key = "7", ticketId = "7", rackAfterFfl = "H H005", productName = "Tani Merah"),
            QcItem(key = "8", ticketId = "8", rackAfterFfl = "R R021C", productName = "Merbabu")
        )

        val sorted = RackSorter.sort(items).map { it.productName }
        assertEquals(
            listOf(
                "Apel Fuji",
                "Zebra Beras",
                "Tani Merah",
                "Tani Putih",
                "Rojolele",
                "Item R2",
                "Item R10",
                "Merbabu"
            ),
            sorted
        )
    }
}
