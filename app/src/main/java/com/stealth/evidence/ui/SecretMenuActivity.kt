package com.stealth.evidence.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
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

    private var isServerRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_secret_menu)

        btnServerMode = findViewById(R.id.btnServerMode)
        btnClientMode = findViewById(R.id.btnClientMode)
        btnClientCamoMode = findViewById(R.id.btnClientCamoMode)
        btnVault = findViewById(R.id.btnVault)
        btnSettings = findViewById(R.id.btnSettings)

        btnServerMode.setOnClickListener {
            if (!isServerRunning) promptPasswordAndStartServer()
            else stopServer()
        }
        btnClientMode.setOnClickListener { startActivity(Intent(this, ClientActivity::class.java)) }
        btnClientCamoMode.setOnClickListener { startActivity(Intent(this, ClientCamoActivity::class.java)) }
        btnVault.setOnClickListener { startActivity(Intent(this, VaultActivity::class.java)) }
        btnSettings.setOnClickListener { showSettingsDialog() }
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

                val ip = getLocalIpAddress()
                btnServerMode.text = "■ サーバーモード 停止\n(動作中 IP: $ip)"
                isServerRunning = true
                Toast.makeText(this, "サーバー起動\n手元の端末から $ip:8080 に接続", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun stopServer() {
        stopService(Intent(this, StealthCameraService::class.java))
        btnServerMode.text = "サーバーモード 起動\n(現場設置用：カメラと通信待機)"
        isServerRunning = false
        Toast.makeText(this, "サーバーモードを停止しました。", Toast.LENGTH_SHORT).show()
    }

    // --- 設定ダイアログ(画質/fps/区切り/認証/パスコード) ---
    private fun showSettingsDialog() {
        val front = Prefs.isFrontCamera(this)
        val caps = CameraCaps.list(this, front)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 24, 0, 4) }

        // 解像度
        root.addView(label("解像度" + if (front) "（前面）" else "（背面）"))
        val resSpinner = Spinner(this)
        val resLabels = caps.map { "${it.width} x ${it.height}" }
        resSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, resLabels).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        root.addView(resSpinner)

        // fps
        root.addView(label("fps"))
        val fpsSpinner = Spinner(this)
        root.addView(fpsSpinner)

        fun refreshFps(resPos: Int, preselectFps: Int?) {
            val list = caps.getOrNull(resPos)?.fpsList ?: listOf(30)
            fpsSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, list.map { it.toString() }).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            val idx = preselectFps?.let { list.indexOf(it) } ?: -1
            fpsSpinner.setSelection(if (idx >= 0) idx else list.size - 1)
        }

        // 現在値で初期選択
        val curW = Prefs.getRecWidth(this); val curH = Prefs.getRecHeight(this); val curFps = Prefs.getRecFps(this)
        val curResIdx = caps.indexOfFirst { it.width == curW && it.height == curH }.let { if (it >= 0) it else 0 }
        resSpinner.setSelection(curResIdx)
        refreshFps(curResIdx, if (curFps > 0) curFps else null)
        resSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, position: Int, id: Long) = refreshFps(position, null)
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        // 区切り秒数
        root.addView(label("区切り(秒) ※平文露出を抑える単位"))
        val segInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(Prefs.getSegmentSec(this@SecretMenuActivity).toString())
        }
        root.addView(segInput)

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
                val resPos = resSpinner.selectedItemPosition
                val cap = caps.getOrNull(resPos)
                val fpsVal = (fpsSpinner.selectedItem as? String)?.toIntOrNull()
                if (cap != null && fpsVal != null) Prefs.setRecConfig(this, cap.width, cap.height, fpsVal)
                segInput.text.toString().toIntOrNull()?.let { Prefs.setSegmentSec(this, it) }

                Prefs.setAuthEnabled(this, authCheck.isChecked)
                Prefs.setAuth(this, userInput.text.toString().ifEmpty { "admin" }, passInput.text.toString())
                val code = codeInput.text.toString()
                if (code.isNotEmpty()) Prefs.setSecretCode(this, code)

                // 録画中なら即反映(新セッション)
                val intent = Intent(this, StealthCameraService::class.java).apply { action = StealthCameraService.ACTION_APPLY_CONFIG }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)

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
