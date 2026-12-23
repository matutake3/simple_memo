package jp.simplist.memo.backup

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * 自動バックアップの WorkManager スケジューリング。
 * - 24h 周期、端末アイドル & ストレージ十分の制約
 * - UNIQUE_WORK_NAME を使って二重スケジューリングを防止
 */
object BackupScheduler {
    const val UNIQUE_WORK_NAME = "auto_backup_daily"

    /**
     * 起動時の立て直し。設定は ON なのに予約が無い (機種変更・再インストールで設定だけ
     * 引き継がれた) 状態を直す。予約がある時は KEEP で触らない。フォルダの書き込み許可が
     * 無い時は予約しても失敗し続けるので何もしない (バックアップ画面で選び直してもらう)。
     */
    fun ensureScheduled(context: Context) {
        val settings = jp.simplist.memo.data.AppSettings.get(context)
        if (!settings.autoBackupEnabled) return
        if (!hasFolderPermission(context, settings.backupFolderUri)) return
        enqueue(context, ExistingPeriodicWorkPolicy.KEEP)
    }

    /**
     * 保存先フォルダの書き込み許可が無くなっていたら (機種変更・再インストールで設定だけ
     * 引き継がれた)、フォルダを未設定に戻す。自動バックアップが ON だった時は OFF にして、
     * ホーム画面で一度知らせる印を立て、true を返す。
     */
    fun resetIfFolderLost(context: Context): Boolean {
        val settings = jp.simplist.memo.data.AppSettings.get(context)
        val folder = settings.backupFolderUri ?: return false
        if (hasFolderPermission(context, folder)) return false
        val wasAuto = settings.autoBackupEnabled
        jp.simplist.memo.diagnostic.DiagnosticLogger.get(context)
            .log("backup_folder_reset", "reason" to "no_permission", "auto" to wasAuto)
        settings.backupFolderUri = null
        if (!wasAuto) return false
        settings.autoBackupEnabled = false
        disable(context)
        settings.autoBackupStoppedNotice = true
        return true
    }

    /** 保存先フォルダに書き込みの永続許可があるか。引き継がれた設定には許可が付いてこない。 */
    fun hasFolderPermission(context: Context, uriString: String?): Boolean {
        if (uriString == null) return false
        return runCatching {
            val uri = android.net.Uri.parse(uriString)
            context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isWritePermission
            }
        }.getOrDefault(false)
    }

    fun enable(context: Context) {
        enqueue(context, ExistingPeriodicWorkPolicy.UPDATE)
    }

    private fun enqueue(context: Context, policy: ExistingPeriodicWorkPolicy) {
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()

        val request = PeriodicWorkRequestBuilder<BackupWorker>(24, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setInitialDelay(1, TimeUnit.HOURS)  // 設定直後に走らないよう少し遅らせる
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_WORK_NAME,
            policy,
            request,
        )
    }

    fun disable(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
    }
}
