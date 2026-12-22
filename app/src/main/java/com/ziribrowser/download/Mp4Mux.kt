package com.ziribrowser.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer

/** Joins a picture-only and a sound-only MP4 into one MP4, copying the samples as they are (nothing is re-encoded). */
internal object Mp4Mux {
    private const val DEFAULT_BUFFER = 1 shl 20

    /** Writes the result to [out]. Returns false if either file has no usable track or the muxer refuses the formats. */
    fun merge(video: File, audio: File, out: FileDescriptor): Boolean {
        val v = MediaExtractor()
        val a = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            v.setDataSource(video.path)
            a.setDataSource(audio.path)
            val vTrack = (0 until v.trackCount).firstOrNull { v.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return false
            val aTrack = (0 until a.trackCount).firstOrNull { a.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return false
            v.selectTrack(vTrack); a.selectTrack(aTrack)
            val vf = v.getTrackFormat(vTrack)
            val af = a.getTrackFormat(aTrack)
            muxer = MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (vf.containsKey(MediaFormat.KEY_ROTATION)) muxer.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
            val vOut = muxer.addTrack(vf)
            val aOut = muxer.addTrack(af)
            muxer.start(); started = true

            val buf = ByteBuffer.allocate(maxOf(DEFAULT_BUFFER, if (vf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0))
            val info = MediaCodec.BufferInfo()
            // Interleave by time so a player can read both tracks as it goes.
            while (true) {
                val vt = v.sampleTime
                val at = a.sampleTime
                if (vt < 0 && at < 0) break
                val takeVideo = at < 0 || (vt in 0..at)
                val src = if (takeVideo) v else a
                buf.clear()
                val size = src.readSampleData(buf, 0)
                if (size < 0) { src.advance(); continue }
                info.set(0, size, src.sampleTime, if (src.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(if (takeVideo) vOut else aOut, buf, info)
                src.advance()
            }
            return true
        } catch (e: Exception) {
            return false
        } finally {
            runCatching { if (started) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { v.release() }
            runCatching { a.release() }
        }
    }
}
