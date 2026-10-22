package jp.simplist.memo.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import jp.simplist.memo.R
import jp.simplist.memo.data.AppSettings
import jp.simplist.memo.data.Memo
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.data.MemoType
import jp.simplist.memo.data.TemplateRepository
import jp.simplist.memo.databinding.ActivityEditMemoBinding
import jp.simplist.memo.trial.TrialManager
import jp.simplist.memo.ui.dialogs.ColorPickerBottomSheet
import jp.simplist.memo.ui.dialogs.PriorityPickerBottomSheet
import jp.simplist.memo.ui.dialogs.TagPickerBottomSheet
import jp.simplist.memo.util.MemoColorUtils
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * テキストメモの編集画面 (DESIGN_SPEC §7-B)。
 *
 * - extras EXTRA_MEMO_ID で既存編集、未指定なら新規作成。
 * - extras EXTRA_TEMPLATE_ID でテンプレートからの新規作成。
 * - extras EXTRA_INITIAL_TAG_ID でタグフィルタからの新規作成 (初期タグ設定)。
 * - 入力は debounce 500ms で自動保存。戻る前にも明示保存。
 * - トライアル切れ後は編集を弾く (Toast → finish)。閲覧は許可だが入力欄を無効化。
 */
class EditMemoActivity : ThemedActivity() {

    private lateinit var binding: ActivityEditMemoBinding
    private lateinit var repo: MemoRepository
    private var memoId: Long = 0L
    private var memo: Memo? = null
    private var saveJob: Job? = null
    private var canEdit: Boolean = true
    /** 当 Activity セッションで新規作成された場合 true。空のまま戻ったら DB から消す判定に使う。 */
    private var isNewMemo: Boolean = false
    /** 保存処理 (insert / update) を直列化して二重 insert を防ぐ。 */
    private val saveMutex = Mutex()
    /** observeMemo を多重起動させないためのジョブ参照。 */
    private var observeJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditMemoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarsInsets()

        repo = MemoRepository.get(this)
        canEdit = TrialManager.get().canEditMemos()

        memoId = intent.getLongExtra(EXTRA_MEMO_ID, 0L)
        isNewMemo = memoId == 0L
        val templateId = intent.getLongExtra(EXTRA_TEMPLATE_ID, 0L)
        val initialTagId = if (intent.hasExtra(EXTRA_INITIAL_TAG_ID))
            intent.getLongExtra(EXTRA_INITIAL_TAG_ID, -1L) else null

        wireToolbar()
        wireBottomBar()
        wireWatchers()

