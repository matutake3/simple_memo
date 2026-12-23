package jp.simplist.memo

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.data.Presets
import jp.simplist.memo.trial.TrialManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Application entry. Initialises the trial state and creates the notification
 * channels used by the app:
 *   - "checklist_lockscreen_v1": ロック画面に常時表示するチェックリスト通知 (LOW)
 *   - "trial_expired_v1":         無料期間終了の一回だけの通知 (DEFAULT)
 *
 * 初回起動時にプリセット (タグ 3 + テンプレ 5) を投入。
 * 起動毎に 7 日経過したゴミ箱メモを完全削除 (idempotent)。
 */
class App : Application(), androidx.work.Configuration.Provider {

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 空き 0 で WorkManager が自分の DB を開けず、WM.task スレッドで例外を投げて
    // 起動のたびに強制終了していた (12-19 エミュレーター実測)。WorkManager の初期化の
    // 失敗はここで受けて記録し、アプリ本体は動かし続ける (更新確認が止まるだけ)。
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder()
            .setInitializationExceptionHandler { t ->
                runCatching {
                    jp.simplist.memo.diagnostic.DiagnosticLogger.get(this).logError("workmanager_init_failed", t)
                }
            }
            .build()

    override fun onCreate() {
        super.onCreate()
        // 診断ログは最初に。以降の初期化で例外が出ても記録が残るように。
        val diag = jp.simplist.memo.diagnostic.DiagnosticLogger.get(this)
        diag.installCrashHandler()
        runCatching { diag.logProcessStart() }
        // Light / dark for every Activity. Must run before the first Activity is created.
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            jp.simplist.memo.data.AppSettings.get(this).themeMode.toNightMode(),
        )
        jp.simplist.memo.update.UpdateCheckWorker.schedule(this)
        // 設定だけ引き継がれて (機種変更・再インストール) 自動バックアップの予約が無い時に予約し直す。
        bgScope.launch {
            try {
                jp.simplist.memo.backup.BackupScheduler.ensureScheduled(this@App)
            } catch (e: Exception) {
                diag.logError("backup_ensure_err", e)
            }
        }
        TrialManager.initialize(this)
        createChecklistChannel()
        createTrialExpiredChannel()
        createReminderChannel()
        // Alarms do not survive a force-stop; hand every stored reminder back
        // to AlarmManager whenever the process comes up.
        bgScope.launch {
            try {
                jp.simplist.memo.reminder.ReminderScheduler.rescheduleAll(this@App)
            } catch (e: Exception) {
                // DB が開けない・読めない時に起動のたびに強制終了しないよう、記録だけする。
                diag.logError("reminder_resched_err", e)
            }
        }
        purgeExpiredTrash()
    }

    private fun purgeExpiredTrash() {
        bgScope.launch {
            // DB を開いた結果を先に残す。マイグレーション失敗はここで最初に表に出る。
            logDbOpen()
            // DB を開いた後に投入する。開いた時に再作成されていれば (初回・壊れて再作成)
            // MemoDatabase の onCreate が presetsSeeded を false にしているので、ここで入る。
            Presets.seedIfNeeded(this@App, bgScope)
            val retention = TimeUnit.DAYS.toMillis(TRASH_RETENTION_DAYS)
            try {
                MemoRepository.get(this@App).purgeExpired(retention)
            } catch (e: Exception) {
                jp.simplist.memo.diagnostic.DiagnosticLogger.get(this@App).logError("trash_auto_purge_err", e)
            }
        }
    }

    /** DB のバージョンと件数 (中身は読まない)。開けなければ例外のクラスと行番号。 */
    private suspend fun logDbOpen() {
        val diag = jp.simplist.memo.diagnostic.DiagnosticLogger.get(this)
        try {
            val db = jp.simplist.memo.data.MemoDatabase.get(this)
            val dao = db.memoDao()
            val ver = db.openHelper.readableDatabase.version
            diag.log(
                "db_open",
                "ver" to ver,
                "active" to dao.countActive(),
                "trash" to dao.countTrash(),
                "items" to dao.countChecklistItems(),
                "tags" to db.tagDao().count(),
                "templates" to db.templateDao().count(),
            )
        } catch (e: Exception) {
            diag.logError("db_open_fail", e)
        }
    }

    private fun createChecklistChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        // v1 (IMPORTANCE_LOW) は ColorOS / Oppo / Xiaomi 等でロック画面に出ないことがあった。
        // v2 で IMPORTANCE_DEFAULT に上げ、setSound/Vibration は引き続き無効化して静音を維持。
        // 既存の v1 チャンネルは削除 (ユーザーが個別調整していても挙動が予期せぬので潔く差替え)。
        nm.deleteNotificationChannel(CHANNEL_CHECKLIST_V1_LEGACY)
        val channel = NotificationChannel(
            CHANNEL_CHECKLIST,
            getString(R.string.notif_channel_checklist),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.notif_channel_checklist_desc)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }

    private fun createTrialExpiredChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_TRIAL_EXPIRED,
            getString(R.string.notif_channel_trial_expired),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.notif_channel_trial_expired_desc)
        }
        nm.createNotificationChannel(channel)
    }

    private fun createReminderChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_REMINDER,
            getString(R.string.notif_channel_reminder),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = getString(R.string.notif_channel_reminder_desc)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_REMINDER = "reminder_v1"
        const val CHANNEL_CHECKLIST = "checklist_lockscreen_v2"
        /** 旧チャンネル ID。重要度を変更できないため新規 ID で作り直す際の clean-up 用。 */
        const val CHANNEL_CHECKLIST_V1_LEGACY = "checklist_lockscreen_v1"
        const val CHANNEL_TRIAL_EXPIRED = "trial_expired_v1"
        const val TRASH_RETENTION_DAYS = 7L
    }
}
