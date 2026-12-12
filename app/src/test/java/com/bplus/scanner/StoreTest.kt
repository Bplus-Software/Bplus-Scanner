package com.bplus.scanner

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class StoreTest {
    private fun fresh(): Pair<Store, File> { val d = java.nio.file.Files.createTempDirectory("st").toFile(); return Store(d) to d }
    private fun mk(s: Store, id: String, pages: Int, name: String = id) {
        val l = s.list()
        File(s.root, id).mkdirs(); for (i in 0 until pages) File(s.root, "$id/p$i.jpg").writeText("x")
        l.add(Doc(id, name, System.currentTimeMillis(), pages, "")); s.save(l)
    }

    @Test fun emptyInstallIsEmpty() { val (s, _) = fresh(); assertEquals(0, s.list().size) }

    @Test fun corruptIndexRecoversFromBackup() {
        val (s, _) = fresh(); mk(s, "d1", 2, "one"); mk(s, "d2", 1, "two")
        File(s.root, "index.json").writeText("[{\"id\":\"d1\",\"na")      // cut off mid-write
        val l = s.list()
        assertEquals(2, l.size)                                           // not wiped
        assertTrue(l.any { it.name == "two" } || l.any { it.name == "one" })
    }

    @Test fun bothIndexFilesBrokenRebuildsFromFolders() {
        val (s, _) = fresh(); mk(s, "d1", 3); mk(s, "d2", 1)
        File(s.root, "index.json").writeText("garbage"); File(s.root, "index.bak").writeText("garbage")
        val l = s.list()
        assertEquals(setOf("d1", "d2"), l.map { it.id }.toSet())
        assertEquals(3, l.first { it.id == "d1" }.pages)
    }

    @Test fun savingAfterCorruptionDoesNotWipeOtherDocs() {
        val (s, _) = fresh(); mk(s, "d1", 1); mk(s, "d2", 1)
        File(s.root, "index.json").writeText("")
        mk(s, "d3", 1)                                                    // a new save after the corruption
        assertEquals(setOf("d1", "d2", "d3"), s.list().map { it.id }.toSet())
    }

    @Test fun setOcrKeepsPagesAndName() {
        val (s, _) = fresh(); mk(s, "d1", 2, "name")
        val stale = s.list()[0]                                           // an OCR thread holding an old copy
        val d = s.list()[0]; d.pages = 5; d.name = "renamed"; s.update(d)
        s.setOcr(stale.id, "hello")
        val now = s.list()[0]
        assertEquals(5, now.pages); assertEquals("renamed", now.name); assertEquals("hello", now.ocr)
    }

    @Test fun deletePageRenumbersAndDeletesEmptyDoc() {
        val (s, _) = fresh(); mk(s, "d1", 2)
        File(s.root, "d1/p0.jpg").writeText("A"); File(s.root, "d1/p1.jpg").writeText("B")
        val d = s.list()[0]; s.deletePage(d, 0)
        assertEquals("B", File(s.root, "d1/p0.jpg").readText()); assertEquals(1, s.list()[0].pages)
        s.deletePage(s.list()[0], 0)
        assertEquals(0, s.list().size); assertFalse(File(s.root, "d1").exists())
    }

    @Test fun missingFolderDropsDocFromList() {
        val (s, _) = fresh(); mk(s, "d1", 1); mk(s, "d2", 1)
        File(s.root, "d1").deleteRecursively()
        assertEquals(listOf("d2"), s.list().map { it.id })
    }
    @Test fun missingIndexRecoversStoredDocs() {
        val (s, _) = fresh(); mk(s, "d1", 1, "one"); mk(s, "d2", 1)
        File(s.root, "index.json").delete()
        assertEquals(setOf("d1", "d2"), s.list().map { it.id }.toSet())
        assertEquals("one", s.list().first { it.id == "d1" }.name)
    }

    @Test fun swapMissingPageRollsBack() {
        val (s, _) = fresh(); mk(s, "d1", 2)
        s.pageFile("d1", 1).delete()
        assertThrows(java.io.IOException::class.java) { s.swapPages(s.list().single(), 0, 1) }
        assertEquals("x", s.pageFile("d1", 0).readText())
        assertFalse(File(s.root, "d1/tmp.jpg").exists())
        assertEquals(2, s.list().single().pages)
    }

    @Test fun mergeFailedSaveLeavesBothDocuments() {
        val (s, _) = fresh(); mk(s, "d1", 1); mk(s, "d2", 1)
        val a = s.list().first { it.id == "d1" }; val b = s.list().first { it.id == "d2" }
        File(s.root, "index.tmp").mkdir()
        assertThrows(java.io.IOException::class.java) { s.merge(a, b) }
        assertEquals(setOf("d1", "d2"), s.list().map { it.id }.toSet())
        assertFalse(s.pageFile("d1", 1).exists())
        assertTrue(s.pageFile("d2", 0).exists())
    }

    @Test fun pageDeleteFailedSaveRestoresOriginalOrder() {
        val (s, _) = fresh(); mk(s, "d1", 3)
        listOf("A", "B", "C").forEachIndexed { i, v -> s.pageFile("d1", i).writeText(v) }
        File(s.root, "index.tmp").mkdir()
        assertThrows(java.io.IOException::class.java) { s.deletePage(s.list().single(), 0) }
        assertEquals(listOf("A", "B", "C"), (0..2).map { s.pageFile("d1", it).readText() })
        assertEquals(3, s.list().single().pages)
    }

}
