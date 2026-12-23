package jp.simplist.memo.widget

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import jp.simplist.memo.R
import jp.simplist.memo.data.ChecklistItem
import jp.simplist.memo.data.MemoRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * チェックリストウィジェットの「項目を追加」行から呼ばれる軽量 Activity。
 *
 * 起動経路: ChecklistWidgetProvider が `quickAddRow` の OnClick に紐付ける PendingIntent。
 * フロー:
 *   1. 渡された memoId から既存項目を取得 (タイトル表示 + sortOrder 算出のみに使用)
 *   2. 入力欄に文字を入れて「追加」or IME Done で保存
 *   3. ChecklistItem を insert → WidgetUpdater 経由でウィジェット再描画 → finish
 *
 * Theme.SimpleMemo.QuickAdd (windowIsFloating=true) で開くため、外側タップで finish。
 */
class QuickAddItemActivity : AppCompatActivity() {

    private var memoId: Long = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(Activity.RESULT_CANCELED)

        memoId = intent?.getLongExtra(EXTRA_MEMO_ID, -1L) ?: -1L
        if (memoId <= 0L) {
            finish(); return
        }

        // ウィジェットから初めて使う人もいるので、ここでも無料期間の時計を始める。
        val trial = jp.simplist.memo.trial.TrialManager.get()
        trial.startIfNeeded()
        // 項目の追加は「編集」。無料期間が切れた後はここからも足せない (1.0.7 までは足せた)。
        // チェックの ON/OFF だけは ChecklistToggleReceiver で引き続き無料。
        if (!trial.canEditMemos()) {
            android.widget.Toast.makeText(this, R.string.trial_locked_message, android.widget.Toast.LENGTH_LONG).show()
            finish(); return
        }

        setContentView(R.layout.activity_quick_add_item)

        val titleView = findViewById<TextView>(R.id.quickAddTitle)
        val input = findViewById<EditText>(R.id.quickAddInput)
        val cancelBtn = findViewById<Button>(R.id.quickAddCancel)
        val submitBtn = findViewById<Button>(R.id.quickAddSubmit)

        loadTitle(titleView)

        cancelBtn.setOnClickListener { finish() }
        submitBtn.setOnClickListener { commitAndClose(input.text.toString()) }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitAndClose(input.text.toString()); true
            } else false
        }

        // フォーカス + キーボード自動表示
        input.requestFocus()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        input.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** タイトル表示 (メモ名がなければ「リスト」フォールバック) */
    private fun loadTitle(titleView: TextView) {
        val id = memoId
        lifecycleScope.launch {
            val memo = withContext(Dispatchers.IO) {
                MemoRepository.get(this@QuickAddItemActivity).getMemo(id)
            }
            if (id != memoId) return@launch
            val displayTitle = memo?.title?.takeIf { it.isNotBlank() } ?: "リスト"
            titleView.text = "${displayTitle}に追加"
        }
    }

    /**
     * singleInstance なので、ホームで離れた後に別のウィジェットから押されると、残っていた
     * この画面に届く。memoId を読み直さないと、前に押したリストに項目が入る。
     */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newId = intent.getLongExtra(EXTRA_MEMO_ID, -1L)
        if (newId <= 0L) { finish(); return }
        if (!jp.simplist.memo.trial.TrialManager.get().canEditMemos()) {
            android.widget.Toast.makeText(this, R.string.trial_locked_message, android.widget.Toast.LENGTH_LONG).show()
            finish(); return
        }
        if (newId == memoId) return
        memoId = newId
        val titleView = findViewById<TextView>(R.id.quickAddTitle) ?: return
        titleView.text = ""
        findViewById<EditText>(R.id.quickAddInput)?.setText("")
        loadTitle(titleView)
    }

    override fun onResume() {
        super.onResume()
        // プライバシーロック: この画面は ThemedActivity を継承していないので自前で呼ぶ。
        // 失敗・キャンセル時は guard が finishAffinity する。
        jp.simplist.memo.privacy.PrivacyLockController.guard(this) {}
    }

    private fun commitAndClose(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) { finish(); return }
        val memoId = memoId
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val repo = MemoRepository.get(this@QuickAddItemActivity)
                // 復元の上書きなどでメモが無くなっていると、外部キー違反で強制終了する。
                // ウィジェットの表示が古いだけなので、何もせず閉じる。
                val memo = repo.getMemo(memoId)
                if (memo == null || memo.deletedAt != null) return@withContext
                val existing = repo.getChecklistItems(memoId)
                val nextOrder = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
                repo.insertChecklistItem(
                    ChecklistItem(
                        memoId = memoId,
                        text = text,
                        checked = false,
                        sortOrder = nextOrder,
                    ),
                )
            }
            finish()
        }
    }

    companion object {
        const val EXTRA_MEMO_ID = "extra_memo_id"
    }
}
