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
import jp.simplist.memo.diagnostic.DiagnosticLogger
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
    /**
     * 入力欄へ DB の文字を流し込み済みか。流し込むのは最初の 1 回だけ。
     * 保存のたびに Flow から戻ってくる内容で上書きすると、その瞬間に打った文字が消えて
     * カーソルが先頭へ飛ぶ (1.0.7 までの競合)。画面を開いている間に title / body を
     * 外から書き換える経路は無いので、2 回目以降は入力欄を触らない。
     */
    private var textLoaded: Boolean = false
    /** 削除ボタンで閉じる時は、onPause の保存を止める (保存前の新規メモが復活しないように)。 */
    private var deleted: Boolean = false
    /** Must be a field: it registers a permission launcher before the activity starts. */
    private val reminderPicker = jp.simplist.memo.reminder.ReminderPicker(this)
    private val diag by lazy { DiagnosticLogger.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditMemoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarsInsets()

        repo = MemoRepository.get(this)
        canEdit = TrialManager.get().canEditMemos()

        // 画面が作り直された時 (回転 / プロセス終了からの復帰 / スタイル切替) は、
        // 前の画面が作ったメモの ID を引き継ぐ。1.0.7 までは引き継がず、同じ内容のメモが
        // もう 1 件できていた。
        val intentMemoId = intent.getLongExtra(EXTRA_MEMO_ID, 0L)
        val restoring = savedInstanceState != null
        memoId = savedInstanceState?.getLong(STATE_MEMO_ID, 0L)?.takeIf { it > 0L } ?: intentMemoId
        isNewMemo = savedInstanceState?.getBoolean(STATE_IS_NEW) ?: (intentMemoId == 0L)
        // 復帰時は入力欄の文字を OS が戻すので、DB の内容で上書きしない (入力欄の方が新しい)。
        textLoaded = restoring
        val templateId = intent.getLongExtra(EXTRA_TEMPLATE_ID, 0L)
        val initialTagId = if (intent.hasExtra(EXTRA_INITIAL_TAG_ID))
            intent.getLongExtra(EXTRA_INITIAL_TAG_ID, -1L) else null

        diag.log("edit_open", "type" to "text", "id" to memoId, "new" to isNewMemo, "restoring" to restoring,
            "tpl" to (templateId > 0L), "canEdit" to canEdit)

        wireToolbar()
        wireBottomBar()
        wireWatchers()

        // システムの戻る: ← ボタンと同じく、タスク先頭ならホームへ寄ってから閉じる。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { leaveScreen() }
        })

        lifecycleScope.launch {
            if (memoId == 0L) {
                // 新規メモは内容 (title / body) が入るまで DB に書かない。
                // → 「FAB タップ → すぐ戻る」で一覧に「無題のメモ」が一瞬映る問題を回避。
                // テンプレートの流し込みは最初の 1 回だけ (復帰時にやると入力済みの文字を潰す)。
                val (initTitle, initBody) = if (templateId > 0L && !restoring) {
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
                // テンプレからの初期内容ありなら即 insert (= ここで実 DB に書く)。
                // 無料期間が切れている時は書かない (saveImmediate 側でも止めている)。
                if (canEdit && (!initTitle.isNullOrBlank() || !initBody.isNullOrBlank())) {
                    saveImmediate(memo!!, "template")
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
        // Undo / redo use the platform's own text history of the focused field.
        binding.undoButton.setOnClickListener { activeEdit().onTextContextMenuItem(android.R.id.undo) }
        binding.redoButton.setOnClickListener { activeEdit().onTextContextMenuItem(android.R.id.redo) }
        binding.pinButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            memo?.let { saveImmediate(it.copy(pinned = !it.pinned), "pin") }
        }
        binding.reminderButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            commitNow("reminder")
            val current = memo ?: return@setOnClickListener
            if (current.title.isNullOrBlank() && current.body.isNullOrBlank()) {
                android.widget.Toast.makeText(this, R.string.reminder_needs_content, android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            reminderPicker.show(current.remindAt) { at ->
                memo?.let { saveImmediate(it.copy(remindAt = at), "reminder") }
            }
        }
        binding.colorButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            val current = memo?.color ?: 0
            ColorPickerBottomSheet.show(supportFragmentManager, current) { picked ->
                memo?.let { saveImmediate(it.copy(color = picked), "color") }
            }
        }
        binding.priorityButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            val current = memo?.priority ?: 0
            PriorityPickerBottomSheet.show(supportFragmentManager, current) { picked ->
                memo?.let { saveImmediate(it.copy(priority = picked), "priority") }
            }
        }
        binding.tagButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            val current = memo?.tagId
            TagPickerBottomSheet.show(supportFragmentManager, current) { picked ->
                memo?.let { saveImmediate(it.copy(tagId = picked), "tag") }
            }
        }
        binding.deleteButton.setOnClickListener {
            val current = memo ?: return@setOnClickListener
            if (current.isProtected) {
                diag.log("delete_blocked", "id" to memoId, "reason" to "protected")
                AlertDialog.Builder(this)
                    .setMessage(R.string.delete_memo_protected_blocked)
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setMessage(R.string.delete_memo_confirm)
                .setPositiveButton(R.string.action_delete) { _, _ ->
                    deleted = true
                    saveJob?.cancel()
                    val id = memoId
                    // id=0: まだ DB に入っていない新規メモ。消す行は無い。
                    diag.log("delete_tap", "id" to id, "type" to "text", "unsaved" to (id == 0L))
                    lifecycleScope.launch {
                        if (id != 0L) repo.moveToTrash(id, src = "edit_text_delete")
                        finish()
                    }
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
            memo?.let { saveImmediate(it.copy(isProtected = !it.isProtected), "protect") }
        }
    }

    private fun wireWatchers() {
        binding.titleEdit.addTextChangedListener(simpleWatcher { scheduleSave() })
        binding.bodyEdit.addTextChangedListener(simpleWatcher { scheduleSave() })
    }

    private fun renderMemo(m: Memo) {
        if (!textLoaded) {
            textLoaded = true
            if (binding.titleEdit.text.toString() != (m.title ?: "")) {
                binding.titleEdit.setText(m.title ?: "")
            }
            if (binding.bodyEdit.text.toString() != (m.body ?: "")) {
                binding.bodyEdit.setText(m.body ?: "")
            }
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
        binding.pinButton.setImageResource(if (m.pinned) R.drawable.ic_pin_filled else R.drawable.ic_pin)
        binding.pinButton.contentDescription =
            getString(if (m.pinned) R.string.action_unpin else R.string.action_pin)
        binding.reminderButton.setImageResource(
            if (m.remindAt != null) R.drawable.ic_bell_filled else R.drawable.ic_bell,
        )
        // 優先度アイコンは設定有無で切替
        binding.priorityButton.setImageResource(
            if (m.priority > 0) R.drawable.ic_star_filled else R.drawable.ic_star_outline,
        )
    }

    private fun activeEdit(): android.widget.EditText =
        (currentFocus as? android.widget.EditText) ?: binding.bodyEdit

    /**
     * 前回の保存要求の後に入力があったか。保存までの 500ms の間に強制停止・kill されると
     * その入力は失われるが、それまでは `save_done` の後に何も残らず「失った入力があったか」が
     * 報告から読めなかった。保存要求ごとに 1 回だけ `edit_dirty` を残す。
     */
    private var dirtyLogged = false

    private fun scheduleSave() {
        if (!canEdit) return
        if (!dirtyLogged) {
            dirtyLogged = true
            diag.log("edit_dirty", "id" to memoId)
        }
        saveJob?.cancel()
        saveJob = lifecycleScope.launch {
            delay(500)
            commitNow("debounce")
        }
    }

    /**
     * ← / 戻る共通の離脱処理。ウィジェットから直接開いた場合この画面がタスク先頭になり、
     * そのまま finish するとアプリごと閉じてしまう。タスク先頭なら MainActivity へ寄せてから閉じる。
     */
    private fun leaveScreen() {
        commitNow("back")
        if (isTaskRoot) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    /**
     * 入力欄の内容を保存へ回す。保存しなかった時は必ず理由を `save_skip` に残す
     * (「書いたのに消えた」報告で、どの早期 return に入ったかを切り分けるため)。
     * 文字そのものは書かない。長さだけ。
     */
    private fun commitNow(src: String) {
        if (deleted) { diag.log("save_skip", "reason" to "deleted", "id" to memoId, "src" to src); return }
        if (!canEdit) { diag.log("save_skip", "reason" to "!canEdit", "id" to memoId, "src" to src); return }
        val current = memo
        if (current == null) {
            // DB からの読み込み前。入力欄に文字があればそれが失われ得る。
            diag.log("save_skip", "reason" to "no_memo", "id" to memoId, "src" to src,
                "tlen" to binding.titleEdit.text?.length, "blen" to binding.bodyEdit.text?.length)
            return
        }
        val title = binding.titleEdit.text?.toString()?.takeIf { it.isNotEmpty() }
        val body = binding.bodyEdit.text?.toString()?.takeIf { it.isNotEmpty() }
        // 直前の保存が失敗していたら、memo は先に新しい内容へ変わっているので比べずに書き直す。
        if (!saveFailed && current.title == title && current.body == body) {
            dirtyLogged = false
            // debounce は文字が変わった後にしか来ないので、ここに来るのは戻した時だけ。
            // pause / back では毎回来るが、離脱の時点で保存済みだった証拠になる。
            diag.log("save_skip", "reason" to "unchanged", "id" to memoId, "src" to src,
                "len" to (title?.length ?: 0) + (body?.length ?: 0))
            return
        }
        saveImmediate(current.copy(title = title, body = body), src)
    }

    private fun startObserving() {
        if (observeJob?.isActive == true) return
        observeJob = lifecycleScope.launch {
            repo.observeMemo(memoId).collect { current ->
                if (current == null) {
                    // 開いている間に行が消えた (別画面で削除 / 復元の上書き / 自動削除)。
                    diag.log("edit_memo_missing", "id" to memoId, "type" to "text")
                    finish(); return@collect
                }
                memo = current
                renderMemo(current)
            }
        }
    }

    /**
     * 直前の保存が失敗した印。saveImmediate は書く前に memo を新しい内容にするので、
     * 失敗した後は「memo と入力欄が同じ」になり、印が無いと二度と保存し直さない。
     */
    @Volatile private var saveFailed: Boolean = false

    private fun saveImmediate(updated: Memo, src: String) {
        // 無料期間が切れた後は、どの経路から来ても DB に書かない。
        if (!canEdit) { diag.log("save_skip", "reason" to "!canEdit", "id" to memoId, "src" to src); return }
        memo = updated
        // まだ insert されていない時点では Flow からの再描画が来ないので手動で render。
        if (memoId == 0L) renderMemo(updated)
        val reqId = memoId
        dirtyLogged = false
        val len = (updated.title?.length ?: 0) + (updated.body?.length ?: 0)
        diag.log("save_req", "id" to reqId, "len" to len, "src" to src)
        // どこまで進んだか。キャンセルされた時に「書く前」か「書いた後」かを分ける。
        // repo の書き込みは NonCancellable なので、"write" に入れば完走する。
        var stage = "queued"
        val job = lifecycleScope.launch {
            try {
                saveMutex.withLock {
                    stage = "locked"
                    val state = memo ?: run { stage = "skip"; diag.log("save_skip", "reason" to "no_memo", "id" to memoId, "src" to src); return@withLock }
                    if (memoId == 0L) {
                        // 内容 (title / body) が空のままなら DB に書かない。
                        val titleBlank = state.title.isNullOrBlank()
                        val bodyBlank = state.body.isNullOrBlank()
                        if (titleBlank && bodyBlank) {
                            stage = "skip"
                            diag.log("save_skip", "reason" to "blank_new", "id" to 0, "src" to src)
                            return@withLock
                        }
                        stage = "write"
                        memoId = repo.insertMemo(state)
                        stage = "done"
                        saveFailed = false
                        diag.log("save_done", "id" to memoId, "op" to "insert", "src" to src,
                            "len" to (state.title?.length ?: 0) + (state.body?.length ?: 0))
                        startObserving()
                    } else {
                        stage = "write"
                        repo.updateMemo(state)
                        stage = "done"
                        saveFailed = false
                        diag.log("save_done", "id" to state.id, "op" to "update", "src" to src,
                            "len" to (state.title?.length ?: 0) + (state.body?.length ?: 0))
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                stage = "error"
                diag.logError("save_err", e, "id" to memoId, "src" to src)
                saveFailed = true
                // 投げ直すと強制終了して、打っていた文字ごと画面が消える。画面は残して知らせる。
                android.widget.Toast.makeText(applicationContext, R.string.memo_save_failed,
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
        // 画面が閉じて lifecycleScope が止まると、本体が一度も走らずに終わることがある。
        // その時は try の中に入らないので、ここで拾う。
        job.invokeOnCompletion { cause ->
            if (cause is kotlinx.coroutines.CancellationException && stage != "done" && stage != "skip") {
                diag.log("save_cancel", "id" to reqId, "stage" to stage, "src" to src, "len" to len)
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_MEMO_ID, memoId)
        outState.putBoolean(STATE_IS_NEW, isNewMemo)
    }

    override fun onPause() {
        super.onPause()
        if (deleted) return
        // 終了 (back / finish) かつ新規メモが空 → DB から消す。それ以外は通常の autosave。
        if (isFinishing && discardIfEmpty()) return
        commitNow(if (isFinishing) "pause_finish" else "pause")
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
        diag.log("blank_new_discard", "id" to id, "type" to "text", "in_db" to (id != 0L))
        if (id != 0L) {
            // lifecycleScope は ON_DESTROY で cancel されるが、Room の delete は数 ms で完了するため
            // onPause → onStop → onDestroy 間に余裕がある。
            lifecycleScope.launch { repo.deletePermanently(id, src = "edit_text_blank") }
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
        const val STATE_MEMO_ID = "state_memo_id"
        const val STATE_IS_NEW = "state_is_new"
    }
}
