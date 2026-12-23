package com.stealth.evidence.ui

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.stealth.evidence.R
import java.io.File

@UnstableApi
class VaultActivity : AppCompatActivity() {

    private lateinit var vaultManager: VaultManager
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: SessionAdapter
    private lateinit var emptyView: TextView
    private lateinit var selectionInfo: TextView
    private lateinit var selectionActions: LinearLayout
    private lateinit var btnSelfDestruct: Button
    private lateinit var btnSelectMode: ImageButton

    // プレイヤー
    private lateinit var playerContainer: View
    private lateinit var playerView: PlayerView
    private lateinit var btnSpeed: Button
    private var player: ExoPlayer? = null
    private var currentPlaybackFiles: List<File> = emptyList()
    private var frameMs: Long = 33L
    private val speeds = floatArrayOf(0.25f, 0.5f, 1.0f, 1.5f, 2.0f)
    private var speedIndex = 2

    private var sessions: List<VaultManager.Session> = emptyList()
    private var selectionMode = false
    private val selectedIds = linkedSetOf<String>()

    // 復号パスワード(録画時と同じ。サービスが保持していればそれを使う)
    private var vaultPassword: String? = null
    private var isDecrypting = false

    // 端末から動画を選んで修復する
    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importAndRepair(uri)
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {}
            Prefs.setExportTree(this, uri.toString())
            Toast.makeText(this, "書き出し先を変更しました", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vault)

        vaultManager = VaultManager(this)
        vaultPassword = StealthCameraService.encryptionPassword

        recycler = findViewById(R.id.vaultRecycler)
        emptyView = findViewById(R.id.emptyView)
        selectionInfo = findViewById(R.id.selectionInfo)
        selectionActions = findViewById(R.id.selectionActions)
        btnSelfDestruct = findViewById(R.id.btnSelfDestruct)
        btnSelectMode = findViewById(R.id.btnSelectMode)

        playerContainer = findViewById(R.id.videoPlayerContainer)
        playerView = findViewById(R.id.playerView)
        btnSpeed = findViewById(R.id.btnSpeed)

        adapter = SessionAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<ImageButton>(R.id.btnImport).setOnClickListener { pickVideo.launch(arrayOf("video/*")) }
        findViewById<ImageButton>(R.id.btnExportDest).setOnClickListener { showExportDestDialog() }
        btnSelectMode.setOnClickListener { if (selectionMode) exitSelectionMode() else enterSelectionMode() }

        findViewById<ImageButton>(R.id.btnCloseVideo).setOnClickListener { closeVideoPlayer() }
        findViewById<ImageButton>(R.id.btnFramePrev).setOnClickListener { stepFrame(-1) }
        findViewById<ImageButton>(R.id.btnFrameNext).setOnClickListener { stepFrame(1) }
        btnSpeed.setOnClickListener { cycleSpeed() }

        findViewById<Button>(R.id.btnExportSelected).setOnClickListener { exportSelected() }
        findViewById<Button>(R.id.btnDeleteSelected).setOnClickListener { deleteSelected() }
        findViewById<Button>(R.id.btnCancelSelect).setOnClickListener { exitSelectionMode() }