        // システムの戻る: ← ボタンと同じく、タスク先頭ならホームへ寄ってから閉じる。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { leaveScreen() }
        })

        lifecycleScope.launch {
            if (isNewMemo) {
                // 新規メモは内容 (title / body) が入るまで DB に書かない。
                // → 「FAB タップ → すぐ戻る」で一覧に「無題のメモ」が一瞬映る問題を回避。
                val (initTitle, initBody) = if (templateId > 0L) {
                    val tpl = TemplateRepository.get(this@EditMemoActivity).getById(templateId)
                    val title = tpl?.title?.takeIf { it.isNotBlank() } ?: tpl?.name
                    (title to tpl?.body)
                } else (null to null)
                memo = Memo(
                    type = MemoType.TEXT,
                    title = initTitle,
                    body = initBody,
                    tagId = initialTagId?.takeIf { it > 0L },
                    color = 0,
                    priority = 0,
                    isProtected = false,
                )
                renderMemo(memo!!)
                // テンプレからの初期内容ありなら即 insert (= ここで実 DB に書く)
                if (!initTitle.isNullOrBlank() || !initBody.isNullOrBlank()) {
                    saveImmediate(memo!!)
                }
            } else {
                startObserving()
            }
        }

        if (!canEdit) {
            binding.titleEdit.isEnabled = false
            binding.bodyEdit.isEnabled = false
        } else if (isNewMemo) {
            // 新規メモはタイトルにフォーカス + IME 自動表示
            binding.titleEdit.requestFocus()
            binding.titleEdit.post {
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(binding.titleEdit, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun wireToolbar() {
        binding.backButton.setOnClickListener { leaveScreen() }
        binding.colorButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            val current = memo?.color ?: 0
            ColorPickerBottomSheet.show(supportFragmentManager, current) { picked ->
                memo?.let { saveImmediate(it.copy(color = picked)) }
            }
        }
        binding.priorityButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            val current = memo?.priority ?: 0
            PriorityPickerBottomSheet.show(supportFragmentManager, current) { picked ->
                memo?.let { saveImmediate(it.copy(priority = picked)) }
            }
        }
        binding.tagButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            val current = memo?.tagId
            TagPickerBottomSheet.show(supportFragmentManager, current) { picked ->
                memo?.let { saveImmediate(it.copy(tagId = picked)) }
            }
        }
        binding.deleteButton.setOnClickListener {
            val current = memo ?: return@setOnClickListener
            if (current.isProtected) {
                AlertDialog.Builder(this)
                    .setMessage(R.string.delete_memo_protected_blocked)
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setMessage(R.string.delete_memo_confirm)
                .setPositiveButton(R.string.action_delete) { _, _ ->
                    lifecycleScope.launch { repo.moveToTrash(memoId); finish() }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun wireBottomBar() {
        binding.shareButton.setOnClickListener {
            val m = memo ?: return@setOnClickListener
            val text = buildString {
                m.title?.takeIf { it.isNotBlank() }?.let { append(it).append("\n\n") }
                m.body?.let { append(it) }
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, m.title ?: "")
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
        }
        binding.protectButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            memo?.let { saveImmediate(it.copy(isProtected = !it.isProtected)) }
        }
    }

    private fun wireWatchers() {
        binding.titleEdit.addTextChangedListener(simpleWatcher { scheduleSave() })
        binding.bodyEdit.addTextChangedListener(simpleWatcher { scheduleSave() })
    }

    private fun renderMemo(m: Memo) {
        if (binding.titleEdit.text.toString() != (m.title ?: "")) {
            binding.titleEdit.setText(m.title ?: "")
        }
        if (binding.bodyEdit.text.toString() != (m.body ?: "")) {
            binding.bodyEdit.setText(m.body ?: "")
        }
        // ウィジェットと同じ 2 段構成: タイトル = フルカラー / 本文 = 同系の淡色。
        // 色なし (0) のときは本文も paper 同色のまま。
        // EditText 自身の背景は @null のまま (XML 定義どおり)。
        val cardColor = MemoColorUtils.resolve(this, m.color)
        binding.titleBlock.setBackgroundColor(cardColor)
        binding.editScroll.setBackgroundColor(
            if (m.color == 0) cardColor else MemoColorUtils.lightenForBody(cardColor),
        )
        // 保護ボタン: ロック開閉アイコンで状態表示。
        binding.protectButton.setImageResource(
            if (m.isProtected) R.drawable.ic_lock else R.drawable.ic_lock_open,
        )
        binding.protectButton.imageTintList =
            ColorStateList.valueOf(getColor(R.color.icon_protect))
        binding.protectButton.contentDescription = getString(
            if (m.isProtected) R.string.action_unprotect else R.string.action_protect,
        )
        // 優先度アイコンは設定有無で切替
        binding.priorityButton.setImageResource(
            if (m.priority > 0) R.drawable.ic_star_filled else R.drawable.ic_star_outline,
        )
    }

    private fun scheduleSave() {
        if (!canEdit) return
        saveJob?.cancel()
        saveJob = lifecycleScope.launch {
            delay(500)
            commitNow()
        }
    }

    /**
     * ← / 戻る共通の離脱処理。ウィジェットから直接開いた場合この画面がタスク先頭になり、
     * そのまま finish するとアプリごと閉じてしまう。タスク先頭なら MainActivity へ寄せてから閉じる。
     */
    private fun leaveScreen() {
        commitNow()
        if (isTaskRoot) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    private fun commitNow() {
        if (!canEdit) return
        val current = memo ?: return
        val title = binding.titleEdit.text?.toString()?.takeIf { it.isNotEmpty() }
        val body = binding.bodyEdit.text?.toString()?.takeIf { it.isNotEmpty() }
        if (current.title == title && current.body == body) return
        saveImmediate(current.copy(title = title, body = body))
    }

    private fun startObserving() {
        if (observeJob?.isActive == true) return
        observeJob = lifecycleScope.launch {
            repo.observeMemo(memoId).collect { current ->
                if (current == null) {
                    finish(); return@collect
                }
                memo = current
                renderMemo(current)
            }
        }
    }

    private fun saveImmediate(updated: Memo) {
        memo = updated
        // まだ insert されていない時点では Flow からの再描画が来ないので手動で render。
        if (memoId == 0L) renderMemo(updated)
        lifecycleScope.launch {
            saveMutex.withLock {
                val state = memo ?: return@withLock
                if (memoId == 0L) {
                    // 内容 (title / body) が空のままなら DB に書かない。
                    val titleBlank = state.title.isNullOrBlank()
                    val bodyBlank = state.body.isNullOrBlank()
                    if (titleBlank && bodyBlank) return@withLock
                    memoId = repo.insertMemo(state)
                    startObserving()
                } else {
                    repo.updateMemo(state)
                }
            }
        }
    }

    private fun ensureCanEdit(): Boolean {
        if (canEdit) return true
        AlertDialog.Builder(this)
            .setMessage(R.string.trial_locked_message)
            .setPositiveButton(R.string.action_ok, null)
            .show()
        return false
    }

    override fun onPause() {
        super.onPause()
        // 終了 (back / finish) かつ新規メモが空 → DB から消す。それ以外は通常の autosave。
        if (isFinishing && discardIfEmpty()) return
        commitNow()
    }

    /**
     * 新規作成された空のメモを破棄する。
     * 戻り値: 破棄が走ったら true (commitNow をスキップしてよい)。
     */
    private fun discardIfEmpty(): Boolean {
        if (!isNewMemo) return false
        val titleBlank = binding.titleEdit.text?.toString()?.isBlank() ?: true
        val bodyBlank = binding.bodyEdit.text?.toString()?.isBlank() ?: true
        if (!(titleBlank && bodyBlank)) return false
        saveJob?.cancel()
        val id = memoId
        if (id != 0L) {
            // lifecycleScope は ON_DESTROY で cancel されるが、Room の delete は数 ms で完了するため
            // onPause → onStop → onDestroy 間に余裕がある。
            lifecycleScope.launch { repo.deletePermanently(id) }
        }
        return true
    }

    private fun simpleWatcher(action: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { action() }
    }

    companion object {
        const val EXTRA_MEMO_ID = "memoId"
        const val EXTRA_TEMPLATE_ID = "templateId"
        const val EXTRA_INITIAL_TAG_ID = "initialTagId"
    }
}
