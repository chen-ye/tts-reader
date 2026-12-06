package io.github.chenye.ttsreader.tts

sealed interface BufferingReason {
    data object Initial : BufferingReason
    data object ColdChunk : BufferingReason
    data object MidPlaybackStall : BufferingReason
}

sealed interface PlaybackPhase {
    val isActive: Boolean

    data object Idle : PlaybackPhase {
        override val isActive: Boolean = false
    }

    data class Buffering(val reason: BufferingReason) : PlaybackPhase {
        override val isActive: Boolean = true
    }

    data object Playing : PlaybackPhase {
        override val isActive: Boolean = true
    }

    data class Paused(
        val sentenceIndex: Int,
        val byteOffset: Int,
    ) : PlaybackPhase {
        override val isActive: Boolean = false
    }

    data class Completed(
        val completionToken: Long,
    ) : PlaybackPhase {
        override val isActive: Boolean = false
    }

    data class Error(
        val message: String,
    ) : PlaybackPhase {
        override val isActive: Boolean = false
    }
}

sealed interface PlaybackAction {
    data object Reset : PlaybackAction
    data class StartBuffering(val reason: BufferingReason) : PlaybackAction
    data object AudioReady : PlaybackAction
    data class Pause(val sentenceIndex: Int, val byteOffset: Int) : PlaybackAction
    data class Complete(val completionToken: Long) : PlaybackAction
    data class Fail(val message: String) : PlaybackAction
}

object PlaybackStateReducer {
    /**
     * Pure transition function for [PlaybackPhase].
     * Returns the next phase if [action] is valid from [current], or `null` when rejected.
     */
    fun reduce(current: PlaybackPhase, action: PlaybackAction): PlaybackPhase? {
        return when (action) {
            PlaybackAction.Reset -> PlaybackPhase.Idle

            is PlaybackAction.StartBuffering -> when (action.reason) {
                BufferingReason.Initial -> PlaybackPhase.Buffering(BufferingReason.Initial)
                BufferingReason.ColdChunk,
                BufferingReason.MidPlaybackStall,
                -> {
                    if (current.isActive) {
                        PlaybackPhase.Buffering(action.reason)
                    } else {
                        null
                    }
                }
            }

            PlaybackAction.AudioReady -> when (current) {
                is PlaybackPhase.Buffering,
                PlaybackPhase.Playing,
                -> PlaybackPhase.Playing
                PlaybackPhase.Idle,
                is PlaybackPhase.Paused,
                is PlaybackPhase.Completed,
                is PlaybackPhase.Error,
                -> null
            }

            is PlaybackAction.Pause -> {
                if (current.isActive || current is PlaybackPhase.Paused) {
                    PlaybackPhase.Paused(
                        sentenceIndex = action.sentenceIndex.coerceAtLeast(0),
                        byteOffset = action.byteOffset.coerceAtLeast(0),
                    )
                } else {
                    null
                }
            }

            is PlaybackAction.Complete -> {
                if (current.isActive) {
                    PlaybackPhase.Completed(completionToken = action.completionToken)
                } else {
                    null
                }
            }

            is PlaybackAction.Fail -> {
                if (current.isActive) {
                    PlaybackPhase.Error(message = action.message)
                } else {
                    null
                }
            }
        }
    }
}

data class PlaybackEngineState(
    val phase: PlaybackPhase = PlaybackPhase.Idle,
    val currentSentenceIndex: Int = 0,
    val currentCharOffsetInSentence: Int = 0,
    val activeWordRange: IntRange? = null,
    val bufferedAheadMs: Long = 0L,
    val totalSentences: Int = 0,
) {
    val isActive: Boolean get() = phase.isActive
    val isPlaying: Boolean get() = phase is PlaybackPhase.Playing
    val isBuffering: Boolean get() = phase is PlaybackPhase.Buffering
    val statusError: String? get() = (phase as? PlaybackPhase.Error)?.message
    val completionToken: Long get() = (phase as? PlaybackPhase.Completed)?.completionToken ?: 0L
}
