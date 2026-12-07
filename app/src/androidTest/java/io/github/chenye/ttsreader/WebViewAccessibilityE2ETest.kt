package io.github.chenye.ttsreader

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chenye.ttsreader.extract.AccessibilityTreeDistiller
import io.github.chenye.ttsreader.extract.DistilledResult
import io.github.chenye.ttsreader.extract.DistillerNode
import io.github.chenye.ttsreader.service.AccessibilityNodeSnapshotter
import io.github.chenye.ttsreader.service.AccessibilitySnapshot
import io.github.chenye.ttsreader.service.ReaderAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebViewAccessibilityE2ETest {

    private lateinit var uiAutomation: UiAutomation
    private lateinit var appContext: Context
    private var savedEnabledServices: String = ""
    private var savedAccessibilityEnabled: String = "0"
    private var settingsCaptured = false
    private var hostActivityLaunched = false

    @Before
    fun enableAccessibilityServiceWithoutSuppression() {
        appContext = ApplicationProvider.getApplicationContext()
        uiAutomation = InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

        savedEnabledServices = runShell("settings get secure enabled_accessibility_services").trim()
        savedAccessibilityEnabled = runShell("settings get secure accessibility_enabled").trim()
        settingsCaptured = true

        val serviceComponent = ComponentName(appContext, ReaderAccessibilityService::class.java)
            .flattenToString()
        val updatedServices = when {
            savedEnabledServices.isBlank() || savedEnabledServices == "null" -> serviceComponent
            savedEnabledServices.split(':').any { it.equals(serviceComponent, ignoreCase = true) } ->
                savedEnabledServices
            else -> "$savedEnabledServices:$serviceComponent"
        }

        runShell("settings put secure enabled_accessibility_services ${shellQuote(updatedServices)}")
        runShell("settings put secure accessibility_enabled 1")

        runBlocking {
            withTimeout(15_000L) {
                while (!ReaderAccessibilityService.isRunning.value ||
                    ReaderAccessibilityService.connectedServiceForTests() == null
                ) {
                    delay(100L)
                }
            }
        }
    }

    @After
    fun restoreAccessibilitySettings() {
        if (!::uiAutomation.isInitialized) return
        if (settingsCaptured) {
            runCatching {
                if (savedEnabledServices.isBlank() || savedEnabledServices == "null") {
                    runShell("settings delete secure enabled_accessibility_services")
                } else {
                    runShell("settings put secure enabled_accessibility_services ${shellQuote(savedEnabledServices)}")
                }
                if (savedAccessibilityEnabled.isBlank() || savedAccessibilityEnabled == "null") {
                    runShell("settings delete secure accessibility_enabled")
                } else {
                    runShell("settings put secure accessibility_enabled ${shellQuote(savedAccessibilityEnabled)}")
                }
            }.let { }
        }
        if (hostActivityLaunched) {
            runCatching {
                val hostContext = InstrumentationRegistry.getInstrumentation().context
                hostContext.startActivity(
                    Intent(hostContext, WebViewTestHostActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP,
                        )
                        putExtra(WebViewTestHostActivity.EXTRA_FINISH, true)
                    },
                )
            }.let { }
        }
    }

    @Test
    fun capturesAndDistillsComposeWebViewArticleViaRealAccessibilityService(): Unit = runBlocking {
        val hostPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        hostActivityLaunched = true
        val startOutput = runShell(
            "am start -W -n ${shellQuote("$hostPackage/${WebViewTestHostActivity::class.java.name}")}",
        )
        assertTrue("Expected am start to launch host activity, got: $startOutput", startOutput.contains("Complete") || startOutput.contains("Status: ok"))

        val service = ReaderAccessibilityService.connectedServiceForTests()
        assertNotNull("Expected ReaderAccessibilityService to stay bound", service)

        var lastSnapshot: AccessibilitySnapshot? = null
        var lastDistilled: DistilledResult? = null
        var readySnapshot: AccessibilitySnapshot? = null
        var readyDistilled: DistilledResult? = null
        withTimeoutOrNull(15_000L) {
            while (true) {
                val snapshot = AccessibilityNodeSnapshotter.capture(service!!)
                val distilled = AccessibilityTreeDistiller.distill(
                    roots = snapshot.roots,
                    screenWidth = snapshot.screenWidth,
                    screenHeight = snapshot.screenHeight,
                )
                lastSnapshot = snapshot
                lastDistilled = distilled
                val joined = distilled.blocks.joinToString("\n") { it.text }
                if (snapshot.sourcePackage == hostPackage &&
                    distilled.totalProseChars >= 350 &&
                    joined.contains("intraword") &&
                    joined.contains("Deterministic tree distillation")
                ) {
                    readySnapshot = snapshot
                    readyDistilled = distilled
                    break
                }
                delay(150L)
            }
        }

        val snapshot = readySnapshot ?: error(
            "Timed out waiting for WebView AX tree: pkg=${lastSnapshot?.sourcePackage} " +
                "roots=${lastSnapshot?.roots?.size} " +
                "chars=${lastDistilled?.totalProseChars} blocks=${lastDistilled?.blocks}",
        )
        val distilled = requireNotNull(readyDistilled)

        val hiddenComposeHolder = findNode(snapshot.roots) { node ->
            !node.isVisibleToUser &&
                (node.className.contains("ViewFactoryHolder") || node.className.contains("AndroidViewHolder"))
        }
        assertNotNull(
            "Expected Compose AndroidView ViewFactoryHolder with isVisibleToUser=false in live snapshot",
            hiddenComposeHolder,
        )

        assertTrue(
            "Expected >= 4 full article blocks, got ${distilled.blocks.size}: ${distilled.blocks}",
            distilled.blocks.size >= 4,
        )
        assertTrue(
            "Expected full prose chars >= 350 (not metadata-only), got ${distilled.totalProseChars}",
            distilled.totalProseChars >= 350,
        )

        val fullText = distilled.blocks.joinToString("\n") { it.text }
        assertTrue(
            "Expected heading in distilled output, got: $fullText",
            fullText.contains("Designing Resilient Mobile Readers"),
        )
        assertTrue(
            "Expected lead_body block to survive negativeIdRegex, got: $fullText",
            fullText.contains("Modern mobile readers frequently embed Chromium WebView"),
        )
        assertTrue(
            "Expected leading-<a> div prose to survive distillation, got: $fullText",
            fullText.contains("ReadYou style layouts pair a native Compose top bar"),
        )
        assertTrue(
            "Expected read_more block to survive negativeIdRegex, got: $fullText",
            fullText.contains("Deterministic tree distillation isolates the primary article container"),
        )
        assertTrue(
            "Expected touching inline <span> runs to join as 'intraword', got: $fullText",
            fullText.contains("intraword"),
        )
        assertFalse("Unexpected space inside 'intraword': $fullText", fullText.contains("intra word"))
        assertTrue(
            "Expected touching <br-bold> inline run to join as 'bionic', got: $fullText",
            fullText.contains("bionic"),
        )
        assertFalse("Unexpected space inside 'bionic': $fullText", fullText.contains("bion ic"))
        assertFalse("Expected footer carousel heading to be pruned: $fullText", fullText.contains("Related Articles"))
    }

    private fun findNode(roots: List<DistillerNode>, predicate: (DistillerNode) -> Boolean): DistillerNode? {
        for (root in roots) {
            if (predicate(root)) return root
            findNode(root.children, predicate)?.let { return it }
        }
        return null
    }

    private fun runShell(command: String): String {
        val rw = uiAutomation.executeShellCommandRw("sh")
        ParcelFileDescriptor.AutoCloseOutputStream(rw[1]).bufferedWriter().use { writer ->
            writer.write(command)
            writer.newLine()
        }
        return ParcelFileDescriptor.AutoCloseInputStream(rw[0]).bufferedReader().use { it.readText() }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
