package com.stealth.evidence.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class StealthCameraService : Service() {

    enum class RecordState { IDLE, STARTING, RECORDING, STOPPING }

    companion object {
        const val ACTION_START_STANDBY = "ACTION_START_STANDBY"
        const val ACTION_START_RECORDING = "ACTION_START_RECORDING"
        const val ACTION_STOP_RECORDING = "ACTION_STOP_RECORDING"
        const val ACTION_SWITCH_CAMERA = "ACTION_SWITCH_CAMERA"
        const val ACTION_APPLY_CONFIG = "ACTION_APPLY_CONFIG"
        const val EXTRA_PASSWORD = "extra_password"

        const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "stealth_camera_channel"
        private const val TAG = "StealthService"

        @Volatile var latestJpeg: ByteArray? = null
        @Volatile var currentRecordState: RecordState = RecordState.IDLE
        @Volatile var isServiceRunning: Boolean = false

        /** 暗号化パスワード。スタンバイ開始時に受け取りメモリ保持。端末には保存しない。 */
        @Volatile var encryptionPassword: String? = null

        /** 現在の録画設定(状態取得用) */
        @Volatile var curW: Int = 0
        @Volatile var curH: Int = 0
        @Volatile var curFps: Int = 0
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val encryptExecutor = Executors.newSingleThreadExecutor()

    // 録画中に1回だけ導出する鍵(暗号化のホットパス用)
    private var sessionKey: javax.crypto.SecretKey? = null
    private var sessionSalt: ByteArray? = null
    // プレビュー単発キャプチャの同時実行を1枚に制限(カメラ=録画を絶対にブロックしないため)
    private val previewInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private var webServer: EmbeddedServer? = null
    private var isFrontCamera = false

    // セッション/セグメント管理
    private var sessionId: String = ""
    private var plainIndex: Int = 0            // 次に作る平文ファイルの連番
    private var currentPlainFile: File? = null // いま録画中の平文ファイル
    private var pendingStartRecording = false

    private val tmpDir: File get() = File(filesDir, "rec_tmp").apply { if (!exists()) mkdirs() }
    private val vaultDir: File get() = File(filesDir, "vault").apply { if (!exists()) mkdirs() }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startBackgroundThread()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // どのactionでも、サービスが前面に居ないとクラッシュするので必ず前面化
        startForeground(NOTIFICATION_ID, createNotification("システム 待機中..."))

        when (intent?.action) {
            ACTION_START_STANDBY -> {
                intent.getStringExtra(EXTRA_PASSWORD)?.let { if (it.isNotEmpty()) encryptionPassword = it }
                isFrontCamera = Prefs.isFrontCamera(applicationContext)
                if (cameraDevice == null) openCamera(isFrontCamera)
                if (webServer == null) {
                    webServer = EmbeddedServer(applicationContext)
                    webServer?.start()
                }
                isServiceRunning = true
            }
            ACTION_START_RECORDING -> startRecording()
            ACTION_STOP_RECORDING -> stopRecording()
            ACTION_SWITCH_CAMERA -> switchCamera()
            ACTION_APPLY_CONFIG -> {
                if (webServer == null && cameraDevice == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                applyConfigChange()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceRunning = false
        stopPreviewSnapshots()
        if (currentRecordState == RecordState.RECORDING || currentRecordState == RecordState.STARTING) {
            try { captureSession?.stopRepeating() } catch (_: Exception) {}
            val last = currentPlainFile
            try {
                if (currentRecordState == RecordState.RECORDING) mediaRecorder?.stop()
                else last?.delete()
            } catch (e: RuntimeException) {
                Log.e(TAG, "recorder.stop failed in onDestroy", e)
                last?.delete()
            }
            releaseRecorder()
            if (last != null && last.exists() && last.length() > 0L) encryptAndRemove(last)
            else last?.delete()
            currentPlainFile = null
            nextArmedFile = null
        } else {
            releaseRecorder()
        }
        currentRecordState = RecordState.IDLE
        latestJpeg = null
        webServer?.stop()
        webServer = null
        closeCamera()
        stopBackgroundThread()
        encryptExecutor.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
        } catch (e: InterruptedException) {
            e.printStackTrace()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "システムサービス", NotificationManager.IMPORTANCE_MIN).apply {
                description = "バックグラウンドで動作するために必要な通知です。"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("システムサービス")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
    }

    private fun switchCamera() {
        if (currentRecordState != RecordState.IDLE) return
        isFrontCamera = !isFrontCamera
        Prefs.setFrontCamera(applicationContext, isFrontCamera)
        Prefs.clearRecConfig(applicationContext)
        closeCamera()
        openCamera(isFrontCamera)
    }

    /** 録画中に解像度/fpsが変わったとき: いったん止めて新セッションで録り直す(=区切り)。 */
    private fun applyConfigChange() {
        if (currentRecordState == RecordState.RECORDING) {
            stopRecording()
            // stopRecording は非同期でプレビューへ戻るので、少し待って再開
            backgroundHandler?.postDelayed({ startRecording() }, 800)
        }
    }

    private fun resolveConfig(): Triple<Int, Int, Int> {
        // リモコン(/setconfig)で明示指定されていれば優先。未設定(-1)なら内/外カメ別プリセット(30fps)。
        val w = Prefs.getRecWidth(applicationContext)
        val h = Prefs.getRecHeight(applicationContext)
        val fps = Prefs.getRecFps(applicationContext)
        if (w > 0 && h > 0 && fps > 0) return Triple(w, h, fps)
        val preset = CameraCaps.presetFor(Prefs.getPreset(applicationContext, isFrontCamera))
        return Triple(preset.w, preset.h, 30)
    }

    @Synchronized
    private fun startRecording() {
        if (currentRecordState != RecordState.IDLE) {
            Log.w(TAG, "startRecording ignored: state=$currentRecordState")
            return
        }
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "RECORD_AUDIO permission missing")
            return
        }
        val pw = encryptionPassword
        if (pw.isNullOrEmpty()) {
            Log.e(TAG, "no encryption password; cannot record")
            return
        }
        // カメラ未オープンなら開いてから録画(デッドロック対策)
        if (cameraDevice == null) {
            pendingStartRecording = true
            openCamera(isFrontCamera)
            return
        }

        currentRecordState = RecordState.STARTING
        try {
            // 鍵はこの録画で1回だけ導出して使い回す(セグメントごとのPBKDF2スパイクを無くす)
            val salt = Crypto.randomSalt()
            sessionSalt = salt
            sessionKey = try { Crypto.deriveKey(pw, salt) } catch (e: Exception) { null }

            sessionId = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            plainIndex = 0
            val first = newPlainFile()
            currentPlainFile = first

            // 希望の設定 → ダメなら 1080p → 720p と自動で落として、必ず録画を開始する。
            // (端末のエンコーダが対応しない解像度だと prepare() で落ちるため)
            val resolved = resolveConfig()
            val candidates = linkedSetOf(
                resolved,
                Triple(1920, 1080, 30),
                Triple(1280, 720, 30)
            ).toList()

            var prepared = false
            for ((w, h, fps) in candidates) {
                var rec: MediaRecorder? = null
                try {
                    val bitrate = (w.toLong() * h * fps * 0.12).toInt().coerceIn(2_000_000, 40_000_000)
                    rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this)
                    else @Suppress("DEPRECATION") MediaRecorder()
                    rec.setAudioSource(MediaRecorder.AudioSource.MIC)
                    rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                    rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    rec.setOutputFile(first.absolutePath)
                    rec.setVideoEncodingBitRate(bitrate)
                    rec.setVideoFrameRate(fps)
                    rec.setVideoSize(w, h)
                    rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                    rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    rec.setAudioEncodingBitRate(128_000)
                    rec.setAudioSamplingRate(44_100)
                    rec.setOrientationHint(if (isFrontCamera) 270 else 90)
                    // 分割(setNextOutputFile)はしない。1本に連続記録し、停止時にまとめて暗号化する。
                    rec.prepare()
                    mediaRecorder = rec
                    curW = w; curH = h; curFps = fps
                    if (w != resolved.first || h != resolved.second) {
                        Log.w(TAG, "fell back to ${w}x${h}@${fps} (wanted ${resolved.first}x${resolved.second})")
                    }
                    prepared = true
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "recorder config failed ${w}x${h}@${fps}", e)
                    try { rec?.reset() } catch (_: Exception) {}
                    try { rec?.release() } catch (_: Exception) {}
                    mediaRecorder = null
                }
            }

            if (!prepared) {
                if (first.exists()) first.delete()
                currentPlainFile = null
                currentRecordState = RecordState.IDLE
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(applicationContext,
                        "録画開始に失敗しました（この端末で使える解像度が見つかりませんでした）",
                        android.widget.Toast.LENGTH_LONG).show()
                }
                return
            }

            startCaptureSession(includeRecording = true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to startRecording", e)
            releaseRecorder()
            currentPlainFile?.let { if (it.exists()) it.delete() }
            currentPlainFile = null
            currentRecordState = RecordState.IDLE
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(applicationContext,
                    "録画開始に失敗しました: ${e.message}",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onRecorderInfo(what: Int) {
        when (what) {
            MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> {
                // 直前のファイルが完結 → 暗号化して平文削除
                val done = currentPlainFile
                val armed = nextArmedFile
                if (done != null) encryptAndRemove(done)
                currentPlainFile = armed
                nextArmedFile = null
                armNextFile()
            }
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING -> {
                armNextFile()
            }
        }
    }

    private var nextArmedFile: File? = null

    private fun armNextFile() {
        if (nextArmedFile != null) return
        try {
            val next = newPlainFile()
            mediaRecorder?.setNextOutputFile(next)
            nextArmedFile = next
        } catch (e: Exception) {
            Log.w(TAG, "armNextFile failed", e)
        }
    }

    private fun newPlainFile(): File = File(tmpDir, "${sessionId}__${plainIndex.toString().padStart(4, '0')}.mp4").also { plainIndex++ }

    private fun encryptAndRemove(plain: File) {
        val pw = encryptionPassword ?: return
        val name = plain.name.removeSuffix(".mp4") + ".dat"
        val out = File(vaultDir, name)
        val key = sessionKey
        val salt = sessionSalt
        encryptExecutor.execute {
            try {
                if (plain.exists() && plain.length() > 0L) {
                    if (key != null && salt != null) Crypto.encryptFileWithKey(plain, out, key, salt)
                    else Crypto.encryptFile(plain, out, pw)
                    Log.d(TAG, "encrypted ${out.name} (${out.length()} bytes)")
                }
            } catch (e: Exception) {
                Log.e(TAG, "encrypt failed for ${plain.name}", e)
            } finally {
                if (plain.exists()) plain.delete()
            }
        }
    }

    @Synchronized
    private fun stopRecording() {
        if (currentRecordState != RecordState.RECORDING) {
            Log.w(TAG, "stopRecording ignored: state=$currentRecordState")
            return
        }
        currentRecordState = RecordState.STOPPING
        backgroundHandler?.post {
            try {
                stopPreviewSnapshots()
                try { captureSession?.stopRepeating() } catch (e: Exception) { Log.w(TAG, "stopRepeating", e) }
                Thread.sleep(120)
                val last = currentPlainFile
                try { mediaRecorder?.stop() } catch (e: RuntimeException) {
                    Log.e(TAG, "recorder.stop failed", e); last?.delete()
                }
                releaseRecorder()
                // 最後のセグメントを暗号化
                if (last != null) encryptAndRemove(last)
                currentPlainFile = null
                nextArmedFile = null

                if (cameraDevice != null) startCaptureSession(includeRecording = false)
                else currentRecordState = RecordState.IDLE
            } catch (e: Exception) {
                Log.e(TAG, "stopRecording error", e)
                currentRecordState = RecordState.IDLE
            }
        }
    }

    private fun releaseRecorder() {
        try { mediaRecorder?.reset() } catch (e: Exception) {}
        try { mediaRecorder?.release() } catch (e: Exception) {}
        mediaRecorder = null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(useFront: Boolean = false) {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val targetId = CameraCaps.cameraId(applicationContext, useFront) ?: manager.cameraIdList.firstOrNull() ?: return
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return

            imageReader?.close()
            imageReader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 4).apply {
                setOnImageAvailableListener({ reader ->
                    // たまった分は全部ドレインして最新だけ保持(詰まらせない)
                    var image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
                    while (image != null) {
                        try {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            latestJpeg = bytes
                        } catch (_: Exception) {}
                        image.close()
                        image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
                    }
                    previewInFlight.set(false)
                }, backgroundHandler)
            }

            manager.openCamera(targetId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startCaptureSession(includeRecording = false)
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); cameraDevice = null }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); cameraDevice = null }
            }, backgroundHandler)
        } catch (e: CameraAccessException) {
            e.printStackTrace()
        }
    }

    private fun startCaptureSession(includeRecording: Boolean) {
        val camera = cameraDevice ?: run { currentRecordState = RecordState.IDLE; return }
        stopPreviewSnapshots()
        captureSession?.close()
        captureSession = null
        try {
            val template = if (includeRecording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val requestBuilder = camera.createCaptureRequest(template)
            requestBuilder.set(CaptureRequest.JPEG_ORIENTATION, if (isFrontCamera) 270 else 90)

            // セッションに載せるサーフェス。録画中もプレビューJPEGは“載せる”が、
            // 連続リクエストには入れない(= プレビューが詰まっても録画は絶対に止まらない)。
            val surfaces = mutableListOf<android.view.Surface>()
            imageReader?.surface?.let { surfaces.add(it) }
            val recordSurface = if (includeRecording && mediaRecorder != null) mediaRecorder!!.surface else null
            if (recordSurface != null) surfaces.add(recordSurface)

            // 連続リクエストの対象: 録画中は録画サーフェスだけ / 待機中はプレビューJPEG
            if (recordSurface != null) {
                requestBuilder.addTarget(recordSurface)
            } else {
                imageReader?.surface?.let { requestBuilder.addTarget(it) }
            }

            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        session.setRepeatingRequest(requestBuilder.build(), null, backgroundHandler)
                        if (includeRecording) {
                            mediaRecorder?.start()
                            currentRecordState = RecordState.RECORDING
                            // 分割はしないので次ファイルの予約(armNextFile)は不要
                            // プレビューは録画と切り離し、間引いた単発キャプチャで撮る
                            startPreviewSnapshots(session, camera)
                            Log.d(TAG, "Recording started: ${curW}x${curH}@${curFps}")
                        } else {
                            currentRecordState = RecordState.IDLE
                            // スタンバイ前に録画要求があった場合はここで実行
                            if (pendingStartRecording) {
                                pendingStartRecording = false
                                backgroundHandler?.post { startRecording() }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "onConfigured error", e)
                        if (includeRecording) {
                            releaseRecorder()
                            currentPlainFile?.let { if (it.exists()) it.delete() }
                            currentPlainFile = null
                        }
                        currentRecordState = RecordState.IDLE
                    }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "Configure failed")
                    if (includeRecording) {
                        releaseRecorder()
                        currentPlainFile?.let { if (it.exists()) it.delete() }
                        currentPlainFile = null
                    }
                    currentRecordState = RecordState.IDLE
                }
            }, backgroundHandler)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "startCaptureSession error", e)
            if (includeRecording) {
                releaseRecorder()
                currentPlainFile?.let { if (it.exists()) it.delete() }
                currentPlainFile = null
            }
            currentRecordState = RecordState.IDLE
        }
    }

    // ---- 録画中のプレビュー: 録画と切り離した“間引き”単発キャプチャ(約3fps) ----
    // 連続リクエストは録画サーフェスだけなので、ここが詰まっても録画は止まらない。
    @Volatile private var previewSnapshotActive = false
    private fun startPreviewSnapshots(session: CameraCaptureSession, camera: CameraDevice) {
        val ir = imageReader ?: return
        previewSnapshotActive = true
        previewInFlight.set(false)
        val req = try {
            camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                set(CaptureRequest.JPEG_ORIENTATION, if (isFrontCamera) 270 else 90)
                addTarget(ir.surface)
            }.build()
        } catch (e: Exception) {
            Log.w(TAG, "preview request build failed", e); return
        }
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                previewInFlight.set(false)
            }
        }
        val loop = object : Runnable {
            override fun run() {
                if (!previewSnapshotActive || currentRecordState != RecordState.RECORDING) return
                // 同時に飛ばすプレビューは最大1枚。詰まってる間はスキップ(録画は無関係に進む)
                if (previewInFlight.compareAndSet(false, true)) {
                    try { session.capture(req, cb, backgroundHandler) }
                    catch (e: Exception) { previewInFlight.set(false) }
                }
                backgroundHandler?.postDelayed(this, 300L)
            }
        }
        backgroundHandler?.post(loop)
    }

    private fun stopPreviewSnapshots() { previewSnapshotActive = false }

    private fun closeCamera() {
        stopPreviewSnapshots()
        captureSession?.close(); captureSession = null
        cameraDevice?.close(); cameraDevice = null
        imageReader?.close(); imageReader = null
    }
}
