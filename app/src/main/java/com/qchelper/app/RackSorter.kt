package com.qchelper.app

import java.math.BigInteger

object RackSorter {

    private sealed class Token {
        data class Num(val value: BigInteger, val raw: String) : Token()
        data class Text(val text: String) : Token()
    }

    private val TOKEN_REGEX = Regex("(\\d+|[A-Za-z]+|[^\\d\\sA-Za-z]+)")

    /**
     * Aturan urutan:
     * 1. Barang kosong / tidak ada kode rak setelah FFL berada di PALING ATAS.
     * 2. Jika ada > 1 barang kosong, diurutkan berdasarkan nama produk (natural A-Z).
     * 3. Barang dengan rak diurutkan berdasarkan huruf dan angka secara natural
     *    (mis. H H005 < P P005 < R R2 < R R10 < R R021C).
     * 4. Jika kode rak sama persis, diurutkan berdasarkan nama produk lalu ticketId.
     */
    val comparator: Comparator<QcItem> = Comparator { a, b ->
        val emptyA = a.isEmptyRack
        val emptyB = b.isEmptyRack

        when {
            emptyA && !emptyB -> -1
            !emptyA && emptyB -> 1
            emptyA && emptyB -> {
                val nameCmp = compareNatural(a.productName, b.productName)
                if (nameCmp != 0) nameCmp else compareNatural(a.ticketId.orEmpty(), b.ticketId.orEmpty())
            }
            else -> {
                val rackCmp = compareNatural(a.rackAfterFfl.orEmpty(), b.rackAfterFfl.orEmpty())
                if (rackCmp != 0) {
                    rackCmp
                } else {
                    val nameCmp = compareNatural(a.productName, b.productName)
                    if (nameCmp != 0) nameCmp else compareNatural(a.ticketId.orEmpty(), b.ticketId.orEmpty())
                }
            }
        }
    }

    fun sort(items: Collection<QcItem>): List<QcItem> {
        return items.sortedWith(comparator)
    }

    fun compareNatural(a: String, b: String): Int {
        val tokensA = tokenize(a.trim())
        val tokensB = tokenize(b.trim())
        val minLen = minOf(tokensA.size, tokensB.size)

        for (i in 0 until minLen) {
            val ta = tokensA[i]
            val tb = tokensB[i]
            val cmp = when {
                ta is Token.Num && tb is Token.Num -> {
                    val numCmp = ta.value.compareTo(tb.value)
                    if (numCmp != 0) numCmp else ta.raw.compareTo(tb.raw)
                }
                ta is Token.Num && tb is Token.Text -> -1
                ta is Token.Text && tb is Token.Num -> 1
                ta is Token.Text && tb is Token.Text -> ta.text.compareTo(tb.text, ignoreCase = true)
                else -> 0
            }
            if (cmp != 0) return cmp
        }
        return tokensA.size.compareTo(tokensB.size)
    }

    private fun tokenize(input: String): List<Token> {
        if (input.isEmpty()) return emptyList()
        return TOKEN_REGEX.findAll(input).map { match ->
            val part = match.value
            if (part[0].isDigit()) {
                Token.Num(BigInteger(part), part)
            } else {
                Token.Text(part)
            }
        }.toList()
    }
}
