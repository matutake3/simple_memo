package jp.simplist.memo.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import jp.simplist.memo.data.MemoRepository

/**
 * メモのリマインダー (1.0.8〜)。常駐サービスは使わず、AlarmManager に 1 件ずつ預ける。
 *
 * - 正は DB の memos.remindAt。アラームはそのコピー。[sync] が両者を合わせる唯一の入口で、
 *   MemoRepository.insertMemo / updateMemo から必ず呼ばれる。
 * - アラームは端末の再起動・アプリの更新・強制停止で消える。ReminderReceiver と App.onCreate が
 *   [rescheduleAll] で預け直す。電源が切れていて時刻を過ぎた分は、預け直した時点ですぐ鳴る。
 * - 正確な時刻に鳴らすには「アラームとリマインダー」の許可 (SCHEDULE_EXACT_ALARM) が要る。
 *   無い時はおおよその時刻 (数分〜、端末が眠っているともっと遅れる) で鳴らす。
 * - 鳴った後の処理は [ReminderReceiver]。ゴミ箱にあるメモ・消えたメモは鳴らさない。
 */
object ReminderScheduler {

    const val EXTRA_MEMO_ID = "reminder_memo_id"
    private const val ACTION_FIRE = "jp.simplist.memo.reminder.action.FIRE"

    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    /** remindAt が null なら解除、そうでなければ預ける (同じメモの古いアラームは置き換わる)。 */
    fun sync(context: Context, memoId: Long, remindAt: Long?) {
        if (memoId <= 0L) return
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(context, memoId)
        if (remindAt == null) {
            am.cancel(pi)
            return
        }
        try {
            if (canScheduleExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, remindAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, remindAt, pi)
            }
        } catch (_: SecurityException) {
            // 許可が直前に取り消された場合。おおよその時刻で預ける。
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, remindAt, pi)
        }
    }

    /** DB にあるリマインダーを全部預ける (再起動・更新・起動時)。 */
    /** @return 預け直した件数 (診断ログ用)。 */
    suspend fun rescheduleAll(context: Context): Int {
        val repo = MemoRepository.get(context)
        val memos = repo.getMemosWithReminders()
        for (memo in memos) {
            sync(context, memo.id, memo.remindAt)
        }
        return memos.size
    }

    private fun pendingIntent(context: Context, memoId: Long): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE
            putExtra(EXTRA_MEMO_ID, memoId)
            // メモごとに別の PendingIntent にするための目印 (extras は同一判定に使われない)。
            data = android.net.Uri.parse("memo-reminder://$memoId")
        }
        return PendingIntent.getBroadcast(
            context,
            (memoId and 0x7FFFFFFF).toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
