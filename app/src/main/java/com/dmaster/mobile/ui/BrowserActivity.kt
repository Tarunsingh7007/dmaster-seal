package com.dmaster.mobile.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.dmaster.mobile.DmasterApp
import com.dmaster.mobile.R
import com.dmaster.mobile.core.MediaResolver
import com.dmaster.mobile.service.DownloadService
import kotlinx.coroutines.launch

/**
 * Built-in Dmaster Browser that sniffs MP4 / WebM / HLS (.m3u8) streams on webpages,
 * mirroring the Dmaster Chrome extension experience on mobile.
 */
class BrowserActivity : AppCompatActivity() {

    private var lastDetectedStreamUrl: String? = null
    private var lastPageUrl: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)

        val browserHeader = findViewById<View>(R.id.browserHeader)
        val browserBar = findViewById<View>(R.id.browserDetectedBar)
        val baseTop = browserHeader.paddingTop
        val baseBottom = browserBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.browserRoot)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            browserHeader.setPadding(browserHeader.paddingLeft, baseTop + bars.top, browserHeader.paddingRight, browserHeader.paddingBottom)
            browserBar.setPadding(browserBar.paddingLeft, browserBar.paddingTop, browserBar.paddingRight, baseBottom + bars.bottom)
            insets
        }

        val etUrl = findViewById<EditText>(R.id.etBrowserUrl)
        val btnGo = findViewById<TextView>(R.id.btnBrowserGo)
        val webView = findViewById<WebView>(R.id.webView)
        val tvDetected = findViewById<TextView>(R.id.tvBrowserDetected)
        val btnDownload = findViewById<TextView>(R.id.btnBrowserDownload)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }

        val navigate = {
            var target = etUrl.text?.toString()?.trim().orEmpty()
            if (target.isNotBlank() && !target.startsWith("http://") && !target.startsWith("https://")) {
                target = "https://$target"
            }
            if (target.isNotBlank()) {
                lastDetectedStreamUrl = null
                btnDownload.visibility = View.GONE
                tvDetected.text = "Browsing • Watching for MP4 & HLS streams…"
                webView.loadUrl(target)
            }
        }

        btnGo.setOnClickListener { navigate() }
        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                navigate()
                true
            } else {
                false
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                lastPageUrl = url.orEmpty()
                etUrl.setText(lastPageUrl)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString().orEmpty()
                if (looksLikeMedia(url) && !MediaResolver.isYouTubeUrl(url)) {
                    val clean = MediaResolver.cleanMediaUrl(url)
                    if (clean != lastDetectedStreamUrl) {
                        lastDetectedStreamUrl = clean
                        runOnUiThread {
                            val isHls = clean.contains(".m3u8", ignoreCase = true)
                            tvDetected.text = if (isHls) "HLS stream detected!" else "Video stream detected!"
                            btnDownload.visibility = View.VISIBLE
                            btnDownload.text = if (DmasterApp.instance.settings.current.oneTapHighestQuality) {
                                "Download Best"
                            } else {
                                "Select Quality"
                            }
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }

        btnDownload.setOnClickListener {
            val streamUrl = lastDetectedStreamUrl ?: return@setOnClickListener
            val oneTap = DmasterApp.instance.settings.current.oneTapHighestQuality
            Toast.makeText(this, "Resolving stream…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                MediaResolver.resolve(streamUrl)
                    .onSuccess { media ->
                        DmasterApp.instance.downloads.upsertDetected(media)
                        val best = media.bestQuality
                        if (oneTap && best != null) {
                            DownloadService.enqueue(this@BrowserActivity, media, best)
                            Toast.makeText(this@BrowserActivity, "Downloading ${best.label}…", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@BrowserActivity, "Added to Dmaster (${media.qualities.size} qualities).", Toast.LENGTH_SHORT).show()
                            finish()
                        }
                    }
                    .onFailure { err ->
                        Toast.makeText(this@BrowserActivity, err.message ?: "Failed to resolve stream.", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    private fun looksLikeMedia(url: String): Boolean {
        val lower = url.substringBefore('?').lowercase()
        return lower.endsWith(".m3u8") ||
            lower.endsWith(".mp4") ||
            lower.endsWith(".webm") ||
            lower.endsWith(".mov") ||
            lower.endsWith(".m4v")
    }
}
