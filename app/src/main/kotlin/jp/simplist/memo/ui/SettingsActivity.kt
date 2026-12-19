package jp.simplist.memo.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import jp.simplist.memo.BuildConfig
import jp.simplist.memo.R
import jp.simplist.memo.backup.BackupActivity
import jp.simplist.memo.billing.BillingManager
import jp.simplist.memo.data.AppSettings
import jp.simplist.memo.data.StyleMode
import jp.simplist.memo.databinding.ActivitySettingsBinding
import jp.simplist.memo.diagnostic.ReportSender
import jp.simplist.memo.notification.ChecklistNotificationsManager
import jp.simplist.memo.privacy.BiometricHelper
import jp.simplist.memo.trial.TrialManager
import jp.simplist.memo.widget.WidgetUpdater

/**
 * 設定画面 (DESIGN_SPEC §7-E)。
 * シリーズ共通 11 項目 + 本アプリ固有 8 項目。
 */
class SettingsActivity : ThemedActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var settings: AppSettings
    private var billing: BillingManager? = null

    /** Android 13+ の POST_NOTIFICATIONS 権限要求結果ハンドラ。 */
    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            settings.widgetNotificationEnabled = true
            ChecklistNotificationsManager.postAll(this)
        } else {
            // 拒否 → スイッチを OFF に戻す + 案内
            binding.switchWidgetNotif.isChecked = false
            settings.widgetNotificationEnabled = false
            AlertDialog.Builder(this)
                .setMessage("通知の権限が必要です。設定 → 通知から許可してください。")
                .setPositiveButton(R.string.action_ok, null)
                .show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarsInsets()

        settings = AppSettings.get(this)
        billing = BillingManager(this) { renderPurchaseCard() }
        billing?.connect()

        binding.backButton.setOnClickListener { finish() }

        binding.rowUsageGuide.setOnClickListener { startActivity(Intent(this, UsageGuideActivity::class.java)) }
        binding.rowFaq.setOnClickListener { startActivity(Intent(this, FaqActivity::class.java)) }
        // The guide lives on the main screen: clear the flag and go back there.
        binding.rowReplayGuide.setOnClickListener {
            settings.mainGuideShown = false
            finish()
        }

        // スタイル切替: 標準 / スタイリッシュ
        binding.styleRadioGroup.check(
            when (settings.styleMode) {
                StyleMode.STANDARD -> R.id.styleRadioStandard
                StyleMode.STYLISH -> R.id.styleRadioStylish
            },
        )
        binding.styleRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            val newMode = when (checkedId) {
                R.id.styleRadioStylish -> StyleMode.STYLISH
                else -> StyleMode.STANDARD
            }
            if (newMode != settings.styleMode) {
                settings.styleMode = newMode
                // 配置済みウィジェットも追従させる (角丸 0dp / 通常 を切替)
                WidgetUpdater.refreshAll(this)
                // 即座にテーマを反映するため SettingsActivity を再生成。
                // 他 Activity (Main 等) は次回起動時に新テーマを取得する。
                recreate()
            }
        }

        // 明るさ: ライト / ダーク / 端末に合わせる。切り替えると全画面が自動で再作成される。
        binding.themeRadioGroup.check(
            when (settings.themeMode) {
                jp.simplist.memo.data.ThemeMode.LIGHT -> R.id.themeRadioLight
                jp.simplist.memo.data.ThemeMode.DARK -> R.id.themeRadioDark
                jp.simplist.memo.data.ThemeMode.SYSTEM -> R.id.themeRadioSystem
            },
        )
        binding.themeRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            val newMode = when (checkedId) {
                R.id.themeRadioDark -> jp.simplist.memo.data.ThemeMode.DARK
                R.id.themeRadioSystem -> jp.simplist.memo.data.ThemeMode.SYSTEM
                else -> jp.simplist.memo.data.ThemeMode.LIGHT
            }
            if (newMode != settings.themeMode) {
                settings.themeMode = newMode
                androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(newMode.toNightMode())
            }
        }

        // ★順スイッチは廃止 (メイン画面の ⇅ 並び替え機能に統合)

        // タグマーク表示
        binding.switchTagInitial.isChecked = settings.showTagInitialOnCard
        binding.switchTagInitial.setOnCheckedChangeListener { _, c -> settings.showTagInitialOnCard = c }

        // よく使う項目を表示 (Switch + 表示数 Radio)
        binding.switchSuggestion.isChecked = settings.suggestionEnabled
        binding.suggestionCountBlock.visibility =
            if (settings.suggestionEnabled) View.VISIBLE else View.GONE
        binding.switchSuggestion.setOnCheckedChangeListener { _, c ->
            settings.suggestionEnabled = c
            binding.suggestionCountBlock.visibility = if (c) View.VISIBLE else View.GONE
        }
        // ラジオの初期選択
        binding.suggestionCountRadioGroup.check(
            when (settings.suggestionMaxCount) {
                5 -> R.id.suggestionCountRadio5
                10 -> R.id.suggestionCountRadio10
                12 -> R.id.suggestionCountRadio12
                else -> R.id.suggestionCountRadio8
            },
        )
        binding.suggestionCountRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            settings.suggestionMaxCount = when (checkedId) {
                R.id.suggestionCountRadio5 -> 5
                R.id.suggestionCountRadio10 -> 10
                R.id.suggestionCountRadio12 -> 12
                else -> 8
            }
        }

        // ウィジェット通知 (チェックリスト): ロック画面 / 通知シェードに常駐
        binding.switchWidgetNotif.isChecked = settings.widgetNotificationEnabled
        binding.switchWidgetNotif.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                // Android 13+ は POST_NOTIFICATIONS 権限が必要
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    // 権限要求。結果は notifPermLauncher で受け取り、許可なら post / 拒否なら revert。
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    settings.widgetNotificationEnabled = true
                    ChecklistNotificationsManager.postAll(this)
                }
            } else {
                settings.widgetNotificationEnabled = false
                ChecklistNotificationsManager.cancelAll(this)
            }
        }

        binding.rowTemplateManager.setOnClickListener { startActivity(Intent(this, TemplateManagerActivity::class.java)) }
        binding.rowTagManager.setOnClickListener { startActivity(Intent(this, TagManagerActivity::class.java)) }

        // プライバシーロック
        binding.switchPrivacyLock.isChecked = settings.privacyLockEnabled
        binding.switchPrivacyLock.setOnCheckedChangeListener { _, c ->
            if (c && !BiometricHelper.canAuthenticate(this)) {
                AlertDialog.Builder(this)
                    .setMessage(R.string.privacy_lock_unavailable)
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
                binding.switchPrivacyLock.isChecked = false
                return@setOnCheckedChangeListener
            }
            settings.privacyLockEnabled = c
        }

        binding.rowBackup.setOnClickListener { startActivity(Intent(this, BackupActivity::class.java)) }
        binding.rowTrash.setOnClickListener { startActivity(Intent(this, TrashActivity::class.java)) }

        binding.rowContact.setOnClickListener {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + getString(R.string.contact_email)))
            startActivity(Intent.createChooser(intent, getString(R.string.settings_contact)))
        }
        // 不具合を報告: 報告文をクリップボードへ入れて投稿フォームを開く (アプリ自身は送らない)。
        binding.rowReportIssue.setOnClickListener {
            lifecycleScope.launch { ReportSender.share(this@SettingsActivity) }
        }
        binding.rowRate.setOnClickListener {
            val pkg = packageName
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")))
            } catch (_: android.content.ActivityNotFoundException) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
            }
        }
        binding.rowShare.setOnClickListener {
            val pkg = packageName
            val text = "${getString(R.string.app_name)} https://play.google.com/store/apps/details?id=$pkg"
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.settings_share)))
        }

        binding.rowPrivacyPolicy.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.privacy_policy_url))))
        }
        binding.rowTokushoho.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.tokushoho_url))))
        }
        binding.rowRestorePurchase.setOnClickListener {
            billing?.queryPurchasesOnce()
            renderPurchaseCard()
        }

        binding.purchaseButton.setOnClickListener {
            billing?.launchPurchase(this)
        }

        binding.versionText.text = getString(R.string.settings_version, BuildConfig.VERSION_NAME)

        renderPurchaseCard()
    }

    override fun onDestroy() {
        super.onDestroy()
        billing?.release()
    }


    private fun renderPurchaseCard() {
        val tm = TrialManager.get()
        when {
            tm.isPurchased() -> {
                binding.purchaseTitle.setText(R.string.trial_purchased_title)
                binding.purchaseSummary.setText(R.string.trial_purchased_desc)
                binding.purchaseButton.visibility = View.GONE
            }
            tm.state() == TrialManager.State.EXPIRED -> {
                binding.purchaseTitle.setText(R.string.trial_expired_title)
                binding.purchaseSummary.setText(R.string.trial_expired_desc)
                binding.purchaseButton.text = billing?.formattedPrice()?.let { "買い切りで購入 $it" }
                    ?: getString(R.string.trial_purchase_button)
                binding.purchaseButton.visibility = View.VISIBLE
            }
            else -> {
                binding.purchaseTitle.setText(R.string.trial_title)
                // Round days up (as people say it): right after the first open this
                // used to read "13 days left" for a 14-day trial.
                val hours = tm.remainingHours()
                binding.purchaseSummary.text = if (hours > 24) {
                    getString(R.string.trial_remaining_days, (hours + 23) / 24)
                } else {
                    getString(R.string.trial_remaining_hours, hours)
                }
                binding.purchaseButton.text = billing?.formattedPrice()?.let { "買い切りで購入 $it" }
                    ?: getString(R.string.trial_purchase_button)
                binding.purchaseButton.visibility = View.VISIBLE
            }
        }
    }
}
