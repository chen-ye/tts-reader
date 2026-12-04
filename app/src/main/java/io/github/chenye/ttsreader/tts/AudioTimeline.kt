package io.github.chenye.ttsreader.tts

sealed interface AudioTimelineEntry {
    val trackStartFrame: Long
    val trackEndFrame: Long

    data class SpeechEntry(
        val chunkKey: ChunkMatchKey,
        val fallbackBuffer: SentenceAudioBuffer?,
        val startFrameInChunk: Int,
        val totalFrames: Int,
        val sampleRateHz: Int,
        val bytesPerFrame: Int,
        val startSegmentIndex: Int,
        override val trackStartFrame: Long,
        override val trackEndFrame: Long,
        val isStreaming: Boolean = false,
        val liveMarkersProvider: (() -> List<WordMarker>)? = null,
    ) : AudioTimelineEntry

    data class SilenceEntry(
        val associatedSegmentIndex: Int,
        val associatedChunkKey: ChunkMatchKey? = null,
        override val trackStartFrame: Long,
        override val trackEndFrame: Long,
    ) : AudioTimelineEntry
}

class AudioTimeline {
    private val lock = Any()
    private val entries = ArrayList<AudioTimelineEntry>()

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    fun appendSpeech(entry: AudioTimelineEntry.SpeechEntry) {
        synchronized(lock) {
            entries.add(entry)
        }
    }

    fun appendSilence(entry: AudioTimelineEntry.SilenceEntry) {
        synchronized(lock) {
            if (entry.trackEndFrame > entry.trackStartFrame) {
                entries.add(entry)
            }
        }
    }

    fun finalizeStreamingSpeech(
        chunkKey: ChunkMatchKey,
        finalizedBuffer: SentenceAudioBuffer?,
        finalTrackEndFrame: Long,
        finalTotalFrames: Int,
    ) {
        synchronized(lock) {
            val idx = entries.indexOfLast {
                it is AudioTimelineEntry.SpeechEntry && it.chunkKey == chunkKey && it.isStreaming
            }
            if (idx >= 0) {
                val cur = entries[idx] as AudioTimelineEntry.SpeechEntry
                entries[idx] = cur.copy(
                    fallbackBuffer = finalizedBuffer ?: cur.fallbackBuffer,
                    trackEndFrame = maxOf(cur.trackStartFrame, finalTrackEndFrame),
                    totalFrames = finalTotalFrames.coerceAtLeast(0),
                    isStreaming = false,
                    liveMarkersProvider = null,
                )
            }
        }
    }

    fun entryAtFrame(acousticFrame: Long): AudioTimelineEntry? {
        synchronized(lock) {
            if (entries.isEmpty()) return null
            var lo = 0
            var hi = entries.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val e = entries[mid]
                when {
                    acousticFrame < e.trackStartFrame -> hi = mid - 1
                    acousticFrame >= e.trackEndFrame -> lo = mid + 1
                    else -> return e
                }
            }
            return null
        }
    }

    fun lastEntry(): AudioTimelineEntry? = synchronized(lock) { entries.lastOrNull() }

    fun snapshot(): List<AudioTimelineEntry> = synchronized(lock) { entries.toList() }
}
