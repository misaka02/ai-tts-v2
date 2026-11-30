package com.aitts.v2

import com.aitts.v2.model.BackupPayload
import com.aitts.v2.model.GlobalSettings
import com.aitts.v2.reader.ReaderDialogueSplitter
import com.aitts.v2.reader.ReaderTtsState
import com.aitts.v2.reader.ReadiumEngine
import com.aitts.v2.reader.model.ReaderSettings
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.readium.r2.navigator.preferences.ReadingProgression

class Stage3FeaturesTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `dialogue splitter separates narration and Japanese or Chinese quotes accurately`() {
        val mixed = "神野铭皱起眉头，「这是从时间底层传来的信号，」她说道，“而且还在持续增强。”"
        val segs = ReaderDialogueSplitter.splitDialogueSegments(mixed)
        assertEquals(4, segs.size)
        assertEquals("神野铭皱起眉头，" to false, segs[0])
        assertEquals("「这是从时间底层传来的信号，」" to true, segs[1])
        assertEquals("她说道，" to false, segs[2])
        assertEquals("“而且还在持续增强。”" to true, segs[3])

        val unclosed = "没有闭合引号的旁白 「这段不算对白"
        val fallback = ReaderDialogueSplitter.splitDialogueSegments(unclosed)
        assertEquals(listOf(unclosed to false), fallback)
    }

    @Test
    fun `backup payload v4 includes reader and library metadata while decoding v3 cleanly`() {
        val rsJson = json.encodeToString(ReaderSettings(fontSizeSp = 22f, ttsDialogueSplitEnabled = true))
        val v4 = BackupPayload(
            settings = GlobalSettings(globalSpeed = 1.25f),
            providers = emptyList(),
            rules = emptyList(),
            readerSettingsJson = rsJson,
            libraryMetadataJson = "[]"
        )
        val decodedV4 = json.decodeFromString<BackupPayload>(json.encodeToString(v4))
        assertEquals(4, decodedV4.version)
        assertEquals(rsJson, decodedV4.readerSettingsJson)
        assertEquals("[]", decodedV4.libraryMetadataJson)

        val legacyV3Json = """{"version":3,"settings":{},"providers":[],"rules":[]}"""
        val decodedV3 = json.decodeFromString<BackupPayload>(legacyV3Json)
        assertEquals(3, decodedV3.version)
        assertNull(decodedV3.readerSettingsJson)
        assertNull(decodedV3.libraryMetadataJson)
    }

    @Test
    fun `auto reading progression uses LTR for horizontal CJK and RTL for vertical or Arabic`() {
        assertEquals(ReadingProgression.LTR, ReadiumEngine.resolveAutoReadingProgression(false, "zh-CN"))
        assertEquals(ReadingProgression.LTR, ReadiumEngine.resolveAutoReadingProgression(false, "ja"))
        assertEquals(ReadingProgression.RTL, ReadiumEngine.resolveAutoReadingProgression(true, "ja"))
        assertEquals(ReadingProgression.RTL, ReadiumEngine.resolveAutoReadingProgression(false, "ar"))
    }

    @Test
    fun `reader tts state tracks audio focus pause flag`() {
        val pausedFocus = ReaderTtsState(isPaused = true, pausedByAudioFocus = true)
        assertTrue(pausedFocus.isSessionActive)
        assertTrue(pausedFocus.pausedByAudioFocus)

        val defaultState = ReaderTtsState()
        assertFalse(defaultState.pausedByAudioFocus)
    }
}
