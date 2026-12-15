package com.stealth.evidence.ui

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/** 同一エンコーダ設定のMP4セグメントを、再エンコードなしで1本に連結する。 */
object VideoJoiner {
    private const val TAG = "VideoJoiner"
    private const val MAX_SAMPLE = 4 * 1024 * 1024

    /** inputs を順に連結して output(.mp4) に書き出す。成功で true。 */
    fun concat(inputs: List<File>, output: File): Boolean {
        if (inputs.isEmpty()) return false
        if (inputs.size == 1) {
            inputs[0].copyTo(output, overwrite = true)
            return true
        }

        var muxer: MediaMuxer? = null
        var started = false
        try {
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // 最初のセグメントからトラックを作る
            var videoOutTrack = -1
            var audioOutTrack = -1
            run {
                val ex = MediaExtractor()
                ex.setDataSource(inputs[0].absolutePath)
                for (i in 0 until ex.trackCount) {
                    val fmt = ex.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("video/") && videoOutTrack < 0) {
                        videoOutTrack = muxer.addTrack(fmt)
                    } else if (mime.startsWith("audio/") && audioOutTrack < 0) {
                        audioOutTrack = muxer.addTrack(fmt)
                    }
                }
                ex.release()
            }
            if (videoOutTrack < 0 && audioOutTrack < 0) return false

            muxer.start()
            started = true

            val buffer = ByteBuffer.allocate(MAX_SAMPLE)
            val info = MediaCodec.BufferInfo()
            var ptsOffsetUs = 0L

            for (seg in inputs) {
                val ex = MediaExtractor()
                ex.setDataSource(seg.absolutePath)

                val trackMap = HashMap<Int, Int>()
                for (i in 0 until ex.trackCount) {
                    val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
                    when {
                        mime.startsWith("video/") && videoOutTrack >= 0 -> trackMap[i] = videoOutTrack
                        mime.startsWith("audio/") && audioOutTrack >= 0 -> trackMap[i] = audioOutTrack
                    }
                }
                for (t in trackMap.keys) ex.selectTrack(t)

                var segMaxPts = 0L
                while (true) {
                    val srcTrack = ex.sampleTrackIndex
                    if (srcTrack < 0) break
                    val outTrack = trackMap[srcTrack]
                    if (outTrack == null) { ex.advance(); continue }

                    buffer.clear()
                    val size = ex.readSampleData(buffer, 0)
                    if (size < 0) break

                    val pts = ex.sampleTime + ptsOffsetUs
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = pts
                    info.flags = extractorToCodecFlags(ex.sampleFlags)
                    muxer.writeSampleData(outTrack, buffer, info)
                    if (pts > segMaxPts) segMaxPts = pts
                    ex.advance()
                }
                ptsOffsetUs = segMaxPts + 33_000L // 次セグメントを1フレーム分後ろへ
                ex.release()
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "concat failed", e)
            if (output.exists()) output.delete()
            return false
        } finally {
            try { if (started) muxer?.stop() } catch (e: Exception) {}
            try { muxer?.release() } catch (e: Exception) {}
        }
    }

    private fun extractorToCodecFlags(extractorFlags: Int): Int {
        var f = 0
        if (extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            f = f or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        return f
    }
}
