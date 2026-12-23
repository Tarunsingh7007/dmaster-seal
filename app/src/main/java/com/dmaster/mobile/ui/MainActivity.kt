package com.dmaster.mobile.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.dmaster.mobile.DmasterApp
import com.dmaster.mobile.R
import com.dmaster.mobile.core.MediaResolver
import com.dmaster.mobile.core.SealDownloaderEngine
import com.dmaster.mobile.model.DownloadStatus
import com.dmaster.mobile.model.DownloadTask
import com.dmaster.mobile.model.FilenameTemplate
import com.dmaster.mobile.model.StreamKind
import com.dmaster.mobile.service.DownloadService
import com.dmaster.mobile.service.OverlayService
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startFloatingOverlay() }

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            requestNotificationsAndStartOverlay()
        } else {
            Toast.makeText(this, "Allow 'Display over other apps' to hover the Dmaster logo.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val store = DmasterApp.instance.settings
        AppCompatDelegate.setDefaultNightMode(
            if (store.current.darkTheme) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Fix Android 15 edge-to-edge: pad header below status bar & scroll above nav bar
        val mainHeader = findViewById<View>(R.id.mainHeader)
        val mainScroll = findViewById<ScrollView>(R.id.mainScroll)
        val baseHeaderTop = mainHeader.paddingTop
        val baseScrollBottom = mainScroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.mainRoot)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            mainHeader.setPadding(
                mainHeader.paddingLeft,
                baseHeaderTop + bars.top,
                mainHeader.paddingRight,
                mainHeader.paddingBottom
            )
            mainScroll.setPadding(
                mainScroll.paddingLeft,
                mainScroll.paddingTop,
                mainScroll.paddingRight,
                baseScrollBottom + bars.bottom
            )
            insets
        }

        val btnOpenDownloads = findViewById<View>(R.id.btnOpenDownloads)
        val tvHeaderDownloadsCount = findViewById<TextView>(R.id.tvHeaderDownloadsCount)
        val btnOpenBrowser = findViewById<ImageView>(R.id.btnOpenBrowser)
        val btnToggleOverlay = findViewById<TextView>(R.id.btnToggleOverlay)
        val btnSetupIgAuto = findViewById<TextView>(R.id.btnSetupIgAuto)
        val etMainUrl = findViewById<EditText>(R.id.etMainUrl)
        val btnMainPaste = findViewById<TextView>(R.id.btnMainPaste)
        val btnMainFetch = findViewById<TextView>(R.id.btnMainFetch)
        val btnBatchQueue = findViewById<TextView>(R.id.btnBatchQueue)
        val tvMainStatus = findViewById<TextView>(R.id.tvMainStatus)
        val detectedHeaderRow = findViewById<View>(R.id.detectedHeaderRow)
        val tvDetectedHeader = findViewById<TextView>(R.id.tvDetectedHeader)
        val btnClearDetected = findViewById<TextView>(R.id.btnClearDetected)
        val mediaContainer = findViewById<LinearLayout>(R.id.mainMediaContainer)
        val downloadsContainer = findViewById<LinearLayout>(R.id.mainDownloadsContainer)
        val btnClearDone = findViewById<TextView>(R.id.btnMainClearDone)

        val swOneTap = findViewById<SwitchCompat>(R.id.swMainOneTap)
        val swIgOnly = findViewById<SwitchCompat>(R.id.swMainIgOnly)
        val swWifiOnly = findViewById<SwitchCompat>(R.id.swMainWifiOnly)
        val btnPrefQuality = findViewById<TextView>(R.id.btnPrefQuality)
        val btnFilenameTemplate = findViewById<TextView>(R.id.btnFilenameTemplate)
        val btnParallelConns = findViewById<TextView>(R.id.btnParallelConns)
        val etSubfolder = findViewById<EditText>(R.id.etSubfolder)
        val swSaveThumb = findViewById<SwitchCompat>(R.id.swSaveThumb)
        val swSaveSubs = findViewById<SwitchCompat>(R.id.swSaveSubs)
        val swDynamicColor = findViewById<SwitchCompat>(R.id.swDynamicColor)
        val swDark = findViewById<SwitchCompat>(R.id.swMainDark)

        // Hydrate Settings
        val cur = store.current
        swOneTap.isChecked = cur.oneTapHighestQuality
        swIgOnly.isChecked = cur.autoShowOverInstagramOnly
        swWifiOnly.isChecked = cur.wifiOnly
        btnPrefQuality.text = cur.preferredQuality
        btnFilenameTemplate.text = cur.filenameTemplate.label
        btnParallelConns.text = "${cur.parallelConnections}×"
        etSubfolder.setText(cur.subfolder)
        swSaveThumb.isChecked = cur.saveThumbnail
        swSaveSubs.isChecked = cur.downloadSubtitles
        swDynamicColor.isChecked = cur.dynamicColor
        swDark.isChecked = cur.darkTheme

        val qualityOptions = listOf("Highest", "1080p", "720p", "480p", "360p")
        btnPrefQuality.setOnClickListener {
            val idx = qualityOptions.indexOf(store.current.preferredQuality)
            val next = qualityOptions[(idx + 1) % qualityOptions.size]
            store.update { it.copy(preferredQuality = next) }
            btnPrefQuality.text = next
        }

        val templates = FilenameTemplate.values().toList()
        btnFilenameTemplate.setOnClickListener {
            val idx = templates.indexOf(store.current.filenameTemplate)
            val next = templates[(idx + 1) % templates.size]
            store.update { it.copy(filenameTemplate = next) }
            btnFilenameTemplate.text = next.label
        }

        val connOptions = listOf(1, 4, 6, 8)
        btnParallelConns.setOnClickListener {
            val idx = connOptions.indexOf(store.current.parallelConnections)
            val next = connOptions[(idx + 1) % connOptions.size]
            store.update { it.copy(parallelConnections = next) }
            btnParallelConns.text = "${next}×"
        }

        etSubfolder.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val clean = etSubfolder.text?.toString()?.trim()?.ifBlank { "Dmaster" } ?: "Dmaster"
                store.update { it.copy(subfolder = clean) }
            }
        }

        swSaveThumb.setOnCheckedChangeListener { _, checked ->
            store.update { it.copy(saveThumbnail = checked) }
        }

        swSaveSubs.setOnCheckedChangeListener { _, checked ->
            store.update { it.copy(downloadSubtitles = checked) }
        }

        swDynamicColor.setOnCheckedChangeListener { _, checked ->
            store.update { it.copy(dynamicColor = checked) }
            Toast.makeText(this, "Restart Dmaster to apply dynamic colors.", Toast.LENGTH_SHORT).show()
        }

        btnMainPaste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val url = MediaResolver.extractFirstUrl(text) ?: text.trim()
            if (url.isNotBlank()) etMainUrl.setText(url)
            else Toast.makeText(this, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
        }

        btnBatchQueue.setOnClickListener {
            showBatchQueueDialog()
        }

        swOneTap.setOnCheckedChangeListener { _, checked ->
            store.update { it.copy(oneTapHighestQuality = checked) }
            Toast.makeText(
                this,
                if (checked) "One-Tap ON: clicking hovering logo downloads highest quality immediately"
                else "One-Tap OFF: clicking hovering logo opens quality picker",
                Toast.LENGTH_LONG
            ).show()
        }

        swIgOnly.setOnCheckedChangeListener { _, checked ->
            store.update { it.copy(autoShowOverInstagramOnly = checked) }
        }

        swWifiOnly.setOnCheckedChangeListener { _, checked ->
            store.update { it.copy(wifiOnly = checked) }
        }

        swDark.setOnCheckedChangeListener { _, checked ->
            store.update { it.copy(darkTheme = checked) }
            AppCompatDelegate.setDefaultNightMode(
                if (checked) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
        }

        btnOpenDownloads.setOnClickListener {
            startActivity(Intent(this, DownloadsActivity::class.java))
        }

        btnClearDetected.setOnClickListener {
            DmasterApp.instance.downloads.clearDetected()
        }

        btnOpenBrowser.setOnClickListener {
            startActivity(Intent(this, BrowserActivity::class.java))
        }

        btnToggleOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermLauncher.launch(intent)
            } else {
                requestNotificationsAndStartOverlay()
            }
        }

        btnSetupIgAuto.setOnClickListener {
            Toast.makeText(
                this,
                "Enable 'Dmaster' so the hovering logo shows automatically over Instagram.",
                Toast.LENGTH_LONG
            ).show()
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        btnMainFetch.setOnClickListener {
            val raw = etMainUrl.text?.toString().orEmpty()
            val url = MediaResolver.extractFirstUrl(raw)
            if (url == null) {
                tvMainStatus.visibility = View.VISIBLE
                tvMainStatus.text = "Enter a valid http/https video link."
                return@setOnClickListener
            }
            tvMainStatus.visibility = View.VISIBLE
            tvMainStatus.text = "Fetching available qualities…"
            DmasterApp.instance.downloads.setLastSharedUrl(url)

            lifecycleScope.launch {
                MediaResolver.resolve(url)
                    .onSuccess { media ->
                        DmasterApp.instance.downloads.upsertDetected(media)
                        tvMainStatus.text = "Ready: ${media.qualities.size} quality option(s) (Highest → Lowest)."
                    }
                    .onFailure { err ->
                        // If Dmaster's native MP4/HLS resolver cannot inspect the page,
                        // fall back to Seal's yt-dlp extractor for supported public sites.
                        tvMainStatus.text = "Dmaster resolver couldn't inspect this link. Trying yt-dlp…"
                        val subfolder = DmasterApp.instance.settings.current.subfolder
                        runCatching {
                            SealDownloaderEngine.downloadBest(this@MainActivity, url, subfolder) { percent, detail ->
                                runOnUiThread {
                                    val pct = (percent * 100).toInt()
                                    tvMainStatus.text = if (detail.isNotBlank()) {
                                        "yt-dlp: $pct% • ${detail.take(100)}"
                                    } else {
                                        "yt-dlp downloading: $pct%"
                                    }
                                }
                            }
                        }.onSuccess { result ->
                            val cleanTitle = result.fileName.substringBeforeLast('.')
                            DmasterApp.instance.downloads.addTask(
                                DownloadTask(
                                    title = cleanTitle,
                                    url = url,
                                    pageUrl = url,
                                    kind = StreamKind.DIRECT,
                                    qualityLabel = "Best",
                                    status = DownloadStatus.COMPLETED,
                                    percent = 100,
                                    downloadedBytes = result.sizeBytes,
                                    totalBytes = result.sizeBytes,
                                    savedUri = result.savedUri?.toString().orEmpty(),
                                    savedPath = result.savedPath
                                )
                            )
                            tvMainStatus.text = "Saved: ${result.savedPath}"
                            Toast.makeText(this@MainActivity, "yt-dlp download completed!", Toast.LENGTH_LONG).show()
                        }.onFailure { downloadError ->
                            tvMainStatus.text = downloadError.message
                                ?: err.message
                                ?: "Unable to download this link."
                        }
                    }
            }
        }

        btnClearDone.setOnClickListener {
            DmasterApp.instance.downloads.clearCompleted()
        }

        // Observe detected media & downloads
        lifecycleScope.launch {
            DmasterApp.instance.downloads.detectedMediaFlow.collectLatest { list ->
                detectedHeaderRow.visibility = if (list.isNotEmpty()) View.VISIBLE else View.GONE
                tvDetectedHeader.text = "Detected Videos (${list.size})"
                MediaUiHelper.populateMediaList(this@MainActivity, mediaContainer, list)
            }
        }

        lifecycleScope.launch {
            DmasterApp.instance.downloads.tasksFlow.collectLatest { list ->
                val doneCount = list.count { it.status == DownloadStatus.COMPLETED }
                tvHeaderDownloadsCount.text = if (doneCount > 0) "Videos ($doneCount)" else "Videos"
                MediaUiHelper.populateDownloadsList(this@MainActivity, downloadsContainer, list)
            }
        }
    }

    private fun showBatchQueueDialog() {
        val input = EditText(this).apply {
            hint = "Paste multiple video links (one per line)…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 5
            maxLines = 10
            setPadding(40, 32, 40, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Batch Download Queue")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Download All") { _, _ ->
                val urls = input.text?.toString().orEmpty()
                    .lineSequence()
                    .mapNotNull { MediaResolver.extractFirstUrl(it) }
                    .distinct()
                    .toList()
                if (urls.isEmpty()) {
                    Toast.makeText(this, "No valid http/https links found.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, "Queueing ${urls.size} video(s)…", Toast.LENGTH_SHORT).show()
                val pref = DmasterApp.instance.settings.current.preferredQuality
                val subfolder = DmasterApp.instance.settings.current.subfolder
                lifecycleScope.launch {
                    var ok = 0
                    for (u in urls) {
                        val resolved = MediaResolver.resolve(u)
                        if (resolved.isSuccess) {
                            val media = resolved.getOrThrow()
                            DmasterApp.instance.downloads.upsertDetected(media)
                            val target = media.pickPreferred(pref)
                            if (target != null) {
                                DownloadService.enqueue(applicationContext, media, target)
                                ok++
                            }
                        } else {
                            val yt = runCatching {
                                SealDownloaderEngine.downloadBest(applicationContext, u, subfolder)
                            }.getOrNull()
                            if (yt != null) {
                                DmasterApp.instance.downloads.addTask(
                                    DownloadTask(
                                        title = yt.fileName.substringBeforeLast('.'),
                                        url = u,
                                        pageUrl = u,
                                        kind = StreamKind.DIRECT,
                                        qualityLabel = "Best",
                                        status = DownloadStatus.COMPLETED,
                                        percent = 100,
                                        downloadedBytes = yt.sizeBytes,
                                        totalBytes = yt.sizeBytes,
                                        savedUri = yt.savedUri?.toString().orEmpty(),
                                        savedPath = yt.savedPath
                                    )
                                )
                                ok++
                            }
                        }
                    }
                    Toast.makeText(applicationContext, "Completed/started $ok of ${urls.size} download(s).", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun requestNotificationsAndStartOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        startFloatingOverlay()
    }

    private fun startFloatingOverlay() {
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_SHOW
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Toast.makeText(this, "Floating Dmaster logo is now active!", Toast.LENGTH_SHORT).show()
    }
}