        btnSelfDestruct.setOnLongClickListener {
            AlertDialog.Builder(this)
                .setTitle("最終警告")
                .setIcon(R.drawable.ic_warning)
                .setMessage("Vault内の全ての録画データを完全に破壊（ゼロ埋め消去）します。元には戻せません。本当に実行しますか？")
                .setPositiveButton("完全消去を実行") { _, _ ->
                    vaultManager.executeSelfDestruct()
                    loadSessions()
                    Toast.makeText(this, "全ての録画データを完全に破壊しました", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("キャンセル", null)
                .show()
            true
        }

        loadSessions()
    }

    private fun loadSessions() {
        sessions = vaultManager.getSessions()
        selectedIds.retainAll(sessions.map { it.id }.toSet())
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
        updateSelectionUi()
    }

    // ---------- パスワード ----------
    private fun ensurePassword(onReady: (String) -> Unit) {
        val pw = vaultPassword
        if (!pw.isNullOrEmpty()) { onReady(pw); return }
        val input = EditText(this).apply {
            hint = "復号パスワード"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("パスワード")
            .setMessage("録画を暗号化したパスワードを入力してください。")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val p = input.text.toString()
                if (p.isEmpty()) Toast.makeText(this, "パスワードが必要です", Toast.LENGTH_SHORT).show()
                else { vaultPassword = p; onReady(p) }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // ---------- 再生 ----------
    private fun playSession(session: VaultManager.Session) {
        if (isDecrypting) return
        ensurePassword { pw ->
            if (isDecrypting) return@ensurePassword
            isDecrypting = true
            Toast.makeText(this, "復号中...", Toast.LENGTH_SHORT).show()
            Thread {
                // セグメントは繋がず、個別に復号してプレイリストで連続再生する
                val parts = vaultManager.decryptSessionSegments(session.id, pw)
                runOnUiThread {
                    isDecrypting = false
                    if (isFinishing || isDestroyed) {
                        parts.forEach { if (it.exists()) it.delete() }
                        return@runOnUiThread
                    }
                    if (parts.isEmpty()) {
                        if (vaultPassword == pw) vaultPassword = null
                        Toast.makeText(this, "復号に失敗しました（パスワード違い？）", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    startPlayer(parts)
                }
            }.start()
        }
    }

    private fun startPlayer(files: List<File>) {
        closeVideoPlayer()
        currentPlaybackFiles = files
        playerContainer.visibility = View.VISIBLE

        val p = ExoPlayer.Builder(this).build()
        p.setSeekParameters(SeekParameters.EXACT)
        player = p
        playerView.player = p
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    val fr = p.videoFormat?.frameRate ?: -1f
                    frameMs = if (fr > 0f) (1000f / fr).toLong().coerceAtLeast(10L) else 33L
                }
            }
        })
        // 全セグメントをプレイリストに積む(端から端まで連続再生される)
        p.setMediaItems(files.map { MediaItem.fromUri(Uri.fromFile(it)) })
        speedIndex = 2
        applySpeed()
        p.prepare()
        p.playWhenReady = true
    }

    private fun stepFrame(dir: Int) {
        val p = player ?: return
        p.playWhenReady = false
        val target = (p.currentPosition + dir * frameMs).coerceIn(0L, if (p.duration > 0) p.duration else Long.MAX_VALUE)
        p.seekTo(target)
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % speeds.size
        applySpeed()
    }

    private fun applySpeed() {
        val s = speeds[speedIndex]
        player?.playbackParameters = PlaybackParameters(s)
        btnSpeed.text = (if (s % 1f == 0f) s.toInt().toString() else s.toString()) + "x"
    }

    private fun closeVideoPlayer() {
        player?.release()
        player = null
        playerView.player = null
        playerContainer.visibility = View.GONE
        currentPlaybackFiles.forEach { if (it.exists()) it.delete() }
        currentPlaybackFiles = emptyList()
    }

    // ---------- 選択モード ----------
    private fun enterSelectionMode() {
        selectionMode = true
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selectedIds.clear()
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    private fun updateSelectionUi() {
        selectionActions.visibility = if (selectionMode) View.VISIBLE else View.GONE
        btnSelfDestruct.visibility = if (selectionMode) View.GONE else View.VISIBLE
        selectionInfo.visibility = if (selectionMode) View.VISIBLE else View.GONE
        if (selectionMode) selectionInfo.text = "${selectedIds.size} 件選択中（項目タップで選択）"
    }

    private fun toggleSelect(id: String) {
        if (selectedIds.contains(id)) selectedIds.remove(id) else selectedIds.add(id)
        updateSelectionUi()
    }

    private fun deleteSelected() {
        if (selectedIds.isEmpty()) { Toast.makeText(this, "選択されていません", Toast.LENGTH_SHORT).show(); return }
        val targets = sessions.filter { selectedIds.contains(it.id) }
        AlertDialog.Builder(this)
            .setTitle("削除")
            .setMessage("${targets.size} 件の録画を完全に削除しますか？")
            .setPositiveButton("削除") { _, _ ->
                targets.forEach { s -> s.segments.forEach { if (it.exists()) it.delete() } }
                Toast.makeText(this, "削除しました", Toast.LENGTH_SHORT).show()
                exitSelectionMode()
                loadSessions()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // ---------- 書き出し ----------
    private fun showExportDestDialog() {
        val current = Prefs.getExportTree(this)
        val label = if (current == null) "現在: ダウンロード（デフォルト）"
                    else "現在: ${friendlyTree(current)}"
        AlertDialog.Builder(this)
            .setTitle("書き出し先")
            .setMessage(label)
            .setPositiveButton("フォルダを選ぶ") { _, _ -> pickFolder.launch(null) }
            .setNeutralButton("ダウンロードに戻す") { _, _ ->
                Prefs.setExportTree(this, null)
                Toast.makeText(this, "書き出し先をダウンロードに戻しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun friendlyTree(uriStr: String): String = try {
        val name = DocumentFile.fromTreeUri(this, Uri.parse(uriStr))?.name
        name ?: Uri.decode(uriStr.substringAfterLast("/"))
    } catch (e: Exception) { "選択フォルダ" }

    private fun exportSelected() {
        if (selectedIds.isEmpty()) { Toast.makeText(this, "選択されていません", Toast.LENGTH_SHORT).show(); return }
        val tree = Prefs.getExportTree(this)
        // Android 9以下 + デフォルト(公開ダウンロード)のときは権限が要る
        if (tree == null && Build.VERSION.SDK_INT <= 28) {
            val perm = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(perm), 1001)
                Toast.makeText(this, "ストレージ権限を許可してからもう一度書き出してください", Toast.LENGTH_LONG).show()
                return
            }
        }
        ensurePassword { pw ->
            val targets = sessions.filter { selectedIds.contains(it.id) }
            Toast.makeText(this, "${targets.size} 件を書き出し中...", Toast.LENGTH_SHORT).show()
            Thread {
                var ok = 0
                var fail = 0
                for (s in targets) {
                    val joined = try { vaultManager.joinSession(s.id, pw) } catch (e: Exception) { null }
                    if (joined == null || !joined.exists()) { fail++; continue }
                    val name = "recording_${s.id}.mp4"
                    val success = if (tree != null) writeToTree(tree, name, joined) else writeToDownloads(name, joined)
                    if (success) ok++ else fail++
                    if (joined.exists()) joined.delete()
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (ok == 0 && fail > 0 && vaultPassword == pw) vaultPassword = null
                    val where = if (tree == null) "ダウンロード/Memo" else friendlyTree(tree)
                    Toast.makeText(this,
                        "書き出し完了: 成功 $ok 件" + (if (fail > 0) " / 失敗 $fail 件" else "") + "\n保存先: $where",
                        Toast.LENGTH_LONG).show()
                    exitSelectionMode()
                }
            }.start()
        }
    }

    /** SAFで選んだ任意フォルダへ書き出す。 */
    private fun writeToTree(treeUri: String, name: String, src: File): Boolean = try {
        val dir = DocumentFile.fromTreeUri(this, Uri.parse(treeUri))
        val existing = dir?.findFile(name)
        existing?.delete()
        val doc = dir?.createFile("video/mp4", name)
        if (doc == null) false else {
            contentResolver.openOutputStream(doc.uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
            true
        }
    } catch (e: Exception) { false }

    /** デフォルトの公開ダウンロードフォルダ(Download/Memo)へ書き出し、プレイヤーから見えるよう登録。 */
    private fun writeToDownloads(name: String, src: File): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Memo")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri == null) false else {
                resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Memo")
            if (!dir.exists()) dir.mkdirs()
            val dst = File(dir, name)
            src.inputStream().use { input -> dst.outputStream().use { input.copyTo(it) } }
            MediaScannerConnection.scanFile(this, arrayOf(dst.absolutePath), arrayOf("video/mp4"), null)
            true
        }
    } catch (e: Exception) { false }

    // ---------- インポート修復 ----------
    private fun importAndRepair(uri: Uri) {
        val tree = Prefs.getExportTree(this)
        if (tree == null && Build.VERSION.SDK_INT <= 28) {
            val perm = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(perm), 1001)
                Toast.makeText(this, "ストレージ権限を許可してからもう一度インポートしてください", Toast.LENGTH_LONG).show()
                return
            }
        }
        val outName = "fixed_" + displayNameOf(uri)
        Toast.makeText(this, "修復中...", Toast.LENGTH_SHORT).show()
        Thread {
            val stamp = System.currentTimeMillis()
            val cache = File(cacheDir, "import_src_$stamp.mp4")
            val out = File(cacheDir, "import_fixed_$stamp.mp4")
            var ok = false
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    cache.outputStream().use { input.copyTo(it) }
                }
                if (cache.exists() && cache.length() > 0 && VideoJoiner.repair(cache, out) && out.exists()) {
                    ok = if (tree != null) writeToTree(tree, outName, out) else writeToDownloads(outName, out)
                }
            } catch (e: Exception) {
                ok = false
            } finally {
                if (cache.exists()) cache.delete()
                if (out.exists()) out.delete()
            }
            val where = if (tree == null) "ダウンロード/Memo" else friendlyTree(tree)
            runOnUiThread {
                if (ok) Toast.makeText(this, "修復完了: $outName\n保存先: $where", Toast.LENGTH_LONG).show()
                else Toast.makeText(this, "修復に失敗しました（対応していない動画かもしれません）", Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /** content Uri から元のファイル名を取り出す(取れなければタイムスタンプ)。拡張子は.mp4に揃える。 */
    private fun displayNameOf(uri: Uri): String {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = c.getString(idx)
                }
            }
        } catch (_: Exception) {}
        var n = name ?: "import_${System.currentTimeMillis()}.mp4"
        if (!n.lowercase().endsWith(".mp4")) n = n.substringBeforeLast('.', n) + ".mp4"
        return n
    }

