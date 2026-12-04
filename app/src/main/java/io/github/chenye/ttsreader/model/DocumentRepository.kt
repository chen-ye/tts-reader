package io.github.chenye.ttsreader.model

import android.content.Context
import io.github.chenye.ttsreader.extract.SentenceSplitter
import io.github.chenye.ttsreader.storage.ReaderPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

data class ActiveDocumentState(
    val rawDocument: ExtractedDocument? = null,
    val aiFilteredBlockIds: Set<Int>? = null,
    val aiCleanEnabled: Boolean = true,
    val aiCleanStatus: AiCleanStatus = AiCleanStatus.IDLE,
    val statusBannerMessage: String? = null,
    val pendingAutoPlayToken: Long = 0L,
    val restoredSentenceIndex: Int = 0,
    val activeDocument: ExtractedDocument? = computeActiveDocument(
        rawDocument = rawDocument,
        aiFilteredBlockIds = aiFilteredBlockIds,
        aiCleanEnabled = aiCleanEnabled,
    ),
    val segments: List<SentenceSegment> = activeDocument?.let { SentenceSplitter.splitBlocks(it.blocks) } ?: emptyList(),
) {
    companion object {
        fun computeActiveDocument(
            rawDocument: ExtractedDocument?,
            aiFilteredBlockIds: Set<Int>?,
            aiCleanEnabled: Boolean,
        ): ExtractedDocument? {
            val raw = rawDocument ?: return null
            if (!aiCleanEnabled) return raw
            val kept = aiFilteredBlockIds ?: return raw
            val filtered = raw.blocks.filter { it.id in kept }
            return if (filtered.isEmpty()) raw else raw.copy(blocks = filtered)
        }

        fun create(
            rawDocument: ExtractedDocument? = null,
            aiFilteredBlockIds: Set<Int>? = null,
            aiCleanEnabled: Boolean = true,
            aiCleanStatus: AiCleanStatus = AiCleanStatus.IDLE,
            statusBannerMessage: String? = null,
            pendingAutoPlayToken: Long = 0L,
            restoredSentenceIndex: Int = 0,
        ): ActiveDocumentState {
            val active = computeActiveDocument(rawDocument, aiFilteredBlockIds, aiCleanEnabled)
            val segs = active?.let { SentenceSplitter.splitBlocks(it.blocks) } ?: emptyList()
            val clamped = if (segs.isEmpty()) 0 else restoredSentenceIndex.coerceIn(0, segs.lastIndex)
            return ActiveDocumentState(
                rawDocument = rawDocument,
                aiFilteredBlockIds = aiFilteredBlockIds,
                aiCleanEnabled = aiCleanEnabled,
                aiCleanStatus = aiCleanStatus,
                statusBannerMessage = statusBannerMessage,
                pendingAutoPlayToken = pendingAutoPlayToken,
                restoredSentenceIndex = clamped,
                activeDocument = active,
                segments = segs,
            )
        }
    }
}

data class PersistedReaderSession(
    val version: Int = CURRENT_VERSION,
    val document: ExtractedDocument,
    val aiFilteredBlockIds: Set<Int>?,
    val aiCleanStatus: AiCleanStatus,
    val currentSentenceIndex: Int,
    val updatedAtEpochMs: Long,
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

object PersistedReaderSessionStore {
    const val FILE_NAME = "active_document_v1.json"
    const val TMP_FILE_NAME = "active_document_v1.json.tmp"
    const val MAX_FILE_BYTES = 512 * 1024

    fun isTransientPlaceholder(document: ExtractedDocument?): Boolean {
        if (document == null) return true
        return document.extractionMethod == ExtractionMethod.SHARED_URL &&
            document.sourceLabel == "Loading article…"
    }

    fun writeAtomic(filesDir: File, session: PersistedReaderSession): Boolean {
        if (isTransientPlaceholder(session.document) || session.document.blocks.isEmpty()) {
            return false
        }
        val normalizedStatus = if (session.aiCleanStatus == AiCleanStatus.CLEANING) {
            AiCleanStatus.IDLE
        } else {
            session.aiCleanStatus
        }
        val normalizedSession = session.copy(
            version = PersistedReaderSession.CURRENT_VERSION,
            aiCleanStatus = normalizedStatus,
            currentSentenceIndex = session.currentSentenceIndex.coerceAtLeast(0),
        )
        val encodedBytes = PersistedReaderSessionCodec.encode(normalizedSession).toByteArray(Charsets.UTF_8)
        if (encodedBytes.size > MAX_FILE_BYTES) {
            return false
        }
        if (!filesDir.exists()) {
            filesDir.mkdirs()
        }
        val tmpFile = File(filesDir, TMP_FILE_NAME)
        val targetFile = File(filesDir, FILE_NAME)
        return runCatching {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(encodedBytes)
                fos.flush()
                runCatching { fos.fd.sync() }.let { }
            }
            if (!tmpFile.renameTo(targetFile)) {
                if (targetFile.exists()) {
                    targetFile.delete()
                }
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.delete()
                    return false
                }
            }
            true
        }.getOrElse {
            runCatching { tmpFile.delete() }.let { }
            false
        }
    }

    fun read(filesDir: File): PersistedReaderSession? {
        val targetFile = File(filesDir, FILE_NAME)
        if (!targetFile.isFile) return null
        val len = targetFile.length()
        if (len <= 0L || len > MAX_FILE_BYTES.toLong()) return null
        val raw = runCatching { targetFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        return PersistedReaderSessionCodec.decode(raw)
    }
}

