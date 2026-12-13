package com.pocketcloud.agent.storage

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log

/**
 * Watches Android MediaStore for newly copied USB / camera / downloaded files
 * and triggers a debounced incremental vault sync so Client & Web see new files within seconds.
 */
class MediaStoreContentWatcher(
    private val context: Context,
    private val debounceMs: Long = 2500L,
    private val onMediaChanged: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var observer: ContentObserver? = null
    private val pendingRunnable = Runnable {
        runCatching { onMediaChanged() }
    }

    fun start() {
        if (observer != null) return
        val obs = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                handler.removeCallbacks(pendingRunnable)
                handler.postDelayed(pendingRunnable, debounceMs)
            }
        }
        observer = obs
        val cr = context.contentResolver
        runCatching { cr.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs) }
        runCatching { cr.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, obs) }
        runCatching { cr.registerContentObserver(MediaStore.Files.getContentUri("external"), true, obs) }
        Log.i(TAG, "MediaStoreContentWatcher started (debounce=${debounceMs}ms)")
    }

    fun stop() {
        handler.removeCallbacks(pendingRunnable)
        observer?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
        observer = null
    }

    companion object {
        private const val TAG = "MediaStoreWatcher"
    }
}
