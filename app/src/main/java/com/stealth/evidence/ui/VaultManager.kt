package com.stealth.evidence.ui

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

class VaultManager(private val context: Context) {
    private val vaultDir = File(context.filesDir, "vault")
    private val tmpDir = File(context.filesDir, "rec_tmp")

    init {
        if (!vaultDir.exists()) vaultDir.mkdirs()
        val nomedia = File(vaultDir, ".nomedia")
        if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
    }

    data class Session(val id: String, val segments: List<File>) {
        val totalSize: Long get() = segments.sumOf { it.length() }
    }

    fun getVaultFiles(): List<File> =
        vaultDir.listFiles { _, name -> name.endsWith(".dat") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

    private fun sessionIdOf(file: File): String {
        val base = file.name.removeSuffix(".dat")
        return if (base.contains("__")) base.substringBeforeLast("__") else base
    }

    private fun segIndexOf(file: File): Int {
        val base = file.name.removeSuffix(".dat")
        return if (base.contains("__")) base.substringAfterLast("__").toIntOrNull() ?: 0 else 0
    }

    /** セッション単位(同一録画の連続セグメント)でまとめて返す。新しい順。 */
    fun getSessions(): List<Session> {
        val files = vaultDir.listFiles { _, name -> name.endsWith(".dat") }?.toList() ?: emptyList()
        return files.groupBy { sessionIdOf(it) }
            .map { (id, segs) -> Session(id, segs.sortedBy { segIndexOf(it) }) }
            .sortedByDescending { it.id }
    }

    /** 1セグメントを復号して再生/配信用の一時ファイルに書き出す。 */
    fun decryptSegment(datFile: File, password: String): File? {
        if (!datFile.exists() || datFile.length() == 0L) return null
        val out = File(context.cacheDir, "play_${System.currentTimeMillis()}_${datFile.name.removeSuffix(".dat")}.mp4")
        return if (Crypto.decryptFile(datFile, out, password)) out else null
    }

    /**
     * セッションの全セグメントを復号して、順番どおりの一時ファイル(.mp4)リストで返す。
     * 連結(mux)はしない。各セグメントは単体で正常再生できるMP4なので、
     * ExoPlayerのプレイリストで連続再生すればmuxer由来の不具合を回避できる。
     */
    fun decryptSessionSegments(sessionId: String, password: String): List<File> {
        val session = getSessions().find { it.id == sessionId } ?: return emptyList()
        val out = mutableListOf<File>()
        for (seg in session.segments) {
            val dec = decryptSegment(seg, password) ?: continue
            out.add(dec)
        }
        return out
    }

    /** セッションの全セグメントを復号→1本に連結して返す。失敗で null。(ダウンロード/書き出し用) */
    fun joinSession(sessionId: String, password: String): File? {
        val session = getSessions().find { it.id == sessionId } ?: return null
        if (session.segments.isEmpty()) return null

        val temps = mutableListOf<File>()
        try {
            for (seg in session.segments) {
                val dec = decryptSegment(seg, password) ?: continue
                temps.add(dec)
            }
            if (temps.isEmpty()) return null
            val output = File(context.cacheDir, "joined_${sessionId}.mp4")
            if (output.exists()) output.delete()
            val ok = VideoJoiner.concat(temps, output)
            return if (ok) output else null
        } catch (e: Exception) {
            Log.e("VaultManager", "joinSession failed", e)
            return null
        } finally {
            temps.forEach { if (it.exists()) it.delete() }
        }
    }

    /** vaultの.datと、録画中の平文一時ファイルをゼロ埋め消去。 */
    fun executeSelfDestruct() {
        wipeDir(vaultDir)
        if (tmpDir.exists()) wipeDir(tmpDir)
    }

    private fun wipeDir(dir: File) {
        val files = dir.listFiles() ?: return
        val zero = ByteArray(4096)
        for (file in files) {
            if (file.name == ".nomedia") continue
            try {
                val size = file.length()
                var written = 0L
                FileOutputStream(file).use { fos ->
                    while (written < size) {
                        val n = if (size - written > zero.size) zero.size else (size - written).toInt()
                        fos.write(zero, 0, n)
                        written += n
                    }
                }
                file.delete()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }
}