    // ---------- 一覧アダプタ ----------
    inner class SessionAdapter : RecyclerView.Adapter<SessionAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val check: ImageView = v.findViewById(R.id.itemCheck)
            val title: TextView = v.findViewById(R.id.itemTitle)
            val sub: TextView = v.findViewById(R.id.itemSub)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_vault_session, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = sessions.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = sessions[position]
            val sizeMb = s.totalSize / (1024 * 1024)
            holder.title.text = "録画 ${s.id}"
            holder.sub.text = "${s.segments.size}本 ・ ${sizeMb}MB"
            holder.check.visibility = if (selectionMode) View.VISIBLE else View.GONE
            holder.check.alpha = if (selectedIds.contains(s.id)) 1.0f else 0.25f
            holder.itemView.setOnClickListener {
                if (selectionMode) { toggleSelect(s.id); notifyItemChanged(position) }
                else playSession(s)
            }
            holder.itemView.setOnLongClickListener {
                if (!selectionMode) {
                    enterSelectionMode()
                    toggleSelect(s.id); notifyItemChanged(position)
                }
                true
            }
        }
    }

    override fun onBackPressed() {
        when {
            playerContainer.visibility == View.VISIBLE -> closeVideoPlayer()
            selectionMode -> exitSelectionMode()
            else -> super.onBackPressed()
        }
    }

    override fun onStop() {
        super.onStop()
        if (playerContainer.visibility == View.VISIBLE) player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        closeVideoPlayer()
    }
}
