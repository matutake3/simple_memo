package jp.simplist.memo.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.ktx.requestAppUpdateInfo
import jp.simplist.memo.R
import java.util.concurrent.TimeUnit

/**
 * Daily background check against Google Play for a newer version of this
 * app. When one exists, posts an "update available" notification that opens
 * the Play Store listing.
 *
 * Same mechanism as Simple Volume 1.3.5 / Multi Player 1.0.2 (added series-wide
 * 2026-10-21): a shipped build cannot be reached any other way, since these
 * apps have no server. Talks to the Play Store app over IPC and sends nothing.
 *
 * Creates its own notification channel so the app's startup code only has to
 * call [schedule].
 */
class UpdateCheckWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // A payment that completed while the app was closed must reach the app
        // within three days, or Play refunds it (see BillingManager).
        runCatching { jp.simplist.memo.billing.BillingManager.syncInBackground(applicationContext) }
        val info = try {
            AppUpdateManagerFactory.create(applicationContext).requestAppUpdateInfo()
        } catch (_: Exception) {
            // No Play Store, Play not signed in, sideloaded build, etc.
            return Result.success()
        }
        if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE) {
            postNotification(applicationContext)
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "update_check"
        // Silent channel: the daily check runs at any hour. A channel's
        // importance can't be lowered once created, hence a new id; the old
        // sounding channel is deleted.
        private const val CHANNEL_ID = "update_silent"
        private const val CHANNEL_ID_LEGACY = "update"
        private const val NOTIF_ID = 47_011
        private const val REQ_TAP = 47_012

        /** Idempotent: safe to call on every process start. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.DAYS).build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            // Keep a user's "off" from the old channel: it is lost on delete.
            val legacyOff = nm.getNotificationChannel(CHANNEL_ID_LEGACY)
                ?.importance == NotificationManager.IMPORTANCE_NONE
            nm.deleteNotificationChannel(CHANNEL_ID_LEGACY)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    ctx.getString(R.string.notif_channel_update),
                    if (legacyOff) NotificationManager.IMPORTANCE_NONE else NotificationManager.IMPORTANCE_LOW,
                ).apply { description = ctx.getString(R.string.notif_channel_update_desc) },
            )
        }

        private fun postNotification(ctx: Context) {
            val nm = NotificationManagerCompat.from(ctx)
            if (!nm.areNotificationsEnabled()) return
            ensureChannel(ctx)
            val store = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("market://details?id=${ctx.packageName}"),
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            val tap = PendingIntent.getActivity(
                ctx,
                REQ_TAP,
                store,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val body = ctx.getString(R.string.notif_update_available_body_fmt, ctx.getString(R.string.app_name))
            val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_update)
                .setContentTitle(ctx.getString(R.string.notif_update_available_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            try {
                nm.notify(NOTIF_ID, notif)
            } catch (_: SecurityException) {
            }
        }
    }
}
