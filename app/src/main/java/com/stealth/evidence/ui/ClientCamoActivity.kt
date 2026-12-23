package com.stealth.evidence.ui

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.util.Base64
import android.view.LayoutInflater
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.stealth.evidence.R
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ClientCamoActivity : AppCompatActivity() {

    private lateinit var tvTargetIpCamo: TextView
    private lateinit var btnConfigIpCamo: ImageView
    private lateinit var ivModeSong: ImageView
    private lateinit var ivModeVideo: ImageView
    private lateinit var jacketContainer: FrameLayout
    private lateinit var imgJacket: ImageView
    private lateinit var webViewCamo: WebView
    private lateinit var tvTrackTitle: TextView
    private lateinit var tvTrackArtist: TextView
    private lateinit var tvMixListTitle: TextView
    private lateinit var progressBarCamo: SeekBar
    private lateinit var btnPrevCamo: ImageView
    private lateinit var btnPlayPauseCamo: ImageView
    private lateinit var btnNextCamo: ImageView
    private lateinit var lvVaultCamo: ListView

    private lateinit var layoutBatchBar: LinearLayout
    private lateinit var cbSelectAll: CheckBox
    private lateinit var btnBatchDownload: LinearLayout
    private lateinit var tvBatchDownloadLabel: TextView

    private val httpClient = OkHttpClient()
    private var targetUrl = "http://127.0.0.1:8080"
    private var hasTargetIp = false
    private var scanPool: ExecutorService? = null
    private val scanCancelled = AtomicBoolean(false)

    private var isRecording = false
    private var toggleGraceUntilMs = 0L
    private var isDummyPlaying = false
    private var isPreviewVisible = false

    data class TrackInfo(val title: String, val artist: String, val imageUrl: String)
    private val trackList = mutableListOf<TrackInfo>()
    private var currentTrackIndex = 0

    data class SessionItem(
        val id: String,
        val segments: Int,
        val sizeMb: Long,
        val date: String,
        var isChecked: Boolean = false
    )
    private val sessionItems = mutableListOf<SessionItem>()
    private var sessionAdapter: SessionAdapter? = null

    private val handler = Handler(Looper.getMainLooper())
    private var progressValue = 0
    private val progressRunnable = object : Runnable {
        override fun run() {
            if (isDummyPlaying) {
                progressValue = (progressValue + 1) % 100
                progressBarCamo.progress = progressValue
                handler.postDelayed(this, 1000)
            }
        }
    }

    private val statusSyncHandler = Handler(Looper.getMainLooper())
    private val statusSyncRunnable = object : Runnable {
        override fun run() { fetchServerStatus(); statusSyncHandler.postDelayed(this, 2000) }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_client_camo)

        tvTargetIpCamo = findViewById(R.id.tvTargetIpCamo)
        btnConfigIpCamo = findViewById(R.id.btnConfigIpCamo)
        ivModeSong = findViewById(R.id.ivModeSong)
        ivModeVideo = findViewById(R.id.ivModeVideo)
        jacketContainer = findViewById(R.id.jacketContainer)
        imgJacket = findViewById(R.id.imgJacket)
        webViewCamo = findViewById(R.id.webViewCamo)
        tvTrackTitle = findViewById(R.id.tvTrackTitle)
        tvTrackArtist = findViewById(R.id.tvTrackArtist)
        tvMixListTitle = findViewById(R.id.tvMixListTitle)
        progressBarCamo = findViewById(R.id.progressBarCamo)
        btnPrevCamo = findViewById(R.id.btnPrevCamo)
        btnPlayPauseCamo = findViewById(R.id.btnPlayPauseCamo)
        btnNextCamo = findViewById(R.id.btnNextCamo)
        lvVaultCamo = findViewById(R.id.lvVaultCamo)

        layoutBatchBar = findViewById(R.id.layoutBatchBar)
        cbSelectAll = findViewById(R.id.cbSelectAll)
        btnBatchDownload = findViewById(R.id.btnBatchDownload)
        tvBatchDownloadLabel = findViewById(R.id.tvBatchDownloadLabel)

        webViewCamo.settings.apply {
            javaScriptEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        webViewCamo.setBackgroundColor(0)

        sessionAdapter = SessionAdapter()
        lvVaultCamo.adapter = sessionAdapter

        setupBatchActions()
        fetchAppleMusicData()

        btnConfigIpCamo.setOnClickListener { showIpConfigDialog() }
        // ミックスリストのタイトル長押しで画質設定(目立たない動線)
        tvMixListTitle.setOnLongClickListener { showConfigDialog(); true }

        jacketContainer.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    isPreviewVisible = true
                    imgJacket.visibility = View.GONE
                    webViewCamo.visibility = View.VISIBLE
                    reloadStream()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isPreviewVisible = false
                    imgJacket.visibility = View.VISIBLE
                    webViewCamo.visibility = View.GONE
                    webViewCamo.loadUrl("about:blank")
                    true
                }
                else -> false
            }
        }

        btnPrevCamo.setOnClickListener {
            if (trackList.isNotEmpty()) {
                currentTrackIndex = if (currentTrackIndex - 1 < 0) trackList.size - 1 else currentTrackIndex - 1
                updateTrackUI()
            }
        }
        btnPrevCamo.setOnLongClickListener {
            vibrateFeedback(longArrayOf(0, 50))
            sendServerRequest("$targetUrl/switch")
            if (isPreviewVisible) webViewCamo.postDelayed({ reloadStream() }, 1500)
            true
        }

        btnPlayPauseCamo.setOnClickListener {
            isDummyPlaying = !isDummyPlaying
            if (isDummyPlaying) { btnPlayPauseCamo.setImageResource(R.drawable.ic_pause_black); handler.post(progressRunnable) }
            else { btnPlayPauseCamo.setImageResource(R.drawable.ic_play_arrow_black); handler.removeCallbacks(progressRunnable) }
        }
        btnPlayPauseCamo.setOnLongClickListener {
            val nextRec = !isRecording
            isRecording = nextRec
            toggleGraceUntilMs = SystemClock.elapsedRealtime() + 1800L
            if (nextRec) { vibrateFeedback(longArrayOf(0, 50)); sendServerRequest("$targetUrl/start") }
            else { vibrateFeedback(longArrayOf(0, 50, 100, 50)); sendServerRequest("$targetUrl/stop") }
            true
        }

        btnNextCamo.setOnClickListener {
            if (trackList.isNotEmpty()) { currentTrackIndex = (currentTrackIndex + 1) % trackList.size; updateTrackUI() }
        }
        btnNextCamo.setOnLongClickListener {
            vibrateFeedback(longArrayOf(0, 50)); sendServerRequest("$targetUrl/notify"); true
        }

        val savedIp = Prefs.getIpAddress(this)
        if (!savedIp.isNullOrEmpty()) setTargetIp(savedIp, showToast = false) else autoScanServer()

        statusSyncHandler.post(statusSyncRunnable)
    }

    // --- 認証 ---
    private fun authToken(): String {
        val u = Prefs.getClientUser(this)
        val p = Prefs.getClientPass(this)
        if (u.isEmpty() && p.isEmpty()) return ""
        return Base64.encodeToString("$u:$p".toByteArray(), Base64.NO_WRAP)
    }
    private fun req(url: String): Request {
        val b = Request.Builder().url(url)
        val t = authToken()
        if (t.isNotEmpty()) b.header("Authorization", "Basic $t")
        return b.build()
    }
    private fun withAuth(url: String): String {
        val t = authToken()
        if (t.isEmpty()) return url
        return url + (if (url.contains("?")) "&" else "?") + "auth=" + URLEncoder.encode(t, "UTF-8")
    }

    private fun setupBatchActions() {
        cbSelectAll.setOnClickListener {
            val checked = cbSelectAll.isChecked
            sessionItems.forEach { it.isChecked = checked }
            sessionAdapter?.notifyDataSetChanged()
            updateBatchButtonLabel()
        }
        btnBatchDownload.setOnClickListener {
            val selected = sessionItems.filter { it.isChecked }
            if (selected.isEmpty()) { Toast.makeText(this, "保存する録画を選択してください", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            Toast.makeText(this, "${selected.size}件の結合保存を開始します...", Toast.LENGTH_SHORT).show()
            selected.forEach { downloadSession(it.id) }
        }
    }

    private fun updateBatchButtonLabel() {
        val n = sessionItems.count { it.isChecked }
        tvBatchDownloadLabel.text = "保存 ($n)"
        cbSelectAll.isChecked = sessionItems.isNotEmpty() && n == sessionItems.size
    }

    private fun downloadSession(id: String) {
        val url = withAuth("$targetUrl/download_session?id=$id")
        try {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("recording_$id.mp4")
                .setMimeType("video/mp4")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Memo/recording_$id.mp4")
            val t = authToken()
            if (t.isNotEmpty()) request.addRequestHeader("Authorization", "Basic $t")
            dm.enqueue(request)
        } catch (_: Exception) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            startActivity(intent)
        }
    }

    private fun vibrateFeedback(pattern: LongArray) {
        val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        if (vibrator.hasVibrator()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            else @Suppress("DEPRECATION") vibrator.vibrate(pattern, -1)
        }
    }

    private fun fetchServerStatus() {
        if (!hasTargetIp) return
        httpClient.newCall(req("$targetUrl/status")).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    tvTargetIpCamo.text = "●"; tvTargetIpCamo.setTextColor(android.graphics.Color.parseColor("#777777"))
                }
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val jsonStr = response.use { it.body?.string() } ?: return
                    val o = JSONObject(jsonStr)
                    val status = o.optString("status", "IDLE")
                    val rec = o.optBoolean("isRecording", false)
                    val videos = o.optJSONArray("videos") ?: JSONArray()
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (SystemClock.elapsedRealtime() >= toggleGraceUntilMs || rec == isRecording) {
                            isRecording = rec
                        }
                        when (status) {
                            "RECORDING" -> { tvTargetIpCamo.text = "●"; tvTargetIpCamo.setTextColor(Color.parseColor("#E53935")); ivModeSong.setColorFilter(Color.parseColor("#666666")); ivModeVideo.setColorFilter(Color.parseColor("#FFFFFF")) }
                            "STARTING", "STOPPING" -> { tvTargetIpCamo.text = "●"; tvTargetIpCamo.setTextColor(Color.parseColor("#FBC02D")) }
                            else -> { tvTargetIpCamo.text = "●"; tvTargetIpCamo.setTextColor(Color.parseColor("#43A047")); ivModeSong.setColorFilter(Color.parseColor("#FFFFFF")); ivModeVideo.setColorFilter(Color.parseColor("#666666")) }
                        }
                        updateSessionListUI(videos)
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        tvTargetIpCamo.text = "●"; tvTargetIpCamo.setTextColor(android.graphics.Color.parseColor("#777777"))
                    }
                }
            }
        })
    }

    private fun updateSessionListUI(arr: JSONArray) {
        val checked = sessionItems.filter { it.isChecked }.map { it.id }.toSet()
        val newList = mutableListOf<SessionItem>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.getString("id")
            val sizeMb = o.optLong("size", 0L) / (1024 * 1024)
            val segs = o.optInt("segments", 1)
            val date = o.optString("date", id)
            newList.add(SessionItem(id, segs, sizeMb, date, checked.contains(id)))
        }
        if (newList.map { "${it.id}_${it.sizeMb}" } != sessionItems.map { "${it.id}_${it.sizeMb}" }) {
            sessionItems.clear(); sessionItems.addAll(newList)
            sessionAdapter?.notifyDataSetChanged(); updateBatchButtonLabel()
        }
    }

    private inner class SessionAdapter : BaseAdapter() {
        override fun getCount(): Int = sessionItems.size
        override fun getItem(position: Int): Any = sessionItems[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@ClientCamoActivity).inflate(R.layout.item_vault_camo, parent, false)
            val item = sessionItems[position]
            val cbSelect = view.findViewById<CheckBox>(R.id.cbSelect)
            val tvItemTitle = view.findViewById<TextView>(R.id.tvItemTitle)
            val tvItemSubtitle = view.findViewById<TextView>(R.id.tvItemSubtitle)
            val ivItemDownloadSingle = view.findViewById<ImageView>(R.id.ivItemDownloadSingle)

            val trackName = if (trackList.isNotEmpty()) trackList[currentTrackIndex % trackList.size].title else "Mix"
            tvItemTitle.text = "Track ${position + 1} : $trackName"
            tvItemSubtitle.text = "${item.date} • ${item.segments}本 • ${item.sizeMb}MB"
            cbSelect.isChecked = item.isChecked

            view.setOnClickListener {
                item.isChecked = !item.isChecked
                cbSelect.isChecked = item.isChecked
                updateBatchButtonLabel()
            }
            ivItemDownloadSingle.setOnClickListener {
                downloadSession(item.id)
                Toast.makeText(this@ClientCamoActivity, "DL...", Toast.LENGTH_SHORT).show()
            }
            return view
        }
    }

    private fun fetchAppleMusicData() {
        val request = Request.Builder().url("https://itunes.apple.com/jp/rss/topsongs/limit=20/json").build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                try {
                    val jsonStr = response.use { it.body?.string() } ?: return
                    val entries = JSONObject(jsonStr).getJSONObject("feed").getJSONArray("entry")
                    val parsed = mutableListOf<TrackInfo>()
                    for (i in 0 until entries.length()) {
                        val e = entries.getJSONObject(i)
                        val title = e.getJSONObject("im:name").getString("label")
                        val artist = e.getJSONObject("im:artist").getString("label")
                        val images = e.getJSONArray("im:image")
                        var imageUrl = images.getJSONObject(images.length() - 1).getString("label")
                        imageUrl = imageUrl.replace("170x170", "600x600")
                        parsed.add(TrackInfo(title, artist, imageUrl))
                    }
                    if (parsed.isNotEmpty()) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            trackList.clear()
                            trackList.addAll(parsed)
                            currentTrackIndex = 0
                            updateTrackUI()
                            sessionAdapter?.notifyDataSetChanged()
                        }
                    }
                } catch (e: Exception) {}
            }
        })
    }

    private fun updateTrackUI() {
        if (trackList.isEmpty()) return
        val t = trackList[currentTrackIndex]
        tvTrackTitle.text = "${t.title} ＞"
        tvTrackArtist.text = t.artist
        tvMixListTitle.text = "「${t.title}」 を元にしたミックスリスト"
        downloadAndSetImage(t.imageUrl)
    }

    private fun downloadAndSetImage(imageUrl: String) {
        httpClient.newCall(Request.Builder().url(imageUrl).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                try {
                    val bitmap = response.use { it.body?.byteStream()?.let { s -> BitmapFactory.decodeStream(s) } }
                    if (bitmap != null) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) imgJacket.setImageBitmap(bitmap)
                        }
                    }
                } catch (e: Exception) {}
            }
        })
    }

    private fun reloadStream() {
        val streamUrl = withAuth("$targetUrl/stream")
        val html = "<html><body style='margin:0;padding:0;height:100%;background:#000;display:flex;" +
                "justify-content:center;align-items:center;'>" +
                "<img src='$streamUrl' style='max-width:100%;max-height:100%;width:auto;height:auto;object-fit:contain;' />" +
                "</body></html>"
        webViewCamo.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun showIpConfigDialog() {
        if (isFinishing || isDestroyed) return
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 0) }
        val ipInput = EditText(this).apply {
            hint = "例: 192.168.43.1"
            setText(targetUrl.replace("http://", "").replace(":8080", ""))
        }
        val userInput = EditText(this).apply { hint = "ユーザーID"; setText(Prefs.getClientUser(this@ClientCamoActivity)) }
        val passInput = EditText(this).apply {
            hint = "パスワード"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.getClientPass(this@ClientCamoActivity))
        }
        container.addView(TextView(this).apply { text = "接続先IP" }); container.addView(ipInput)
        container.addView(TextView(this).apply { text = "ユーザーID" }); container.addView(userInput)
        container.addView(TextView(this).apply { text = "パスワード" }); container.addView(passInput)

        AlertDialog.Builder(this)
            .setTitle("接続設定")
            .setView(container)
            .setPositiveButton("接続") { _, _ ->
                Prefs.setClientAuth(this, userInput.text.toString(), passInput.text.toString())
                val ip = ipInput.text.toString().trim()
                if (ip.isNotEmpty()) setTargetIp(ip)
            }
            .setNeutralButton("再スキャン") { _, _ -> autoScanServer() }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun setTargetIp(ip: String, showToast: Boolean = true) {
        targetUrl = "http://$ip:8080"
        hasTargetIp = true
        tvTargetIpCamo.text = "●"; tvTargetIpCamo.setTextColor(android.graphics.Color.parseColor("#43A047"))
        Prefs.setIpAddress(this, ip)
        if (showToast) Toast.makeText(this, "接続先を $ip に設定しました", Toast.LENGTH_SHORT).show()
        if (isPreviewVisible) reloadStream()
    }

    private fun autoScanServer() {
        scanPool?.shutdownNow()
        scanCancelled.set(false)
        val base = localSubnetBase()
        val candidates = mutableListOf<String>()
        if (base != null) for (i in 1..254) candidates.add("$base$i")
        else candidates.addAll(listOf("192.168.43.1", "192.168.49.1", "127.0.0.1"))

        val pool = Executors.newFixedThreadPool(50)
        scanPool = pool
        val done = AtomicBoolean(false)
        val client = OkHttpClient.Builder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(500, TimeUnit.MILLISECONDS).build()

        for (ip in candidates) {
            pool.execute {
                if (done.get() || scanCancelled.get()) return@execute
                try {
                    val r = client.newCall(req("http://$ip:8080/")).execute()
                    if (r.isSuccessful || r.code == 401) {
                        if (done.compareAndSet(false, true)) {
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) setTargetIp(ip)
                            }
                        }
                    }
                    r.close()
                } catch (e: Exception) {}
            }
        }
        pool.shutdown()
        Thread {
            try {
                pool.awaitTermination(20, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {}
            if (!done.get() && !scanCancelled.get()) runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                tvTargetIpCamo.text = "●"; tvTargetIpCamo.setTextColor(android.graphics.Color.parseColor("#777777"))
            }
        }.start()
    }

    private fun localSubnetBase(): String? {
        try {
            for (intf in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("172.") || ip.startsWith("10.")) {
                            return ip.substring(0, ip.lastIndexOf('.') + 1)
                        }
                    }
                }
            }
        } catch (e: Exception) { e.printStackTrace() }
        return null
    }

    private fun sendServerRequest(url: String) {
        httpClient.newCall(req(url)).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    // --- 画質/fps設定(リモコンから) ---
    private fun showConfigDialog() {
        httpClient.newCall(req("$targetUrl/caps")).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) Toast.makeText(this@ClientCamoActivity, "設定取得失敗", Toast.LENGTH_SHORT).show()
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val body = response.body?.string() ?: "[]"
                response.close()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (code == 401) {
                        Toast.makeText(this@ClientCamoActivity, "認証エラー: ID/パスを確認", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    buildConfigDialog(body)
                }
            }
        })
    }

    private data class Cap(val w: Int, val h: Int, val fps: List<Int>)

    private fun buildConfigDialog(capsJson: String) {
        if (isFinishing || isDestroyed) return
        val caps = mutableListOf<Cap>()
        try {
            val arr = JSONArray(capsJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val f = o.getJSONArray("fps"); val fl = mutableListOf<Int>()
                for (j in 0 until f.length()) fl.add(f.getInt(j))
                caps.add(Cap(o.getInt("w"), o.getInt("h"), fl))
            }
        } catch (e: Exception) {}
        if (caps.isEmpty()) { Toast.makeText(this, "対応解像度が取得できません", Toast.LENGTH_SHORT).show(); return }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 0) }
        root.addView(TextView(this).apply { text = "解像度" })
        val resSpinner = Spinner(this).also {
            it.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, caps.map { c -> "${c.w} x ${c.h}" })
                .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        root.addView(resSpinner)
        root.addView(TextView(this).apply { text = "fps" })
        val fpsSpinner = Spinner(this); root.addView(fpsSpinner)
        fun refreshFps(pos: Int) {
            val l = caps.getOrNull(pos)?.fps ?: listOf(30)
            fpsSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, l.map { it.toString() })
                .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            fpsSpinner.setSelection(l.size - 1)
        }
        refreshFps(0)
        resSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, position: Int, id: Long) = refreshFps(position)
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        AlertDialog.Builder(this)
            .setTitle("録画画質 (保存ファイル)")
            .setView(root)
            .setPositiveButton("適用") { _, _ ->
                val c = caps[resSpinner.selectedItemPosition]
                val fps = (fpsSpinner.selectedItem as? String)?.toIntOrNull() ?: c.fps.last()
                sendServerRequest("$targetUrl/setconfig?w=${c.w}&h=${c.h}&fps=$fps")
                Toast.makeText(this, "画質を ${c.w}x${c.h}@${fps} に変更", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                sendServerRequest("$targetUrl/notify")
                vibrateFeedback(longArrayOf(0, 50))
            }
            if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val nextRec = !isRecording
                isRecording = nextRec
                toggleGraceUntilMs = SystemClock.elapsedRealtime() + 1800L
                if (nextRec) {
                    vibrateFeedback(longArrayOf(0, 60, 120, 60)) // バイブ2回
                    sendServerRequest("$targetUrl/start")
                } else {
                    vibrateFeedback(longArrayOf(0, 250)) // バイブ1回（長め）
                    sendServerRequest("$targetUrl/stop")
                }
            }
            if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        scanCancelled.set(true)
        scanPool?.shutdownNow()
        webViewCamo.destroy()
        handler.removeCallbacks(progressRunnable)
        statusSyncHandler.removeCallbacks(statusSyncRunnable)
    }
}
