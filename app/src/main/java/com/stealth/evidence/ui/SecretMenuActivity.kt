package com.stealth.evidence.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.stealth.evidence.R
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

class SecretMenuActivity : AppCompatActivity() {

    private lateinit var btnServerMode: Button
    private lateinit var btnClientMode: Button
    private lateinit var btnClientCamoMode: Button
    private lateinit var btnVault: Button
    private lateinit var btnSettings: Button

    private val httpClient = OkHttpClient()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                sendNotify(msg = "通知を送信")
            }
            if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        return super.onKeyUp(keyCode, event)
    }

    private fun buildNotifyRequest(url: String, isLocalServer: Boolean): Request {
        val b = Request.Builder().url(url).get()
        val token = if (isLocalServer) {
            if (Prefs.authActive(this)) {
                val u = Prefs.getAuthUser(this)
                val p = Prefs.getAuthPass(this)
                Base64.encodeToString("$u:$p".toByteArray(), Base64.NO_WRAP)
            } else ""
        } else {
            val u = Prefs.getClientUser(this)
            val p = Prefs.getClientPass(this)
            if (u.isEmpty() && p.isEmpty()) "" else Base64.encodeToString("$u:$p".toByteArray(), Base64.NO_WRAP)
        }
        if (token.isNotEmpty()) b.header("Authorization", "Basic $token")
        return b.build()
    }

    private fun sendNotify(msg: String = "通知を送信") {
        val isLocalServer = StealthCameraService.isServiceRunning
        val ip = if (isLocalServer) "127.0.0.1" else Prefs.getIpAddress(this) ?: getLocalIpAddress()
        val url = "http://$ip:8080/notify"
        httpClient.newCall(buildNotifyRequest(url, isLocalServer)).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@SecretMenuActivity, "送信失敗 ($url)", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val ok = response.isSuccessful
                response.close()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val displayMsg = when {
                        code == 401 -> "認証エラー: ID/パスを確認 ($ip)"
                        ok -> "$msg ($ip)"
                        else -> "送信失敗 (HTTP $code)"
                    }
                    Toast.makeText(this@SecretMenuActivity, displayMsg, Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_secret_menu)

        btnServerMode = findViewById(R.id.btnServerMode)
        btnClientMode = findViewById(R.id.btnClientMode)
        btnClientCamoMode = findViewById(R.id.btnClientCamoMode)
        btnVault = findViewById(R.id.btnVault)
        btnSettings = findViewById(R.id.btnSettings)

        updateServerButtonUi()

        btnServerMode.setOnClickListener {
            if (!StealthCameraService.isServiceRunning) promptPasswordAndStartServer()
            else stopServer()
        }
        btnClientMode.setOnClickListener { startActivity(Intent(this, ClientActivity::class.java)) }
        btnClientCamoMode.setOnClickListener { startActivity(Intent(this, ClientCamoActivity::class.java)) }
        btnVault.setOnClickListener { startActivity(Intent(this, VaultActivity::class.java)) }
        btnSettings.setOnClickListener { showSettingsDialog() }
    }

    override fun onResume() {
        super.onResume()
        updateServerButtonUi()
    }

    private fun updateServerButtonUi() {
        if (StealthCameraService.isServiceRunning) {
            val ip = getLocalIpAddress()
            btnServerMode.text = "■ サーバーモード 停止\n(動作中 IP: $ip)"
        } else {
            btnServerMode.text = "サーバーモード 起動\n(現場設置用：カメラと通信待機)"
        }
    }

    // --- サーバー起動(暗号化パスワードを入力して待機) ---
    private fun promptPasswordAndStartServer() {
        val input = EditText(this).apply {
            hint = "録画を暗号化するパスワード"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("暗号化パスワード")
            .setMessage("録画はこのパスワードで暗号化されます。忘れると復号できません。")
            .setView(input)
            .setPositiveButton("起動") { _, _ ->
                val pw = input.text.toString()
                if (pw.isEmpty()) { Toast.makeText(this, "パスワードを入力してください", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                val intent = Intent(this, StealthCameraService::class.java).apply {
                    action = StealthCameraService.ACTION_START_STANDBY
                    putExtra(StealthCameraService.EXTRA_PASSWORD, pw)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)

                StealthCameraService.isServiceRunning = true
                val ip = getLocalIpAddress()
                btnServerMode.text = "■ サーバーモード 停止\n(動作中 IP: $ip)"
                Toast.makeText(this, "サーバー起動\n手元の端末から $ip:8080 に接続", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun stopServer() {
        stopService(Intent(this, StealthCameraService::class.java))
        StealthCameraService.isServiceRunning = false
        updateServerButtonUi()
        Toast.makeText(this, "サーバーモードを停止しました。", Toast.LENGTH_SHORT).show()
    }

    // --- 設定ダイアログ(画質/fps/区切り/認証/パスコード) ---
    private fun showSettingsDialog() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 24, 0, 4) }

        // 画質プリセット(内/外カメ別、対応するものだけ表示。4K/1080p/720p、既定720p)
        val frontPresets = CameraCaps.supportedPresets(this, true)
        val backPresets = CameraCaps.supportedPresets(this, false)

        root.addView(label("画質（前面カメラ）"))
        val frontSpinner = Spinner(this)
        frontSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, frontPresets.map { it.label }).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        frontSpinner.setSelection(frontPresets.indexOfFirst { it.key == Prefs.getPreset(this, true) }.coerceAtLeast(0))
        root.addView(frontSpinner)

        root.addView(label("画質（背面カメラ）"))
        val backSpinner = Spinner(this)
        backSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, backPresets.map { it.label }).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        backSpinner.setSelection(backPresets.indexOfFirst { it.key == Prefs.getPreset(this, false) }.coerceAtLeast(0))
        root.addView(backSpinner)

        // 認証
        val authCheck = CheckBox(this).apply {
            text = "リモコン接続に認証を使う"
            isChecked = Prefs.isAuthEnabled(this@SecretMenuActivity)
        }
        root.addView(authCheck)
        root.addView(label("ユーザーID"))
        val userInput = EditText(this).apply { setText(Prefs.getAuthUser(this@SecretMenuActivity)) }
        root.addView(userInput)
        root.addView(label("パスワード"))
        val passInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.getAuthPass(this@SecretMenuActivity))
        }
        root.addView(passInput)

        // パスコード
        root.addView(label("秘密メニューのパスコード"))
        val codeInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setText(Prefs.getSecretCode(this@SecretMenuActivity))
        }
        root.addView(codeInput)

        val scroll = ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        AlertDialog.Builder(this)
            .setTitle("設定")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                frontPresets.getOrNull(frontSpinner.selectedItemPosition)?.let { Prefs.setPreset(this, true, it.key) }
                backPresets.getOrNull(backSpinner.selectedItemPosition)?.let { Prefs.setPreset(this, false, it.key) }
                Prefs.clearRecConfig(this)

                Prefs.setAuthEnabled(this, authCheck.isChecked)
                Prefs.setAuth(this, userInput.text.toString().ifEmpty { "admin" }, passInput.text.toString())
                val code = codeInput.text.toString()
                if (code.isNotEmpty()) Prefs.setSecretCode(this, code)

                // サーバー稼働中のみ反映を通知(未起動時に不要なフォアグラウンド起動をしない)
                if (StealthCameraService.isServiceRunning) {
                    val intent = Intent(this, StealthCameraService::class.java).apply { action = StealthCameraService.ACTION_APPLY_CONFIG }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
                }

                var msg = "設定を保存しました"
                if (authCheck.isChecked && passInput.text.toString().isEmpty()) msg += "\n※認証パスワードが空のため認証は無効です"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun getLocalIpAddress(): String {
        try {
            for (intf in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                // テザリング/ホットスポットのインターフェースを優先
                val name = intf.name ?: ""
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan") || ip.startsWith("192.168.")) {
                            return ip
                        }
                    }
                }
            }
            // 見つからなければ最初の非ループバックIPv4
            for (intf in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) return addr.hostAddress ?: "127.0.0.1"
                }
            }
        } catch (e: Exception) { e.printStackTrace() }
        return "127.0.0.1"
    }
}
