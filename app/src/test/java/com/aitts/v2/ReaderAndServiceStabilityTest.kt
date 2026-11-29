package com.aitts.v2

import com.aitts.v2.reader.ReaderTtsQueueHelper
import com.aitts.v2.reader.SavedTtsBookmark
import com.aitts.v2.service.mapSystemTtsScale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReaderAndServiceStabilityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `mapSystemTtsScale uses standard percentage scale across whole range`() {
        assertEquals(0.25f, mapSystemTtsScale(25, 0.25f, 3.0f), 0.001f)
        assertEquals(0.50f, mapSystemTtsScale(50, 0.25f, 3.0f), 0.001f)
        assertEquals(1.00f, mapSystemTtsScale(100, 0.25f, 3.0f), 0.001f)
        assertEquals(1.00f, mapSystemTtsScale(0, 0.25f, 3.0f), 0.001f)
        assertEquals(1.50f, mapSystemTtsScale(150, 0.25f, 3.0f), 0.001f)
        assertEquals(3.00f, mapSystemTtsScale(450, 0.25f, 3.0f), 0.001f)
    }

    @Test
    fun `prunePlayedQueue retains rewind window and remaps prefetched indices`() {
        val queue = (0 until 30).map { "chunk_$it" }.toMutableList()
        val earlyTask = CompletableDeferred<String>()
        val keptTask26 = CompletableDeferred("chunk_26")
        val keptTask27 = CompletableDeferred("chunk_27")
        val prefetched: MutableMap<Int, Deferred<String>> = hashMapOf(
            2 to earlyTask,
            26 to keptTask26,
            27 to keptTask27
        )

        val newCursor = ReaderTtsQueueHelper.prunePlayedQueue(queue, cursor = 25, prefetched = prefetched, rewindWindow = 20)

        assertEquals(20, newCursor)
        assertEquals(25, queue.size)
        assertEquals("chunk_5", queue.first())
        assertEquals("chunk_25", queue[newCursor])
        assertTrue(earlyTask.isCancelled)
        assertNull(prefetched[2])
        assertEquals(keptTask26, prefetched[21])
        assertEquals(keptTask27, prefetched[22])
    }

    @Test
    fun `ReaderTtsQueueHelper saves loads and clears bookmark atomically`() {
        val file = File(tempFolder.newFolder("books"), "last_tts_session.json")
        val mark = SavedTtsBookmark(
            bookId = "book-1",
            chapterIndex = 4,
            blockIndex = 19,
            chapterTitle = "第四章",
            updatedAt = 123456L
        )
        ReaderTtsQueueHelper.saveBookmark(file, mark)
        assertEquals(mark, ReaderTtsQueueHelper.loadBookmark(file))

        ReaderTtsQueueHelper.clearBookmark(file)
        assertNull(ReaderTtsQueueHelper.loadBookmark(file))
    }
}
