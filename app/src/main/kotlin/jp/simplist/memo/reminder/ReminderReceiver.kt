package jp.simplist.memo.reminder

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import jp.simplist.memo.App
import jp.simplist.memo.R
import jp.simplist.memo.data.Memo
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.data.MemoType
import jp.simplist.memo.ui.EditChecklistActivity
import jp.simplist.memo.ui.EditMemoActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * リマインダーの時刻になった時と、端末の再起動・アプリ更新の後に呼ばれる。
 *
 * - 時刻になった時: メモがまだあり、ゴミ箱に無く、remindAt が残っていれば通知を出して
 *   remindAt を消す (1 回きり)。
 * - 再起動 / 更新の後: アラームは消えているので全部預け直す。
 *
 * 無料期間が切れた後も、期間中に設定済みのリマインダーは鳴らす (設定そのものは編集画面の
 * 判定で止まる)。約束した通知を黙って落とさないための判断。
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    Intent.ACTION_BOOT_COMPLETED,
                    Intent.ACTION_MY_PACKAGE_REPLACED,
                    "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
                    -> {
                        val n = ReminderScheduler.rescheduleAll(appContext)
                        // 再起動・更新の後に預け直した数。「再起動したら鳴らなかった」の切り分け用。
                        diag(appContext).log("reminder_resched",
                            "why" to (intent.action ?: "-").substringAfterLast('.').lowercase(), "n" to n)
                        // 更新で OS がこのアプリの通知を全部消すので、リストの常時表示を出し直す
                        // (再起動の分は BootReceiver が出す)。
                        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                            jp.simplist.memo.notification.ChecklistNotificationsManager.postAll(appContext)
                        }
                    }
                    else -> fire(appContext, intent.getLongExtra(ReminderScheduler.EXTRA_MEMO_ID, 0L))
                }
            } catch (e: Exception) {
                diag(appContext).logError("reminder_err", e, "action" to intent.action?.substringAfterLast('.'))
            } finally {
                pending.finish()
            }
        }
    }

    private fun diag(context: Context) = jp.simplist.memo.diagnostic.DiagnosticLogger.get(context)

    private suspend fun fire(context: Context, memoId: Long) {
        if (memoId <= 0L) return
        val repo = MemoRepository.get(context)
        val memo = repo.getMemo(memoId)
            ?: run { diag(context).log("reminder_fire", "id" to memoId, "result" to "no_memo"); return }
        if (memo.deletedAt != null || memo.remindAt == null) {
            diag(context).log("reminder_fire", "id" to memoId,
                "result" to if (memo.deletedAt != null) "in_trash" else "cleared")
            return
        }
        // 時刻を後ろへ変更した直後に古いアラームが届いた場合は鳴らさない (1 分の余裕を見る)。
        if (memo.remindAt > System.currentTimeMillis() + 60_000L) {
            diag(context).log("reminder_fire", "id" to memoId, "result" to "early",
                "ahead_s" to (memo.remindAt - System.currentTimeMillis()) / 1000)
            return
        }
        val late = (System.currentTimeMillis() - memo.remindAt) / 1000

        val text = bodyText(context, repo, memo)
        val openIntent = Intent(
            context,
            if (memo.type == MemoType.TEXT) EditMemoActivity::class.java else EditChecklistActivity::class.java,
        ).apply {
            putExtra(EditMemoActivity.EXTRA_MEMO_ID, memo.id)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val notifId = NOTIF_ID_BASE + (memo.id and 0xFFFFFF).toInt()
        val openPi = PendingIntent.getActivity(
            context,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = memo.title?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.reminder_notif_default_title)
        val notification = NotificationCompat.Builder(context, App.CHANNEL_REMINDER)
            .setSmallIcon(R.drawable.ic_bell)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(notifId, notification)
            diag(context).log("reminder_fire", "id" to memoId, "result" to
                if (NotificationManagerCompat.from(context).areNotificationsEnabled()) "shown" else "notif_off",
                "late_s" to late)
        } catch (_: SecurityException) {
            diag(context).log("reminder_fire", "id" to memoId, "result" to "no_permission", "late_s" to late)
            // 通知の許可が無い。remindAt は消して、次の起動で何度も鳴ろうとしないようにする。
        }
        repo.clearReminder(memo.id)
    }

    private suspend fun bodyText(context: Context, repo: MemoRepository, memo: Memo): String =
        when (memo.type) {
            MemoType.TEXT -> memo.body.orEmpty().trim().take(300)
            MemoType.CHECKLIST -> repo.getChecklistItems(memo.id)
                .filter { !it.checked && it.text.isNotBlank() }
                .take(8)
                .joinToString(context.getString(R.string.list_separator)) { it.text }
        }

    companion object {
        private const val NOTIF_ID_BASE = 2_000_000
    }
}
