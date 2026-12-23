package jp.simplist.memo.backup

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import jp.simplist.memo.R
import jp.simplist.memo.ui.ThemedActivity
import jp.simplist.memo.ui.applySystemBarsInsets
import jp.simplist.memo.data.AppSettings
import jp.simplist.memo.databinding.ActivityBackupBinding
import jp.simplist.memo.trial.TrialManager
import jp.simplist.memo.util.TimeFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupActivity : ThemedActivity() {

    private lateinit var binding: ActivityBackupBinding
    private lateinit var settings: AppSettings
    private val diag by lazy { jp.simplist.memo.diagnostic.DiagnosticLogger.get(this) }

    // === SAF launchers ===

    /** ワンショット保存 (Tree URI 未設定時のフォールバック) */
    // ピッカーを閉じただけ (uri == null) も残す。「保存できない」報告の多くはここで止まっている。
    private val createTxt = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) doExportTxt(uri) else diag.log("picker_cancel", "what" to "export_txt")
    }
    private val createJson = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) doExportJson(uri) else diag.log("picker_cancel", "what" to "export_json")
    }
    private val openJson = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) confirmAndImport(uri) else diag.log("picker_cancel", "what" to "import")
    }
    /** バックアップフォルダ選択 (永続化) */
    private val openTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) onTreePicked(uri) else diag.log("picker_cancel", "what" to "folder")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBackupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarsInsets()
        settings = AppSettings.get(this)

        binding.backButton.setOnClickListener { finish() }

        // 機種変更・再インストールで設定だけ引き継がれると、フォルダの書き込み許可が無いまま
        // 「ON・フォルダ設定済み」に見える。許可が無ければ未設定に戻して選び直してもらう。
        if (BackupScheduler.resetIfFolderLost(this)) {
            // この画面で知らせたので、ホーム画面ではもう出さない。
            settings.autoBackupStoppedNotice = false
            Toast.makeText(this, R.string.backup_auto_needs_folder, Toast.LENGTH_LONG).show()
        }

        binding.rowBackupFolder.setOnClickListener {
            // 既存設定があってもピッカーを開いて変更可能にする
            openTree.launch(null)
        }

        binding.switchBackupAuto.setOnCheckedChangeListener(null)
        binding.switchBackupAuto.isChecked = settings.autoBackupEnabled
        binding.switchBackupAuto.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (settings.backupFolderUri == null) {
                    diag.log("backup_auto_toggle", "on" to true, "result" to "needs_folder")
                    binding.switchBackupAuto.isChecked = false
                    Toast.makeText(this, R.string.backup_auto_needs_folder, Toast.LENGTH_LONG).show()
                    openTree.launch(null)
                } else {
                    settings.autoBackupEnabled = true
                    BackupScheduler.enable(this)
                    diag.log("backup_auto_toggle", "on" to true, "perm" to
                        jp.simplist.memo.diagnostic.ReportState.folderPermission(this, settings.backupFolderUri))
                }
            } else {
                settings.autoBackupEnabled = false
                BackupScheduler.disable(this)
                diag.log("backup_auto_toggle", "on" to false)
            }
        }

        binding.rowExportTxt.setOnClickListener { exportTxtFlow() }
        binding.rowExportJson.setOnClickListener { exportJsonFlow() }
        binding.rowImport.setOnClickListener {
            if (!ensureCanEdit()) { diag.log("import_blocked", "reason" to "!canEdit"); return@setOnClickListener }
            openJson.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        renderFolderSummary()
        renderAutoSummary()
    }

    private fun renderFolderSummary() {
        val folder = settings.backupFolderUri
        if (folder == null) {
            binding.backupFolderSummary.setText(R.string.backup_folder_unset)
        } else {
            val tree = runCatching { DocumentFile.fromTreeUri(this, Uri.parse(folder)) }.getOrNull()
            binding.backupFolderSummary.text = tree?.name ?: folder
        }
    }

    private fun renderAutoSummary() {
        val last = settings.lastBackupAt
        val lastText = if (last == 0L) {
            getString(R.string.backup_last_never)
        } else {
            TimeFormat.relative(last)
        }
        binding.backupAutoSummary.text = buildString {
            append(getString(R.string.backup_auto_desc))
            append('\n')
            append(getString(R.string.backup_last_format, lastText))
        }
    }

    private fun onTreePicked(uri: Uri) {
        val hadFolder = settings.backupFolderUri != null
        try {
            // 永続化された URI 権限を取得 (端末再起動後もアクセスできる)
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (e: Exception) {
            // ここで失敗すると、今は書けても再起動後や翌日の自動バックアップで書けなくなる。
            diag.logError("folder_perm_fail", e)
        }
        // 前のフォルダの権限は手放さない (1.0.8 まで同じ)。保持数の上限に近いかを見るため数だけ残す。
        diag.log("folder_picked", "replaced" to hadFolder,
            "perm" to jp.simplist.memo.diagnostic.ReportState.folderPermission(this, uri.toString()),
            "persisted_total" to runCatching { contentResolver.persistedUriPermissions.size }.getOrNull(),
            "auto" to settings.autoBackupEnabled)
        settings.backupFolderUri = uri.toString()
        renderFolderSummary()
        // 自動バックアップが ON ならフォルダ変更で再スケジュール
        if (settings.autoBackupEnabled) BackupScheduler.enable(this)
    }

    // === Manual export ===

    /** Tree URI が設定されていればそこへ直接書く。未設定なら SAF ワンショット picker。 */
    private fun exportJsonFlow() {
        val folder = settings.backupFolderUri
        if (folder != null) {
            lifecycleScope.launch {
                val mgr = BackupManager(this@BackupActivity)
                try {
                    // 成否の理由は exportJsonToTreeUri が backup_done / backup_fail で残す。
                    val result = withContext(Dispatchers.IO) {
                        mgr.exportJsonToTreeUri(Uri.parse(folder))
                    }
                    if (result != null) {
                        Toast.makeText(this@BackupActivity, R.string.backup_export_done, Toast.LENGTH_SHORT).show()
                        renderAutoSummary()
                    } else {
                        Toast.makeText(this@BackupActivity, "エクスポートに失敗しました", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    diag.log("export_cancel", "what" to "json_folder")
                    throw e
                } catch (e: Exception) {
                    diag.logError("export_fail", e, "what" to "json_folder")
                    Toast.makeText(this@BackupActivity, "エクスポートに失敗しました", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            diag.log("export_pick", "what" to "json", "reason" to "no_folder")
            val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
            createJson.launch("simple_memo_$ts.json")
        }
    }

    private fun exportTxtFlow() {
        val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        // TXT は読み物用なのでフォルダ固定の対象外。毎回保存先を選ばせる。
        createTxt.launch("simple_memo_$ts.txt")
    }

    private fun doExportJson(uri: Uri) {
        val mgr = BackupManager(this)
        lifecycleScope.launch {
            try {
                val st = withContext(Dispatchers.IO) { mgr.exportJson(uri) }
                diag.log("export_done", "what" to "json_file", "memos" to st.memos, "items" to st.items,
                    "tags" to st.tags, "templates" to st.templates, "bytes" to st.bytes)
                Toast.makeText(this@BackupActivity, R.string.backup_export_done, Toast.LENGTH_SHORT).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                diag.log("export_cancel", "what" to "json_file")
                throw e
            } catch (e: Exception) {
                diag.logError("export_fail", e, "what" to "json_file")
                Toast.makeText(this@BackupActivity, "エクスポートに失敗しました", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun doExportTxt(uri: Uri) {
        val mgr = BackupManager(this)
        lifecycleScope.launch {
            try {
                val st = withContext(Dispatchers.IO) { mgr.exportTxt(uri) }
                diag.log("export_done", "what" to "txt", "memos" to st.memos, "bytes" to st.bytes)
                Toast.makeText(this@BackupActivity, R.string.backup_export_done, Toast.LENGTH_SHORT).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                diag.log("export_cancel", "what" to "txt")
                throw e
            } catch (e: Exception) {
                diag.logError("export_fail", e, "what" to "txt")
                Toast.makeText(this@BackupActivity, "エクスポートに失敗しました", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun confirmAndImport(uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle(R.string.backup_import_dialog_title)
            .setItems(arrayOf(getString(R.string.backup_import_overwrite), getString(R.string.backup_import_merge))) { _, which ->
                val mode = if (which == 0) BackupManager.ImportMode.OVERWRITE else BackupManager.ImportMode.MERGE
                runImport(uri, mode)
            }
            .setNegativeButton(R.string.action_cancel) { _, _ -> diag.log("import_dialog_cancel") }
            .show()
    }

    private fun runImport(uri: Uri, mode: BackupManager.ImportMode) {
        val mgr = BackupManager(this)
        lifecycleScope.launch {
            try {
                val count = withContext(Dispatchers.IO) { mgr.importJson(uri, mode) }
                diag.log("import_done", "mode" to mode.name.lowercase(), "memos" to count)
                Toast.makeText(this@BackupActivity, getString(R.string.backup_import_done, count), Toast.LENGTH_SHORT).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 書き込みはトランザクションなので、write の途中なら全部戻っている。
                diag.log("import_cancel", "mode" to mode.name.lowercase(), "stage" to mgr.importStage)
                throw e
            } catch (e: Exception) {
                // stage=read: ファイルが開けない / parse: このアプリのものでない・壊れている /
                // write: DB 側 (全部戻っている) / after_write: 書けたが通知・ウィジェットの更新で失敗
                diag.logError("import_fail", e, "mode" to mode.name.lowercase(), "stage" to mgr.importStage)
                Toast.makeText(this@BackupActivity, R.string.backup_import_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun ensureCanEdit(): Boolean {
        if (TrialManager.get().canEditMemos()) return true
        AlertDialog.Builder(this)
            .setMessage(R.string.trial_locked_message)
            .setPositiveButton(R.string.action_ok, null)
            .show()
        return false
    }
}
