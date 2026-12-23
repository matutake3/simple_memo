package jp.simplist.memo.backup

import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import jp.simplist.memo.data.AppSettings

/**
 * 定期自動バックアップを実行する WorkManager Worker。
 * - AppSettings.backupFolderUri に書き込む
 * - 端末アイドル + Wi-Fi 不要 + ストレージ十分の制約で起動
 * - 失敗時はリトライ (WorkManager のデフォルトバックオフ)
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val settings = AppSettings.get(applicationContext)
        val diag = jp.simplist.memo.diagnostic.DiagnosticLogger.get(applicationContext)
        // 走った理由 (何回目か・前回成功からの間隔) と、走っても何もしなかった理由を残す。
        // 「自動バックアップが止まっていた」報告は、ここが無いと動いたのかすら分からない。
        val last = settings.lastBackupAt
        diag.log(
            "backup_run",
            "attempt" to runAttemptCount,
            "since_last_h" to if (last > 0L) (System.currentTimeMillis() - last) / 3_600_000L else null,
        )
        if (!settings.autoBackupEnabled) {
            diag.log("backup_skip", "reason" to "auto_off")
            return Result.success()
        }
        val folderStr = settings.backupFolderUri ?: run {
            diag.log("backup_skip", "reason" to "no_folder")
            return Result.success()
        }
        val tree = Uri.parse(folderStr)
        return try {
            // メモが 0 件の時は書かない。DB の再作成や誤った上書きの後に空のファイルを毎日書くと、
            // 古い自動バックアップを 1 個ずつ消して、1 週間で戻せる物が無くなる。
            val active = jp.simplist.memo.data.MemoDatabase.get(applicationContext).memoDao().countActive()
            if (active == 0) {
                diag.log("backup_skip", "reason" to "no_memos")
                return Result.success()
            }
            val mgr = BackupManager(applicationContext)
            val result = mgr.exportJsonToTreeUri(tree, auto = true)
            if (result != null) Result.success() else {
                diag.log("backup_retry", "attempt" to runAttemptCount)
                Result.retry()
            }
        } catch (e: Exception) {
            diag.logError("backup_err", e, "attempt" to runAttemptCount)
            Result.retry()
        }
    }
}
