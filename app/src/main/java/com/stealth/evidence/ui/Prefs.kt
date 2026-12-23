package com.stealth.evidence.ui

import android.content.Context
import android.content.SharedPreferences

/**
 * サーバー(カメラ)側・クライアント側 共通の設定ストア。
 * 暗号化パスワードだけはここに保存しない(メモリのみ保持)。
 */
object Prefs {
    private const val FILE = "stealth_cfg"

    // 録画設定
    private const val KEY_REC_W = "rec_w"
    private const val KEY_REC_H = "rec_h"
    private const val KEY_REC_FPS = "rec_fps"
    private const val KEY_CAMERA_FRONT = "camera_front"
    private const val KEY_SEGMENT_SEC = "segment_sec"

    // 認証
    private const val KEY_AUTH_ENABLED = "auth_enabled"
    private const val KEY_AUTH_USER = "auth_user"
    private const val KEY_AUTH_PASS = "auth_pass"

    // 秘密メニューのパスコード
    private const val KEY_SECRET_CODE = "secret_code"

    // 書き出し先(SAFツリーURI。未設定ならデフォルトのダウンロードフォルダ)
    private const val KEY_EXPORT_TREE = "export_tree_uri"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // --- 録画解像度/fps (-1 = 未設定 → 呼び出し側で最大にフォールバック) ---
    fun getRecWidth(ctx: Context): Int = sp(ctx).getInt(KEY_REC_W, -1)
    fun getRecHeight(ctx: Context): Int = sp(ctx).getInt(KEY_REC_H, -1)
    fun getRecFps(ctx: Context): Int = sp(ctx).getInt(KEY_REC_FPS, -1)
    fun setRecConfig(ctx: Context, w: Int, h: Int, fps: Int) {
        sp(ctx).edit().putInt(KEY_REC_W, w).putInt(KEY_REC_H, h).putInt(KEY_REC_FPS, fps).apply()
    }
    fun clearRecConfig(ctx: Context) {
        sp(ctx).edit().remove(KEY_REC_W).remove(KEY_REC_H).remove(KEY_REC_FPS).apply()
    }

    // --- 画質プリセット(内/外カメ別。4k / 1080p / 720p。デフォルト720p) ---
    fun getPreset(ctx: Context, front: Boolean): String =
        sp(ctx).getString(if (front) "rec_preset_front" else "rec_preset_back", "720p") ?: "720p"
    fun setPreset(ctx: Context, front: Boolean, preset: String) {
        sp(ctx).edit().putString(if (front) "rec_preset_front" else "rec_preset_back", preset).apply()
    }

    fun isFrontCamera(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_CAMERA_FRONT, false)
    fun setFrontCamera(ctx: Context, front: Boolean) {
        sp(ctx).edit().putBoolean(KEY_CAMERA_FRONT, front).apply()
    }

    fun getSegmentSec(ctx: Context): Int = sp(ctx).getInt(KEY_SEGMENT_SEC, 15)
    fun setSegmentSec(ctx: Context, sec: Int) {
        sp(ctx).edit().putInt(KEY_SEGMENT_SEC, sec.coerceIn(5, 600)).apply()
    }

    // --- 認証 (初期値オン) ---
    fun isAuthEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_AUTH_ENABLED, true)
    fun setAuthEnabled(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_AUTH_ENABLED, on).apply()
    }
    fun getAuthUser(ctx: Context): String = sp(ctx).getString(KEY_AUTH_USER, "admin") ?: "admin"
    fun getAuthPass(ctx: Context): String = sp(ctx).getString(KEY_AUTH_PASS, "") ?: ""
    fun setAuth(ctx: Context, user: String, pass: String) {
        sp(ctx).edit().putString(KEY_AUTH_USER, user).putString(KEY_AUTH_PASS, pass).apply()
    }

    /** 認証が有効 かつ パスワードが設定済みのときだけ true。未設定ならロックアウト回避のため認証しない。 */
    fun authActive(ctx: Context): Boolean = isAuthEnabled(ctx) && getAuthPass(ctx).isNotEmpty()

    // --- 書き出し先フォルダ (SAFツリーURI。null=デフォルトのダウンロード) ---
    fun getExportTree(ctx: Context): String? = sp(ctx).getString(KEY_EXPORT_TREE, null)
    fun setExportTree(ctx: Context, uri: String?) {
        sp(ctx).edit().apply { if (uri == null) remove(KEY_EXPORT_TREE) else putString(KEY_EXPORT_TREE, uri) }.apply()
    }

    // --- 秘密コード (初期値 9999、変更可) ---
    private const val KEY_LAST_IP = "last_client_ip"
    private const val CLIENT_PREFS_FILE = "stealth_client_prefs"

    fun getSecretCode(ctx: Context): String = sp(ctx).getString(KEY_SECRET_CODE, "9999") ?: "9999"
    fun setSecretCode(ctx: Context, code: String) {
        sp(ctx).edit().putString(KEY_SECRET_CODE, code).apply()
    }

    // --- 接続先 IP (ClientCamo/Client/SecretMenu 共通。旧キーからのフォールバック対応) ---
    fun getIpAddress(ctx: Context): String? {
        val saved = sp(ctx).getString(KEY_LAST_IP, null)
        if (!saved.isNullOrEmpty()) return saved
        val legacy = ctx.getSharedPreferences(CLIENT_PREFS_FILE, Context.MODE_PRIVATE)
        val migrated = legacy.getString("last_connected_ip", null)?.takeIf { it.isNotEmpty() }
            ?: legacy.getString("last_ip", null)?.takeIf { it.isNotEmpty() }
        if (migrated != null) setIpAddress(ctx, migrated)
        return migrated
    }
    fun setIpAddress(ctx: Context, ip: String) {
        sp(ctx).edit().putString(KEY_LAST_IP, ip).apply()
    }

    // --- クライアント側認証情報 (Client/ClientCamo/SecretMenu 共通) ---
    fun getClientUser(ctx: Context): String =
        ctx.getSharedPreferences(CLIENT_PREFS_FILE, Context.MODE_PRIVATE).getString("cli_user", "") ?: ""
    fun getClientPass(ctx: Context): String =
        ctx.getSharedPreferences(CLIENT_PREFS_FILE, Context.MODE_PRIVATE).getString("cli_pass", "") ?: ""
    fun setClientAuth(ctx: Context, user: String, pass: String) {
        ctx.getSharedPreferences(CLIENT_PREFS_FILE, Context.MODE_PRIVATE).edit()
            .putString("cli_user", user)
            .putString("cli_pass", pass)
            .apply()
    }
}