internal object PersistedReaderSessionCodec {
    fun encode(session: PersistedReaderSession): String {
        val sb = StringBuilder(2048)
        sb.append('{')
        sb.append("\"version\":").append(session.version)
        sb.append(",\"document\":")
        appendDocument(sb, session.document)
        sb.append(",\"aiFilteredBlockIds\":")
        if (session.aiFilteredBlockIds == null) {
            sb.append("null")
        } else {
            sb.append('[')
            session.aiFilteredBlockIds.sorted().forEachIndexed { idx, id ->
                if (idx > 0) sb.append(',')
                sb.append(id)
            }
            sb.append(']')
        }
        sb.append(",\"aiCleanStatus\":")
        appendJsonString(sb, session.aiCleanStatus.name)
        sb.append(",\"currentSentenceIndex\":").append(session.currentSentenceIndex)
        sb.append(",\"updatedAtEpochMs\":").append(session.updatedAtEpochMs)
        sb.append('}')
        return sb.toString()
    }

    fun decode(raw: String): PersistedReaderSession? {
        val parsed = runCatching { JsonReader(raw).readValue() }.getOrNull() as? Map<*, *> ?: return null
        val version = (parsed["version"] as? Number)?.toInt() ?: return null
        if (version != PersistedReaderSession.CURRENT_VERSION) return null

        val docMap = parsed["document"] as? Map<*, *> ?: return null
        val doc = decodeDocument(docMap) ?: return null

        val keptIds = when (val rawIds = parsed["aiFilteredBlockIds"]) {
            null -> null
            is List<*> -> {
                val out = LinkedHashSet<Int>(rawIds.size)
                for (item in rawIds) {
                    val num = item as? Number ?: return null
                    out += num.toInt()
                }
                out
            }
            else -> return null
        }

        val statusStr = parsed["aiCleanStatus"] as? String ?: return null
        val rawStatus = runCatching { AiCleanStatus.valueOf(statusStr) }.getOrNull() ?: AiCleanStatus.IDLE
        val status = if (rawStatus == AiCleanStatus.CLEANING) AiCleanStatus.IDLE else rawStatus

        val sentenceIdx = (parsed["currentSentenceIndex"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
        val updatedAt = (parsed["updatedAtEpochMs"] as? Number)?.toLong() ?: 0L

        return PersistedReaderSession(
            version = version,
            document = doc,
            aiFilteredBlockIds = keptIds,
            aiCleanStatus = status,
            currentSentenceIndex = sentenceIdx,
            updatedAtEpochMs = updatedAt,
        )
    }

    private fun appendDocument(sb: StringBuilder, doc: ExtractedDocument) {
        sb.append('{')
        sb.append("\"id\":"); appendJsonString(sb, doc.id)
        sb.append(",\"title\":"); appendJsonString(sb, doc.title)
        sb.append(",\"sourceLabel\":"); appendJsonString(sb, doc.sourceLabel)
        sb.append(",\"sourceUrl\":"); appendNullableJsonString(sb, doc.sourceUrl)
        sb.append(",\"extractionMethod\":"); appendJsonString(sb, doc.extractionMethod.name)
        sb.append(",\"blocks\":[")
        doc.blocks.forEachIndexed { idx, block ->
            if (idx > 0) sb.append(',')
            sb.append('{')
            sb.append("\"id\":").append(block.id)
            sb.append(",\"text\":"); appendJsonString(sb, block.text)
            sb.append(",\"isHeading\":").append(block.isHeading)
            sb.append(",\"sourceTag\":"); appendNullableJsonString(sb, block.sourceTag)
            sb.append('}')
        }
        sb.append(']')
        sb.append(",\"statusNotice\":"); appendNullableJsonString(sb, doc.statusNotice)
        sb.append(",\"collapsedSectionsDetected\":").append(doc.collapsedSectionsDetected)
        sb.append('}')
    }

    private fun decodeDocument(map: Map<*, *>): ExtractedDocument? {
        val id = map["id"] as? String ?: return null
        val title = map["title"] as? String ?: return null
        val sourceLabel = map["sourceLabel"] as? String ?: return null
        val sourceUrl = map["sourceUrl"] as? String
        val methodStr = map["extractionMethod"] as? String ?: return null
        val method = runCatching { ExtractionMethod.valueOf(methodStr) }.getOrNull() ?: return null
        val rawBlocks = map["blocks"] as? List<*> ?: return null
        val blocks = ArrayList<ExtractedBlock>(rawBlocks.size)
        for (item in rawBlocks) {
            val bMap = item as? Map<*, *> ?: return null
            val bId = (bMap["id"] as? Number)?.toInt() ?: return null
            val bText = bMap["text"] as? String ?: return null
            val bHeading = bMap["isHeading"] as? Boolean ?: false
            val bTag = bMap["sourceTag"] as? String
            blocks += ExtractedBlock(
                id = bId,
                text = bText,
                isHeading = bHeading,
                sourceTag = bTag,
            )
        }
        val statusNotice = map["statusNotice"] as? String
        val collapsed = map["collapsedSectionsDetected"] as? Boolean ?: false
        return ExtractedDocument(
            id = id,
            title = title,
            sourceLabel = sourceLabel,
            sourceUrl = sourceUrl,
            extractionMethod = method,
            blocks = blocks,
            statusNotice = statusNotice,
            collapsedSectionsDetected = collapsed,
        )
    }

    private fun appendNullableJsonString(sb: StringBuilder, value: String?) {
        if (value == null) sb.append("null") else appendJsonString(sb, value)
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                    sb.append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private class JsonReader(private val input: String) {
        private var pos = 0

        fun readValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) error("Unexpected EOF")
            return when (val ch = input[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't', 'f' -> readBoolean()
                'n' -> readNull()
                '-', in '0'..'9' -> readNumber()
                else -> error("Unexpected char '$ch' at $pos")
            }
        }

        private fun readObject(): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                expect(':')
                val value = readValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list += readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) error("Unterminated escape")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) error("Invalid unicode escape")
                                val hex = input.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            error("Unterminated string")
        }

