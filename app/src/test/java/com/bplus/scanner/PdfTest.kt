package com.bplus.scanner
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class PdfTest {
    private val sizes = mapOf(0 to intArrayOf(600, 800), 1 to intArrayOf(800, 600), 2 to intArrayOf(300, 300))
    @Test fun writes() {
        val js = (0..2).map { File("/tmp/t$it.jpg").readBytes() }
        var k = 0
        for (ps in 0..1) {
            val o = ByteArrayOutputStream(); k = 0
            Export.writePdf(o, js, ps) { sizes[k++]!! }
            File("/tmp/test_ps$ps.pdf").writeBytes(o.toByteArray())
        }
        assert(Updater.newer("1.0.1", "1.0.0")); assert(!Updater.newer("1.0.0", "1.0.0")); assert(Updater.newer("v1.1", "1.0.9")); assert(!Updater.newer("1.0", "1.0.1"))
    }
}
