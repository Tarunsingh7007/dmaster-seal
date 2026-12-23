package com.dmaster.mobile.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

object ThumbnailLoader {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = object : LruCache<String, Bitmap>(24) {}

    fun load(url: String?, target: ImageView) {
        target.tag = url
        if (url.isNullOrBlank() || !url.startsWith("http")) {
            target.setImageDrawable(null)
            return
        }
        cache.get(url)?.let {
            target.setImageBitmap(it)
            return
        }
        target.setImageDrawable(null)
        scope.launch {
            val bmp = runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    conn.inputStream.use { BitmapFactory.decodeStream(it) }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: return@launch

            cache.put(url, bmp)
            withContext(Dispatchers.Main) {
                if (target.tag == url) {
                    target.setImageBitmap(bmp)
                }
            }
        }
    }
}
