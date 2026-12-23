package com.dmaster.mobile.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.dmaster.mobile.DmasterApp
import com.dmaster.mobile.R
import com.dmaster.mobile.core.MediaResolver
import com.dmaster.mobile.ui.MainActivity
import com.dmaster.mobile.ui.MediaUiHelper
import com.dmaster.mobile.ui.ShareReceiverActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var bubbleView: View? = null
    private var closeView: View? = null
    private var panelView: View? = null
    private lateinit var bubbleParams: WindowManager.LayoutParams

    private var oneTapDot: View? = null
    private var overlayMediaContainer: LinearLayout? = null
    private var overlayDownloadsContainer: LinearLayout? = null
    private var overlayStatusTv: TextView? = null
    private var overlaySubTv: TextView? = null

    private var isTemporarilyHidden = false
    private var activeTab = TAB_DETECTED

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        scope.launch {
            DmasterApp.instance.settings.settingsFlow.collectLatest { s ->
                oneTapDot?.visibility = if (s.oneTapHighestQuality) View.VISIBLE else View.GONE
                overlaySubTv?.text = if (s.oneTapHighestQuality) {
                    "One-Tap Highest Quality ON"
                } else {
                    "Video & HLS Stream Downloader"
                }
            }
        }

        scope.launch {
            DmasterApp.instance.downloads.detectedMediaFlow.collectLatest { list ->
                val c = overlayMediaContainer ?: return@collectLatest
                MediaUiHelper.populateMediaList(themedContext(), c, list) {
                    switchOverlayTab(TAB_DOWNLOADS)
                }
            }
        }

        scope.launch {
            DmasterApp.instance.downloads.tasksFlow.collectLatest { list ->
                val c = overlayDownloadsContainer ?: return@collectLatest
                MediaUiHelper.populateDownloadsList(themedContext(), c, list)
            }
        }
    }

    private fun themedContext() = ContextThemeWrapper(this, R.style.Theme_Dmaster)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                removeAllViews()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_HIDE_TEMP -> {
                isTemporarilyHidden = true
                bubbleView?.visibility = View.GONE
                closePanel()
                return START_STICKY
            }
            ACTION_OPEN_PANEL -> {
                startForegroundOverlay()
                isTemporarilyHidden = false
                showBubble()
                openPanel()
                return START_STICKY
            }
            else -> {
                startForegroundOverlay()
                isTemporarilyHidden = false
                showBubble()
                bubbleView?.visibility = View.VISIBLE
            }
        }
        return START_STICKY
    }

    private fun startForegroundOverlay() {
        val openApp = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val oneTap = DmasterApp.instance.settings.current.oneTapHighestQuality
        val notif: Notification = NotificationCompat.Builder(this, DmasterApp.CHANNEL_OVERLAY)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(getString(R.string.overlay_notif_title))
            .setContentText(
                if (oneTap) getString(R.string.overlay_notif_one_tap)
                else getString(R.string.overlay_notif_text)
            )
            .setContentIntent(openApp)
            .addAction(0, getString(R.string.action_stop_overlay), stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubbleView != null) {
            bubbleView?.visibility = if (isTemporarilyHidden) View.GONE else View.VISIBLE
            return
        }

        val dm = resources.displayMetrics
        val store = DmasterApp.instance.settings
        val initX = if (store.bubbleX >= 0) store.bubbleX else dm.widthPixels - dp(72)
        val initY = store.bubbleY.coerceIn(dp(60), (dm.heightPixels - dp(160)).coerceAtLeast(dp(80)))

        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
        }

        val view = LayoutInflater.from(themedContext()).inflate(R.layout.overlay_bubble, null)
        oneTapDot = view.findViewById(R.id.oneTapDot)
        oneTapDot?.visibility = if (store.current.oneTapHighestQuality) View.VISIBLE else View.GONE

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = bubbleParams.x
                    startY = bubbleParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (!moved && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                        moved = true
                        showCloseTarget()
                    }
                    if (moved) {
                        bubbleParams.x = startX + dx
                        bubbleParams.y = startY + dy
                        runCatching { wm.updateViewLayout(view, bubbleParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    hideCloseTarget()
                    if (!moved) {
                        handleBubbleClick()
                    } else {
                        val metrics = resources.displayMetrics
                        if (event.rawY > metrics.heightPixels - dp(120)) {
                            removeAllViews()
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        } else {
                            // Snap smoothly to nearest left/right edge
                            bubbleParams.x = if (bubbleParams.x + dp(32) < metrics.widthPixels / 2) {
                                dp(6)
                            } else {
                                metrics.widthPixels - dp(70)
                            }
                            store.bubbleX = bubbleParams.x
                            store.bubbleY = bubbleParams.y
                            runCatching { wm.updateViewLayout(view, bubbleParams) }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        wm.addView(view, bubbleParams)
        bubbleView = view
    }

    /**
     * Core click handler for the hovering Dmaster logo:
     * Always routes through ShareReceiverActivity trampoline so Android 10–15 allows reading
     * any copied link from the clipboard on tap:
     * - If "One-Tap Highest Quality" is ON -> immediately downloads highest quality Video+Audio!
     * - If OFF -> auto-fetches any copied link and opens the full Dmaster overlay sheet.
     */
    private fun handleBubbleClick() {
        val oneTap = DmasterApp.instance.settings.current.oneTapHighestQuality
        val trampoline = Intent(this, ShareReceiverActivity::class.java).apply {
            action = if (oneTap) {
                ShareReceiverActivity.ACTION_ONE_TAP_FROM_OVERLAY
            } else {
                ShareReceiverActivity.ACTION_AUTO_CHECK_CLIPBOARD
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        startActivity(trampoline)
    }

    private fun openPanel() {
        if (panelView != null) {
            closePanel()
            return
        }

        val ctx = themedContext()
        val view = LayoutInflater.from(ctx).inflate(R.layout.overlay_panel, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        val scrim = view.findViewById<View>(R.id.panelScrim)
        val btnClose = view.findViewById<TextView>(R.id.btnOverlayClose)
        val etUrl = view.findViewById<EditText>(R.id.etOverlayUrl)
        val btnFetch = view.findViewById<TextView>(R.id.btnOverlayFetch)
        val btnOpenMain = view.findViewById<TextView>(R.id.btnOpenMainApp)
        val swOneTap = view.findViewById<SwitchCompat>(R.id.swOverlayOneTap)
        val swIgOnly = view.findViewById<SwitchCompat>(R.id.swOverlayIgOnly)

        overlaySubTv = view.findViewById(R.id.overlaySub)
        overlayStatusTv = view.findViewById(R.id.tvOverlayStatus)
        overlayMediaContainer = view.findViewById(R.id.overlayMediaContainer)
        overlayDownloadsContainer = view.findViewById(R.id.overlayDownloadsContainer)

        val cur = DmasterApp.instance.settings.current
        swOneTap.isChecked = cur.oneTapHighestQuality
        swIgOnly.isChecked = cur.autoShowOverInstagramOnly
        overlaySubTv?.text = if (cur.oneTapHighestQuality) {
            "One-Tap Highest Quality ON"
        } else {
            "Video & HLS Stream Downloader"
        }

        swOneTap.setOnCheckedChangeListener { _, isChecked ->
            DmasterApp.instance.settings.update { it.copy(oneTapHighestQuality = isChecked) }
            Toast.makeText(
                this,
                if (isChecked) "One-Tap Highest Quality ON" else "Quality picker mode ON",
                Toast.LENGTH_SHORT
            ).show()
        }

        swIgOnly.setOnCheckedChangeListener { _, isChecked ->
            DmasterApp.instance.settings.update { it.copy(autoShowOverInstagramOnly = isChecked) }
        }

        scrim.setOnClickListener { closePanel() }
        btnClose.setOnClickListener { closePanel() }

        btnOpenMain.setOnClickListener {
            closePanel()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }

        view.findViewById<TextView>(R.id.tabDetected).setOnClickListener { switchOverlayTab(TAB_DETECTED) }
        view.findViewById<TextView>(R.id.tabDownloads).setOnClickListener { switchOverlayTab(TAB_DOWNLOADS) }
        view.findViewById<TextView>(R.id.tabSettings).setOnClickListener { switchOverlayTab(TAB_SETTINGS) }

        btnFetch.setOnClickListener {
            val raw = etUrl.text?.toString().orEmpty()
            val url = MediaResolver.extractFirstUrl(raw)
            if (url == null) {
                overlayStatusTv?.text = "Paste a valid http/https video or Instagram link."
                return@setOnClickListener
            }
            overlayStatusTv?.text = "Resolving available qualities…"
            scope.launch {
                MediaResolver.resolve(url)
                    .onSuccess { media ->
                        DmasterApp.instance.downloads.upsertDetected(media)
                        overlayStatusTv?.text = "Found ${media.qualities.size} quality option(s) (Highest → Lowest)."
                    }
                    .onFailure { err ->
                        overlayStatusTv?.text = err.message ?: "Could not fetch video."
                    }
            }
        }

        // Pre-fill last shared URL if available
        val last = DmasterApp.instance.downloads.lastSharedUrlFlow.value
        if (last.isNotBlank()) etUrl.setText(last)

        panelView = view
        wm.addView(view, params)
        bubbleView?.visibility = View.GONE

        MediaUiHelper.populateMediaList(ctx, overlayMediaContainer!!, DmasterApp.instance.downloads.detectedMediaFlow.value) {
            switchOverlayTab(TAB_DOWNLOADS)
        }
        MediaUiHelper.populateDownloadsList(ctx, overlayDownloadsContainer!!, DmasterApp.instance.downloads.tasksFlow.value)
        switchOverlayTab(activeTab)
    }

    private fun switchOverlayTab(tab: Int) {
        activeTab = tab
        val v = panelView ?: return
        val accent = ContextCompat.getColor(this, R.color.dm_accent)
        val muted = ContextCompat.getColor(this, R.color.dm_text_muted)

        v.findViewById<TextView>(R.id.tabDetected).setTextColor(if (tab == TAB_DETECTED) accent else muted)
        v.findViewById<TextView>(R.id.tabDownloads).setTextColor(if (tab == TAB_DOWNLOADS) accent else muted)
        v.findViewById<TextView>(R.id.tabSettings).setTextColor(if (tab == TAB_SETTINGS) accent else muted)

        v.findViewById<LinearLayout>(R.id.pageDetected).visibility = if (tab == TAB_DETECTED) View.VISIBLE else View.GONE
        v.findViewById<ScrollView>(R.id.pageDownloads).visibility = if (tab == TAB_DOWNLOADS) View.VISIBLE else View.GONE
        v.findViewById<ScrollView>(R.id.pageSettings).visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
    }

    private fun closePanel() {
        panelView?.let {
            runCatching { wm.removeView(it) }
            panelView = null
        }
        overlayMediaContainer = null
        overlayDownloadsContainer = null
        overlayStatusTv = null
        overlaySubTv = null
        if (!isTemporarilyHidden) bubbleView?.visibility = View.VISIBLE
    }

    private fun showCloseTarget() {
        if (closeView != null) return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        val view = LayoutInflater.from(themedContext()).inflate(R.layout.overlay_close_target, null)
        wm.addView(view, params)
        closeView = view
    }

    private fun hideCloseTarget() {
        closeView?.let {
            runCatching { wm.removeView(it) }
            closeView = null
        }
    }

    private fun removeAllViews() {
        closePanel()
        hideCloseTarget()
        bubbleView?.let {
            runCatching { wm.removeView(it) }
            bubbleView = null
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        removeAllViews()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 4101
        private const val TAB_DETECTED = 0
        private const val TAB_DOWNLOADS = 1
        private const val TAB_SETTINGS = 2

        const val ACTION_SHOW = "com.dmaster.mobile.OVERLAY_SHOW"
        const val ACTION_HIDE_TEMP = "com.dmaster.mobile.OVERLAY_HIDE_TEMP"
        const val ACTION_OPEN_PANEL = "com.dmaster.mobile.OVERLAY_OPEN_PANEL"
        const val ACTION_STOP = "com.dmaster.mobile.OVERLAY_STOP"
    }
}
