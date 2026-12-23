package com.dmaster.mobile.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.dmaster.mobile.DmasterApp
import com.dmaster.mobile.R
import com.dmaster.mobile.core.ThumbnailLoader
import com.dmaster.mobile.model.DownloadStatus
import com.dmaster.mobile.model.DownloadTask
import com.dmaster.mobile.model.Formatters
import com.dmaster.mobile.model.MediaQuality
import com.dmaster.mobile.model.ResolvedMedia
import com.dmaster.mobile.model.StreamKind
import com.dmaster.mobile.service.DownloadService

/**
 * Shared card renderer used identically by both the hovering Overlay Panel
 * and MainActivity so both display the same Dmaster thumbnail + Video+Audio
 * quality ladder (Highest -> Lowest).
 */
object MediaUiHelper {

    fun populateMediaList(
        context: Context,
        container: LinearLayout,
        items: List<ResolvedMedia>,
        onDownloadStarted: ((DownloadTask) -> Unit)? = null
    ) {
        container.removeAllViews()
        val inflater = LayoutInflater.from(context)

        for (media in items) {
            val card = inflater.inflate(R.layout.item_media_card, container, false)
            val ivThumb = card.findViewById<ImageView>(R.id.ivThumb)
            val tvThumbQ = card.findViewById<TextView>(R.id.tvThumbQuality)
            val tvThumbDur = card.findViewById<TextView>(R.id.tvThumbDuration)
            val tvFormat = card.findViewById<TextView>(R.id.tvBadgeFormat)
            val tvCombined = card.findViewById<TextView>(R.id.tvBadgeCombined)
            val tvTitle = card.findViewById<TextView>(R.id.tvTitle)
            val tvMeta = card.findViewById<TextView>(R.id.tvMeta)
            val qContainer = card.findViewById<LinearLayout>(R.id.qualitiesContainer)

            val best = media.bestQuality
            ThumbnailLoader.load(media.thumbnailUrl, ivThumb)

            tvThumbQ.text = best?.label ?: "HD"
            if (media.isLive) {
                tvThumbDur.visibility = View.VISIBLE
                tvThumbDur.text = "LIVE"
                tvThumbDur.setBackgroundColor(ContextCompat.getColor(context, R.color.dm_danger))
            } else if (media.durationSec > 0) {
                tvThumbDur.visibility = View.VISIBLE
                tvThumbDur.text = Formatters.formatDuration(media.durationSec)
            } else {
                tvThumbDur.visibility = View.GONE
            }

            tvFormat.text = if (best?.kind == StreamKind.HLS) "HLS" else "MP4"
            tvCombined.visibility = if (best?.isCombinedVideoAudio != false) View.VISIBLE else View.GONE
            tvTitle.text = media.title

            val metaParts = buildList {
                if (media.host.isNotBlank()) add(media.host)
                best?.resolutionText?.takeIf { it.isNotBlank() }?.let { add(it) }
                best?.codec?.takeIf { it.isNotBlank() }?.let { add(it) }
                if (media.qualities.size > 1) add("${media.qualities.size} qualities")
            }
            tvMeta.text = metaParts.joinToString(" • ")

            media.qualities.forEachIndexed { idx, q ->
                val row = inflater.inflate(R.layout.item_quality_row, qContainer, false)
                val root = row.findViewById<LinearLayout>(R.id.qualityRowRoot)
                val tvLabel = row.findViewById<TextView>(R.id.tvQualityLabel)
                val tvBest = row.findViewById<TextView>(R.id.tvBestTag)
                val tvSub = row.findViewById<TextView>(R.id.tvQualitySub)
                val btnDl = row.findViewById<TextView>(R.id.btnDownloadQuality)

                if (idx == 0) {
                    root.setBackgroundResource(R.drawable.bg_quality_best)
                    tvBest.visibility = View.VISIBLE
                }

                tvLabel.text = q.label
                val sub = buildList {
                    if (q.resolutionText.isNotBlank()) add(q.resolutionText)
                    if (q.codec.isNotBlank()) add(q.codec)
                    if (q.frameRate > 0) add("${q.frameRate}fps")
                    if (q.isCombinedVideoAudio) add("Video+Audio")
                }.joinToString(" • ")
                tvSub.text = sub.ifBlank { if (q.kind == StreamKind.HLS) "HLS Stream" else "MP4" }

                btnDl.text = if (q.isLive) "Record" else if (idx == 0) "Download" else "Get"
                btnDl.setOnClickListener {
                    val task = DownloadService.enqueue(context, media, q)
                    onDownloadStarted?.invoke(task)
                }

                qContainer.addView(row)
            }

            container.addView(card)
        }
    }

