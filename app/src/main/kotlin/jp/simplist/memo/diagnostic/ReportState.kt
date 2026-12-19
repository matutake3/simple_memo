package jp.simplist.memo.diagnostic

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.work.WorkManager
import jp.simplist.memo.backup.BackupScheduler
import jp.simplist.memo.data.AppSettings
import jp.simplist.memo.data.MemoDatabase
import jp.simplist.memo.trial.TrialManager
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit

/**
 * 報告を作った瞬間の状態。1 行ずつが「なぜ」の候補を 1 つ潰す:
 *
 *  - active / trash / trash_expiring: メモが消えた (削除 / ゴミ箱 / 7 日の自動削除) のどれか
 *  - db_ver / db_kb: マイグレーション前後か、DB が作り直されていないか
 *  - backup_*: 自動バックアップが本当に動ける状態か (フォルダの権限が生きているか、WorkManager に載っているか)
 *  - trial: 編集できない理由が無料期間か
 *  - battery_* / standby_bucket: OS が裏の処理 (自動バックアップ・リマインダー) を止めていないか
 *
 * 数値と真偽値だけ。利用者が書いた文字・フォルダ名は載せない。
 * DB を読むので主スレッドから呼ばないこと。
 */
object ReportState {

    fun lines(context: Context): List<String> = buildList {
        val ctx = context.applicationContext
        fun put(key: String, value: () -> Any?) {
            add("$key=" + runCatching { value() ?: "-" }.getOrElse { "err:${it.javaClass.simpleName}" })
        }
        val settings = AppSettings.get(ctx)
        put("now") { DiagnosticLogger.stamp(System.currentTimeMillis()) }
        put("uptime_min") { SystemClock.elapsedRealtime() / 60_000L }

        // --- data ---
        put("db_ver") { MemoDatabase.get(ctx).openHelper.readableDatabase.version }
        put("db_kb") { ctx.getDatabasePath("memos.db").length() / 1024 }
        put("storage_free_mb") { ctx.filesDir.usableSpace / (1024 * 1024) }
        put("memos") {
            runBlocking {
                val dao = MemoDatabase.get(ctx).memoDao()
                val expiring = dao.countExpired(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(6))
                "active=${dao.countActive()} trash=${dao.countTrash()} trash_expiring_1d=$expiring items=${dao.countChecklistItems()}"
            }
        }
        put("tags_templates") {
            runBlocking {
                val db = MemoDatabase.get(ctx)
                "tags=${db.tagDao().count()} templates=${db.templateDao().count()}"
            }
        }
        put("reminders") { runBlocking { MemoDatabase.get(ctx).memoDao().getWithReminders().size } }

        // --- backup ---
        put("backup_auto") { settings.autoBackupEnabled }
        put("backup_folder") { folderPermission(ctx, settings.backupFolderUri) }
        put("backup_last") { DiagnosticLogger.stamp(settings.lastBackupAt) }
        put("backup_work") {
            val infos = WorkManager.getInstance(ctx)
                .getWorkInfosForUniqueWork(BackupScheduler.UNIQUE_WORK_NAME).get(2, TimeUnit.SECONDS)
            if (infos.isEmpty()) "none"
            else infos.joinToString(",") { "${it.state.name.lowercase()}/attempt=${it.runAttemptCount}" }
        }
        put("persisted_uris") { ctx.contentResolver.persistedUriPermissions.size }

        // --- purchase ---
        put("trial") {
            val tm = TrialManager.get()
            "${tm.state().name.lowercase()} purchased=${tm.isPurchased()} bypass=${tm.isTrialBypass()} " +
                "canEdit=${tm.canEditMemos()} left_h=${tm.remainingHours()}"
        }

        // --- device / background limits ---
        put("battery_pct") {
            ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }
        put("battery_opt_exempt") {
            ctx.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(ctx.packageName)
        }
        put("power_save") { ctx.getSystemService(PowerManager::class.java)?.isPowerSaveMode }
        put("bg_restricted") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ctx.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
            } else null
        }
        put("standby_bucket") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ctx.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket
            } else null
        }
        put("exact_alarm") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ctx.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms()
            } else true
        }
        put("notifications") { NotificationManagerCompat.from(ctx).areNotificationsEnabled() }
        put("privacy_lock") { settings.privacyLockEnabled }
    }

    /**
     * 保存先フォルダの権限が今も生きているか。
     *  - unset: フォルダ未設定
     *  - rw / r_only / w_only: 永続化された権限がある
     *  - missing: 設定はあるが権限が無い (端末の初期化・別端末への移行・利用者が取り消した等)。
     *    この状態では自動バックアップは毎回失敗する。
     */
    fun folderPermission(context: Context, uriString: String?): String {
        if (uriString == null) return "unset"
        return runCatching {
            val uri = Uri.parse(uriString)
            val p = context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
                ?: return "missing"
            when {
                p.isReadPermission && p.isWritePermission -> "rw"
                p.isWritePermission -> "w_only"
                p.isReadPermission -> "r_only"
                else -> "none"
            }
        }.getOrElse { "err:${it.javaClass.simpleName}" }
    }
}
