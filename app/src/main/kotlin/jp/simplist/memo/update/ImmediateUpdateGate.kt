package jp.simplist.memo.update

import android.app.Activity
import android.content.IntentSender
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability

/**
 * Forces Play's immediate in-app update flow whenever a newer version is
 * published: the user sees Play's full-screen update UI on open and cannot
 * use the app until it is installed.
 *
 * Immediate (not flexible) on purpose. A version that is out there with a
 * money-related bug has to be replaced, not offered.
 *
 * Call [check] from `onResume`. Play's flow may be interrupted (user backs
 * out, process dies mid-download); the
 * `DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS` branch resumes it on the next
 * resume so a half-finished update cannot be bypassed by relaunching.
 */
class ImmediateUpdateGate(private val activity: Activity) {

    private val manager: AppUpdateManager = AppUpdateManagerFactory.create(activity)

    fun check() {
        manager.appUpdateInfo.addOnSuccessListener { info ->
            val availability = info.updateAvailability()
            val shouldStart =
                availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS ||
                    (
                        availability == UpdateAvailability.UPDATE_AVAILABLE &&
                            info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)
                        )
            if (!shouldStart) return@addOnSuccessListener
            try {
                manager.startUpdateFlowForResult(
                    info,
                    activity,
                    AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build(),
                    REQUEST_CODE,
                )
            } catch (_: IntentSender.SendIntentException) {
                // Play UI could not be launched; nothing more to do here. The
                // daily UpdateCheckWorker notification is the fallback path.
            } catch (_: IllegalStateException) {
                // Activity finishing.
            }
        }
        // On failure (no Play, offline) do nothing: the app works, and the
        // worker retries tomorrow.
    }

    companion object {
        const val REQUEST_CODE = 7001
    }
}
