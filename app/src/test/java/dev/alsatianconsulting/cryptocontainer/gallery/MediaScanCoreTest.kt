package dev.alsatianconsulting.cryptocontainer.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaScanCoreTest {
    private class FakeFs(val tree: Map<String, List<VolEntry>>, val bad: Set<String> = emptySet()) : VolumeReader {
        override fun listDetailed(path: String) = if (path in bad) null else tree[path]
        override fun fileSize(path: String) = 0L
        override fun readRange(path: String, offset: Long, dst: ByteArray, dstOffset: Int, length: Int) = 0
    }

    private fun fs() = FakeFs(
        mapOf(
            "/" to listOf(
                VolEntry("DCIM", true, 0, 0), VolEntry("\$RECYCLE.BIN", true, 0, 0),
                VolEntry("a.jpg", false, 10, 5), VolEntry("empty.jpg", false, 0, 5),
                VolEntry("doc.pdf", false, 9, 1), VolEntry("System Volume Information", true, 0, 0),
                VolEntry("broken", true, 0, 0)
            ),
            "/DCIM" to listOf(VolEntry("v.mp4", false, 99, 7), VolEntry("sub", true, 0, 0), VolEntry("._v.mp4", false, 4, 1)),
            "/DCIM/sub" to listOf(VolEntry("b.png", false, 3, 9)),
            "\$RECYCLE.BIN" to listOf(VolEntry("x.jpg", false, 1, 1))
        ),
        bad = setOf("/broken")
    )

    @Test fun findsMediaAndSkipsJunk() {
        val got = ArrayList<MediaItem>()
        val r = MediaScanCore(fs(), { false }).scan({ got.addAll(it) }, { _, _ -> })
        assertEquals(listOf("/DCIM/sub/b.png", "/DCIM/v.mp4", "/a.jpg"), got.map { it.path }.sorted())
        assertEquals(1, r.unreadableDirs)
        assertEquals(3, r.found)
        assertEquals("/DCIM", got.first { it.path == "/DCIM/v.mp4" }.folder)
    }

    @Test fun cancellationStopsScan() {
        var calls = 0
        val r = MediaScanCore(fs(), { calls++ > 0 }).scan({}, { _, _ -> })
        assertTrue(r.cancelled)
    }

    @Test fun parsesNativeEntries() {
        assertEquals(VolEntry("IMG 1.jpg", false, 123, 1700000000), parseDetailedEntry("f\t123\t1700000000\tIMG 1.jpg"))
        assertEquals("a\tb", parseDetailedEntry("f\t1\t2\ta\tb")!!.name)
        assertNull(parseDetailedEntry("x\t1\t2\tn"))
        assertNull(parseDetailedEntry("f\t1\t2"))
    }

    @Test fun classifiesMedia() {
        assertEquals(MediaKind.IMAGE, MediaTypes.classify("A.JPG"))
        assertEquals(MediaKind.VIDEO, MediaTypes.classify("clip.MKV"))
        assertNull(MediaTypes.classify("._IMG_1.jpg"))
        assertNull(MediaTypes.classify("notes.txt"))
    }
}
