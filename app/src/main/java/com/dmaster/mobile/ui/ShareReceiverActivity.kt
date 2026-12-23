package com.dmaster.mobile.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.dmaster.mobile.DmasterApp
import com.dmaster.mobile.R
import com.dmaster.mobile.core.MediaResolver
import com.dmaster.mobile.core.ThumbnailLoader
import com.dmaster.mobile.model.Formatters
import com.dmaster.mobile.model.MediaQuality
import com.dmaster.mobile.model.ResolvedMedia
import com.dmaster.mobile.model.StreamKind
import com.dmaster.mobile.service.DownloadService
import com.dmaster.mobile.service.OverlayService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Shows a sleek dark Quick Download bottom sheet right over Instagram when sharing a video
 * (or tapping the hovering Dmaster logo):
 * - Select a quality (highest pre-selected with checkmark) -> tap Download -> download starts
 *   immediately in the background AND this sheet disappears straight back to Instagram!
 * - If "One-Tap Highest Quality" is ON in Settings, skips the sheet completely and starts
 *   downloading the highest quality immediately!
 */
class ShareReceiverActivity : AppCompatActivity() {

    private var handled = false
    private var sheetShown = false
    private var resolvedMedia: ResolvedMedia? = null
    private var selectedIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            handled = true
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val url = MediaResolver.extractFirstUrl(sharedText)
            if (url == null) {
                Toast.makeText(this, "No valid video link found.", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            val oneTap = DmasterApp.instance.settings.current.oneTapHighestQuality
            if (oneTap) {
                processOneTap(url)
            } else {
                showQuickSheetAndResolve(url)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        val act = intent?.action
        if (act == ACTION_ONE_TAP_FROM_OVERLAY || act == ACTION_AUTO_CHECK_CLIPBOARD) {
            handled = true
            val isOneTap = act == ACTION_ONE_TAP_FROM_OVERLAY
            val clipUrl = readClipboardText()?.let { MediaResolver.extractFirstUrl(it) }
            val lastUrl = DmasterApp.instance.downloads.lastSharedUrlFlow.value.ifBlank { null }
            val url = clipUrl ?: (if (isOneTap) lastUrl else null)

            if (url == null) {
                if (isOneTap && DmasterApp.instance.downloads.detectedMediaFlow.value.isEmpty()) {
                    Toast.makeText(
                        this,
                        "Tap Share → Copy Link on the video first, or Share → Dmaster.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                openOverlayPanel()
                finish()
                return
            }

            if (isOneTap) {
                processOneTap(url)
            } else {
                showQuickSheetAndResolve(url)
            }
        }
    }

    private fun readClipboardText(): String? = runCatching {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
    }.getOrNull()

    private fun processOneTap(url: String) {
        DmasterApp.instance.downloads.setLastSharedUrl(url)
        Toast.makeText(this, "Dmaster: Downloading highest quality…", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            MediaResolver.resolve(url)
                .onSuccess { media ->
                    DmasterApp.instance.downloads.upsertDetected(media)
                    val preferred = DmasterApp.instance.settings.current.preferredQuality
                    val best = media.pickPreferred(preferred)
                    if (best != null) {
                        DownloadService.enqueue(applicationContext, media, best)
                        Toast.makeText(
                            applicationContext,
                            "Downloading ${best.label}…",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                .onFailure { err ->
                    Toast.makeText(
                        applicationContext,
                        err.message ?: "Could not fetch video.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            finish()
        }
    }

    private fun showQuickSheetAndResolve(url: String) {
        sheetShown = true
        DmasterApp.instance.downloads.setLastSharedUrl(url)
        setContentView(R.layout.activity_quick_download)

        val scrim = findViewById<View>(R.id.quickScrim)
        val sheet = findViewById<View>(R.id.quickSheet)
        val previewRow = findViewById<View>(R.id.quickPreviewRow)
        val ivThumb = findViewById<ImageView>(R.id.ivQuickThumb)
        val tvTitle = findViewById<TextView>(R.id.tvQuickTitle)
        val tvMeta = findViewById<TextView>(R.id.tvQuickMeta)
        val loadingRow = findViewById<View>(R.id.quickLoadingRow)
        val tvSection = findViewById<View>(R.id.tvQuickSection)
        val listContainer = findViewById<LinearLayout>(R.id.quickQualityList)
        val tvError = findViewById<TextView>(R.id.tvQuickError)
        val btnDownload = findViewById<TextView>(R.id.btnQuickDownload)

        val baseBottom = sheet.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(scrim) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            sheet.setPadding(sheet.paddingLeft, sheet.paddingTop, sheet.paddingRight, baseBottom + bars.bottom)
            insets
        }

        // Tap outside the dimmed scrim to dismiss cleanly right back to Instagram
        scrim.setOnClickListener { finishWithoutAnim() }

        btnDownload.setOnClickListener {
            val media = resolvedMedia ?: return@setOnClickListener
            val quality = media.qualities.getOrNull(selectedIndex) ?: return@setOnClickListener
            DownloadService.enqueue(applicationContext, media, quality)
            Toast.makeText(
                applicationContext,
                "Downloading ${quality.label}…",
                Toast.LENGTH_SHORT
            ).show()
            // Disappear immediately right back to Instagram!
            finishWithoutAnim()
        }

        lifecycleScope.launch {
            MediaResolver.resolve(url)
                .onSuccess { media ->
                    DmasterApp.instance.downloads.upsertDetected(media)
                    val withAudio = if (media.qualities.isNotEmpty() && !media.isLive) {
                        val ref = media.qualities.first()
                        val audioOption = MediaQuality(
                            url = ref.url,
                            audioUrl = ref.audioUrl,
                            kind = StreamKind.AUDIO,
                            label = "Audio (M4A)",
                            codec = "AAC",
                            isProgressive = false
                        )
                        media.copy(qualities = media.qualities + audioOption)
                    } else {
                        media
                    }
                    resolvedMedia = withAudio
                    val pref = DmasterApp.instance.settings.current.preferredQuality
                    val prefTarget = withAudio.pickPreferred(pref)
                    selectedIndex = withAudio.qualities.indexOfFirst { it.id == prefTarget?.id }.coerceAtLeast(0)
                    loadingRow.visibility = View.GONE

                    previewRow.visibility = View.VISIBLE
                    ThumbnailLoader.load(withAudio.thumbnailUrl, ivThumb)
                    tvTitle.text = withAudio.title
                    tvMeta.text = buildList {
                        add(withAudio.host)
                        if (withAudio.durationSec > 0) add(Formatters.formatDuration(withAudio.durationSec))
                        add("Video + Audio / M4A")
                    }.joinToString(" • ")

                    tvSection.visibility = View.VISIBLE
                    btnDownload.visibility = View.VISIBLE
                    renderQualityRows(listContainer, withAudio.qualities, btnDownload)

                    // Probe file sizes asynchronously so e.g. "3.0 MB" shows next to checkmark
                    withAudio.qualities.forEachIndexed { idx, q ->
                        if (q.kind != StreamKind.HLS && q.kind != StreamKind.AUDIO && q.sizeBytes <= 0L) {
                            launch {
                                val size = fetchContentLength(q.url) + (q.audioUrl?.let { fetchContentLength(it) } ?: 0L)
                                if (size > 0L && !isFinishing) {
                                    val sizeTv = listContainer.getChildAt(idx)?.findViewById<TextView>(R.id.tvQuickRowSize)
                                    sizeTv?.text = Formatters.formatBytes(size)
                                }
                            }
                        }
                    }
                }
                .onFailure { err ->
                    loadingRow.visibility = View.GONE
                    tvError.visibility = View.VISIBLE
                    tvError.text = err.message ?: "Could not fetch video at this link."
                }
        }
    }

    private fun renderQualityRows(
        container: LinearLayout,
        qualities: List<MediaQuality>,
        btnDownload: TextView
    ) {
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)

        qualities.forEachIndexed { idx, q ->
            val row = inflater.inflate(R.layout.item_quick_quality_row, container, false)
            val tvLabel = row.findViewById<TextView>(R.id.tvQuickRowLabel)
            val tvBest = row.findViewById<TextView>(R.id.tvQuickRowBest)
            val tvSub = row.findViewById<TextView>(R.id.tvQuickRowSub)
            val tvSize = row.findViewById<TextView>(R.id.tvQuickRowSize)
            val radio = row.findViewById<FrameLayout>(R.id.quickRowRadio)
            val check = row.findViewById<ImageView>(R.id.ivQuickRowCheck)

            tvLabel.text = q.label
            tvBest.visibility = if (idx == 0 && qualities.size > 1) View.VISIBLE else View.GONE
            tvSub.text = buildList {
                if (q.resolutionText.isNotBlank()) add(q.resolutionText)
                if (q.codec.isNotBlank()) add(q.codec)
            }.joinToString(" • ")
            tvSize.text = if (q.sizeBytes > 0) Formatters.formatBytes(q.sizeBytes) else ""

            val isSelected = idx == selectedIndex
            radio.setBackgroundResource(if (isSelected) R.drawable.bg_radio_checked else R.drawable.bg_radio_unchecked)
            check.visibility = if (isSelected) View.VISIBLE else View.GONE

            row.setOnClickListener {
                selectedIndex = idx
                // Refresh checkmark state across all rows
                for (i in 0 until container.childCount) {
                    val child = container.getChildAt(i)
                    val r = child.findViewById<FrameLayout>(R.id.quickRowRadio)
                    val c = child.findViewById<ImageView>(R.id.ivQuickRowCheck)
                    val sel = i == selectedIndex
                    r.setBackgroundResource(if (sel) R.drawable.bg_radio_checked else R.drawable.bg_radio_unchecked)
                    c.visibility = if (sel) View.VISIBLE else View.GONE
                }
                btnDownload.text = if (q.isLive) "Record Live" else "Download ${q.label}"
            }

            container.addView(row)
        }

        val initial = qualities.getOrNull(selectedIndex)
        btnDownload.text = if (initial?.isLive == true) "Record Live" else "Download"
    }

    private suspend fun fetchContentLength(url: String): Long = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 5_000
                readTimeout = 5_000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode in 200..299) conn.contentLengthLong.coerceAtLeast(0L) else 0L
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(0L)
    }

    private fun openOverlayPanel() {
        if (Settings.canDrawOverlays(this)) {
            startForegroundService(
                Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_OPEN_PANEL
                }
            )
        } else {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
    }

    private fun finishWithoutAnim() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val ACTION_ONE_TAP_FROM_OVERLAY = "com.dmaster.mobile.ACTION_ONE_TAP_FROM_OVERLAY"
        const val ACTION_AUTO_CHECK_CLIPBOARD = "com.dmaster.mobile.ACTION_AUTO_CHECK_CLIPBOARD"
    }
}
