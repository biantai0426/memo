package com.stealth.evidence.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

class EmbeddedServer(private val appContext: Context) {
    private var server: NettyApplicationEngine? = null
    @Volatile private var running = false
    private val TAG = "EmbeddedServer"

    private fun expectedToken(): String {
        val u = Prefs.getAuthUser(appContext)
        val p = Prefs.getAuthPass(appContext)
        return Base64.encodeToString("$u:$p".toByteArray(), Base64.NO_WRAP)
    }

    /** Authorizationヘッダ(Basic) か ?auth= トークンで認可。認証無効なら常に許可。 */
    private fun isAuthorized(authHeader: String?, authParam: String?): Boolean {
        if (!Prefs.authActive(appContext)) return true
        val expected = expectedToken()
        if (authHeader != null && authHeader.startsWith("Basic ")) {
            if (authHeader.removePrefix("Basic ").trim() == expected) return true
        }
        if (authParam != null && (authParam == expected || authParam.replace(' ', '+') == expected)) return true
        return false
    }

    private fun buildSessionsJson(sessions: List<VaultManager.Session>): JSONArray {
        val arr = JSONArray()
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        for (s in sessions) {
            val date = df.format(Date(s.segments.firstOrNull()?.lastModified() ?: 0L))
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("segments", s.segments.size)
                put("size", s.totalSize)
                put("date", date)
            })
        }
        return arr
    }

    fun start() {
        try {
            running = true
            server = embeddedServer(Netty, port = 8080, host = "0.0.0.0") {
                routing {

                    fun authed(h: String?, q: String?) = isAuthorized(h, q)

                    get("/") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        call.respondText("StealthVault Server is running")
                    }

                    // --- 録画設定: 対応一覧 ---
                    get("/caps") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        val front = Prefs.isFrontCamera(appContext)
                        val caps = CameraCaps.list(appContext, front)
                        call.respondText(CameraCaps.toJson(caps), ContentType.Application.Json)
                    }

                    // --- 録画設定: 現在値 ---
                    get("/config") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        val front = Prefs.isFrontCamera(appContext)
                        var w = Prefs.getRecWidth(appContext)
                        var h = Prefs.getRecHeight(appContext)
                        var fps = Prefs.getRecFps(appContext)
                        if (w <= 0 || h <= 0 || fps <= 0) {
                            val preset = CameraCaps.presetFor(Prefs.getPreset(appContext, front))
                            w = preset.w; h = preset.h; fps = 30
                        }
                        val seg = Prefs.getSegmentSec(appContext)
                        val json = JSONObject().apply {
                            put("w", w)
                            put("h", h)
                            put("fps", fps)
                            put("segment", seg)
                            put("front", front)
                        }.toString()
                        call.respondText(json, ContentType.Application.Json)
                    }

                    // --- 録画設定: 変更 ---
                    get("/setconfig") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        val w = call.request.queryParameters["w"]?.toIntOrNull()
                        val h = call.request.queryParameters["h"]?.toIntOrNull()
                        val fps = call.request.queryParameters["fps"]?.toIntOrNull()
                        val seg = call.request.queryParameters["seg"]?.toIntOrNull()
                        if (w != null && h != null && fps != null && w > 0 && h > 0 && fps > 0) {
                            Prefs.setRecConfig(appContext, w, h, fps)
                        }
                        if (seg != null) Prefs.setSegmentSec(appContext, seg)
                        // 録画中なら新セッションで反映
                        sendAction(StealthCameraService.ACTION_APPLY_CONFIG)
                        call.respondText("Config updated")
                    }

                    // --- ステータス ---
                    get("/status") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        val state = StealthCameraService.currentRecordState
                        val isRec = state == StealthCameraService.RecordState.RECORDING
                        val vaultManager = VaultManager(appContext)
                        val sessions = vaultManager.getSessions()
                        val json = JSONObject().apply {
                            put("status", state.name)
                            put("isRecording", isRec)
                            put("w", StealthCameraService.curW)
                            put("h", StealthCameraService.curH)
                            put("fps", StealthCameraService.curFps)
                            put("videos", buildSessionsJson(sessions))
                        }.toString()
                        call.respondText(json, ContentType.Application.Json)
                    }

                    // --- 操作 ---
                    get("/start") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        sendAction(StealthCameraService.ACTION_START_RECORDING)
                        call.respondText("Recording started")
                    }
                    get("/stop") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        sendAction(StealthCameraService.ACTION_STOP_RECORDING)
                        call.respondText("Recording stopped")
                    }
                    get("/switch") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        sendAction(StealthCameraService.ACTION_SWITCH_CAMERA)
                        call.respondText("Camera switched")
                    }
                    get("/notify") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        sendCamouflageNotification()
                        call.respondText("Notification sent")
                    }

                    // --- セッション一覧 ---
                    get("/sessions") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        val vaultManager = VaultManager(appContext)
                        val sessions = vaultManager.getSessions()
                        call.respondText(buildSessionsJson(sessions).toString(), ContentType.Application.Json)
                    }

                    // --- セッション結合ダウンロード ---
                    get("/download_session") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        val id = call.request.queryParameters["id"]
                        if (id == null) { call.respondText("Missing id", status = HttpStatusCode.BadRequest); return@get }
                        val pw = StealthCameraService.encryptionPassword
                        if (pw.isNullOrEmpty()) { call.respondText("Vault locked (standby not started with password)", status = HttpStatusCode.Conflict); return@get }

                        val vaultManager = VaultManager(appContext)
                        val joined = vaultManager.joinSession(id, pw)
                        if (joined == null) { call.respondText("Join failed", status = HttpStatusCode.InternalServerError); return@get }

                        val safeName = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        call.response.header("Content-Disposition", "attachment; filename=\"$safeName.mp4\"")
                        call.respondOutputStream(ContentType.parse("video/mp4")) {
                            try { joined.inputStream().use { it.copyTo(this) } }
                            finally { if (joined.exists()) joined.delete() }
                        }
                    }

                    // --- 単一セグメントのダウンロード ---
                    get("/download") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        val fileName = call.request.queryParameters["name"]
                        if (fileName == null) { call.respondText("Missing name", status = HttpStatusCode.BadRequest); return@get }
                        val pw = StealthCameraService.encryptionPassword
                        if (pw.isNullOrEmpty()) { call.respondText("Vault locked", status = HttpStatusCode.Conflict); return@get }

                        val vaultManager = VaultManager(appContext)
                        val target = vaultManager.getVaultFiles().find { it.name == fileName }
                        if (target == null) { call.respondText("Not found", status = HttpStatusCode.NotFound); return@get }
                        val dec = vaultManager.decryptSegment(target, pw)
                        if (dec == null) { call.respondText("Decrypt failed", status = HttpStatusCode.InternalServerError); return@get }

                        val safeName = fileName.removeSuffix(".dat").replace(Regex("[^A-Za-z0-9._-]"), "_")
                        call.response.header("Content-Disposition", "attachment; filename=\"$safeName.mp4\"")
                        call.respondOutputStream(ContentType.parse("video/mp4")) {
                            try { dec.inputStream().use { it.copyTo(this) } }
                            finally { if (dec.exists()) dec.delete() }
                        }
                    }

                    // --- キルスイッチ(全消去) ---
                    get("/kill") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        call.respondText("Wiping all Vault data.")
                        Thread {
                            try { appContext.stopService(Intent(appContext, StealthCameraService::class.java)) } catch (_: Exception) {}
                            try { Thread.sleep(300) } catch (_: InterruptedException) {}
                            VaultManager(appContext).executeSelfDestruct()
                            try { Thread.sleep(500) } catch (_: InterruptedException) {}
                            exitProcess(0)
                        }.start()
                    }

                    // --- MJPEGストリーミング(低負荷: 約15fps) ---
                    get("/stream") {
                        if (!authed(call.request.header("Authorization"), call.request.queryParameters["auth"])) {
                            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized); return@get
                        }
                        call.response.header("Cache-Control", "no-cache")
                        call.respondOutputStream(ContentType.parse("multipart/x-mixed-replace; boundary=--BoundaryString")) {
                            val out: OutputStream = this
                            try {
                                while (running) {
                                    val jpeg = StealthCameraService.latestJpeg
                                    if (jpeg != null) {
                                        out.write("--BoundaryString\r\n".toByteArray())
                                        out.write("Content-Type: image/jpeg\r\n".toByteArray())
                                        out.write("Content-Length: ${jpeg.size}\r\n\r\n".toByteArray())
                                        out.write(jpeg)
                                        out.write("\r\n".toByteArray())
                                        out.flush()
                                    }
                                    Thread.sleep(66)
                                }
                            } catch (e: Exception) {
                                // 接続切断または停止
                            }
                        }
                    }
                }
            }
            server?.start(wait = false)
            Log.d(TAG, "Ktor Server started on 0.0.0.0:8080")
        } catch (e: Exception) {
            running = false
            Log.e(TAG, "Failed to start server: ${e.message}", e)
        }
    }

    private fun sendAction(action: String) {
        val intent = Intent(appContext, StealthCameraService::class.java).apply { this.action = action }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appContext.startForegroundService(intent)
        else appContext.startService(intent)
    }

    private fun sendCamouflageNotification() {
        val channelId = "camouflage_channel"
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(channelId, "System Background Sync", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val notification = NotificationCompat.Builder(appContext, channelId)
            .setContentTitle("システム同期")
            .setContentText("同期を開始しました (バックグラウンド処理中)")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setAutoCancel(true)
            .build()
        nm.notify(999, notification)
    }

    fun stop() {
        running = false
        server?.stop(1000, 2000)
    }
}
