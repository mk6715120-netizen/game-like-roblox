package com.example

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val TAG = "MainActivity"
private const val LOCAL_APP_HOST = "bloxverse.app.local"

class MainActivity : ComponentActivity() {

  private val studioAiEngine by lazy { StudioAiEngine() }
  private var activeWebView: WebView? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    // STEP 1: Configure Firebase App Check with launch intent before any UI or Firebase calls
    configureAppCheck(this, intent)

    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#111214")),
      navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#191B1D"))
    )

    setContent {
      MyApplicationTheme {
        BloxVerseWebViewScreen(
          onWebViewCreated = { webView -> activeWebView = webView },
          onBackExit = { finish() },
          studioAiEngine = studioAiEngine,
          coroutineScope = lifecycleScope
        )
      }
    }
  }

  override fun onPause() {
    super.onPause()
    activeWebView?.onPause()
  }

  override fun onResume() {
    super.onResume()
    activeWebView?.onResume()
  }

  override fun onDestroy() {
    activeWebView?.destroy()
    activeWebView = null
    super.onDestroy()
  }
}

private class AndroidAIBridge(
  private val webView: WebView,
  private val engine: StudioAiEngine,
  private val scope: CoroutineScope
) {
  @JavascriptInterface
  fun generateGame(requestId: String, prompt: String, currentConfigJson: String) {
    scope.launch(Dispatchers.IO) {
      try {
        val resultJson = engine.generateGameConfigJson(prompt, currentConfigJson)
        val quotedReqId = JSONObject.quote(requestId)
        val quotedResult = JSONObject.quote(resultJson)
        withContext(Dispatchers.Main) {
          webView.evaluateJavascript(
            "window.onAndroidAiResult && window.onAndroidAiResult($quotedReqId, $quotedResult);",
            null
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Gemini Create Studio generation failed", e)
        val quotedReqId = JSONObject.quote(requestId)
        val quotedErr = JSONObject.quote(e.localizedMessage ?: "AI generation error")
        withContext(Dispatchers.Main) {
          webView.evaluateJavascript(
            "window.onAndroidAiError && window.onAndroidAiError($quotedReqId, $quotedErr);",
            null
          )
        }
      }
    }
  }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BloxVerseWebViewScreen(
  onWebViewCreated: (WebView) -> Unit,
  onBackExit: () -> Unit,
  studioAiEngine: StudioAiEngine,
  coroutineScope: CoroutineScope
) {
  val webViewRef = remember { arrayOfNulls<WebView>(1) }

  BackHandler {
    val wv = webViewRef[0]
    if (wv != null) {
      wv.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : false") { res ->
        if (res != "true") {
          onBackExit()
        }
      }
    } else {
      onBackExit()
    }
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color(0xFF111214))
      .windowInsetsPadding(WindowInsets.safeDrawing)
  ) {
    AndroidView(
      modifier = Modifier.fillMaxSize(),
      factory = { context ->
        WebView(context).apply {
          layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
          )
          setLayerType(View.LAYER_TYPE_HARDWARE, null)
          setBackgroundColor(AndroidColor.parseColor("#111214"))
          settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
          }
          webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
              view: WebView?,
              request: WebResourceRequest?
            ): WebResourceResponse? {
              val url = request?.url ?: return null
              if (url.host == LOCAL_APP_HOST) {
                val assetPath = url.path?.trimStart('/')?.ifEmpty { "index.html" } ?: "index.html"
                if (assetPath == "favicon.ico") {
                  return WebResourceResponse(
                    "image/x-icon",
                    "UTF-8",
                    204,
                    "No Content",
                    emptyMap(),
                    java.io.ByteArrayInputStream(ByteArray(0))
                  )
                }
                return try {
                  val stream = context.assets.open(assetPath)
                  val mime = when {
                    assetPath.endsWith(".html") -> "text/html"
                    assetPath.endsWith(".js") -> "application/javascript"
                    assetPath.endsWith(".css") -> "text/css"
                    else -> "application/octet-stream"
                  }
                  WebResourceResponse(mime, "UTF-8", stream)
                } catch (e: Exception) {
                  Log.e(TAG, "Failed to load asset: $assetPath", e)
                  null
                }
              }
              return super.shouldInterceptRequest(view, request)
            }
          }
          webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
              if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                Log.e(TAG, "WebView JS error: ${consoleMessage.message()} (${consoleMessage.lineNumber()})")
              }
              return super.onConsoleMessage(consoleMessage)
            }
          }
          addJavascriptInterface(
            AndroidAIBridge(this, studioAiEngine, coroutineScope),
            "AndroidAIBridge"
          )
          loadUrl("https://$LOCAL_APP_HOST/index.html")
          webViewRef[0] = this
          onWebViewCreated(this)
        }
      }
    )
  }
}
