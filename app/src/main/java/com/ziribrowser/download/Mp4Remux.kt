package com.ziribrowser.download

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/**
 * Repackages a transport-stream (.ts) video as an .mp4 without re-encoding it (the picture and sound are copied as they are), so
 * file managers and galleries recognise it as a normal video. Returns false if the streams can't go into an MP4: the caller then
 * keeps the original .ts file.
 */
@OptIn(UnstableApi::class)
internal object Mp4Remux {
    suspend fun run(context: Context, input: Uri, output: File): Boolean = suspendCancellableCoroutine { cont ->
        val main = Handler(Looper.getMainLooper())
        var transformer: Transformer? = null
        main.post {
            try {
                val t = Transformer.Builder(context)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) { if (cont.isActive) cont.resume(true) }
                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) { if (cont.isActive) cont.resume(false) }
                    })
                    .build()
                transformer = t
                if (!cont.isActive) return@post
                t.start(EditedMediaItem.Builder(MediaItem.fromUri(input)).build(), output.absolutePath)
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(false)
            }
        }
        cont.invokeOnCancellation { main.post { runCatching { transformer?.cancel() } } }
    }
}