        private fun readBoolean(): Boolean {
            return if (input.startsWith("true", pos)) {
                pos += 4
                true
            } else if (input.startsWith("false", pos)) {
                pos += 5
                false
            } else {
                error("Invalid boolean at $pos")
            }
        }

        private fun readNull(): Any? {
            if (input.startsWith("null", pos)) {
                pos += 4
                return null
            }
            error("Invalid null at $pos")
        }

        private fun readNumber(): Number {
            val start = pos
            if (input[pos] == '-') pos++
            while (pos < input.length && input[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val token = input.substring(start, pos)
            return if (isFloat) {
                token.toDouble()
            } else {
                token.toLong()
            }
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos] in " \t\r\n") {
                pos++
            }
        }

        private fun peek(): Char {
            if (pos >= input.length) error("Unexpected EOF")
            return input[pos]
        }

        private fun expect(expected: Char) {
            if (pos >= input.length || input[pos] != expected) {
                error("Expected '$expected' at $pos")
            }
            pos++
        }
    }
}

object DocumentRepository {
    private val stateLock = Any()
    private val hydrated = AtomicBoolean(false)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val persistenceDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val persistenceScope = CoroutineScope(SupervisorJob() + persistenceDispatcher)

    @Volatile
    private var persistenceDir: File? = null

    @Volatile
    private var lastCursorSentenceIndex: Int = 0

    private data class FlushedSnapshotKey(
        val docId: String,
        val aiFilteredBlockIds: Set<Int>?,
        val aiCleanStatus: AiCleanStatus,
        val currentSentenceIndex: Int,
    )

    private var lastFlushedKey: FlushedSnapshotKey? = null

    private val _state = MutableStateFlow(ActiveDocumentState())
    val state: StateFlow<ActiveDocumentState> = _state.asStateFlow()

    fun ensureHydrated(context: Context) {
        val appContext = context.applicationContext
        val dir = appContext.filesDir
        val aiCleanEnabled = ReaderPreferences.getInstance(appContext).settings.value.aiCleanEnabled
        hydrateFromDir(dir, aiCleanEnabled)
    }

