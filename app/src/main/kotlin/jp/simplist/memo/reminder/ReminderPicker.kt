package jp.simplist.memo.reminder

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import jp.simplist.memo.R
import jp.simplist.memo.util.TimeFormat
import java.util.Calendar

/**
 * 編集画面のベルボタンから開く、リマインダーの日時選択。
 *
 * Activity のフィールドとして作ること (権限の launcher は画面が始まる前に登録するルール)。
 * 選んだ結果は [show] のコールバックに返すだけで、保存 (= アラームを預ける) は呼び出し側が
 * MemoRepository 経由で行う。
 *
 * 流れ: 日付 → 時刻 → (Android 13+ で通知の許可が無ければ求める) → 結果を返す →
 *       正確なアラームの許可が無ければ案内を出す (許可しなくても、おおよその時刻では鳴る)。
 */
class ReminderPicker(private val activity: AppCompatActivity) {

    private var pendingAt: Long? = null
    private var pendingCallback: ((Long?) -> Unit)? = null

    private val notifPermission =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            deliver(granted)
        }

    /**
     * @param current 今の設定 (null = 未設定)
     * @param onResult 新しい日時 (null = 解除)。キャンセル時は呼ばれない。
     */
    fun show(current: Long?, onResult: (Long?) -> Unit) {
        if (current == null) {
            pickDate(null, onResult)
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.reminder_current_format, TimeFormat.short(current)))
            .setItems(
                arrayOf(
                    activity.getString(R.string.reminder_change),
                    activity.getString(R.string.reminder_clear),
                ),
            ) { _, which ->
                if (which == 0) pickDate(current, onResult) else onResult(null)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun pickDate(initial: Long?, onResult: (Long?) -> Unit) {
        val cal = Calendar.getInstance()
        if (initial != null && initial > System.currentTimeMillis()) {
            cal.timeInMillis = initial
        } else {
            // 既定は 1 時間後 (分は切り捨て)。
            cal.add(Calendar.HOUR_OF_DAY, 1)
            cal.set(Calendar.MINUTE, 0)
        }
        DatePickerDialog(
            activity,
            { _, year, month, day ->
                TimePickerDialog(
                    activity,
                    { _, hour, minute ->
                        val picked = Calendar.getInstance().apply {
                            set(year, month, day, hour, minute, 0)
                            set(Calendar.MILLISECOND, 0)
                        }.timeInMillis
                        onPicked(picked, onResult)
                    },
                    cal[Calendar.HOUR_OF_DAY],
                    cal[Calendar.MINUTE],
                    true,
                ).show()
            },
            cal[Calendar.YEAR],
            cal[Calendar.MONTH],
            cal[Calendar.DAY_OF_MONTH],
        ).apply {
            datePicker.minDate = System.currentTimeMillis() - 1000L
        }.show()
    }

    private fun onPicked(at: Long, onResult: (Long?) -> Unit) {
        if (at <= System.currentTimeMillis()) {
            Toast.makeText(activity, R.string.reminder_past, Toast.LENGTH_SHORT).show()
            return
        }
        pendingAt = at
        pendingCallback = onResult
        val needsRequest = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsRequest) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            deliver(true)
        }
    }

    private fun deliver(notificationsAllowed: Boolean) {
        val at = pendingAt
        val callback = pendingCallback
        pendingAt = null
        pendingCallback = null
        if (at == null || callback == null) return
        if (!notificationsAllowed) {
            // 通知が出せないリマインダーを「設定できた」ように見せない。
            AlertDialog.Builder(activity)
                .setMessage(R.string.reminder_needs_notification)
                .setPositiveButton(R.string.action_ok, null)
                .show()
            return
        }
        callback(at)
        Toast.makeText(
            activity,
            activity.getString(R.string.reminder_current_format, TimeFormat.short(at)),
            Toast.LENGTH_SHORT,
        ).show()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !ReminderScheduler.canScheduleExact(activity)) {
            AlertDialog.Builder(activity)
                .setMessage(R.string.reminder_exact_message)
                .setPositiveButton(R.string.reminder_exact_open) { _, _ ->
                    try {
                        activity.startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                Uri.parse("package:" + activity.packageName),
                            ),
                        )
                    } catch (_: android.content.ActivityNotFoundException) {
                    }
                }
                .setNegativeButton(R.string.action_later, null)
                .show()
        }
    }
}
