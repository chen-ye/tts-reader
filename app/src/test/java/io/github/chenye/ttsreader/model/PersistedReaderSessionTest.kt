package io.github.chenye.ttsreader.model

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PersistedReaderSessionTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("tts_reader_persist_test").toFile()
        DocumentRepository.resetForTests()
    }

    @After
    fun tearDown() {
        DocumentRepository.resetForTests()
        tempDir.deleteRecursively()
    }

    @Test
    fun activeDocumentStateCachesSegmentsOnceAcrossReadsAndNoticeUpdates() {
        val doc = ExtractedDocument(
            id = "doc-cache",
            title = "Cached Title",
            sourceLabel = "example.com",
            extractionMethod = ExtractionMethod.SHARED_URL,
            blocks = listOf(
                ExtractedBlock(0, "Cached Title", isHeading = true),
                ExtractedBlock(1, "First sentence. Second sentence."),
            ),
        )
        val state = ActiveDocumentState.create(rawDocument = doc, aiCleanEnabled = true)
        val segs1 = state.segments
        val segs2 = state.segments
        assertSame("Repeated segments reads must return cached list instance", segs1, segs2)
        assertEquals(3, segs1.size)

        val noticeUpdated = state.copy(statusBannerMessage = "Notice")
        assertSame("Notice-only copy must preserve cached segments", segs1, noticeUpdated.segments)
    }

    @Test
    fun persistedReaderSessionCodecRoundTripsAndRejectsCorruptJson() {
        val doc = ExtractedDocument(
            id = "doc-123",
            title = "Title with \"quotes\", emoji \uD83D\uDE80 & newline\nline",
            sourceLabel = "Example Blog",
            sourceUrl = "https://example.com/posts/1?a=1&b=2",
            extractionMethod = ExtractionMethod.ACCESSIBILITY_TREE,
            blocks = listOf(
                ExtractedBlock(0, "Heading \\ One", isHeading = true, sourceTag = "h1"),
                ExtractedBlock(1, "Line 1\tTabbed.\nLine 2.", isHeading = false, sourceTag = null),
            ),
            statusNotice = "Minor notice",
            collapsedSectionsDetected = true,
        )
        val session = PersistedReaderSession(
            version = PersistedReaderSession.CURRENT_VERSION,
            document = doc,
            aiFilteredBlockIds = setOf(1, 0),
            aiCleanStatus = AiCleanStatus.APPLIED,
            currentSentenceIndex = 2,
            updatedAtEpochMs = 1_760_000_000_123L,
        )

        val encoded = PersistedReaderSessionCodec.encode(session)
        val decoded = PersistedReaderSessionCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(session.version, decoded!!.version)
        assertEquals(session.document, decoded.document)
        assertEquals(session.aiFilteredBlockIds, decoded.aiFilteredBlockIds)
        assertEquals(session.aiCleanStatus, decoded.aiCleanStatus)
        assertEquals(session.currentSentenceIndex, decoded.currentSentenceIndex)
        assertEquals(session.updatedAtEpochMs, decoded.updatedAtEpochMs)

        // CLEANING status normalizes to IDLE on decode
        val cleaningSession = session.copy(aiCleanStatus = AiCleanStatus.CLEANING, aiFilteredBlockIds = null)
        val decodedCleaning = PersistedReaderSessionCodec.decode(PersistedReaderSessionCodec.encode(cleaningSession))
        assertNotNull(decodedCleaning)
        assertEquals(AiCleanStatus.IDLE, decodedCleaning!!.aiCleanStatus)
        assertNull(decodedCleaning.aiFilteredBlockIds)

        // Corrupt JSON fails safely
        assertNull(PersistedReaderSessionCodec.decode("{not valid json"))
        assertNull(PersistedReaderSessionCodec.decode("{\"version\":99}"))
    }

    @Test
    fun storeSkipsPlaceholdersEnforces512KbCapAndWritesAtomically() {
        val placeholder = ExtractedDocument(
            id = "placeholder",
            title = "https://example.com/loading",
            sourceLabel = "Loading article…",
            sourceUrl = "https://example.com/loading",
            extractionMethod = ExtractionMethod.SHARED_URL,
            blocks = listOf(ExtractedBlock(0, "Fetching article from https://example.com/loading…")),
        )
        assertFalse(
            PersistedReaderSessionStore.writeAtomic(
                tempDir,
                PersistedReaderSession(
                    document = placeholder,
                    aiFilteredBlockIds = null,
                    aiCleanStatus = AiCleanStatus.IDLE,
                    currentSentenceIndex = 0,
                    updatedAtEpochMs = 100L,
                ),
            ),
        )
        assertFalse(File(tempDir, PersistedReaderSessionStore.FILE_NAME).exists())

        // Oversized > 512 KB document is skipped cleanly
        val hugeText = "A".repeat(600 * 1024)
        val oversized = ExtractedDocument(
            id = "huge",
            title = "Huge",
            sourceLabel = "Test",
            extractionMethod = ExtractionMethod.PASTED_TEXT,
            blocks = listOf(ExtractedBlock(0, hugeText)),
        )
        assertFalse(
            PersistedReaderSessionStore.writeAtomic(
                tempDir,
                PersistedReaderSession(
                    document = oversized,
                    aiFilteredBlockIds = null,
                    aiCleanStatus = AiCleanStatus.SKIPPED,
                    currentSentenceIndex = 0,
                    updatedAtEpochMs = 200L,
                ),
            ),
        )
        assertFalse(File(tempDir, PersistedReaderSessionStore.FILE_NAME).exists())

        // Valid write leaves no .tmp behind and reads back cleanly
        val valid = ExtractedDocument(
            id = "valid-1",
            title = "Valid Article",
            sourceLabel = "example.com",
            extractionMethod = ExtractionMethod.SHARED_URL,
            blocks = listOf(
                ExtractedBlock(0, "Boilerplate", isHeading = false),
                ExtractedBlock(1, "First sentence. Second sentence. Third sentence.", isHeading = false),
            ),
        )
        assertTrue(
            PersistedReaderSessionStore.writeAtomic(
                tempDir,
                PersistedReaderSession(
                    document = valid,
                    aiFilteredBlockIds = setOf(1),
                    aiCleanStatus = AiCleanStatus.APPLIED,
                    currentSentenceIndex = 2,
                    updatedAtEpochMs = 300L,
                ),
            ),
        )
        assertTrue(File(tempDir, PersistedReaderSessionStore.FILE_NAME).isFile)
        assertFalse(File(tempDir, PersistedReaderSessionStore.TMP_FILE_NAME).exists())

        // Hydrate into DocumentRepository: idempotent, skips Nano re-run (status=APPLIED), clamps cursor
        assertTrue(DocumentRepository.hydrateFromDir(tempDir, aiCleanEnabled = true))
        val hydratedState = DocumentRepository.state.value
        assertEquals("valid-1", hydratedState.rawDocument?.id)
        assertEquals(AiCleanStatus.APPLIED, hydratedState.aiCleanStatus)
        assertEquals(setOf(1), hydratedState.aiFilteredBlockIds)
        assertEquals(3, hydratedState.segments.size)
        assertEquals(2, hydratedState.restoredSentenceIndex)

        // Second hydration call is a no-op (idempotent)
        assertFalse(DocumentRepository.hydrateFromDir(tempDir, aiCleanEnabled = true))

        // Reset and test SKIPPED status + out-of-range cursor clamping + Nano-off preservation
        DocumentRepository.resetForTests()
        assertTrue(
            PersistedReaderSessionStore.writeAtomic(
                tempDir,
                PersistedReaderSession(
                    document = valid,
                    aiFilteredBlockIds = setOf(1),
                    aiCleanStatus = AiCleanStatus.SKIPPED,
                    currentSentenceIndex = 999,
                    updatedAtEpochMs = 400L,
                ),
            ),
        )
        assertTrue(DocumentRepository.hydrateFromDir(tempDir, aiCleanEnabled = true))
        val skippedState = DocumentRepository.state.value
        assertEquals(AiCleanStatus.SKIPPED, skippedState.aiCleanStatus)
        assertEquals(2, skippedState.restoredSentenceIndex) // clamped to lastIndex=2
    }
}
