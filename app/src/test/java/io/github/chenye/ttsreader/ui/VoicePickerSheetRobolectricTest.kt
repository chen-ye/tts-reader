package io.github.chenye.ttsreader.ui

import android.app.Application
import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.chenye.ttsreader.storage.ReaderSettings
import io.github.chenye.ttsreader.ui.theme.TtsReaderTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoicePickerSheetRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun registerFakeTtsEngineService() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)
        val component = ComponentName("io.github.chenye.genaitts", "io.github.chenye.genaitts.FakeTtsService")
        val serviceInfo = ServiceInfo().apply {
            packageName = component.packageName
            name = component.className
            nonLocalizedLabel = "GenAI TTS"
            applicationInfo = app.applicationInfo
        }
        shadowPm.addOrUpdateService(serviceInfo)
        shadowPm.addIntentFilterForService(
            component,
            IntentFilter(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
        )
    }

    @Test
    fun speedPitchSlidersBreathGroupSwitchAndTargetChunkSizeRenderAndUpdate() {
        var settingsState by mutableStateOf(ReaderSettings())
        val rateUpdates = mutableListOf<Float>()
        val pitchUpdates = mutableListOf<Float>()
        val chunkCharsUpdates = mutableListOf<Int>()

        composeRule.setContent {
            TtsReaderTheme(dynamicColor = false) {
                VoicePickerSheet(
                    settings = settingsState,
                    onSelectEngineAndVoice = { _, _ -> },
                    onRateChange = {
                        rateUpdates += it
                        settingsState = settingsState.copy(speechRate = it)
                    },
                    onPitchChange = {
                        pitchUpdates += it
                        settingsState = settingsState.copy(pitch = it)
                    },
                    onBreathGroupChunkingChange = {
                        settingsState = settingsState.copy(breathGroupChunkingEnabled = it)
                    },
                    onTargetChunkCharsChange = {
                        chunkCharsUpdates += it
                        settingsState = settingsState.copy(targetChunkChars = it)
                    },
                    onResetProsody = {
                        settingsState = settingsState.copy(
                            speechRate = ReaderSettings.DEFAULT_SPEECH_RATE,
                            pitch = ReaderSettings.DEFAULT_PITCH,
                        )
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Voice & Engine").assertIsDisplayed()
        composeRule.onNodeWithText("Speed: 1.00x").assertIsDisplayed()
        composeRule.onNodeWithText("Pitch: 1.00x").assertIsDisplayed()
        composeRule.onNodeWithText("Breath-group chunking").assertIsDisplayed()
        composeRule.onNodeWithText("Target chunk size").assertIsDisplayed()
        composeRule.onNodeWithText("150 chars").assertIsDisplayed()
        composeRule.onNode(isToggleable()).assertIsOn()

        // Verify slider bounds and adjust Speed, Pitch, and Target chunk size
        val sliders = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        sliders[0].assertExists()
        sliders[1].assertExists()
        sliders[2].assertExists()

        val chunkRangeInfo = sliders[2].fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(ReaderSettings.MIN_TARGET_CHUNK_CHARS.toFloat(), chunkRangeInfo.range.start, 0.01f)
        assertEquals(ReaderSettings.MAX_TARGET_CHUNK_CHARS.toFloat(), chunkRangeInfo.range.endInclusive, 0.01f)

        sliders[0].performSemanticsAction(SemanticsActions.SetProgress) { it(1.50f).let { } }
        sliders[1].performSemanticsAction(SemanticsActions.SetProgress) { it(1.25f).let { } }
        sliders[2].performSemanticsAction(SemanticsActions.SetProgress) { it(90f).let { } }
        composeRule.waitForIdle()

        assertTrue("Expected rate update near 1.50f, got $rateUpdates", rateUpdates.any { it in 1.45f..1.55f })
        assertTrue("Expected pitch update near 1.25f, got $pitchUpdates", pitchUpdates.any { it in 1.20f..1.30f })
        assertTrue("Expected targetChunkChars update to 90, got $chunkCharsUpdates", chunkCharsUpdates.contains(90))
        composeRule.onNodeWithText("Speed: 1.50x").assertIsDisplayed()
        composeRule.onNodeWithText("Pitch: 1.25x").assertIsDisplayed()
        composeRule.onNodeWithText("90 chars").assertIsDisplayed()

        // Toggle Breath-group chunking off -> Target chunk size collapses
        composeRule.onNode(isToggleable()).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(isToggleable()).assertIsOff()
        composeRule.onNodeWithText("Target chunk size").assertDoesNotExist()
    }

    @Test
    fun interactiveTargetsMeetMinimum48dpTouchTargetSize() {
        composeRule.setContent {
            TtsReaderTheme(dynamicColor = false) {
                VoicePickerSheet(
                    settings = ReaderSettings(),
                    onSelectEngineAndVoice = { _, _ -> },
                    onRateChange = {},
                    onPitchChange = {},
                    onBreathGroupChunkingChange = {},
                    onTargetChunkCharsChange = {},
                    onResetProsody = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()

        composeRule.onNodeWithText("Reset 1.0x").assertHeightIsAtLeast(48.dp)
        composeRule.onNode(isToggleable()).assertHeightIsAtLeast(48.dp)

        val lazyList = composeRule.onNode(hasScrollAction())
        lazyList.performScrollToNode(hasText("GenAI TTS", substring = true))
        composeRule.onNodeWithText("GenAI TTS", substring = true)
            .assertHeightIsAtLeast(48.dp)

        lazyList.performScrollToNode(hasText("Voices (", substring = true))
        composeRule.onNodeWithContentDescription("Refresh voices")
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
    }
}
