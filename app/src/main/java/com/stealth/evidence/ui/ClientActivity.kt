package com.stealth.evidence.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.webkit.WebView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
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

class ClientActivity : AppCompatActivity() {

    private lateinit var tvTargetIp: TextView
    private lateinit var btnConfigIp: Button
    private lateinit var previewToggleSwitch: Switch
    private lateinit var switchCameraButton: Button
    private lateinit var startRecordButton: Button
    private lateinit var stopRecordButton: Button
    private lateinit var sendNotificationButton: Button
    private lateinit var downloadVideoButton: Button
    private lateinit var webView: WebView

    private val httpClient = OkHttpClient()
    private var targetUrl = "http://127.0.0.1:8080"
    private var scanPool: ExecutorService? = null
    private val scanCancelled = AtomicBoolean(false)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_client)

        tvTargetIp = findViewById(R.id.tvTargetIp)
        btnConfigIp = findViewById(R.id.btnConfigIp)
        previewToggleSwitch = findViewById(R.id.previewToggleSwitch)
        switchCameraButton = findViewById(R.id.switchCameraButton)
        startRecordButton = findViewById(R.id.startRecordButton)
        stopRecordButton = findViewById(R.id.stopRecordButton)
        sendNotificationButton = findViewById(R.id.sendNotificationButton)
        downloadVideoButton = findViewById(R.id.downloadVideoButton)
        webView = findViewById(R.id.webView)

        webView.settings.apply {
            javaScriptEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        webView.setBackgroundColor(0)

        btnConfigIp.setOnClickListener { showIpConfigDialog() }
        // IPラベル長押しで画質設定
        tvTargetIp.setOnLongClickListener { showConfigDialog(); true }

        previewToggleSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) { webView.visibility = View.VISIBLE; reloadStream() }
            else { webView.visibility = View.GONE; webView.loadUrl("about:blank") }
        }

        switchCameraButton.setOnClickListener {
            sendServerRequest("$targetUrl/switch", "カメラの向きを切り替えました")
            if (previewToggleSwitch.isChecked) webView.postDelayed({ reloadStream() }, 1500)
        }
        startRecordButton.setOnClickListener { sendServerRequest("$targetUrl/start", "Vaultへの証拠保存を開始") }
        stopRecordButton.setOnClickListener { sendServerRequest("$targetUrl/stop", "Vaultへの証拠保存を停止") }
        sendNotificationButton.setOnClickListener { sendServerRequest("$targetUrl/notify", "カモフラージュ通知を送信") }
        downloadVideoButton.setOnClickListener { fetchSessionList() }

        val savedIp = Prefs.getIpAddress(this)
        if (!savedIp.isNullOrEmpty()) setTargetIp(savedIp) else autoScanServer()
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

    private fun reloadStream() {
        val streamUrl = withAuth("$targetUrl/stream")
        val html = "<html><body style='margin:0;padding:0;height:100%;background:#000;display:flex;" +
                "justify-content:center;align-items:center;'>" +
                "<img src='$streamUrl' style='max-width:100%;max-height:100%;width:auto;height:auto;object-fit:contain;' />" +
                "</body></html>"
        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    // --- IP / 認証情報の設定 ---
    private fun showIpConfigDialog() {
        if (isFinishing || isDestroyed) return
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 0) }
        val ipInput = EditText(this).apply {
            hint = "例: 192.168.43.1"
            setText(targetUrl.replace("http://", "").replace(":8080", ""))
        }
        val userInput = EditText(this).apply { hint = "ユーザーID"; setText(Prefs.getClientUser(this@ClientActivity)) }
        val passInput = EditText(this).apply {
            hint = "パスワード"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.getClientPass(this@ClientActivity))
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

    private fun setTargetIp(ip: String) {
        targetUrl = "http://$ip:8080"
        tvTargetIp.text = "接続先: $ip"
        Prefs.setIpAddress(this, ip)
        sendServerRequest("$targetUrl/", "接続テスト: $ip")
        if (previewToggleSwitch.isChecked) reloadStream()
    }

    // --- /24サブネット並列スキャン ---
    private fun autoScanServer() {
        scanPool?.shutdownNow()
        scanCancelled.set(false)
        tvTargetIp.text = "スキャン中..."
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
                    // 200(認証通過) または 401(サーバーは居る) で発見扱い
                    if (r.isSuccessful || r.code == 401) {
                        if (done.compareAndSet(false, true)) {
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) setTargetIp(ip)
                            }
                        }
                    }
                    r.close()
                } catch (e: Exception) { /* 次へ */ }
            }
        }
        pool.shutdown()
        Thread {
            try {
                pool.awaitTermination(20, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {}
            if (!done.get() && !scanCancelled.get()) runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                tvTargetIp.text = "未接続"
                Toast.makeText(this, "サーバーが見つかりません。手動で入力してください。", Toast.LENGTH_LONG).show()
                showIpConfigDialog()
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

    private fun sendServerRequest(url: String, successMessage: String) {
        httpClient.newCall(req(url)).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@ClientActivity, "通信失敗: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val ok = response.isSuccessful
                response.close()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when {
                        code == 401 -> Toast.makeText(this@ClientActivity, "認証エラー: ID/パスを確認", Toast.LENGTH_SHORT).show()
                        ok -> Toast.makeText(this@ClientActivity, successMessage, Toast.LENGTH_SHORT).show()
                        else -> Toast.makeText(this@ClientActivity, "エラー (HTTP $code)", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
    }

    // --- 画質/fps設定(リモコンから) ---
    private fun showConfigDialog() {
        httpClient.newCall(req("$targetUrl/caps")).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) Toast.makeText(this@ClientActivity, "設定取得失敗", Toast.LENGTH_SHORT).show()
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val body = response.body?.string() ?: "[]"
                response.close()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (code == 401) {
                        Toast.makeText(this@ClientActivity, "認証エラー: ID/パスを確認", Toast.LENGTH_SHORT).show()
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
                sendServerRequest("$targetUrl/setconfig?w=${c.w}&h=${c.h}&fps=$fps", "画質を ${c.w}x${c.h}@${fps} に変更")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // --- セッション一覧→結合ダウンロード ---
    private fun fetchSessionList() {
        httpClient.newCall(req("$targetUrl/sessions")).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) Toast.makeText(this@ClientActivity, "一覧取得失敗: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val jsonStr = response.body?.string() ?: ""
                response.close()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (code == 401) {
                        Toast.makeText(this@ClientActivity, "認証エラー: ID/パスを確認", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    try {
                        val arr = JSONArray(jsonStr)
                        if (arr.length() == 0) { Toast.makeText(this@ClientActivity, "録画はありません", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                        val ids = mutableListOf<String>(); val items = mutableListOf<String>()
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val id = o.getString("id")
                            val sizeMb = o.getLong("size") / (1024 * 1024)
                            ids.add(id)
                            items.add("録画: ${o.getString("date")}\n${o.getInt("segments")}本 • ${sizeMb}MB")
                        }
                        AlertDialog.Builder(this@ClientActivity)
                            .setTitle("結合ダウンロードする録画を選択")
                            .setItems(items.toTypedArray()) { _, which -> downloadSession(ids[which]) }
                            .setNegativeButton("キャンセル", null)
                            .show()
                    } catch (e: Exception) {
                        Toast.makeText(this@ClientActivity, "データ解析エラー", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
    }

    private fun downloadSession(id: String) {
        val url = withAuth("$targetUrl/download_session?id=$id")
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        Toast.makeText(this, "結合ダウンロードを開始します", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        scanCancelled.set(true)
        scanPool?.shutdownNow()
        webView.destroy()
    }
}
