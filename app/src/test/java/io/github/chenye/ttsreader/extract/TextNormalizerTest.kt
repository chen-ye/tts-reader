package io.github.chenye.ttsreader.extract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextNormalizerTest {

    @Test
    fun unwrapsMarkdownLinksWithExactOneToOneDisplayOffsets() {
        val display = "Read [the documentation](https://docs.example.com/guide?v=2) carefully"
        val result = TextNormalizer.normalize(display)

        assertEquals("Read the documentation carefully.", result.spokenText)

        // Highlight "documentation" in spokenText -> maps to "documentation" inside displayText
        val spokenStart = result.spokenText.indexOf("documentation")
        val spokenEnd = spokenStart + "documentation".length
        val mapped = result.offsetMapper.mapSpokenSpanToDisplay(spokenStart, spokenEnd)
        assertNotNull(mapped)
        assertEquals("documentation", display.substring(mapped!!.first, mapped.last + 1))

        // Highlight synthetic trailing "." -> pure insertion returns null
        val dotIndex = result.spokenText.lastIndex
        assertNull(result.offsetMapper.mapSpokenRangeToDisplay(dotIndex..dotIndex))
    }

    @Test
    fun stripsPauseAndAudioTagsAndMarkdownFormatting() {
        val display = "### **Important** *notice* on `SEND_GRACE` [short pause] <sigh> <break time=\"200ms\"/> check"
        val result = TextNormalizer.normalize(display)

        assertEquals("Important notice on SEND GRACE check.", result.spokenText)
        assertFalse(result.spokenText.contains("**"))
        assertFalse(result.spokenText.contains("`"))
        assertFalse(result.spokenText.contains("<sigh>"))
        assertFalse(result.spokenText.contains("[short pause]"))

        val noticeStart = result.spokenText.indexOf("notice")
        val mapped = result.offsetMapper.mapSpokenRangeToDisplay(noticeStart until (noticeStart + 6))
        assertNotNull(mapped)
        assertEquals("notice", display.substring(mapped!!.first, mapped.last + 1))
    }

    @Test
    fun expandsIntraIdentifierUnderscoresAndInterwordSlashesWithNullForPureInsertions() {
        val display = "Use foo_bar with A/B testing on 2026/12/04"
        val result = TextNormalizer.normalize(display)

        assertEquals("Use foo bar with A slash B testing on 2026/12/04.", result.spokenText)

        // "foo" and "bar" map cleanly
        val fooStart = result.spokenText.indexOf("foo")
        val fooMapped = result.offsetMapper.mapSpokenSpanToDisplay(fooStart, fooStart + 3)
        assertEquals("foo", display.substring(fooMapped!!.first, fooMapped.last + 1))

        val barStart = result.spokenText.indexOf("bar")
        val barMapped = result.offsetMapper.mapSpokenSpanToDisplay(barStart, barStart + 3)
        assertEquals("bar", display.substring(barMapped!!.first, barMapped.last + 1))

        // "slash" is a pure insertion -> returns null so UI falls back to sentence tint
        val slashStart = result.spokenText.indexOf("slash")
        assertNull(result.offsetMapper.mapSpokenSpanToDisplay(slashStart, slashStart + "slash".length))

        // "B" maps cleanly to 'B'
        val bStart = result.spokenText.indexOf("B testing")
        val bMapped = result.offsetMapper.mapSpokenSpanToDisplay(bStart, bStart + 1)
        assertEquals("B", display.substring(bMapped!!.first, bMapped.last + 1))
    }

    @Test
    fun condensesBareUrlsPreservingHostAndTrailingPunctuation() {
        val display = "Visit https://docs.example.com/v2/reference/index.html?lang=en#top."
        val result = TextNormalizer.normalize(display)

        assertEquals("Visit docs.example.com.", result.spokenText)
        val hostStart = result.spokenText.indexOf("docs.example.com")
        val mapped = result.offsetMapper.mapSpokenSpanToDisplay(hostStart, hostStart + "docs.example.com".length)
        assertNotNull(mapped)
        assertEquals("docs.example.com", display.substring(mapped!!.first, mapped.last + 1))
    }

    @Test
    fun normalizesDashesEllipsesParentheticalsQuotesAndZeroWidthChars() {
        val display = "\u200B“Systems\u00AD—when tuned (like this)—work\u2026 really well” (2026) and end..."
        val result = TextNormalizer.normalize(display)

        assertEquals("\"Systems, when tuned, like this, work, really well\" (2026) and end.", result.spokenText)
        assertFalse(result.spokenText.contains('\u200B'))
        assertFalse(result.spokenText.contains('\u00AD'))

        val tunedStart = result.spokenText.indexOf("tuned")
        val mapped = result.offsetMapper.mapSpokenSpanToDisplay(tunedStart, tunedStart + 5)
        assertNotNull(mapped)
        assertEquals("tuned", display.substring(mapped!!.first, mapped.last + 1))
    }

    @Test
    fun normalizesAllCapsHeadingsKeepingShortAcronymsAndFullwidthCjkPunctuation() {
        val heading = "SYSTEM OVERVIEW FOR NASA API"
        val headingNorm = TextNormalizer.normalize(heading, isHeading = true)
        assertEquals("System overview for NASA API.", headingNorm.spokenText)

        val nasaStart = headingNorm.spokenText.indexOf("NASA")
        val nasaMapped = headingNorm.offsetMapper.mapSpokenSpanToDisplay(nasaStart, nasaStart + 4)
        assertEquals("NASA", heading.substring(nasaMapped!!.first, nasaMapped.last + 1))

        val cjk = "你好，世界（测试）！"
        val cjkNorm = TextNormalizer.normalize(cjk)
        assertEquals("你好,世界(测试)!", cjkNorm.spokenText)
    }

    @Test
    fun handlesEmptyAndOutOfBoundsRangesSafely() {
        val empty = TextNormalizer.normalize("   ")
        assertEquals("", empty.spokenText)
        assertNull(empty.offsetMapper.mapSpokenRangeToDisplay(0..2))

        val nonEmpty = TextNormalizer.normalize("Hello")
        assertEquals("Hello.", nonEmpty.spokenText)
        assertNull(nonEmpty.offsetMapper.mapSpokenRangeToDisplay(10..12))
        assertEquals(0..4, nonEmpty.offsetMapper.mapSpokenRangeToDisplay(0..5))
    }
}
