package io.github.chenye.ttsreader

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.chenye.ttsreader.ui.theme.TtsReaderTheme

class WebViewTestHostActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_FINISH, false) == true) {
            finishAndRemoveTask()
            return
        }

        setContent {
            TtsReaderTheme(dynamicColor = false) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = "Embedded Feed Reader Host",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                        )
                        AndroidView(
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT,
                                    )
                                    loadDataWithBaseURL(
                                        BASE_URL,
                                        DETERMINISTIC_HTML,
                                        "text/html",
                                        "UTF-8",
                                        null,
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 1200.dp),
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FINISH, false)) {
            finishAndRemoveTask()
        }
    }

    companion object {
        const val EXTRA_FINISH = "io.github.chenye.ttsreader.EXTRA_FINISH"
        const val BASE_URL = "https://example.org/articles/resilient-readers"

        val DETERMINISTIC_HTML = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8" />
              <style>
                body { font-family: sans-serif; margin: 16px; line-height: 1.6; }
                nav { font-size: 12px; margin-bottom: 12px; }
                br-bold { font-weight: bold; }
              </style>
            </head>
            <body>
              <header>
                <nav><a href="/home">Home</a> | <a href="/topics">Topics</a> | <a href="/about">About</a></nav>
              </header>
              <main>
                <article>
                  <h1>Designing Resilient Mobile Readers</h1>
                  <p class="byline">By Staff Engineering • 4 min read</p>
                  <div id="lead_body">
                    <p>Modern mobile readers frequently embed Chromium WebView inside Jetpack Compose scrollable containers while preserving clean accessibility semantics for assistive tools.</p>
                  </div>
                  <div>
                    <a href="https://example.org/architecture">ReadYou style layouts</a> pair a native Compose top bar with an embedded article canvas so long technical essays remain legible on compact screens.
                  </div>
                  <p>Testing <span style="font-weight:700">intra</span><span style="color:#0E6B5E">word</span> and <br-bold>bion</br-bold>ic inline runs ensures touching spans join cleanly without spurious whitespace gaps.</p>
                  <div id="read_more">
                    <p>Deterministic tree distillation isolates the primary article container from navigation links, headers, and trailing recommendations before optional on-device refinement runs.</p>
                  </div>
                </article>
              </main>
              <footer>
                <p>Related Articles</p>
                <a href="/r1">Another story</a>
              </footer>
            </body>
            </html>
        """.trimIndent()
    }
}
