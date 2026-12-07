package io.github.chenye.ttsreader.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import io.github.chenye.ttsreader.service.PlaybackSnapshot
import io.github.chenye.ttsreader.tts.BufferingReason
import io.github.chenye.ttsreader.tts.PlaybackPhase
import io.github.chenye.ttsreader.ui.theme.TtsReaderTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BottomPlayerBarRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun noDocumentShowsReadyToReadAndDisablesTransportButtons() {
        composeRule.setContent {
            TtsReaderTheme(dynamicColor = false) {
                BottomPlayerBar(
                    playback = PlaybackSnapshot(),
                    hasDocument = false,
                    totalSegments = 0,
                    onPlayPause = {},
                    onPrevSentence = {},
                    onNextSentence = {},
                    onRewind15s = {},
                    onForward15s = {},
                    onSeekPercent = {},
                )
            }
        }

        composeRule.onNodeWithText("Ready to read").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Play").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Previous sentence").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Next sentence").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Rewind 15 seconds").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Forward 15 seconds").assertIsNotEnabled()
    }

    @Test
    fun activeBufferedStateShowsSentenceProgressAndBufferedSeconds() {
        var playPauseClicks = 0
        composeRule.setContent {
            TtsReaderTheme(dynamicColor = false) {
                BottomPlayerBar(
                    playback = PlaybackSnapshot(
                        documentId = "doc-1",
                        phase = PlaybackPhase.Playing,
                        currentSentenceIndex = 2,
                        progressPercent = 42,
                        bufferedAheadMs = 12_400L,
                        totalSentences = 10,
                    ),
                    hasDocument = true,
                    totalSegments = 10,
                    onPlayPause = { playPauseClicks++ },
                    onPrevSentence = {},
                    onNextSentence = {},
                    onRewind15s = {},
                    onForward15s = {},
                    onSeekPercent = {},
                )
            }
        }

        composeRule.onNodeWithText("Sentence 3 of 10 · 42%").assertIsDisplayed()
        composeRule.onNodeWithText("12s buffered").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Pause").assertIsDisplayed().assertIsEnabled()

        composeRule.onNodeWithContentDescription("Pause").performClick()
        assertEquals(1, playPauseClicks)
    }

    @Test
    fun bufferingPhaseMarksPauseAndZeroSecondsWithBufferingStateDescription() {
        composeRule.setContent {
            TtsReaderTheme(dynamicColor = false) {
                BottomPlayerBar(
                    playback = PlaybackSnapshot(
                        documentId = "doc-1",
                        phase = PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall),
                        currentSentenceIndex = 1,
                        progressPercent = 25,
                        bufferedAheadMs = 0L,
                        totalSentences = 6,
                    ),
                    hasDocument = true,
                    totalSegments = 6,
                    onPlayPause = {},
                    onPrevSentence = {},
                    onNextSentence = {},
                    onRewind15s = {},
                    onForward15s = {},
                    onSeekPercent = {},
                )
            }
        }

        composeRule.onNodeWithText("Sentence 2 of 6 · 25%").assertIsDisplayed()
        composeRule.onNode(
            hasContentDescription("Pause") and hasStateDescription("Buffering"),
        ).assertIsDisplayed().assertIsEnabled()
        composeRule.onNode(
            hasText("0s buffered") and hasStateDescription("Buffering"),
        ).assertIsDisplayed()
    }

    @Test
    fun errorPhaseDisplaysErrorLabelAndPlayButton() {
        composeRule.setContent {
            TtsReaderTheme(dynamicColor = false) {
                BottomPlayerBar(
                    playback = PlaybackSnapshot(
                        documentId = "doc-1",
                        phase = PlaybackPhase.Error("TTS synthesis timed out"),
                        currentSentenceIndex = 1,
                        progressPercent = 30,
                        bufferedAheadMs = 8_000L,
                        totalSentences = 5,
                    ),
                    hasDocument = true,
                    totalSegments = 5,
                    onPlayPause = {},
                    onPrevSentence = {},
                    onNextSentence = {},
                    onRewind15s = {},
                    onForward15s = {},
                    onSeekPercent = {},
                )
            }
        }

        composeRule.onNodeWithText("Sentence 2 of 5 · 30%").assertIsDisplayed()
        composeRule.onNodeWithText("TTS synthesis timed out").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Play").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun seekSliderInvokesOnSeekPercentCallback() {
        val seekedTargets = mutableListOf<Long>()
        composeRule.setContent {
            TtsReaderTheme(dynamicColor = false) {
                BottomPlayerBar(
                    playback = PlaybackSnapshot(
                        documentId = "doc-1",
                        phase = PlaybackPhase.Playing,
                        currentSentenceIndex = 0,
                        progressPercent = 10,
                        bufferedAheadMs = 5_000L,
                        totalSentences = 8,
                    ),
                    hasDocument = true,
                    totalSegments = 8,
                    onPlayPause = {},
                    onPrevSentence = {},
                    onNextSentence = {},
                    onRewind15s = {},
                    onForward15s = {},
                    onSeekPercent = { seekedTargets += it },
                )
            }
        }

        val slider = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        slider.assertIsEnabled()
        slider.performSemanticsAction(SemanticsActions.SetProgress) { setProgress ->
            setProgress(72f).let { }
        }
        if (seekedTargets.isEmpty()) {
            slider.performTouchInput { swipeRight() }
        }
        composeRule.waitForIdle()

        assertTrue("Expected onSeekPercent to be called, got $seekedTargets", seekedTargets.isNotEmpty())
        assertTrue(
            "Expected seek target > 10, got $seekedTargets",
            seekedTargets.last() > 10L,
        )
    }
}
