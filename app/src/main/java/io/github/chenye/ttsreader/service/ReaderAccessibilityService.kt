package io.github.chenye.ttsreader.service

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import io.github.chenye.ttsreader.extract.AccessibilityTreeDistiller
import io.github.chenye.ttsreader.extract.ScreenOcrExtractor
import io.github.chenye.ttsreader.model.DocumentRepository
import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.model.ExtractedDocument
import io.github.chenye.ttsreader.model.ExtractionMethod
import io.github.chenye.ttsreader.storage.ReaderPreferences
import io.github.chenye.ttsreader.ui.ReaderActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class ReaderAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val captureInProgress = AtomicBoolean(false)
    private var lastScreenshotAtMs = 0L

    private var buttonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isRunning.value = true
        requestTileRefresh()

        val callback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) {
                triggerCapture(fromQuickSettings = false)
            }
        }
        buttonCallback = callback
        runCatching {
            accessibilityButtonController.registerAccessibilityButtonCallback(callback)
        }.let { }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        buttonCallback?.let { cb ->
            runCatching {
                accessibilityButtonController.unregisterAccessibilityButtonCallback(cb)
            }.let { }
        }
        buttonCallback = null
        if (instance === this) {
            instance = null
        }
        _isRunning.value = false
        requestTileRefresh()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun triggerCapture(fromQuickSettings: Boolean) {
        if (!captureInProgress.compareAndSet(false, true)) return

        serviceScope.launch {
            try {
                if (fromQuickSettings) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        runCatching { performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }.let { }
                    } else {
                        runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }.let { }
                    }
                    delay(450L)
                }

                val snapshot = AccessibilityNodeSnapshotter.capture(this@ReaderAccessibilityService)
                val distilled = AccessibilityTreeDistiller.distill(
                    roots = snapshot.roots,
                    screenWidth = snapshot.screenWidth,
                    screenHeight = snapshot.screenHeight,
                )

                val prefs = ReaderPreferences.getInstance(applicationContext).settings.value
                if (distilled.totalProseChars >= MIN_ACCESSIBLE_PROSE_CHARS && distilled.blocks.isNotEmpty()) {
                    val doc = ExtractedDocument(
                        title = distilled.title ?: friendlySourceName(snapshot.sourcePackage),
                        sourceLabel = friendlySourceName(snapshot.sourcePackage),
                        extractionMethod = ExtractionMethod.ACCESSIBILITY_TREE,
                        blocks = distilled.blocks,
                    )
                    DocumentRepository.publishDocument(
                        document = doc,
                        aiCleanEnabled = prefs.aiCleanEnabled,
                        autoPlay = prefs.autoPlayOnCapture,
                    )
                    openReaderForeground()
                    return@launch
                }

                // Single-viewport screenshot + ML Kit OCR fallback (no scroll hijacking)
                val ocrOutcome = captureSingleViewportOcr(snapshot.activeWindowId)
                when (ocrOutcome) {
                    is OcrCaptureOutcome.Success -> {
                        val title = ocrOutcome.blocks.firstOrNull { it.isHeading }?.text
                            ?: distilled.title
                            ?: "${friendlySourceName(snapshot.sourcePackage)} (OCR)"
                        val doc = ExtractedDocument(
                            title = title,
                            sourceLabel = friendlySourceName(snapshot.sourcePackage),
                            extractionMethod = ExtractionMethod.SCREEN_OCR,
                            blocks = ocrOutcome.blocks,
                        )
                        DocumentRepository.publishDocument(
                            document = doc,
                            aiCleanEnabled = prefs.aiCleanEnabled,
                            autoPlay = prefs.autoPlayOnCapture,
                        )
                        openReaderForeground()
                    }
                    is OcrCaptureOutcome.FallbackToDistilled -> {
                        val fallbackBlocks = distilled.blocks.ifEmpty {
                            listOf(
                                ExtractedBlock(
                                    id = 0,
                                    text = ocrOutcome.notice,
                                    isHeading = false,
                                ),
                            )
                        }
                        val doc = ExtractedDocument(
                            title = distilled.title ?: friendlySourceName(snapshot.sourcePackage),
                            sourceLabel = friendlySourceName(snapshot.sourcePackage),
                            extractionMethod = ExtractionMethod.ACCESSIBILITY_TREE,
                            blocks = fallbackBlocks,
                            statusNotice = ocrOutcome.notice,
                        )
                        DocumentRepository.publishDocument(
                            document = doc,
                            aiCleanEnabled = prefs.aiCleanEnabled,
                            autoPlay = distilled.blocks.isNotEmpty() && prefs.autoPlayOnCapture,
                            notice = ocrOutcome.notice,
                        )
                        openReaderForeground()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Capture failed: ${t.message}", t)
                DocumentRepository.publishNotice("Screen capture failed: ${t.message ?: "Unknown error"}")
                openReaderForeground()
            } finally {
                captureInProgress.set(false)
            }
        }
    }

    private sealed interface OcrCaptureOutcome {
        data class Success(val blocks: List<ExtractedBlock>) : OcrCaptureOutcome
        data class FallbackToDistilled(val notice: String) : OcrCaptureOutcome
    }

    private suspend fun captureSingleViewportOcr(activeWindowId: Int?): OcrCaptureOutcome {
        val elapsedSinceLast = SystemClock.elapsedRealtime() - lastScreenshotAtMs
        if (elapsedSinceLast in 0 until SCREENSHOT_COOLDOWN_MS) {
            delay(SCREENSHOT_COOLDOWN_MS - elapsedSinceLast)
        }

        val bitmapResult = takeSingleViewportBitmap(activeWindowId)
        lastScreenshotAtMs = SystemClock.elapsedRealtime()

        return when (bitmapResult) {
            is BitmapCaptureResult.Success -> {
                val bitmap = bitmapResult.bitmap
                try {
                    val ocrBlocks = ScreenOcrExtractor.extractBlocks(bitmap)
                    if (ocrBlocks.isEmpty()) {
                        OcrCaptureOutcome.FallbackToDistilled(
                            "No readable text detected on screen.",
                        )
                    } else {
                        OcrCaptureOutcome.Success(ocrBlocks)
                    }
                } finally {
                    runCatching { bitmap.recycle() }.let { }
                }
            }
            is BitmapCaptureResult.Failure -> {
                OcrCaptureOutcome.FallbackToDistilled(bitmapResult.reason)
            }
        }
    }

    private sealed interface BitmapCaptureResult {
        data class Success(val bitmap: Bitmap) : BitmapCaptureResult
        data class Failure(val reason: String) : BitmapCaptureResult
    }

    private suspend fun takeSingleViewportBitmap(activeWindowId: Int?): BitmapCaptureResult =
        suspendCancellableCoroutine { cont ->
            val callback = object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hardwareBuffer = screenshot.hardwareBuffer
                    val colorSpace = screenshot.colorSpace
                    val softwareBitmap = try {
                        val wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                        val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        runCatching { wrapped?.recycle() }.let { }
                        copy
                    } finally {
                        runCatching { hardwareBuffer.close() }.let { }
                    }
                    if (cont.isActive) {
                        if (softwareBitmap != null) {
                            cont.resume(BitmapCaptureResult.Success(softwareBitmap))
                        } else {
                            cont.resume(BitmapCaptureResult.Failure("Unable to decode captured screen frame."))
                        }
                    } else {
                        runCatching { softwareBitmap?.recycle() }.let { }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    val message = if (errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                        "This app marks its screen as secure (FLAG_SECURE), so OCR capture is blocked."
                    } else if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        "Screenshot cooldown active; please try again in a moment."
                    } else if (errorCode == ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS) {
                        "Accessibility screenshot permission is not granted."
                    } else {
                        "Screen OCR capture unavailable (error=$errorCode)."
                    }
                    if (cont.isActive) {
                        cont.resume(BitmapCaptureResult.Failure(message))
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && activeWindowId != null) {
                runCatching {
                    takeScreenshotOfWindow(activeWindowId, mainExecutor, callback)
                }.onFailure {
                    takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, callback)
                }
            } else {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, callback)
            }
        }

    private fun openReaderForeground() {
        val intent = Intent(applicationContext, ReaderActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
        }
        startActivity(intent)
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                applicationContext,
                ComponentName(applicationContext, ReaderTileService::class.java),
            )
        }.let { }
    }

    private fun friendlySourceName(pkg: String): String {
        if (pkg.isBlank()) return "Screen Capture"
        return pkg.substringAfterLast('.')
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            .ifBlank { pkg }
    }

    companion object {
        private const val TAG = "ReaderA11yService"
        private const val MIN_ACCESSIBLE_PROSE_CHARS = 80
        private const val SCREENSHOT_COOLDOWN_MS = 333L

        @Volatile
        private var instance: ReaderAccessibilityService? = null

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun requestCaptureFromTile(): Boolean {
            val service = instance ?: return false
            service.triggerCapture(fromQuickSettings = true)
            return true
        }
    }
}
