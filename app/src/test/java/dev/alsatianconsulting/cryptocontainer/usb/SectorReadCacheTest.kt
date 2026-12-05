package dev.alsatianconsulting.cryptocontainer.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class SectorReadCacheTest {
    private val bs = 512
    private val total = 5000L

    @Test fun randomReadsAndWritesStayCoherent() {
        val disk = ByteArray((total * bs).toInt()).also { Random(1).nextBytes(it) }
        val cache = SectorReadCache(bs, total, chunkBytes = 16 * 1024, maxBytes = 64 * 1024) { lba, c ->
            disk.copyOfRange((lba * bs).toInt(), ((lba + c) * bs).toInt())
        }
        val rnd = Random(42)
        repeat(20000) {
            val lba = rnd.nextInt(total.toInt()).toLong()
            val cnt = 1 + rnd.nextInt(minOf(80, (total - lba).toInt()))
            if (rnd.nextInt(5) == 0) {
                val data = ByteArray(cnt * bs).also(rnd::nextBytes)
                System.arraycopy(data, 0, disk, (lba * bs).toInt(), data.size)
                cache.onWrite(lba, data)
            } else {
                assertArrayEquals(disk.copyOfRange((lba * bs).toInt(), ((lba + cnt) * bs).toInt()), cache.read(lba, cnt))
            }
        }
        assertNull(cache.read(total - 1, 2))
        assertNull(cache.read(-1, 1))
    }

    @Test fun smallSequentialReadsAreAmortised() {
        var loads = 0
        val cache = SectorReadCache(bs, total) { _, c -> loads++; ByteArray(c * bs) }
        for (s in 0 until 256L) cache.read(s, 1)
        assertTrue("loads=$loads", loads <= 2)
    }
}
