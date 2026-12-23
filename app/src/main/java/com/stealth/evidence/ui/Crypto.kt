package com.stealth.evidence.ui

import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * パスワードベースのファイル暗号化。
 * フォーマット: [MAGIC "SVE1"(4)][version(1)][salt(16)][iv(16)][AES/CTR 暗号文...]
 *
 * - パスワードから PBKDF2(HMAC-SHA256) で 256bit 鍵を導出(ファイルごとにsalt)。
 * - AES/CTR のストリーミングで、平文をディスクに残さず書き出す。
 * - CTR は改ざん検知(認証)を持たない。秘匿が目的で、完全性検証は別途。
 * - パスワードは端末に保存しない。忘れると復号不可。
 */
object Crypto {
    private val MAGIC = byteArrayOf('S'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte(), '1'.code.toByte())
    private const val VERSION = 1
    private const val SALT_LEN = 16
    private const val IV_LEN = 16
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val BUF = 64 * 1024

    const val SALT_LEN_PUBLIC = SALT_LEN

    /** PBKDF2で鍵を導出。録画中は1回だけ呼んで使い回す(重いPBKDF2のCPUスパイクを無くすため)。 */
    fun deriveKey(password: String, salt: ByteArray): SecretKey {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS)
        val keyBytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(keyBytes, "AES")
    }

    fun randomSalt(): ByteArray = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }

    /**
     * 導出済みの鍵とsaltで暗号化(録画のホットパス用)。IVはファイルごとにランダム。
     * 形式は encryptFile と完全互換(ヘッダに salt と iv を書くので復号側は変更不要)。
     */
    fun encryptFileWithKey(src: File, dst: File, key: SecretKey, salt: ByteArray) {
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
        dst.outputStream().buffered().use { out ->
            out.write(MAGIC)
            out.write(VERSION)
            out.write(salt)
            out.write(iv)
            src.inputStream().buffered().use { inp ->
                val buf = ByteArray(BUF)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    val enc = cipher.update(buf, 0, n)
                    if (enc != null && enc.isNotEmpty()) out.write(enc)
                }
                val fin = cipher.doFinal()
                if (fin != null && fin.isNotEmpty()) out.write(fin)
            }
        }
    }

    /** src(平文) を dst(.dat) に暗号化して書き出す。例外は呼び出し側に投げる。 */
    fun encryptFile(src: File, dst: File, password: String) {
        val rnd = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { rnd.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { rnd.nextBytes(it) }
        val key = deriveKey(password, salt)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))

        dst.outputStream().buffered().use { out ->
            out.write(MAGIC)
            out.write(VERSION)
            out.write(salt)
            out.write(iv)
            src.inputStream().buffered().use { inp ->
                val buf = ByteArray(BUF)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    val enc = cipher.update(buf, 0, n)
                    if (enc != null && enc.isNotEmpty()) out.write(enc)
                }
                val fin = cipher.doFinal()
                if (fin != null && fin.isNotEmpty()) out.write(fin)
            }
        }
    }

    private val MP4_BOX_TYPES = setOf("ftyp", "moov", "mdat", "free", "wide", "skip")

    private fun looksLikeMp4(bytes: ByteArray, len: Int): Boolean {
        if (len < 8) return false
        val boxSize = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        if (boxSize != 0 && boxSize != 1 && boxSize < 8) return false
        val type = String(bytes, 4, 4, Charsets.US_ASCII)
        return type in MP4_BOX_TYPES
    }

    /** src(.dat) を dst に復号して書き出す。パスワード誤りや破損時は false を返し出力ファイルを消去する。 */
    fun decryptFile(src: File, dst: File, password: String): Boolean {
        var validHeader = false
        return try {
            src.inputStream().buffered().use { inp ->
                val header = ByteArray(MAGIC.size + 1 + SALT_LEN + IV_LEN)
                var read = 0
                while (read < header.size) {
                    val n = inp.read(header, read, header.size - read)
                    if (n < 0) return false
                    read += n
                }
                for (i in MAGIC.indices) if (header[i] != MAGIC[i]) return false
                if ((header[MAGIC.size].toInt() and 0xFF) != VERSION) return false
                val saltStart = MAGIC.size + 1
                val salt = header.copyOfRange(saltStart, saltStart + SALT_LEN)
                val iv = header.copyOfRange(saltStart + SALT_LEN, saltStart + SALT_LEN + IV_LEN)
                val key = deriveKey(password, salt)
                val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))

                val probe = ByteArray(8)
                var probeLen = 0
                var headerFailed = false
                dst.outputStream().buffered().use { out ->
                    val buf = ByteArray(BUF)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        val dec = cipher.update(buf, 0, n)
                        if (dec != null && dec.isNotEmpty()) {
                            if (probeLen < probe.size) {
                                val take = minOf(probe.size - probeLen, dec.size)
                                System.arraycopy(dec, 0, probe, probeLen, take)
                                probeLen += take
                                if (probeLen == probe.size) {
                                    if (!looksLikeMp4(probe, probeLen)) {
                                        headerFailed = true
                                        break
                                    }
                                    validHeader = true
                                }
                            }
                            out.write(dec)
                        }
                    }
                    if (!headerFailed) {
                        val fin = cipher.doFinal()
                        if (fin != null && fin.isNotEmpty()) {
                            if (probeLen < probe.size) {
                                val take = minOf(probe.size - probeLen, fin.size)
                                System.arraycopy(fin, 0, probe, probeLen, take)
                                probeLen += take
                                if (probeLen == probe.size) {
                                    validHeader = looksLikeMp4(probe, probeLen)
                                }
                            }
                            if (validHeader) out.write(fin)
                        }
                    }
                }
            }
            if (!validHeader) {
                if (dst.exists()) dst.delete()
                false
            } else {
                true
            }
        } catch (e: Exception) {
            e.printStackTrace()
            if (dst.exists()) dst.delete()
            false
        }
    }
}
