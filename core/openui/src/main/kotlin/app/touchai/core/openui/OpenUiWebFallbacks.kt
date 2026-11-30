package app.touchai.core.openui

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.serialization.json.JsonPrimitive

/**
 * Local lightweight WebView fallbacks matching ChatGPT Android's hybrid strategy:
 * only Math (LaTeX) and HtmlView (interactive canvas/games) use a scoped WebView;
 * all prose, cards, lists, SVG diagrams, charts, and inputs remain 100% native Compose.
 */

private const val KATEX_BASE_URL = "file:///android_asset/openui/katex/"

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun OpenUiMath(element: OpenUiElement, modifier: Modifier = Modifier) {
    val tex = element.props.stringProp("tex").orEmpty()
    if (tex.isBlank()) return
    val inline = element.props.boolProp("inline") == true
    val scheme = MaterialTheme.colorScheme
    val fgHex = String.format("#%06X", 0xFFFFFF and scheme.onSurface.toArgb())
    var measuredHeightDp by remember(tex, inline) { mutableIntStateOf(if (inline) 28 else 52) }
    var measuredWidthDp by remember(tex, inline) { mutableIntStateOf(if (inline) 120 else 320) }

    val texJson = remember(tex) {
        JsonPrimitive(tex).toString().replace("</", "<\\/")
    }
    val escapedFallback = remember(tex) {
        tex.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
    val html = remember(texJson, fgHex, inline) {
        """
        <!doctype html>
        <html>
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
        <link rel="stylesheet" href="katex.min.css">
        <style>
          html, body {
            margin: 0;
            padding: 0;
            background: transparent;
            color: $fgHex;
            overflow-x: auto;
            overflow-y: hidden;
          }
          body {
            padding: ${if (inline) "2px 4px" else "6px 4px"};
          }
          #math {
            font-size: ${if (inline) "15px" else "17px"};
            text-align: ${if (inline) "left" else "center"};
            display: ${if (inline) "inline-block" else "block"};
            white-space: ${if (inline) "nowrap" else "normal"};
          }
          .katex-display {
            margin: 0.25em 0 !important;
          }
          .fallback {
            font-family: monospace;
            font-size: 14px;
          }
        </style>
        </head>
        <body>
          <div id="math" class="fallback">$escapedFallback</div>
          <script src="katex.min.js"></script>
          <script>
            (function() {
              function reportSize() {
                if (!window.TouchAiBridge) return;
                var el = document.getElementById('math');
                var rect = el ? el.getBoundingClientRect() : null;
                var h = Math.ceil(Math.max(
                  document.body ? document.body.scrollHeight : 0,
                  rect ? rect.height + ${if (inline) 6 else 14} : 0
                ));
                var w = Math.ceil(Math.max(
                  el ? el.scrollWidth + 10 : 0,
                  rect ? rect.width + 10 : 0
                ));
                window.TouchAiBridge.onSize(w, h);
              }
              function renderMath() {
                try {
                  if (typeof katex !== 'undefined') {
                    var el = document.getElementById('math');
                    el.className = '';
                    katex.render($texJson, el, {
                      displayMode: ${!inline},
                      throwOnError: false,
                      strict: "ignore"
                    });
                  }
                } catch (e) {}
                reportSize();
              }
              renderMath();
              if (document.fonts && document.fonts.ready) {
                document.fonts.ready.then(reportSize);
              }
              window.addEventListener('load', reportSize);
              setTimeout(reportSize, 80);
              if (typeof ResizeObserver !== 'undefined' && document.body) {
                new ResizeObserver(reportSize).observe(document.body);
              }
            })();
          </script>
        </body>
        </html>
        """.trimIndent()
    }

    val sizeModifier = if (inline) {
        modifier
            .width(measuredWidthDp.coerceIn(28, 340).dp)
            .height(measuredHeightDp.coerceIn(24, 140).dp)
    } else {
        modifier
            .fillMaxWidth()
            .height(measuredHeightDp.coerceIn(30, 360).dp)
    }

    AndroidView(
        modifier = sizeModifier,
        factory = { ctx ->
            WebView(ctx).apply {
                setBackgroundColor(AndroidColor.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                settings.apply {
                    javaScriptEnabled = true
                    allowFileAccess = true
                    allowContentAccess = false
                    domStorageEnabled = false
                    blockNetworkLoads = true
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onSize(widthDp: Int, heightDp: Int) {
                            post {
                                if (heightDp > 0) measuredHeightDp = heightDp.coerceIn(24, 360)
                                if (widthDp > 0) measuredWidthDp = widthDp.coerceIn(28, 340)
                            }
                        }
                    },
                    "TouchAiBridge",
                )
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                }
            }
        },
        update = { webView ->
            if (webView.tag != html) {
                webView.tag = html
                webView.loadDataWithBaseURL(KATEX_BASE_URL, html, "text/html", "utf-8", null)
            }
        },
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun OpenUiHtmlView(element: OpenUiElement, modifier: Modifier = Modifier) {
    val rawHtml = element.props.stringProp("html").orEmpty()
    if (rawHtml.isBlank()) return
    val explicitHeight = element.props.intProp("height")
    val title = element.props.stringProp("title")
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.surface.luminance() < 0.5f
    var autoHeightDp by remember(rawHtml) { mutableIntStateOf(explicitHeight ?: 260) }

    val heightObserverScript = """
        <script>
          (function(){
            function notify(){
              if (window.TouchAiBridge) {
                var h = Math.max(document.documentElement.scrollHeight, document.body ? document.body.scrollHeight : 0);
                window.TouchAiBridge.onHeight(Math.ceil(h));
              }
            }
            window.addEventListener('load', function(){ notify(); setTimeout(notify, 250); });
            if (typeof ResizeObserver !== 'undefined' && document.body) {
              new ResizeObserver(notify).observe(document.body);
            }
          })();
        </script>
    """.trimIndent()

    val wrappedHtml = remember(rawHtml, isDark) {
        val baseCss = "<style>html,body{margin:0;padding:0;color-scheme:${if (isDark) "dark" else "light"};}</style>"
        if (rawHtml.contains("</body>", ignoreCase = true)) {
            rawHtml.replace("</body>", "$heightObserverScript</body>", ignoreCase = true)
        } else {
            "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">$baseCss</head><body>$rawHtml$heightObserverScript</body></html>"
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (!title.isNullOrBlank()) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .height((explicitHeight ?: autoHeightDp).coerceIn(120, 640).dp)
                    .clip(RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp)),
                factory = { ctx ->
                    WebView(ctx).apply {
                        setBackgroundColor(AndroidColor.TRANSPARENT)
                        settings.apply {
                            javaScriptEnabled = true
                            allowFileAccess = false
                            allowContentAccess = false
                            domStorageEnabled = false
                            setSupportMultipleWindows(false)
                        }
                        addJavascriptInterface(
                            object {
                                @JavascriptInterface
                                fun onHeight(px: Int) {
                                    if (explicitHeight == null) {
                                        post { autoHeightDp = px.coerceIn(120, 640) }
                                    }
                                }
                            },
                            "TouchAiBridge",
                        )
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                        }
                    }
                },
                update = { webView ->
                    if (webView.tag != wrappedHtml) {
                        webView.tag = wrappedHtml
                        webView.loadDataWithBaseURL("https://openui.local/", wrappedHtml, "text/html", "utf-8", null)
                    }
                },
            )
        }
    }
}