    fun populateDownloadsList(
        context: Context,
        container: LinearLayout,
        tasks: List<DownloadTask>
    ) {
        container.removeAllViews()
        if (tasks.isEmpty()) {
            val empty = TextView(context).apply {
                text = "No downloads yet."
                setTextColor(ContextCompat.getColor(context, R.color.dm_text_muted))
                textSize = 12.5f
                setPadding(16, 40, 16, 40)
                gravity = android.view.Gravity.CENTER
            }
            container.addView(empty)
            return
        }

        val inflater = LayoutInflater.from(context)
        for (t in tasks) {
            val card = inflater.inflate(R.layout.item_download_task, container, false)
            val ivThumb = card.findViewById<ImageView>(R.id.ivTaskThumb)
            val tvQ = card.findViewById<TextView>(R.id.tvTaskQuality)
            val tvStatus = card.findViewById<TextView>(R.id.tvTaskStatus)
            val tvTitle = card.findViewById<TextView>(R.id.tvTaskTitle)
            val tvStats = card.findViewById<TextView>(R.id.tvTaskStats)
            val pb = card.findViewById<ProgressBar>(R.id.pbTask)
            val tvError = card.findViewById<TextView>(R.id.tvTaskError)
            val btnPrimary = card.findViewById<TextView>(R.id.btnTaskPrimary)
            val btnSecondary = card.findViewById<TextView>(R.id.btnTaskSecondary)

            ThumbnailLoader.load(t.thumbnailUrl, ivThumb)
            tvQ.text = t.qualityLabel
            tvStatus.text = t.status.name
            tvTitle.text = t.title

            val stats = buildList {
                if (t.status == DownloadStatus.RECORDING) {
                    add(Formatters.formatDuration(t.durationSec))
                    add("${t.completedSegments} segs")
                } else if (t.totalSegments > 0) {
                    add("${t.completedSegments}/${t.totalSegments} segs")
                }
                add(Formatters.formatBytes(t.downloadedBytes))
                if (t.speedBytesPerSec > 0) add("${Formatters.formatBytes(t.speedBytesPerSec)}/s")
                if (t.status == DownloadStatus.DOWNLOADING) add("${t.percent}%")
            }.filter { it.isNotBlank() && it != "—" }
            tvStats.text = stats.joinToString(" • ")

            pb.progress = if (t.status == DownloadStatus.COMPLETED) 100 else t.percent
            pb.isIndeterminate = t.status == DownloadStatus.PREPARING || t.status == DownloadStatus.RECORDING

            if (t.error.isNotBlank()) {
                tvError.visibility = View.VISIBLE
                tvError.text = t.error
            } else {
                tvError.visibility = View.GONE
            }

            when (t.status) {
                DownloadStatus.RECORDING -> {
                    btnPrimary.text = "Stop & Save"
                    btnPrimary.setOnClickListener { DownloadService.stopAndSave(context, t.id) }
                    btnSecondary.visibility = View.VISIBLE
                    btnSecondary.text = "Cancel"
                    btnSecondary.setOnClickListener { DownloadService.cancel(context, t.id) }
                }
                DownloadStatus.COMPLETED -> {
                    val mimeType = if (t.kind == StreamKind.AUDIO) "audio/*" else "video/*"
                    btnPrimary.text = if (t.kind == StreamKind.AUDIO) "Play Audio" else "Open Video"
                    btnPrimary.setOnClickListener {
                        if (t.savedUri.isNotBlank()) {
                            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(Uri.parse(t.savedUri), mimeType)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching { context.startActivity(viewIntent) }
                        }
                    }
                    btnSecondary.visibility = if (t.savedUri.isNotBlank()) View.VISIBLE else View.GONE
                    btnSecondary.text = "Share"
                    btnSecondary.setOnClickListener {
                        if (t.savedUri.isNotBlank()) {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = mimeType
                                putExtra(Intent.EXTRA_STREAM, Uri.parse(t.savedUri))
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching {
                                context.startActivity(Intent.createChooser(shareIntent, "Share via"))
                            }
                        }
                    }
                }
                DownloadStatus.FAILED, DownloadStatus.CANCELLED -> {
                    btnPrimary.text = "Retry"
                    btnPrimary.setOnClickListener { DownloadService.retry(context, t) }
                    btnSecondary.visibility = View.VISIBLE
                    btnSecondary.text = "Remove"
                    btnSecondary.setOnClickListener { DmasterApp.instance.downloads.removeTask(t.id) }
                }
                else -> {
                    btnPrimary.text = "Cancel"
                    btnPrimary.setOnClickListener { DownloadService.cancel(context, t.id) }
                    btnSecondary.visibility = View.GONE
                }
            }

            container.addView(card)
        }
    }
}
