package jp.simplist.memo.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import jp.simplist.memo.R
import jp.simplist.memo.data.ChecklistItem
import jp.simplist.memo.data.Memo
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.data.MemoType
import jp.simplist.memo.data.TemplateRepository
import jp.simplist.memo.databinding.ActivityEditChecklistBinding
import jp.simplist.memo.share.SharedTextParser
import jp.simplist.memo.trial.TrialManager
import jp.simplist.memo.ui.adapters.ChecklistItemAdapter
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
 * チェックリスト編集画面 (DESIGN_SPEC §7-C)。
 *
 * Enter / Backspace 仕様:
 *   - タイトルで Enter:
 *       - 項目が 0 件 → 新規項目を作成して focus
 *       - 項目が 1 件以上 → 先頭項目に focus 移動
 *   - 項目で Enter → 直下に新規項目を挿入して focus
 *   - 項目が空のまま Backspace → その項目を削除して 1 つ前 (なければ title) に focus
 *   - 「+ 項目を追加」ボタンは廃止 (Enter で十分なため)
 */
class EditChecklistActivity : ThemedActivity() {

    private lateinit var binding: ActivityEditChecklistBinding
    private lateinit var repo: MemoRepository
    private lateinit var adapter: ChecklistItemAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    private var memoId: Long = 0L
    private var memo: Memo? = null
    private var saveJob: Job? = null
    private var canEdit: Boolean = true
    /** 当 Activity セッションで新規作成された場合 true。空のまま戻ったら DB から消す判定に使う。 */
    private var isNewMemo: Boolean = false
    /** 最新の checklist items キャッシュ (Flow から更新)。discardIfEmpty で参照。 */
    private var currentItems: List<ChecklistItem> = emptyList()
    /** 入力候補テキスト (頻度順)。Activity 起動時に 1 回ロード、以降キャッシュ。 */
    private var allSuggestions: List<String> = emptyList()
    private var suggestionsLoaded: Boolean = false
    /** 保存処理 (insert / update) を直列化して二重 insert を防ぐ。 */
    private val saveMutex = Mutex()
    /** observe を多重起動させないためのジョブ参照。 */
    private var memoObserveJob: Job? = null
    private var itemsObserveJob: Job? = null
    /** タイトル欄へ DB の文字を流し込み済みか (最初の 1 回だけ流す。EditMemoActivity と同じ理由)。 */
    private var titleLoaded: Boolean = false
    /** 削除ボタンで閉じる時は、onPause の保存を止める。 */
    private var deleted: Boolean = false
    /** Must be a field: it registers a permission launcher before the activity starts. */
    private val reminderPicker = jp.simplist.memo.reminder.ReminderPicker(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditChecklistBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarsInsets()

        repo = MemoRepository.get(this)
        canEdit = TrialManager.get().canEditMemos()

        // 画面が作り直された時は、前の画面が作ったリストの ID を引き継ぐ。1.0.7 までは引き継がず、
        // 項目の無い画面に変わってタイトルだけの別のリストができていた (EditMemoActivity と同じ)。
        val intentMemoId = intent.getLongExtra(EditMemoActivity.EXTRA_MEMO_ID, 0L)
        val restoring = savedInstanceState != null
        memoId = savedInstanceState?.getLong(EditMemoActivity.STATE_MEMO_ID, 0L)?.takeIf { it > 0L }
            ?: intentMemoId
        isNewMemo = savedInstanceState?.getBoolean(EditMemoActivity.STATE_IS_NEW) ?: (intentMemoId == 0L)
        titleLoaded = restoring
        val templateId = intent.getLongExtra(EditMemoActivity.EXTRA_TEMPLATE_ID, 0L)
        val initialTagId = if (intent.hasExtra(EditMemoActivity.EXTRA_INITIAL_TAG_ID))
            intent.getLongExtra(EditMemoActivity.EXTRA_INITIAL_TAG_ID, -1L) else null
        // 外部アプリ (Gemini 等) からの共有取り込み内容 (ShareReceiverActivity 経由)。
        val sharedTitle = intent.getStringExtra(EXTRA_SHARED_TITLE)
        val sharedItems = intent.getStringArrayListExtra(EXTRA_SHARED_ITEMS)

        wireToolbar()
        wireBottom()
        wireWatchers()
        setupRecycler()

        // システムの戻る: ← ボタンと同じく、タスク先頭ならホームへ寄ってから閉じる。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { leaveScreen() }
        })

        lifecycleScope.launch(writeErrors) {
            if (memoId == 0L) {
                // 新規リストはタイトル / 項目が入るまで DB に書かない。
                // 共有・テンプレートの流し込みは最初の 1 回だけ (復帰時にやると二重に入る)。
                val (initTitle, items) = when {
                    restoring -> null to emptyList<String>()
                    // 共有取り込み: パース済みの title + 項目をそのまま seed。
                    // Shared text is not seeded here any more: the user picks the lines first (below).
                    !sharedItems.isNullOrEmpty() -> null to emptyList<String>()
                    templateId > 0L -> {
                        val tpl = TemplateRepository.get(this@EditChecklistActivity).getById(templateId)
                        val title = tpl?.title?.takeIf { it.isNotBlank() } ?: tpl?.name
                        title to (tpl?.items() ?: emptyList())
                    }
                    else -> null to emptyList<String>()
                }
                memo = Memo(
                    type = MemoType.CHECKLIST,
                    title = initTitle,
                    color = 0,
                    priority = 0,
                    tagId = initialTagId?.takeIf { it > 0L },
                    isProtected = false,
                )
                renderMemo(memo!!)
                // 項目0件なのでタップ要素を見せる (まだ observe を始めていないので手動で)
                binding.emptyTapZone.visibility = android.view.View.VISIBLE
                if (!restoring && !sharedItems.isNullOrEmpty()) {
                    offerImport(sharedTitle, sharedItems.toList())
                }
                // テンプレからの初期内容ありなら即 insert + 項目投入
                // 無料期間が切れている時は書かない (ensureMemoInserted 側でも止めている)。
                if (canEdit && (!initTitle.isNullOrBlank() || items.isNotEmpty())) {
                    ensureMemoInserted()
                    if (memoId != 0L && items.isNotEmpty()) {
                        val seeded = items.mapIndexed { i, t ->
                            ChecklistItem(memoId = memoId, text = t, sortOrder = i)
                        }
                        repo.insertChecklistItems(seeded)
                    }
                }
            } else {
                startObservingMemo()
                startObservingItems()
            }
        }

        binding.pasteListButton.setOnClickListener { importFromClipboard() }

        binding.emptyFirstRow.setOnClickListener {
            if (!canEdit) return@setOnClickListener
            lifecycleScope.launch(writeErrors) {
                ensureMemoInserted()
                if (memoId == 0L) return@launch
                val newId = repo.insertChecklistItem(
                    ChecklistItem(memoId = memoId, text = "", checked = false, sortOrder = 0),
                )
                adapter.requestFocusForItem(newId)
            }
        }

        if (!canEdit) {
            binding.titleEdit.isEnabled = false
        } else if (isNewMemo && sharedItems.isNullOrEmpty()) {
            // 通常の新規のみタイトルにフォーカス + IME 自動表示。
            // 共有取り込み時は内容確認が主目的なので IME は出さない。
            binding.titleEdit.requestFocus()
            binding.titleEdit.post {
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(binding.titleEdit, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        // 入力候補をロード (memoId の有無に関わらず横断履歴から取得)。
        // 多めにキャッシュしておくのは、blacklist や current items で除外しても
        // 上位 10 件を確保するための headroom。
        lifecycleScope.launch {
            allSuggestions = repo.getFrequentChecklistTexts(50)
            suggestionsLoaded = true
            bindSuggestions()
        }
    }

    private fun setupRecycler() {
        adapter = ChecklistItemAdapter(
            onChecked = { item, checked ->
                // チェックの ON/OFF は無料期間が切れた後も使える (ウィジェットと同じ扱い)。
                lifecycleScope.launch(writeErrors) { repo.setItemChecked(item.id, checked) }
            },
            onTextChanged = { item, text ->
                if (!canEdit) return@ChecklistItemAdapter
                // 文字だけを書く。行ごと書くと、画面が持っている古い並び順やチェック状態で
                // DB を上書きしてしまう (ドラッグ後に文字を直すと元の位置へ戻る不具合の原因)。
                lifecycleScope.launch(writeErrors) { repo.setChecklistItemText(item.id, text) }
            },
            onEnterPressed = { item -> handleItemEnter(item) },
            onBackspaceOnEmpty = { item -> handleItemBackspaceEmpty(item) },
            onDragStart = { vh -> itemTouchHelper.startDrag(vh) },
            onMultilinePaste = { item, raw -> handleItemMultilinePaste(item, raw) },
            canEdit = canEdit,
        )
        binding.itemList.layoutManager = LinearLayoutManager(this)
        binding.itemList.adapter = adapter

        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            /** 無料期間が切れた後はスワイプ削除もドラッグも止める (項目の編集に当たる)。 */
            override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int =
                if (canEdit) super.getMovementFlags(rv, vh) else makeMovementFlags(0, 0)

            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = vh.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                adapter.move(from, to)
                return true
            }

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return
                val item = adapter.itemAt(pos) ?: return
                lifecycleScope.launch(writeErrors) { repo.deleteChecklistItem(item.id) }
                // 誤スワイプ救済: 5 秒間「元に戻す」で復元可能
                Snackbar.make(binding.root, "項目を削除しました", Snackbar.LENGTH_LONG)
                    .setAction("元に戻す") {
                        lifecycleScope.launch(writeErrors) {
                            // 同一 sortOrder で再 insert (id は新規採番)
                            repo.insertChecklistItem(item.copy(id = 0L))
                        }
                    }
                    .show()
            }

            override fun onSelectedChanged(
                vh: RecyclerView.ViewHolder?,
                actionState: Int,
            ) {
                super.onSelectedChanged(vh, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && vh != null) {
                    // 透明背景だと他項目の文字が透けて重なって見えるので、ドラッグ中だけ
                    // 不透明な surface 色を敷いて、elevation で「持ち上がっている」感を出す。
                    vh.itemView.setBackgroundColor(getColor(R.color.surface))
                    vh.itemView.elevation = 8f * resources.displayMetrics.density
                }
            }

            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                // ドラッグ終了で背景・影を元に戻す
                vh.itemView.background = null
                vh.itemView.elevation = 0f
                lifecycleScope.launch(writeErrors) { repo.applyChecklistOrder(adapter.currentIds()) }
            }
        }
        itemTouchHelper = ItemTouchHelper(callback)
        itemTouchHelper.attachToRecyclerView(binding.itemList)
    }

    private fun wireToolbar() {
        binding.backButton.setOnClickListener { leaveScreen() }
        binding.pinButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            memo?.let { saveImmediate(it.copy(pinned = !it.pinned)) }
        }
        binding.reminderButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            commitTitleNow()
            val current = memo ?: return@setOnClickListener
            if (current.title.isNullOrBlank() && currentItems.none { it.text.isNotBlank() }) {
                android.widget.Toast.makeText(this, R.string.reminder_needs_content, android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            reminderPicker.show(current.remindAt) { at ->
                memo?.let { saveImmediate(it.copy(remindAt = at)) }
            }
        }
        binding.colorButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            ColorPickerBottomSheet.show(supportFragmentManager, memo?.color ?: 0) { picked ->
                memo?.let { saveImmediate(it.copy(color = picked)) }
            }
        }
        binding.priorityButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            PriorityPickerBottomSheet.show(supportFragmentManager, memo?.priority ?: 0) { picked ->
                memo?.let { saveImmediate(it.copy(priority = picked)) }
            }
        }
        binding.tagButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            TagPickerBottomSheet.show(supportFragmentManager, memo?.tagId) { picked ->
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
                    deleted = true
                    saveJob?.cancel()
                    val id = memoId
                    lifecycleScope.launch(writeErrors) {
                        if (id != 0L) repo.moveToTrash(id, src = "edit_list_delete")
                        finish()
                    }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun wireBottom() {
        // Unchecking is a check operation, so it stays free after the trial (same as toggling one box).
        binding.uncheckAllButton.setOnClickListener {
            if (memoId == 0L || currentItems.none { it.checked }) return@setOnClickListener
            AlertDialog.Builder(this)
                .setMessage(R.string.uncheck_all_confirm)
                .setPositiveButton(R.string.action_uncheck) { _, _ ->
                    lifecycleScope.launch(writeErrors) { repo.uncheckAllItems(memoId) }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
        binding.deleteCheckedButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setMessage(R.string.delete_completed_confirm)
                .setPositiveButton(R.string.action_delete) { _, _ ->
                    lifecycleScope.launch(writeErrors) { repo.deleteCheckedItems(memoId) }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
        binding.shareButton.setOnClickListener {
            val m = memo ?: return@setOnClickListener
            lifecycleScope.launch {
                val items = repo.getChecklistItems(memoId)
                val text = buildString {
                    m.title?.takeIf { it.isNotBlank() }?.let { append(it).append("\n\n") }
                    for (it in items) {
                        append(if (it.checked) getString(R.string.share_checklist_checked) else getString(R.string.share_checklist_unchecked))
                        append(' ')
                        append(it.text)
                        append('\n')
                    }
                }
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, m.title ?: "")
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
            }
        }
        binding.protectButton.setOnClickListener {
            if (!ensureCanEdit()) return@setOnClickListener
            memo?.let { saveImmediate(it.copy(isProtected = !it.isProtected)) }
        }
    }

    private fun wireWatchers() {
        binding.titleEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                saveJob?.cancel()
                saveJob = lifecycleScope.launch {
                    delay(500)
                    commitTitleNow()
                }
            }
        })
        // タイトルで Enter → 先頭項目を作成 / フォーカス
        binding.titleEdit.setOnEditorActionListener { _, actionId, event ->
            // A hardware / Bluetooth keyboard sends Enter as IME_NULL + key event.
            val hardwareEnter = actionId == EditorInfo.IME_NULL && event != null &&
                event.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                event.action == android.view.KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_NEXT || actionId == EditorInfo.IME_ACTION_DONE || hardwareEnter) {
                if (canEdit) {
                    handleTitleEnter()
                    true
                } else false
            } else false
        }
        // タイトルへの複数行ペースト → 先頭行をタイトル、残りを項目に分割
        binding.titleEdit.onMultilinePaste = { raw -> handleTitleMultilinePaste(raw) }
    }

    private fun handleTitleEnter() {
        // タイトルを即時保存 (debounce 待ちにしない)
        saveJob?.cancel()
        commitTitleNow()
        lifecycleScope.launch(writeErrors) {
            ensureMemoInserted()
            if (memoId == 0L) return@launch
            val items = repo.getChecklistItems(memoId).sortedBy { it.sortOrder }
            if (items.isEmpty()) {
                val newId = repo.insertChecklistItem(
                    ChecklistItem(memoId = memoId, text = "", checked = false, sortOrder = 0),
                )
                adapter.requestFocusForItem(newId)
            } else {
                adapter.requestFocusForItem(items.first().id)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The clipboard can only be looked at while this window has focus (Android 10+).
        if (hasFocus) updatePasteButton()
    }

    /**
     * Shows "make a list from the copied text" on the empty list screen while the
     * clipboard holds text. Only the clip's description (its type) is looked at here;
     * the content is read when the button is pressed, so the system's "pasted from
     * clipboard" notice never appears on its own. The button sits inside emptyTapZone,
     * so it disappears by itself once the list has items.
     */
    private fun updatePasteButton() {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        val hasText = canEdit && cm != null && cm.hasPrimaryClip() &&
            cm.primaryClipDescription?.hasMimeType("text/*") == true
        binding.pasteListButton.visibility =
            if (hasText) android.view.View.VISIBLE else android.view.View.GONE
    }

    /**
     * Reads the copied text and offers it as list items (same parser as "share to this app").
     */
    private fun importFromClipboard() {
        if (!ensureCanEdit()) return
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        val parsed = SharedTextParser.parse(text, null)
        if (parsed == null) {
            android.widget.Toast.makeText(this, R.string.paste_as_list_none, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        offerImport(parsed.title, parsed.items)
    }

    /**
     * Lets the user untick the lines they do not want before anything is added.
     * An AI answer usually carries extras (seasonings already at home, notes), and
     * removing them afterwards meant one swipe per item. Used for both the paste
     * button and text shared from another app. A single line is added as is.
     */
    private fun offerImport(title: String?, items: List<String>) {
        if (!canEdit) return
        if (items.size <= 1) {
            doImport(title, items)
            return
        }
        val checked = BooleanArray(items.size) { true }
        AlertDialog.Builder(this)
            .setTitle(R.string.import_select_title)
            .setMultiChoiceItems(items.toTypedArray(), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.action_add) { _, _ ->
                doImport(title, items.filterIndexed { i, _ -> checked[i] })
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** Adds the lines at the end of this list. A heading becomes the title if the title is still empty. */
    private fun doImport(title: String?, items: List<String>) {
        val titleEmpty = binding.titleEdit.text.isNullOrBlank()
        val newTitle = title?.takeIf { titleEmpty && it.isNotBlank() }
        if (newTitle == null && items.isEmpty()) return
        if (newTitle != null) {
            binding.titleEdit.setText(newTitle)
            saveJob?.cancel() // saved right below, not by the debounce
        }
        lifecycleScope.launch(writeErrors) {
            if (newTitle != null) {
                memo = (memo ?: Memo(type = MemoType.CHECKLIST)).copy(title = newTitle)
            }
            if (memoId == 0L) ensureMemoInserted() else if (newTitle != null) repo.updateMemo(memo!!)
            if (memoId == 0L || items.isEmpty()) return@launch
            val start = (repo.getChecklistItems(memoId).maxOfOrNull { it.sortOrder } ?: -1) + 1
            repo.insertChecklistItems(
                items.mapIndexed { i, t ->
                    ChecklistItem(memoId = memoId, text = t, sortOrder = start + i)
                },
            )
        }
    }

    private fun startObservingMemo() {
        if (memoObserveJob?.isActive == true) return
        memoObserveJob = lifecycleScope.launch {
            repo.observeMemo(memoId).collect {
                if (it == null) {
                    jp.simplist.memo.diagnostic.DiagnosticLogger.get(this@EditChecklistActivity)
                        .log("edit_memo_missing", "id" to memoId, "type" to "list")
                    finish(); return@collect
                }
                memo = it; renderMemo(it)
            }
        }
    }

    private fun startObservingItems() {
        if (itemsObserveJob?.isActive == true) return
        itemsObserveJob = lifecycleScope.launch {
            repo.observeChecklistItems(memoId).collect { items ->
                currentItems = items
                adapter.submit(items)
                binding.emptyTapZone.visibility =
                    if (items.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
                bindSuggestions()
            }
        }
    }

    /**
     * 入力候補チップを描画。allSuggestions から、現在のリストに既に存在するテキスト + 除外リストを
     * 弾いてチップ化する。候補なしなら container を非表示。
     */
    private fun bindSuggestions() {
        val settings = jp.simplist.memo.data.AppSettings.get(this)
        if (!suggestionsLoaded || !canEdit || !settings.suggestionEnabled) {
            binding.suggestionContainer.visibility = android.view.View.GONE
            return
        }
        val existing = currentItems.map { it.text }.toSet()
        val blacklist = settings.suggestionBlacklist
        val limit = settings.suggestionMaxCount
        val candidates = allSuggestions.filter {
            it.isNotBlank() && it !in existing && it !in blacklist
        }.take(limit)
        if (candidates.isEmpty()) {
            binding.suggestionContainer.visibility = android.view.View.GONE
            return
        }
        binding.suggestionContainer.visibility = android.view.View.VISIBLE
        binding.suggestionRow.removeAllViews()

        val ctx = this
        val density = resources.displayMetrics.density
        val padH = (12f * density).toInt()
        val padV = (4f * density).toInt()
        val height = (32f * density).toInt()

        // 背景 (チップ) は theme attr 経由 (標準=ピル / スタイリッシュ=直角)
        val tv = android.util.TypedValue()
        theme.resolveAttribute(R.attr.bgChipFilterUnselected, tv, true)
        val bgRes = tv.resourceId

        for (text in candidates) {
            val chip = android.widget.TextView(ctx).apply {
                this.text = text
                setTextColor(getColor(R.color.ink_secondary))
                textSize = 13f
                typeface = androidx.core.content.res.ResourcesCompat.getFont(ctx, R.font.inter_regular)
                gravity = android.view.Gravity.CENTER
                setPadding(padH, padV, padH, padV)
                if (bgRes != 0) setBackgroundResource(bgRes)
                isClickable = true
                isFocusable = true
                setOnClickListener { onSuggestionTapped(text) }
                setOnLongClickListener { onSuggestionLongPressed(text); true }
            }
            // ChipGroup が chipSpacingHorizontal/Vertical で勝手に間隔を取るので margin 不要。
            val params = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                height,
            )
            binding.suggestionRow.addView(chip, params)
        }
    }

    /** 候補チップ長押し: 確認ダイアログ → blacklist に追加 + 即時非表示。 */
    private fun onSuggestionLongPressed(text: String) {
        AlertDialog.Builder(this)
            .setMessage("「$text」を入力候補から除外しますか？")
            .setPositiveButton(R.string.action_ok) { _, _ ->
                jp.simplist.memo.data.AppSettings.get(this).addToSuggestionBlacklist(text)
                allSuggestions = allSuggestions - text
                bindSuggestions()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** 候補チップタップ時: 末尾に新規項目として追加してフォーカス。 */
    private fun onSuggestionTapped(text: String) {
        if (!ensureCanEdit()) return
        lifecycleScope.launch(writeErrors) {
            ensureMemoInserted()
            if (memoId == 0L) return@launch
            val nextOrder = (currentItems.maxOfOrNull { it.sortOrder } ?: -1) + 1
            val newId = repo.insertChecklistItem(
                ChecklistItem(memoId = memoId, text = text, checked = false, sortOrder = nextOrder),
            )
            adapter.requestFocusForItem(newId)
        }
    }

    /**
     * memoId が 0 なら memo を実 DB へ insert し、observe を起動する。
     * 既に insert 済みなら何もしない。saveMutex で直列化済み。
     */
    private suspend fun ensureMemoInserted() {
        // 無料期間が切れた後は、どの経路から来ても新しいリストを作らない。
        if (!canEdit) return
        saveMutex.withLock {
            if (memoId == 0L) {
                val state = memo ?: return@withLock
                memoId = repo.insertMemo(state)
                listDiag.log("save_done", "id" to memoId, "op" to "insert", "type" to "list", "src" to "first_item")
                startObservingMemo()
                startObservingItems()
            }
        }
    }

    /** 項目で Enter → 直下に新規項目を挿入してフォーカス。 */
    private fun handleItemEnter(item: ChecklistItem) {
        lifecycleScope.launch(writeErrors) {
            val all = repo.getChecklistItems(memoId).sortedBy { it.sortOrder }
            // 並び順は画面の持つ値ではなく DB の今の値を使う (ドラッグ直後は画面側が古い)。
            val idx = all.indexOfFirst { it.id == item.id }
            val anchorOrder = if (idx >= 0) all[idx].sortOrder else item.sortOrder
            val before = if (idx >= 0) all.subList(0, idx + 1) else all
            val after = if (idx >= 0) all.subList(idx + 1, all.size) else emptyList()
            // 新しい項目を入れてから、全体の並び順を 1 回のトランザクションで振り直す。
            // 以前は後ろの項目を 1 件ずつ更新しており、件数ぶんウィジェット更新が走っていた。
            val newId = repo.insertChecklistItem(
                ChecklistItem(
                    memoId = memoId,
                    text = "",
                    checked = false,
                    sortOrder = anchorOrder + 1,
                ),
            )
            repo.applyChecklistOrder(before.map { it.id } + newId + after.map { it.id })
            adapter.requestFocusForItem(newId)
        }
    }

    /** 空項目で Backspace → 削除して直前の項目 (なければ title) にフォーカス。 */
    private fun handleItemBackspaceEmpty(item: ChecklistItem) {
        lifecycleScope.launch(writeErrors) {
            val all = repo.getChecklistItems(memoId).sortedBy { it.sortOrder }
            val idx = all.indexOfFirst { it.id == item.id }
            val prevId = if (idx > 0) all[idx - 1].id else null
            repo.deleteChecklistItem(item.id)
            if (prevId != null) {
                adapter.requestFocusForItem(prevId)
            } else {
                // 直前項目なし → タイトルにフォーカスを戻す
                binding.itemList.post {
                    binding.titleEdit.requestFocus()
                    binding.titleEdit.setSelection(binding.titleEdit.text?.length ?: 0)
                }
            }
        }
    }

    /**
     * 項目欄への複数行ペースト。行ごとに分割し、対象項目の直後に挿入する。
     * 対象が空欄なら先頭行をそこに流用。単一行なら false を返して通常ペーストに任せる。
     */
    private fun handleItemMultilinePaste(target: ChecklistItem, raw: CharSequence): Boolean {
        if (!canEdit) return false
        val lines = SharedTextParser.splitItems(raw.toString())
        if (lines.size <= 1) return false
        lifecycleScope.launch(writeErrors) {
            ensureMemoInserted()
            if (memoId == 0L) return@launch
            val all = repo.getChecklistItems(memoId).sortedBy { it.sortOrder }
            val targetInDb = all.firstOrNull { it.id == target.id }
            val anchorOrder = targetInDb?.sortOrder ?: (all.maxOfOrNull { it.sortOrder } ?: -1)
            val reuseTarget = targetInDb != null && targetInDb.text.isBlank()
            val firstForTarget = if (reuseTarget) lines.first() else null
            val toInsert = if (reuseTarget) lines.drop(1) else lines
            // 対象の直後に toInsert.size 件分の空席を作る (後続項目の sortOrder をずらす)
            if (toInsert.isNotEmpty()) {
                val bump = all.filter { it.sortOrder > anchorOrder }
                for (b in bump) repo.updateChecklistItem(b.copy(sortOrder = b.sortOrder + toInsert.size))
            }
            if (firstForTarget != null && targetInDb != null) {
                repo.updateChecklistItem(targetInDb.copy(text = firstForTarget))
            }
            if (toInsert.isNotEmpty()) {
                val seeded = toInsert.mapIndexed { i, t ->
                    ChecklistItem(memoId = memoId, text = t, sortOrder = anchorOrder + 1 + i)
                }
                val ids = repo.insertChecklistItems(seeded)
                ids.lastOrNull()?.let { adapter.requestFocusForItem(it) }
            }
        }
        return true
    }

    /**
     * タイトルへの複数行ペースト。先頭行をタイトル、残りを項目として末尾に追加する。
     * 単一行なら false を返して通常ペーストに任せる。
     */
    private fun handleTitleMultilinePaste(raw: CharSequence): Boolean {
        if (!canEdit) return false
        val lines = SharedTextParser.splitItems(raw.toString())
        if (lines.size <= 1) return false
        val titleLine = lines.first()
        val itemLines = lines.drop(1)
        binding.titleEdit.setText(titleLine)
        binding.titleEdit.setSelection(titleLine.length)
        saveJob?.cancel() // debounce 保存をキャンセルし、下で確定保存する
        lifecycleScope.launch(writeErrors) {
            memo = (memo ?: Memo(type = MemoType.CHECKLIST)).copy(title = titleLine)
            if (memoId == 0L) ensureMemoInserted() else repo.updateMemo(memo!!)
            if (memoId == 0L) return@launch
            val existing = repo.getChecklistItems(memoId)
            val start = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
            val seeded = itemLines.mapIndexed { i, t ->
                ChecklistItem(memoId = memoId, text = t, sortOrder = start + i)
            }
            if (seeded.isNotEmpty()) repo.insertChecklistItems(seeded)
        }
        return true
    }

    private fun renderMemo(m: Memo) {
        if (!titleLoaded) {
            titleLoaded = true
            if (binding.titleEdit.text.toString() != (m.title ?: "")) {
                binding.titleEdit.setText(m.title ?: "")
            }
        }
        // ウィジェットと同じ 2 段構成: タイトル = フルカラー / 本文 = 同系の淡色。
        // 色なし (0) のときは本文も paper 同色のまま。
        // EditText 自身の背景は @null のまま (XML 定義どおり)。
        val cardColor = MemoColorUtils.resolve(this, m.color)
        binding.titleBlock.setBackgroundColor(cardColor)
        binding.bodyBlock.setBackgroundColor(
            if (m.color == 0) cardColor else MemoColorUtils.lightenForBody(cardColor),
        )
        binding.pinButton.setImageResource(if (m.pinned) R.drawable.ic_pin_filled else R.drawable.ic_pin)
        binding.pinButton.contentDescription =
            getString(if (m.pinned) R.string.action_unpin else R.string.action_pin)
        binding.reminderButton.setImageResource(
            if (m.remindAt != null) R.drawable.ic_bell_filled else R.drawable.ic_bell,
        )
        // 各チェックボックスの縁取り / チェック色も同色に追従させる
        adapter.setMemoCardColor(cardColor)
        binding.priorityButton.setImageResource(
            if (m.priority > 0) R.drawable.ic_star_filled else R.drawable.ic_star_outline,
        )
        binding.priorityButton.imageTintList = ColorStateList.valueOf(getColor(R.color.icon_priority))
        // 保護ボタン: ロック開閉アイコンで状態表示。
        binding.protectButton.setImageResource(
            if (m.isProtected) R.drawable.ic_lock else R.drawable.ic_lock_open,
        )
        binding.protectButton.imageTintList =
            ColorStateList.valueOf(getColor(R.color.icon_protect))
        binding.protectButton.contentDescription = getString(
            if (m.isProtected) R.string.action_unprotect else R.string.action_protect,
        )
    }

    private fun commitTitleNow() {
        if (deleted) { listDiag.log("save_skip", "reason" to "deleted", "id" to memoId, "type" to "list"); return }
        if (!canEdit) { listDiag.log("save_skip", "reason" to "!canEdit", "id" to memoId, "type" to "list"); return }
        val current = memo ?: run {
            listDiag.log("save_skip", "reason" to "no_memo", "id" to memoId, "type" to "list")
            return
        }
        val title = binding.titleEdit.text?.toString()?.takeIf { it.isNotEmpty() }
        if (!titleSaveFailed && current.title == title) return
        saveImmediate(current.copy(title = title))
    }

    private val listDiag by lazy { jp.simplist.memo.diagnostic.DiagnosticLogger.get(this) }

    /**
     * 直前の保存が失敗した印。立っている間は「画面の memo と入力欄が同じ」でも書き直す
     * (失敗しても memo は先に新しい内容へ変わっているので、比べるだけでは二度と保存しない)。
     */
    private var titleSaveFailed: Boolean = false
    private var lastWriteErrorToastAt: Long = 0L

    /**
     * 項目の文字・チェック・追加・削除などの書き込みで投げられた例外を受ける。
     * 受けないと空き容量が無い時に最初の 1 文字で強制終了する。記録して知らせるだけにする。
     * 項目の文字は次の入力で全文を書き直すので、空きができれば追い付く。
     */
    private val writeErrors = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        titleSaveFailed = true
        listDiag.logError("write_err", e, "id" to memoId, "type" to "list")
        runOnUiThread {
            // 1 文字ごとに失敗するので、知らせるのは数秒に 1 回まで。
            val now = android.os.SystemClock.elapsedRealtime()
            if (lastWriteErrorToastAt == 0L || now - lastWriteErrorToastAt > 3_000L) {
                lastWriteErrorToastAt = now
                android.widget.Toast.makeText(applicationContext, R.string.memo_save_failed,
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * ← / 戻る共通の離脱処理。ウィジェットから直接開いた場合この画面がタスク先頭になり、
     * そのまま finish するとアプリごと閉じてしまう。タスク先頭なら MainActivity へ寄せてから閉じる。
     */
    private fun leaveScreen() {
        commitTitleNow()
        if (isTaskRoot) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    private fun saveImmediate(updated: Memo) {
        if (!canEdit) { listDiag.log("save_skip", "reason" to "!canEdit", "id" to memoId, "type" to "list"); return }
        memo = updated
        // まだ insert されていない時点では Flow からの再描画が来ないので手動で render。
        if (memoId == 0L) renderMemo(updated)
        val reqId = memoId
        listDiag.log("save_req", "id" to reqId, "type" to "list", "tlen" to (updated.title?.length ?: 0))
        var stage = "queued"
        val job = lifecycleScope.launch {
            try {
                saveMutex.withLock {
                    stage = "locked"
                    val state = memo ?: run { stage = "skip"; return@withLock }
                    if (memoId == 0L) {
                        // タイトルが空のままなら DB に書かない (項目追加時は ensureMemoInserted 経由で別途 insert)。
                        if (state.title.isNullOrBlank()) {
                            stage = "skip"
                            listDiag.log("save_skip", "reason" to "blank_new", "id" to 0, "type" to "list")
                            return@withLock
                        }
                        stage = "write"
                        memoId = repo.insertMemo(state)
                        stage = "done"
                        titleSaveFailed = false
                        listDiag.log("save_done", "id" to memoId, "op" to "insert", "type" to "list")
                        startObservingMemo()
                        startObservingItems()
                    } else {
                        stage = "write"
                        repo.updateMemo(state)
                        stage = "done"
                        titleSaveFailed = false
                        listDiag.log("save_done", "id" to state.id, "op" to "update", "type" to "list")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                stage = "error"
                listDiag.logError("save_err", e, "id" to memoId, "type" to "list")
                titleSaveFailed = true
                // 投げ直すと強制終了して、打っていた文字ごと画面が消える。画面は残して知らせる。
                android.widget.Toast.makeText(applicationContext, R.string.memo_save_failed,
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause is kotlinx.coroutines.CancellationException && stage != "done" && stage != "skip") {
                listDiag.log("save_cancel", "id" to reqId, "stage" to stage, "type" to "list")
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
        outState.putLong(EditMemoActivity.STATE_MEMO_ID, memoId)
        outState.putBoolean(EditMemoActivity.STATE_IS_NEW, isNewMemo)
    }

    override fun onPause() {
        super.onPause()
        if (deleted) return
        if (isFinishing && discardIfEmpty()) return
        commitTitleNow()
    }

    /**
     * 新規作成された空のリストを破棄する。タイトル空 + 全項目テキスト空が条件。
     * CASCADE で checklist_items も同時に消える。
     */
    private fun discardIfEmpty(): Boolean {
        if (!isNewMemo) return false
        val titleBlank = binding.titleEdit.text?.toString()?.isBlank() ?: true
        if (!titleBlank) return false
        if (currentItems.any { it.text.isNotBlank() }) return false
        saveJob?.cancel()
        val id = memoId
        if (id != 0L) {
            jp.simplist.memo.diagnostic.DiagnosticLogger.get(this)
                .log("blank_new_discard", "id" to id, "type" to "list", "items" to currentItems.size)
            lifecycleScope.launch(writeErrors) { repo.deletePermanently(id, src = "edit_list_blank") }
        }
        return true
    }

    companion object {
        /** 共有取り込み時のタイトル (ShareReceiverActivity が設定)。 */
        const val EXTRA_SHARED_TITLE = "sharedTitle"
        /** 共有取り込み時の項目リスト (ArrayList<String>)。 */
        const val EXTRA_SHARED_ITEMS = "sharedItems"
    }
}
