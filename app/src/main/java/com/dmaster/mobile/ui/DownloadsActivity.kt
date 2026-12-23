package com.dmaster.mobile.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.dmaster.mobile.DmasterApp
import com.dmaster.mobile.R
import com.dmaster.mobile.model.DownloadStatus
import com.dmaster.mobile.model.DownloadTask
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class DownloadsActivity : AppCompatActivity() {

    private var allTasks: List<DownloadTask> = emptyList()
    private var activeFilter: Int = FILTER_ALL
    private var searchQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_downloads)

        val header = findViewById<View>(R.id.downloadsHeader)
        val scroll = findViewById<ScrollView>(R.id.downloadsScroll)
        val baseTop = header.paddingTop
        val baseBottom = scroll.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.downloadsRoot)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            header.setPadding(header.paddingLeft, baseTop + bars.top, header.paddingRight, header.paddingBottom)
            scroll.setPadding(scroll.paddingLeft, scroll.paddingTop, scroll.paddingRight, baseBottom + bars.bottom)
            insets
        }

        val btnBack = findViewById<ImageView>(R.id.btnBack)
        val btnClear = findViewById<TextView>(R.id.btnClearAllDone)
        val tvCount = findViewById<TextView>(R.id.tvDownloadsCount)
        val etSearch = findViewById<EditText>(R.id.etSearchDownloads)
        val container = findViewById<LinearLayout>(R.id.downloadsListContainer)

        val chipAll = findViewById<TextView>(R.id.chipFilterAll)
        val chipActive = findViewById<TextView>(R.id.chipFilterActive)
        val chipDone = findViewById<TextView>(R.id.chipFilterDone)
        val chipFailed = findViewById<TextView>(R.id.chipFilterFailed)

        val updateChips = {
            val map = listOf(
                chipAll to FILTER_ALL,
                chipActive to FILTER_ACTIVE,
                chipDone to FILTER_DONE,
                chipFailed to FILTER_FAILED
            )
            for ((chip, key) in map) {
                val sel = activeFilter == key
                chip.setBackgroundResource(if (sel) R.drawable.bg_pill_accent else R.drawable.bg_pill_muted)
                chip.setTextColor(
                    ContextCompat.getColor(this, if (sel) R.color.dm_white else R.color.dm_text_secondary)
                )
            }
        }

        val render = {
            val filtered = allTasks.filter { t ->
                val matchesFilter = when (activeFilter) {
                    FILTER_ACTIVE -> t.status in ACTIVE_STATES
                    FILTER_DONE -> t.status == DownloadStatus.COMPLETED
                    FILTER_FAILED -> t.status == DownloadStatus.FAILED || t.status == DownloadStatus.CANCELLED
                    else -> true
                }
                val q = searchQuery.trim()
                val matchesQuery = q.isEmpty() ||
                    t.title.contains(q, ignoreCase = true) ||
                    t.pageUrl.contains(q, ignoreCase = true) ||
                    t.qualityLabel.contains(q, ignoreCase = true)
                matchesFilter && matchesQuery
            }
            MediaUiHelper.populateDownloadsList(this@DownloadsActivity, container, filtered)
        }

        chipAll.setOnClickListener { activeFilter = FILTER_ALL; updateChips(); render() }
        chipActive.setOnClickListener { activeFilter = FILTER_ACTIVE; updateChips(); render() }
        chipDone.setOnClickListener { activeFilter = FILTER_DONE; updateChips(); render() }
        chipFailed.setOnClickListener { activeFilter = FILTER_FAILED; updateChips(); render() }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                render()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        btnBack.setOnClickListener { finish() }
        btnClear.setOnClickListener { DmasterApp.instance.downloads.clearCompleted() }

        lifecycleScope.launch {
            DmasterApp.instance.downloads.tasksFlow.collectLatest { list ->
                allTasks = list
                val doneCount = list.count { it.status == DownloadStatus.COMPLETED }
                val activeCount = list.count { it.status in ACTIVE_STATES }
                val subfolder = DmasterApp.instance.settings.current.subfolder
                tvCount.text = buildString {
                    if (activeCount > 0) append("$activeCount active • ")
                    append("$doneCount saved in Movies/$subfolder")
                }
                render()
            }
        }
    }

    companion object {
        private const val FILTER_ALL = 0
        private const val FILTER_ACTIVE = 1
        private const val FILTER_DONE = 2
        private const val FILTER_FAILED = 3
        private val ACTIVE_STATES = setOf(
            DownloadStatus.PREPARING,
            DownloadStatus.DOWNLOADING,
            DownloadStatus.RECORDING,
            DownloadStatus.MERGING
        )
    }
}
