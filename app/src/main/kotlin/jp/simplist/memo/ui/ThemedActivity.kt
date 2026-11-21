package jp.simplist.memo.ui

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import jp.simplist.memo.R
import jp.simplist.memo.data.AppSettings
import jp.simplist.memo.data.StyleMode
import jp.simplist.memo.privacy.BiometricHelper
import jp.simplist.memo.privacy.PrivacyLockController
import jp.simplist.memo.trial.TrialManager

/**
 * 全 Activity の基底。以下を自動で行う:
 *  - onCreate: 現在の styleMode に対応するテーマを setTheme()
 *  - onCreate: 無料期間の時計を始める (初めて画面を開いた時が起点。1.0.8〜)
 *  - onResume: 設定値が onCreate 時と変わっていたら recreate() (他画面で切替されたとき自分も追従)
 *  - onResume: プライバシーロックの認証 (1.0.8〜)。1.0.7 までは MainActivity にしか無く、
 *    ウィジェット / 通知から編集画面を直接開いた時や、プロセス終了後に履歴から編集・検索・設定へ
 *    戻った時は認証なしで内容が見えた。**新しい画面を足す時は必ずこのクラスを継承すること。**
 *
 * 例外: QuickAddItemActivity は独自テーマ (Theme.SimpleMemo.QuickAdd) を使うため
 * AppCompatActivity を直接継承し、同じ処理を自前で呼ぶ。
 */
abstract class ThemedActivity : AppCompatActivity() {

    private lateinit var appliedStyleMode: StyleMode

    /**
     * 自前の目隠しを持つ画面 (MainActivity の lockOverlay) は true にして、
     * ここでの認証処理を止める。二重に認証画面が出るのを防ぐ。
     */
    protected open val handlesPrivacyLockItself: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedStyleMode = AppSettings.get(this).styleMode
        setTheme(
            when (appliedStyleMode) {
                StyleMode.STANDARD -> R.style.Theme_SimpleMemo
                StyleMode.STYLISH -> R.style.Theme_SimpleMemo_Stylish
            },
        )
        super.onCreate(savedInstanceState)
        TrialManager.get().startIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        if (AppSettings.get(this).styleMode != appliedStyleMode) {
            recreate()
            return
        }
        if (!handlesPrivacyLockItself) applyPrivacyLock()
    }

    /** 認証が済むまで画面の内容を隠す。認証できない端末では guard がそのまま通す。 */
    private fun applyPrivacyLock() {
        val content = findViewById<View>(android.R.id.content) ?: return
        val needsAuth = AppSettings.get(this).privacyLockEnabled &&
            !PrivacyLockController.isUnlocked() &&
            BiometricHelper.canAuthenticate(this)
        if (needsAuth) content.visibility = View.INVISIBLE
        PrivacyLockController.guard(this) {
            content.visibility = View.VISIBLE
        }
    }
}
