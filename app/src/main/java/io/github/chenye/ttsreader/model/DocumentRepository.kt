package io.github.chenye.ttsreader.model

import io.github.chenye.ttsreader.extract.SentenceSplitter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ActiveDocumentState(
    val rawDocument: ExtractedDocument? = null,
    val aiFilteredBlockIds: Set<Int>? = null,
    val aiCleanEnabled: Boolean = true,
    val aiCleanStatus: AiCleanStatus = AiCleanStatus.IDLE,
    val statusBannerMessage: String? = null,
    val pendingAutoPlayToken: Long = 0L,
) {
    val activeDocument: ExtractedDocument?
        get() {
            val raw = rawDocument ?: return null
            if (!aiCleanEnabled) return raw
            val kept = aiFilteredBlockIds ?: return raw
            val filtered = raw.blocks.filter { it.id in kept }
            return if (filtered.isEmpty()) raw else raw.copy(blocks = filtered)
        }

    val segments: List<SentenceSegment>
        get() = activeDocument?.let { SentenceSplitter.splitBlocks(it.blocks) } ?: emptyList()
}

object DocumentRepository {
    private val _state = MutableStateFlow(ActiveDocumentState())
    val state: StateFlow<ActiveDocumentState> = _state.asStateFlow()

    fun publishDocument(
        document: ExtractedDocument,
        aiCleanEnabled: Boolean,
        autoPlay: Boolean = false,
        notice: String? = document.statusNotice,
    ) {
        val current = _state.value
        _state.value = ActiveDocumentState(
            rawDocument = document,
            aiFilteredBlockIds = null,
            aiCleanEnabled = aiCleanEnabled,
            aiCleanStatus = if (aiCleanEnabled) AiCleanStatus.IDLE else AiCleanStatus.DISABLED,
            statusBannerMessage = notice,
            pendingAutoPlayToken = if (autoPlay) current.pendingAutoPlayToken + 1L else current.pendingAutoPlayToken,
        )
    }

    fun updateAiCleanState(
        documentId: String,
        status: AiCleanStatus,
        keptBlockIds: Set<Int>? = null,
    ) {
        val current = _state.value
        if (current.rawDocument?.id != documentId) return
        _state.value = current.copy(
            aiFilteredBlockIds = keptBlockIds ?: current.aiFilteredBlockIds,
            aiCleanStatus = status,
        )
    }

    fun setAiCleanEnabled(enabled: Boolean) {
        val current = _state.value
        val nextStatus = when {
            !enabled -> AiCleanStatus.DISABLED
            current.aiFilteredBlockIds != null -> AiCleanStatus.APPLIED
            current.aiCleanStatus == AiCleanStatus.UNAVAILABLE -> AiCleanStatus.UNAVAILABLE
            else -> AiCleanStatus.IDLE
        }
        _state.value = current.copy(
            aiCleanEnabled = enabled,
            aiCleanStatus = nextStatus,
        )
    }

    fun publishNotice(message: String?) {
        val current = _state.value
        _state.value = current.copy(statusBannerMessage = message)
    }
}
