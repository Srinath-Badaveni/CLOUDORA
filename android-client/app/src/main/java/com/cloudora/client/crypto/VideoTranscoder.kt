package com.cloudora.client.crypto

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object VideoTranscoder {
    const val PREVIEW_CLIP_DURATION_MS = 60_000L

    /**
     * Returns video duration in milliseconds, or 0L if unavailable.
     */
    fun getVideoDurationMs(context: Context, sourceUri: Uri): Long {
        return runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context.applicationContext, sourceUri)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrDefault(0L)
    }

    /**
     * Transcodes [sourceUri] to a compact 360p MP4 at [outFile] using Media3 Transformer.
     * When [maxDurationMs] > 0, only the first [maxDurationMs] milliseconds are transcoded.
     * Returns true on success; returns false cleanly on any codec/timeout failure so callers
     * can fall back to Head+Tail chunking without failing the upload.
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    fun transcodeTo360p(
        context: Context,
        sourceUri: Uri,
        outFile: File,
        maxDurationMs: Long = 0L,
    ): Boolean {
        if (outFile.exists()) outFile.delete()
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val mainHandler = Handler(Looper.getMainLooper())
        var transformerRef: Transformer? = null

        mainHandler.post {
            runCatching {
                val itemBuilder = MediaItem.Builder().setUri(sourceUri)
                if (maxDurationMs > 0L) {
                    itemBuilder.setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(0L)
                            .setEndPositionMs(maxDurationMs)
                            .build()
                    )
                }
                val mediaItem = itemBuilder.build()
                val effects = Effects(emptyList(), listOf(Presentation.createForHeight(360)))
                val edited = EditedMediaItem.Builder(mediaItem)
                    .setEffects(effects)
                    .build()
                val transformer = Transformer.Builder(context.applicationContext)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            ok.set(outFile.exists() && outFile.length() > 0L)
                            latch.countDown()
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            ok.set(false)
                            latch.countDown()
                        }
                    })
                    .build()
                transformerRef = transformer
                transformer.start(edited, outFile.absolutePath)
            }.onFailure {
                ok.set(false)
                latch.countDown()
            }
        }

        val finished = latch.await(90, TimeUnit.SECONDS)
        if (!finished) {
            mainHandler.post { runCatching { transformerRef?.cancel() } }
            runCatching { outFile.delete() }
            return false
        }
        if (!ok.get()) {
            runCatching { outFile.delete() }
            return false
        }
        return true
    }
}
