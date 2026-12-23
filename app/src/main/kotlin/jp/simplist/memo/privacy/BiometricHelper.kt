package jp.simplist.memo.privacy

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import jp.simplist.memo.R

/**
 * 生体認証 / 端末認証 (PIN フォールバック) の薄いラッパー。
 * BIOMETRIC_STRONG | DEVICE_CREDENTIAL を要求し、生体が利用できない端末でも
 * 端末 PIN/パスワードで通る挙動にする。
 */
object BiometricHelper {

    // Android 9・10 (API 28・29) では STRONG と端末認証の組み合わせを biometric ライブラリが
    // 未対応として扱い、常に「利用できない」になる。その 2 つだけ WEAK と端末認証にする。
    private val ALLOWED: Int =
        if (android.os.Build.VERSION.SDK_INT == android.os.Build.VERSION_CODES.P ||
            android.os.Build.VERSION.SDK_INT == android.os.Build.VERSION_CODES.Q
        ) {
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        }

    fun canAuthenticate(context: Context): Boolean {
        val mgr = BiometricManager.from(context)
        return mgr.canAuthenticate(ALLOWED) == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun authenticate(activity: FragmentActivity, onSuccess: () -> Unit, onFailure: () -> Unit = {}) {
        val executor = androidx.core.content.ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(activity, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                onSuccess()
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                onFailure()
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(activity.getString(R.string.privacy_lock_title))
            .setSubtitle(activity.getString(R.string.privacy_lock_subtitle))
            .setAllowedAuthenticators(ALLOWED)
            .build()
        prompt.authenticate(info)
    }
}
