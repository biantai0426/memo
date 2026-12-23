package com.stealth.evidence.ui

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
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

            // 最初のセグメントの回転情報を引き継ぐ(これが無いと結合時に横向きになる)
            val rotation = readRotation(inputs[0])
            if (rotation != 0) {
                try { muxer.setOrientationHint(rotation) } catch (_: Exception) {}
            }

            // 最初のセグメントからトラックを作る。
            // あわせて各トラックの「1サンプルの長さ(us)」を控えておき、
            // セグメントの継ぎ目に入れる間隔として使う(映像・音声で別々に計算する)。
            var videoOutTrack = -1
            var audioOutTrack = -1
            val stepByOut = HashMap<Int, Long>() // 出力トラック番号 -> 1サンプルの長さ(us)
            run {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(inputs[0].absolutePath)
                    for (i in 0 until ex.trackCount) {
                        val fmt = ex.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("video/") && videoOutTrack < 0) {
                            videoOutTrack = muxer.addTrack(fmt)
                            val fps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE))
                                fmt.getInteger(MediaFormat.KEY_FRAME_RATE) else 30
                            stepByOut[videoOutTrack] = 1_000_000L / (if (fps > 0) fps else 30)
                        } else if (mime.startsWith("audio/") && audioOutTrack < 0) {
                            audioOutTrack = muxer.addTrack(fmt)
                            val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                                fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
                            // AACは1フレーム=1024サンプル
                            stepByOut[audioOutTrack] = 1_024L * 1_000_000L / (if (sr > 0) sr else 48000)
                        }
                    }
                } finally {
                    try { ex.release() } catch (_: Exception) {}
                }
            }
            if (videoOutTrack < 0 && audioOutTrack < 0) return false

            muxer.start()
            started = true

            val buffer = ByteBuffer.allocate(MAX_SAMPLE)
            val info = MediaCodec.BufferInfo()

            // 出力トラックごとに、次セグメントを置き始めるオフセット(us)と最終出力PTSを独立して持つ。
            // 共通オフセットにすると、音声の方が少し長い分だけ映像が前へずれて
            // 継ぎ目に映像ギャップ/音ズレが出る(これが「10秒で止まる」原因だった)。
            val nextOffsetByOut = HashMap<Int, Long>()
            val globalLastByOut = HashMap<Int, Long>()

            for (seg in inputs) {
                val ex = MediaExtractor()
                try {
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

                    // このセグメント内での各出力トラックの先頭サンプル時刻(us)。
                    // 端末によってセグメントの時刻が0始まりだったり連番だったりするので、
                    // 「このセグメントの先頭」を基準に正規化することでどちらでも正しく繋がる。
                    val segFirstByOut = HashMap<Int, Long>()
                    // このセグメントで各トラックに最後に書いた出力PTS(us)。
                    val segLastByOut = HashMap<Int, Long>()

                    while (true) {
                        val srcTrack = ex.sampleTrackIndex
                        if (srcTrack < 0) break
                        val outTrack = trackMap[srcTrack]
                        if (outTrack == null) { ex.advance(); continue }

                        buffer.clear()
                        val size = ex.readSampleData(buffer, 0)
                        if (size < 0) break

                        val srcTime = ex.sampleTime
                        val first = segFirstByOut.getOrPut(outTrack) { srcTime }
                        val baseOffset = nextOffsetByOut[outTrack] ?: 0L
                        var outPts = baseOffset + (srcTime - first)
                        val prevGlobal = globalLastByOut[outTrack]
                        if (prevGlobal != null && outPts <= prevGlobal) outPts = prevGlobal + 1

                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = outPts
                        info.flags = extractorToCodecFlags(ex.sampleFlags)
                        muxer.writeSampleData(outTrack, buffer, info)

                        segLastByOut[outTrack] = outPts
                        globalLastByOut[outTrack] = outPts
                        ex.advance()
                    }

                    // 各トラックの次オフセット = このセグメントで最後に書いたPTS + そのトラックの1サンプル長。
                    // トラックごとに独立して進めるので、映像と音声がずれない。
                    for (ot in trackMap.values.toSet()) {
                        val last = segLastByOut[ot] ?: continue
                        val step = stepByOut[ot] ?: 33_000L
                        nextOffsetByOut[ot] = last + step
                    }
                } finally {
                    try { ex.release() } catch (_: Exception) {}
                }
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

    /**
     * 単一のMP4を、再エンコードなしで時間軸を正規化して書き直す(修復)。
     * 各トラックを先頭サンプル基準で0始まりに直し、厳密に単調増加させる。
     * 「再生が途中で止まる/尺や時間軸がおかしい」系のMP4を直すのに使う。
     * 成功で true。ヘッダごと壊れて読めない動画は false。
     */
    fun repair(input: File, output: File): Boolean {
        if (!input.exists() || input.length() == 0L) return false
        var muxer: MediaMuxer? = null
        var started = false
        try {
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val rotation = readRotation(input)
            if (rotation != 0) {
                try { muxer.setOrientationHint(rotation) } catch (_: Exception) {}
            }

            var videoOutTrack = -1
            var audioOutTrack = -1
            run {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(input.absolutePath)
                    for (i in 0 until ex.trackCount) {
                        val fmt = ex.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("video/") && videoOutTrack < 0) {
                            videoOutTrack = muxer.addTrack(fmt)
                        } else if (mime.startsWith("audio/") && audioOutTrack < 0) {
                            audioOutTrack = muxer.addTrack(fmt)
                        }
                    }
                } finally {
                    try { ex.release() } catch (_: Exception) {}
                }
            }
            if (videoOutTrack < 0 && audioOutTrack < 0) return false

            muxer.start()
            started = true

            val buffer = ByteBuffer.allocate(MAX_SAMPLE)
            val info = MediaCodec.BufferInfo()

            val ex = MediaExtractor()
            try {
                ex.setDataSource(input.absolutePath)
                val trackMap = HashMap<Int, Int>()
                for (i in 0 until ex.trackCount) {
                    val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
                    when {
                        mime.startsWith("video/") && videoOutTrack >= 0 -> trackMap[i] = videoOutTrack
                        mime.startsWith("audio/") && audioOutTrack >= 0 -> trackMap[i] = audioOutTrack
                    }
                }
                for (t in trackMap.keys) ex.selectTrack(t)

                val firstByOut = HashMap<Int, Long>()
                val lastByOut = HashMap<Int, Long>()
                while (true) {
                    val srcTrack = ex.sampleTrackIndex
                    if (srcTrack < 0) break
                    val outTrack = trackMap[srcTrack]
                    if (outTrack == null) { ex.advance(); continue }

                    buffer.clear()
                    val size = ex.readSampleData(buffer, 0)
                    if (size < 0) break

                    val srcTime = ex.sampleTime
                    val first = firstByOut.getOrPut(outTrack) { srcTime }
                    var pts = srcTime - first
                    val last = lastByOut[outTrack]
                    if (last != null && pts <= last) pts = last + 1 // 単調性の保険

                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = pts
                    info.flags = extractorToCodecFlags(ex.sampleFlags)
                    muxer.writeSampleData(outTrack, buffer, info)
                    lastByOut[outTrack] = pts
                    ex.advance()
                }
            } finally {
                try { ex.release() } catch (_: Exception) {}
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "repair failed", e)
            if (output.exists()) output.delete()
            return false
        } finally {
            try { if (started) muxer?.stop() } catch (e: Exception) {}
            try { muxer?.release() } catch (e: Exception) {}
        }
    }

    /** MP4に埋め込まれた回転(度)を読む。失敗時は0。 */
    private fun readRotation(file: File): Int {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            try { r.release() } catch (_: Exception) {}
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