    internal fun hydrateFromDir(filesDir: File, aiCleanEnabled: Boolean): Boolean {
        synchronized(stateLock) {
            persistenceDir = filesDir
            if (!hydrated.compareAndSet(false, true)) {
                return false
            }
            // Do not clobber a document already published in this process before hydration ran.
            if (_state.value.rawDocument != null) {
                return false
            }
        }

        val session = PersistedReaderSessionStore.read(filesDir) ?: return false
        synchronized(stateLock) {
            if (_state.value.rawDocument != null) {
                return false
            }
            val effectiveStatus = when {
                !aiCleanEnabled -> AiCleanStatus.DISABLED
                session.aiCleanStatus == AiCleanStatus.DISABLED -> {
                    if (session.aiFilteredBlockIds != null) AiCleanStatus.APPLIED else AiCleanStatus.IDLE
                }
                else -> session.aiCleanStatus
            }
            val restoredState = ActiveDocumentState.create(
                rawDocument = session.document,
                aiFilteredBlockIds = session.aiFilteredBlockIds,
                aiCleanEnabled = aiCleanEnabled,
                aiCleanStatus = effectiveStatus,
                statusBannerMessage = null,
                pendingAutoPlayToken = 0L,
                restoredSentenceIndex = session.currentSentenceIndex,
            )
            lastCursorSentenceIndex = restoredState.restoredSentenceIndex
            lastFlushedKey = FlushedSnapshotKey(
                docId = session.document.id,
                aiFilteredBlockIds = session.aiFilteredBlockIds,
                aiCleanStatus = effectiveStatus,
                currentSentenceIndex = restoredState.restoredSentenceIndex,
            )
            _state.value = restoredState
            return true
        }
    }

    fun publishDocument(
        document: ExtractedDocument,
        aiCleanEnabled: Boolean,
        autoPlay: Boolean = false,
        notice: String? = document.statusNotice,
    ) {
        val toPersist: PersistedReaderSession?
        synchronized(stateLock) {
            hydrated.set(true)
            val current = _state.value
            val nextState = ActiveDocumentState.create(
                rawDocument = document,
                aiFilteredBlockIds = null,
                aiCleanEnabled = aiCleanEnabled,
                aiCleanStatus = if (aiCleanEnabled) AiCleanStatus.IDLE else AiCleanStatus.DISABLED,
                statusBannerMessage = notice,
                pendingAutoPlayToken = if (autoPlay) current.pendingAutoPlayToken + 1L else current.pendingAutoPlayToken,
                restoredSentenceIndex = 0,
            )
            lastCursorSentenceIndex = 0
            _state.value = nextState
            toPersist = buildPersistableSessionLocked(nextState, 0)
        }
        enqueuePersist(toPersist, force = true)
    }

    fun updateAiCleanState(
        documentId: String,
        status: AiCleanStatus,
        keptBlockIds: Set<Int>? = null,
    ) {
        val toPersist: PersistedReaderSession?
        synchronized(stateLock) {
            val current = _state.value
            if (current.rawDocument?.id != documentId) return
            val nextKept = keptBlockIds ?: current.aiFilteredBlockIds
            val nextActiveDoc = ActiveDocumentState.computeActiveDocument(
                rawDocument = current.rawDocument,
                aiFilteredBlockIds = nextKept,
                aiCleanEnabled = current.aiCleanEnabled,
            )
            val nextSegments = if (nextActiveDoc?.blocks == current.activeDocument?.blocks) {
                current.segments
            } else {
                nextActiveDoc?.let { SentenceSplitter.splitBlocks(it.blocks) } ?: emptyList()
            }
            val clampedCursor = if (nextSegments.isEmpty()) 0 else lastCursorSentenceIndex.coerceIn(0, nextSegments.lastIndex)
            lastCursorSentenceIndex = clampedCursor
            val nextState = current.copy(
                aiFilteredBlockIds = nextKept,
                aiCleanStatus = status,
                restoredSentenceIndex = clampedCursor,
                activeDocument = nextActiveDoc,
                segments = nextSegments,
            )
            _state.value = nextState
            toPersist = if (status == AiCleanStatus.CLEANING) {
                null
            } else {
                buildPersistableSessionLocked(nextState, clampedCursor)
            }
        }
        enqueuePersist(toPersist, force = false)
    }

