package com.bplus.scanner

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class PdfTest {
    @Test fun writesAllPagesAndValidXref() {
        val originals = listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
        for (mode in 0..1) {
            val o = ByteArrayOutputStream()
            Export.writePdf(o, originals, mode) { when (it[0].toInt()) {
                1 -> intArrayOf(600, 800); 2 -> intArrayOf(800, 600); else -> intArrayOf(300, 300)
            } }
            val pdf = o.toString("ISO-8859-1")
            assertTrue(pdf.contains("/Count 3 /Kids [5 0 R 8 0 R 11 0 R]"))
            assertEquals(3, Regex("/Subtype /Image").findAll(pdf).count())
            val xref = pdf.substringAfter("\nstartxref\n").substringBefore('\n').toInt()
            assertTrue(pdf.substring(xref).startsWith("xref\n0 12\n"))
            pdf.substring(xref).lineSequence().drop(3).take(11).forEachIndexed { i, line ->
                val offset = line.substringBefore(' ').toInt()
                assertTrue(pdf.substring(offset).startsWith("${i + 1} 0 obj\n"))
            }
        }
    }

    @Test fun rejectsUnreadablePdfPage() {
        assertThrows(IllegalArgumentException::class.java) {
            Export.writePdf(ByteArrayOutputStream(), listOf(byteArrayOf()), 0) { intArrayOf(-1, -1) }
        }
    }

    @Test fun impossibleTargetStopsAtFloor() {
        val tried = mutableListOf<Pair<Int, Int>>()
        val result = Export.targetBytes({ side, q -> tried.add(side to q); listOf(ByteArray(15)) }, 1)
        assertEquals(15, result.single().size)
        assertEquals(600 to 30, tried.last())
        assertTrue(tried.size <= 28)
    }

    @Test fun reachableTargetStopsImmediately() {
        var attempts = 0
        val result = Export.targetBytes({ _, _ -> attempts++; listOf(ByteArray(1)) }, 1)
        assertEquals(1, result.single().size)
        assertEquals(1, attempts)
    }

    @Test fun comparesVersions() {
        assertTrue(Updater.newer("1.0.1", "1.0.0")); assertFalse(Updater.newer("1.0.0", "1.0.0"))
        assertTrue(Updater.newer("v1.1", "1.0.9")); assertFalse(Updater.newer("1.0", "1.0.1"))
    }
}
