package com.aitts.v2.reader

import com.aitts.v2.reader.model.ReaderFontFamily
import com.aitts.v2.reader.model.ReaderImageFilter
import com.aitts.v2.reader.model.ReaderSettings
import com.aitts.v2.reader.model.ReaderTextAlign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.readium.r2.navigator.preferences.ReadingProgression

class ReadiumCssOverrideInjectorTest {

    @Test
    fun `override css enforces generic typography and avoids hardcoded sample classes or svg height break`() {
        val settings = ReaderSettings(
            fontFamily = ReaderFontFamily.SERIF,
            fontWeight = 600,
            letterSpacingEm = 0.12f,
            wordSpacingEm = 0.25f,
            paragraphIndentEm = 2f,
            paragraphSpacingDp = 16f,
            textAlign = ReaderTextAlign.JUSTIFY,
            hyphens = true,
            verticalText = false,
            nightImageFilter = ReaderImageFilter.DARKEN,
            publisherStyles = false
        )
        val css = ReadiumCssOverrideInjector.buildOverrideCss(
            settings = settings,
            resolvedTextHex = "#E6DFD3",
            resolvedBgHex = "#181614",
            hasCustomFont = true
        )
        assertTrue(css.contains("font-weight: 600 !important"))
        assertTrue(css.contains("AiTtsCustomFont"))
        assertTrue(css.contains("letter-spacing: 0.12em !important"))
        assertTrue(css.contains("text-indent: 2.0em !important"))
        assertTrue(css.contains("background-color: transparent !important"))
        assertFalse(css.contains(".hanging-punc"))
        assertFalse(css.contains(".label-logo"))
        assertFalse(css.contains(".vrtl"))
        assertFalse(css.contains(".hltr"))
        assertFalse(css.contains("svg image { max-width: 100% !important; height: auto"))
        assertTrue(css.contains("svg { max-width: 100% !important; max-height: 95vh !important; }"))
    }

    @Test
    fun `publisherStyles preserves publisher rules while dark theme protects contrast`() {
        val settings = ReaderSettings(
            fontWeight = 400,
            letterSpacingEm = 0.20f,
            publisherStyles = true,
            nightImageFilter = ReaderImageFilter.INVERT
        )
        val css = ReadiumCssOverrideInjector.buildOverrideCss(
            settings = settings,
            resolvedTextHex = "#FAF8F4",
            resolvedBgHex = "#111111",
            hasCustomFont = false
        )
        assertFalse(css.contains("font-weight:"))
        assertFalse(css.contains("font-family:"))
        assertFalse(css.contains("letter-spacing:"))
        assertTrue(css.contains("writing-mode: horizontal-tb !important"))
        assertTrue(css.contains("invert(100%) !important"))
        assertTrue(css.contains("background-color: transparent !important"))
    }

    @Test
    fun `inject script performs generic computed writing-mode normalization and ReadingProgression respects fixed RTL`() {
        val horizJs = ReadiumCssOverrideInjector.buildInjectScript(
            css = "body { color: #111; }",
            hasCustomFont = false,
            fontToken = "",
            scriptConvertMode = 0,
            verticalText = false
        )
        assertTrue(horizJs.contains("st.textContent !== nextCss"))
        assertTrue(horizJs.contains("window.getComputedStyle"))
        assertTrue(horizJs.contains("cs.writingMode"))
        assertFalse(horizJs.contains(".vrtl"))
        assertFalse(horizJs.contains(".hltr"))

        assertEquals(ReadingProgression.LTR, ReadiumEngine.resolveAutoReadingProgression(verticalText = false, languageCode = "ja", isFixedLayoutRtl = false))
        assertEquals(ReadingProgression.RTL, ReadiumEngine.resolveAutoReadingProgression(verticalText = false, languageCode = "ja", isFixedLayoutRtl = true))
        assertEquals(ReadingProgression.RTL, ReadiumEngine.resolveAutoReadingProgression(verticalText = true, languageCode = "zh-CN", isFixedLayoutRtl = false))
    }
}