    fun setAiCleanEnabled(enabled: Boolean) {
        val toPersist: PersistedReaderSession?
        synchronized(stateLock) {
            val current = _state.value
            val nextStatus = when {
                !enabled -> AiCleanStatus.DISABLED
                current.aiFilteredBlockIds != null -> AiCleanStatus.APPLIED
                current.aiCleanStatus == AiCleanStatus.UNAVAILABLE -> AiCleanStatus.UNAVAILABLE
                else -> AiCleanStatus.IDLE
            }
            val nextActiveDoc = ActiveDocumentState.computeActiveDocument(
                rawDocument = current.rawDocument,
                aiFilteredBlockIds = current.aiFilteredBlockIds,
                aiCleanEnabled = enabled,
            )
            val nextSegments = if (nextActiveDoc?.blocks == current.activeDocument?.blocks) {
                current.segments
            } else {
                nextActiveDoc?.let { SentenceSplitter.splitBlocks(it.blocks) } ?: emptyList()
            }
            val clampedCursor = if (nextSegments.isEmpty()) 0 else lastCursorSentenceIndex.coerceIn(0, nextSegments.lastIndex)
            lastCursorSentenceIndex = clampedCursor
            val nextState = current.copy(
                aiCleanEnabled = enabled,
                aiCleanStatus = nextStatus,
                restoredSentenceIndex = clampedCursor,
                activeDocument = nextActiveDoc,
                segments = nextSegments,
            )
            _state.value = nextState
            toPersist = buildPersistableSessionLocked(nextState, clampedCursor)
        }
        enqueuePersist(toPersist, force = false)
    }

    fun publishNotice(message: String?) {
        synchronized(stateLock) {
            val current = _state.value
            _state.value = current.copy(statusBannerMessage = message)
        }
    }

    fun updatePlaybackCursor(documentId: String?, sentenceIndex: Int) {
        synchronized(stateLock) {
            val current = _state.value
            val activeId = current.rawDocument?.id ?: return
            if (documentId != null && documentId != activeId) return
            val clamped = if (current.segments.isEmpty()) 0 else sentenceIndex.coerceIn(0, current.segments.lastIndex)
            lastCursorSentenceIndex = clamped
        }
    }

    fun flushPlaybackCursor(
        context: Context? = null,
        documentId: String? = null,
        sentenceIndex: Int? = null,
        force: Boolean = false,
    ) {
        val toPersist: PersistedReaderSession?
        synchronized(stateLock) {
            if (persistenceDir == null && context != null) {
                persistenceDir = context.applicationContext.filesDir
            }
            val current = _state.value
            val doc = current.rawDocument ?: return
            if (documentId != null && documentId != doc.id) return
            val rawIndex = sentenceIndex ?: lastCursorSentenceIndex
            val clamped = if (current.segments.isEmpty()) 0 else rawIndex.coerceIn(0, current.segments.lastIndex)
            lastCursorSentenceIndex = clamped
            if (current.restoredSentenceIndex != clamped) {
                _state.value = current.copy(restoredSentenceIndex = clamped)
            }
            toPersist = buildPersistableSessionLocked(_state.value, clamped)
        }
        enqueuePersist(toPersist, force = force)
    }

    internal fun resetForTests() {
        synchronized(stateLock) {
            hydrated.set(false)
            persistenceDir = null
            lastCursorSentenceIndex = 0
            lastFlushedKey = null
            _state.value = ActiveDocumentState()
        }
    }

    private fun buildPersistableSessionLocked(
        state: ActiveDocumentState,
        sentenceIndex: Int,
    ): PersistedReaderSession? {
        val doc = state.rawDocument ?: return null
        if (PersistedReaderSessionStore.isTransientPlaceholder(doc) || doc.blocks.isEmpty()) {
            return null
        }
        val persistedStatus = if (state.aiCleanStatus == AiCleanStatus.CLEANING) {
            AiCleanStatus.IDLE
        } else {
            state.aiCleanStatus
        }
        return PersistedReaderSession(
            version = PersistedReaderSession.CURRENT_VERSION,
            document = doc,
            aiFilteredBlockIds = state.aiFilteredBlockIds,
            aiCleanStatus = persistedStatus,
            currentSentenceIndex = sentenceIndex.coerceAtLeast(0),
            updatedAtEpochMs = System.currentTimeMillis(),
        )
    }

    private fun enqueuePersist(session: PersistedReaderSession?, force: Boolean) {
        if (session == null) return
        val dir = persistenceDir ?: return
        val key = FlushedSnapshotKey(
            docId = session.document.id,
            aiFilteredBlockIds = session.aiFilteredBlockIds,
            aiCleanStatus = session.aiCleanStatus,
            currentSentenceIndex = session.currentSentenceIndex,
        )
        synchronized(stateLock) {
            if (!force && lastFlushedKey == key) return
            lastFlushedKey = key
        }
        persistenceScope.launch {
            PersistedReaderSessionStore.writeAtomic(dir, session)
        }
    }
}
