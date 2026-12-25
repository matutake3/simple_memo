package jp.simplist.memo.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import jp.simplist.memo.R
import jp.simplist.memo.data.AppSettings
import jp.simplist.memo.data.ListSortMode
import jp.simplist.memo.data.Memo
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.data.MemoType
import jp.simplist.memo.data.Tag
import jp.simplist.memo.data.TagRepository
import jp.simplist.memo.databinding.ActivityMainBinding
import jp.simplist.memo.privacy.PrivacyLockController
import jp.simplist.memo.search.SearchActivity
import jp.simplist.memo.ui.dialogs.TagPickerBottomSheet
import jp.simplist.memo.ui.dialogs.TemplatePickerBottomSheet
import jp.simplist.memo.ui.adapters.MemoListAdapter
import jp.simplist.memo.ui.adapters.TagFilterRowBinder
import jp.simplist.memo.ui.adapters.TagFilterSelection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

/**
 * Main screen — メモ一覧 + タグフィルタ + FAB ペア + 並び替えモード。
 * SPEC §4.1 / DESIGN_SPEC §7-A 参照。
 */
class MainActivity : ThemedActivity() {
    private var updateGate: jp.simplist.memo.update.ImmediateUpdateGate? = null
    /**
     * 後から確定する支払い (コンビニ払いなど) や、送れなかった承認をここでも拾う。
     * 設定画面でしか照合しないと、確定から 3 日で Play が自動返金してしまう。
     */
    private var billing: jp.simplist.memo.billing.BillingManager? = null

    /** lockOverlay で自前の目隠しをするので、ThemedActivity 側の認証処理は止める。 */
    override val handlesPrivacyLockItself: Boolean = true

    private lateinit var binding: ActivityMainBinding
    private lateinit var memoAdapter: MemoListAdapter
    private lateinit var memoRepo: MemoRepository
    private lateinit var tagRepo: TagRepository
    private lateinit var settings: AppSettings
    private lateinit var tagFilterBinder: TagFilterRowBinder
    private lateinit var itemTouchHelper: ItemTouchHelper

    private var currentSelection: TagFilterSelection = TagFilterSelection.All
    /** ハンドルでドラッグ実行中。drop でカスタム順を保存して false に戻す。 */
    private var isDragging: Boolean = false
    /** 複数選択モード (長押しから入る)。 */
    private var isMultiSelectMode: Boolean = false
    private val selectedMemoIds: MutableSet<Long> = mutableSetOf()
    private var allMemos: List<Memo> = emptyList()
    private var allTags: List<Tag> = emptyList()
    /** memoId -> checklist items, for the card previews. */
    private var allItemsByMemo: Map<Long, List<jp.simplist.memo.data.ChecklistItem>> = emptyMap()
    /** 並び替え基準を流す StateFlow。値変更 → flatMapLatest で観測対象 Flow を切替。 */
    private lateinit var sortModeFlow: MutableStateFlow<ListSortMode>
    /** First-run coach guide, while it is on screen. */
    private var coachGuide: CoachGuide? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        updateGate = jp.simplist.memo.update.ImmediateUpdateGate(this)
        billing = jp.simplist.memo.billing.BillingManager(this)
        binding.root.applySystemBarsInsets()

        memoRepo = MemoRepository.get(this)
        tagRepo = TagRepository.get(this)
        settings = AppSettings.get(this)
        sortModeFlow = MutableStateFlow(settings.listSortMode)

        // プライバシーロックが必要なら、最初のフレームから目隠しオーバーレイを出す。
        // setContentView 直後に判定して Visibility を確定させることで「コンテンツが一瞬見える」を防ぐ。
        if (settings.privacyLockEnabled && !PrivacyLockController.isUnlocked()) {
            binding.lockOverlay.visibility = View.VISIBLE
        }

        setupRecycler()
        setupToolbar()
        setupMultiSelectToolbar()
        setupFabs()
        setupBackHandler()

        observeData()

        // 初回起動時のオンボーディング
        if (!settings.onboardingDone) {
            startActivity(Intent(this, OnboardingActivity::class.java))
        }
    }

    override fun onDestroy() {
        billing?.release()
        billing = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Every visit, not only the first: a slow payment may have completed
        // while the app sat in recents (see BillingManager).
        billing?.connect()
        updateGate?.check()
        // 認証必要なら目隠しオーバーレイを出してから guard を呼ぶ
        // (背後にメモ一覧が透けて見えないようにする)
        if (settings.privacyLockEnabled && !PrivacyLockController.isUnlocked()) {
            binding.lockOverlay.visibility = View.VISIBLE
        }
        // 自動バックアップのフォルダ許可が無くなっていたら止めて、ここで一度知らせる。
        // バックアップ画面を開かない人には、ほかに止まったことが伝わる所が無い。
        jp.simplist.memo.backup.BackupScheduler.resetIfFolderLost(this)
        PrivacyLockController.guard(this) {
            binding.lockOverlay.visibility = View.GONE
            maybeShowBackupStopped()
        }
        maybeShowGuide()
        // タグ先頭文字オプションは設定画面から戻ったときに反映
        memoAdapter.setShowTagInitial(settings.showTagInitialOnCard)
    }

    /** 自動バックアップを止めたことを一度だけ知らせ、バックアップ画面へ案内する。 */
    private fun maybeShowBackupStopped() {
        if (!settings.autoBackupStoppedNotice) return
        binding.root.post {
            if (isFinishing || coachGuide != null || !settings.autoBackupStoppedNotice) return@post
            if (binding.lockOverlay.visibility == View.VISIBLE) return@post
            settings.autoBackupStoppedNotice = false
            AlertDialog.Builder(this)
                .setMessage(R.string.backup_auto_stopped_message)
                .setPositiveButton(R.string.backup_auto_stopped_open) { _, _ ->
                    startActivity(Intent(this, jp.simplist.memo.backup.BackupActivity::class.java))
                }
                .setNegativeButton(R.string.action_later, null)
                .show()
        }
    }

    /**
     * Shows the first-run guide once: after onboarding, when the list is visible
     * (not behind the privacy lock) and nothing else is going on. Also re-shown
     * after "show the guide again" in settings clears the flag.
     */
    private fun maybeShowGuide() {
        if (!settings.onboardingDone || settings.mainGuideShown) return
        if (coachGuide != null || isMultiSelectMode) return
        binding.root.post {
            if (isFinishing || coachGuide != null || settings.mainGuideShown) return@post
            if (binding.lockOverlay.visibility == View.VISIBLE) return@post
            val guide = CoachGuide(this, buildGuideSteps()) {
                settings.mainGuideShown = true
                coachGuide = null
            }
            coachGuide = guide
            guide.start()
        }
    }

    /** Keep this to 6 steps at most: only what cannot be discovered by looking. */
    private fun buildGuideSteps(): List<CoachGuide.Step> = listOf(
        CoachGuide.Step(listOf(binding.fabMemo), R.string.guide_step_memo),
        CoachGuide.Step(listOf(binding.fabList), R.string.guide_step_list),
        CoachGuide.Step(listOf(binding.memoList), R.string.guide_step_cards, maxHeightDp = 150, sideInsetDp = 14),
        CoachGuide.Step(listOf(binding.tagFilterScroll), R.string.guide_step_tags),
        CoachGuide.Step(
            listOf(binding.sortButton, binding.searchButton, binding.trashButton),
            R.string.guide_step_tools,
        ),
        CoachGuide.Step(listOf(binding.menuButton), R.string.guide_step_menu),
    )

    private fun setupRecycler() {
        memoAdapter = MemoListAdapter(
            onMemoClick = ::handleMemoClick,
            onMemoLongClick = ::handleMemoLongClick,
            onDragStart = { vh -> itemTouchHelper.startDrag(vh) },
        )
        binding.memoList.layoutManager = LinearLayoutManager(this)
        binding.memoList.adapter = memoAdapter

        // ハンドルからのドラッグ並び替え (上下) + 左右スワイプ削除。
        // 複数選択中は両方無効。保護中メモはスワイプ削除のみ無効 (ドラッグは可)。
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun getMovementFlags(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
            ): Int {
                if (isMultiSelectMode) return makeMovementFlags(0, 0)
                val memo = memoAdapter.memoAt(vh.bindingAdapterPosition)
                val swipe = if (memo?.isProtected == true) 0 else ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
                return makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, swipe)
            }

            override fun onSelectedChanged(vh: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(vh, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && !isDragging) {
                    isDragging = true
                    memoAdapter.setDragging(true)
                }
            }

            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                if (!isDragging) return false
                memoAdapter.moveItem(vh.bindingAdapterPosition, target.bindingAdapterPosition)
                return true
            }

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val memo = memoAdapter.memoAt(vh.bindingAdapterPosition) ?: return
                swipeDelete(memo)
            }

            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                if (isDragging) onDragEnded()
            }
        }
        itemTouchHelper = ItemTouchHelper(callback)
        itemTouchHelper.attachToRecyclerView(binding.memoList)
    }

    private fun setupToolbar() {
        binding.menuButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.searchButton.setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }
        // ⇅ アイコン: 並び替え基準ダイアログを表示
        binding.sortButton.setOnClickListener { showSortDialog() }
        // ゴミ箱アイコン (旧 ⋮ メニュー): ゴミ箱を直接開く
        binding.trashButton.setOnClickListener {
            startActivity(Intent(this, TrashActivity::class.java))
        }

        tagFilterBinder = TagFilterRowBinder(
            container = binding.tagFilterRow,
            onSelected = { sel ->
                if (sel is TagFilterSelection.Add) {
                    showCreateTagSheet()
                } else {
                    currentSelection = sel
                    // タグチップの選択状態を即時反映する (Flow 再 emit を待たずに再描画)
                    tagFilterBinder.bind(allTags, currentSelection)
                    refreshList()
                }
            },
        )
    }

    private fun setupFabs() {
        binding.fabMemo.setOnClickListener { startCreate(MemoType.TEXT) }
        binding.fabList.setOnClickListener { startCreate(MemoType.CHECKLIST) }
        binding.fabMemo.setOnLongClickListener { showTemplatePicker(MemoType.TEXT); true }
        binding.fabList.setOnLongClickListener { showTemplatePicker(MemoType.CHECKLIST); true }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    coachGuide?.isShowing == true -> coachGuide?.dismiss()
                    isMultiSelectMode -> exitMultiSelectMode()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun setupMultiSelectToolbar() {
        binding.msCloseButton.setOnClickListener { exitMultiSelectMode() }
        binding.msDeleteButton.setOnClickListener { bulkDelete() }
        binding.msPinButton.setOnClickListener { bulkTogglePin() }
        binding.msTagButton.setOnClickListener { bulkChangeTag() }
        binding.msProtectButton.setOnClickListener { bulkToggleProtect() }
        binding.msDuplicateButton.setOnClickListener { bulkDuplicate() }
        binding.msSelectAllButton.setOnClickListener { selectAllVisible() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeData() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    sortModeFlow.flatMapLatest { mode -> memoRepo.observeActive(mode) },
                    tagRepo.observeAll(),
                    memoRepo.observeAllChecklistItems(),
                ) { memos, tags, items -> Triple(memos, tags, items) }
                    .collect { (memos, tags, items) ->
                        allMemos = memos
                        allTags = tags
                        allItemsByMemo = items.groupBy { it.memoId }
                        // 選んでいたタグが消えた時 (削除・上書きの読み込み) は「すべて」に戻す。
                        val sel = currentSelection
                        if (sel is TagFilterSelection.Specific && tags.none { it.id == sel.tagId }) {
                            currentSelection = TagFilterSelection.All
                        }
                        tagFilterBinder.bind(tags, currentSelection)
                        refreshList()
                    }
            }
        }
    }

    private fun refreshList() {
        // ドラッグ中は Flow 起点の再描画を抑止 (drop で確定する)。
        if (isDragging) return
        val filtered = when (val sel = currentSelection) {
            TagFilterSelection.All -> allMemos
            TagFilterSelection.Untagged -> allMemos.filter { it.tagId == null }
            is TagFilterSelection.Specific -> allMemos.filter { it.tagId == sel.tagId }
            TagFilterSelection.Add -> allMemos
        }
        binding.emptyState.visibility =
            if (filtered.isEmpty() && !isMultiSelectMode) View.VISIBLE else View.GONE
        memoAdapter.submit(filtered, allTags, buildPreviews(filtered))
        memoAdapter.updateMultiSelect(isMultiSelectMode, selectedMemoIds)
        // 削除済みなどで存在しない id を選択集合から自動除去
        if (isMultiSelectMode) {
            val visibleIds = filtered.map { it.id }.toSet()
            val pruned = selectedMemoIds.filter { it in visibleIds }
            if (pruned.size != selectedMemoIds.size) {
                selectedMemoIds.clear()
                selectedMemoIds.addAll(pruned)
                if (selectedMemoIds.isEmpty()) exitMultiSelectMode() else updateMultiSelectCount()
            }
        }
    }

    /**
     * Second line of each card. Memo: the start of the body. List: "done/total"
     * and the first unchecked items. A reminder time, if set, comes first.
     * Without this every untitled list looked the same on the main screen.
     */
    private fun buildPreviews(memos: List<Memo>): Map<Long, String> {
        val sep = getString(R.string.preview_separator)
        val listSep = getString(R.string.list_separator)
        return memos.associate { memo ->
            val parts = mutableListOf<String>()
            memo.remindAt?.let { parts.add(jp.simplist.memo.util.TimeFormat.short(it)) }
            when (memo.type) {
                MemoType.TEXT -> {
                    val lines = memo.body.orEmpty().lineSequence()
                        .map { it.trim() }.filter { it.isNotEmpty() }.take(5).toList()
                    // With no title the first body line is already the card title.
                    val rest = if (memo.title.isNullOrBlank()) lines.drop(1) else lines
                    val text = rest.take(3).joinToString(" ").take(120)
                    if (text.isNotEmpty()) parts.add(text)
                }
                MemoType.CHECKLIST -> {
                    val items = allItemsByMemo[memo.id].orEmpty().filter { it.text.isNotBlank() }
                    if (items.isNotEmpty()) {
                        parts.add(
                            getString(R.string.checklist_progress_format, items.count { it.checked }, items.size),
                        )
                        val open = items.filter { !it.checked }.sortedBy { it.sortOrder }
                            .take(4).joinToString(listSep) { it.text }
                        if (open.isNotEmpty()) parts.add(open)
                    }
                }
            }
            memo.id to parts.joinToString(sep)
        }
    }

    // === Sort & Reorder ===

    /** ⇅ アイコンで開く並び替え基準ダイアログ。カスタムを含む 5 択。 */
    private fun showSortDialog() {
        val labels = arrayOf(
            getString(R.string.sort_updated),
            getString(R.string.sort_created),
            getString(R.string.sort_title),
            getString(R.string.sort_priority),
            getString(R.string.sort_custom),
        )
        val modes = arrayOf(
            ListSortMode.UPDATED,
            ListSortMode.CREATED,
            ListSortMode.TITLE,
            ListSortMode.PRIORITY,
            ListSortMode.CUSTOM,
        )
        val currentIdx = modes.indexOf(settings.listSortMode)
        AlertDialog.Builder(this)
            .setTitle(R.string.sort_dialog_title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                applySortMode(modes[which])
                dialog.dismiss()
            }
            .show()
    }

    private fun applySortMode(mode: ListSortMode) {
        settings.listSortMode = mode
        sortModeFlow.value = mode  // flatMapLatest が即座に観測対象を切替
    }

    /**
     * ハンドルでのドラッグ確定時。並び替え後の並びを「カスタム順」として保存し、
     * 並び順を自動でカスタムに切り替える (現状がカスタム以外なら)。
     * フィルタ中でも崩れないよう、表示外メモの位置は保ったまま表示メモだけ新順序で差し込む。
     */
    private fun onDragEnded() {
        isDragging = false
        memoAdapter.setDragging(false)
        val visibleOrder = memoAdapter.orderedIds()
        val visibleSet = visibleOrder.toSet()
        var vi = 0
        val fullOrder = allMemos.map { it.id }.map { id ->
            if (id in visibleSet) visibleOrder[vi++] else id
        }
        lifecycleScope.launch {
            memoRepo.applyManualOrder(fullOrder)
            if (settings.listSortMode != ListSortMode.CUSTOM) {
                applySortMode(ListSortMode.CUSTOM)
            }
        }
    }

    /** 左右スワイプ → 即ゴミ箱へ。直後に Snackbar で「元に戻す」。 */
    private fun swipeDelete(memo: Memo) {
        lifecycleScope.launch {
            memoRepo.moveToTrash(memo.id, src = "main_swipe")
            Snackbar.make(binding.root, R.string.swipe_deleted, Snackbar.LENGTH_LONG)
                .setAction(R.string.action_undo) {
                    lifecycleScope.launch { memoRepo.restoreFromTrash(memo.id, src = "main_swipe_undo") }
                }
                .show()
        }
    }

    // === Menus ===

    // 旧長押しコンテキストメニュー (showMemoContextMenu / confirmDeleteMemo / duplicateMemo /
    //   showTagSheetForMemo / toggleProtect) は廃止。長押し → 複数選択モード経由のバルク操作に統合。

    /**
     * Trial gate for everything on this screen that creates or changes data.
     * Through 1.0.7 this screen had no gate at all, so after the trial ended
     * memos could still be created from templates, duplicated, re-tagged and
     * protected. Deleting, sorting and reading stay free on purpose.
     * Add this check to any new action here that writes.
     */
    private fun ensureCanEdit(): Boolean {
        if (jp.simplist.memo.trial.TrialManager.get().canEditMemos()) return true
        AlertDialog.Builder(this)
            .setMessage(R.string.trial_locked_message)
            .setPositiveButton(R.string.action_ok, null)
            .show()
        return false
    }

    private fun showCreateTagSheet() {
        if (!ensureCanEdit()) return
        TagEditDialog.showCreate(this) {
            currentSelection = TagFilterSelection.All
            tagFilterBinder.bind(allTags, currentSelection)
        }
    }

    private fun showTemplatePicker(type: MemoType) {
        if (!ensureCanEdit()) return
        TemplatePickerBottomSheet.show(supportFragmentManager, type) { templateId ->
            startCreate(type, templateId)
        }
    }

    // === Open / Create ===

    private fun openMemo(memo: Memo) {
        val intent = when (memo.type) {
            MemoType.TEXT -> Intent(this, EditMemoActivity::class.java)
            MemoType.CHECKLIST -> Intent(this, EditChecklistActivity::class.java)
        }.apply {
            putExtra(EditMemoActivity.EXTRA_MEMO_ID, memo.id)
        }
        startActivity(intent)
    }

    /** タップ時のディスパッチ: 複数選択中なら toggle、通常なら開く。 */
    private fun handleMemoClick(memo: Memo) {
        if (isMultiSelectMode) {
            toggleSelection(memo.id)
        } else {
            openMemo(memo)
        }
    }

    /** 長押し: 通常モードなら複数選択を開始してその id を選択状態に。 */
    private fun handleMemoLongClick(memo: Memo, anchor: View) {
        if (!isMultiSelectMode) {
            enterMultiSelectMode(memo.id)
        } else {
            toggleSelection(memo.id)
        }
    }

    // === Multi-select ===

    private fun enterMultiSelectMode(initialId: Long) {
        isMultiSelectMode = true
        selectedMemoIds.clear()
        selectedMemoIds.add(initialId)
        binding.toolbar.visibility = View.GONE
        binding.multiSelectToolbar.visibility = View.VISIBLE
        binding.multiSelectFooter.visibility = View.VISIBLE
        binding.tagFilterScroll.visibility = View.GONE
        binding.fabContainer.visibility = View.GONE
        updateMultiSelectCount()
        refreshProtectIcon()
        refreshList()
    }

    private fun exitMultiSelectMode() {
        isMultiSelectMode = false
        selectedMemoIds.clear()
        binding.toolbar.visibility = View.VISIBLE
        binding.multiSelectToolbar.visibility = View.GONE
        binding.multiSelectFooter.visibility = View.GONE
        binding.tagFilterScroll.visibility = View.VISIBLE
        binding.fabContainer.visibility = View.VISIBLE
        refreshList()
    }

    private fun toggleSelection(id: Long) {
        if (id in selectedMemoIds) selectedMemoIds.remove(id) else selectedMemoIds.add(id)
        if (selectedMemoIds.isEmpty()) {
            exitMultiSelectMode()
        } else {
            updateMultiSelectCount()
            refreshProtectIcon()
            memoAdapter.updateMultiSelect(true, selectedMemoIds)
        }
    }

    private fun updateMultiSelectCount() {
        binding.msCountText.text = getString(R.string.multi_count_format, selectedMemoIds.size)
    }

    /** 選択中メモが「すべて保護中」なら鍵を閉に、それ以外は開に。 */
    private fun refreshProtectIcon() {
        val selected = allMemos.filter { it.id in selectedMemoIds }
        val allProtected = selected.isNotEmpty() && selected.all { it.isProtected }
        binding.msProtectButton.setImageResource(
            if (allProtected) R.drawable.ic_lock else R.drawable.ic_lock_open,
        )
    }

    private fun selectAllVisible() {
        val ids = memoAdapter.currentVisibleIds()
        selectedMemoIds.clear()
        selectedMemoIds.addAll(ids)
        if (selectedMemoIds.isEmpty()) {
            exitMultiSelectMode()
        } else {
            updateMultiSelectCount()
            refreshProtectIcon()
            memoAdapter.updateMultiSelect(true, selectedMemoIds)
        }
    }

    private fun bulkDelete() {
        val selected = allMemos.filter { it.id in selectedMemoIds }
        if (selected.isEmpty()) return
        val protectedIds = selected.filter { it.isProtected }.map { it.id }.toSet()
        val deletableIds = selected.map { it.id }.filterNot { it in protectedIds }

        if (deletableIds.isEmpty()) {
            // 全件保護中 → ブロック
            AlertDialog.Builder(this)
                .setMessage(R.string.multi_delete_all_protected)
                .setPositiveButton(R.string.action_ok, null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.multi_delete_confirm_format, deletableIds.size))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                lifecycleScope.launch {
                    jp.simplist.memo.diagnostic.DiagnosticLogger.get(this@MainActivity)
                        .log("multi_delete", "n" to deletableIds.size, "protected_skipped" to protectedIds.size)
                    for (id in deletableIds) memoRepo.moveToTrash(id, src = "main_multi")
                    if (protectedIds.isNotEmpty()) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.multi_delete_skipped_format, deletableIds.size, protectedIds.size),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    exitMultiSelectMode()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** All selected already pinned -> unpin them; otherwise pin them all. */
    private fun bulkTogglePin() {
        if (!ensureCanEdit()) return
        val selected = allMemos.filter { it.id in selectedMemoIds }
        if (selected.isEmpty()) return
        val newPinned = !selected.all { it.pinned }
        lifecycleScope.launch {
            for (m in selected) {
                if (m.pinned != newPinned) memoRepo.setPinned(m.id, newPinned)
            }
            exitMultiSelectMode()
        }
    }

    private fun bulkChangeTag() {
        if (!ensureCanEdit()) return
        TagPickerBottomSheet.show(supportFragmentManager, currentTagId = null) { newTagId ->
            lifecycleScope.launch {
                val ids = selectedMemoIds.toList()
                for (id in ids) {
                    val m = memoRepo.getMemo(id) ?: continue
                    memoRepo.updateMemo(m.copy(tagId = newTagId))
                }
                exitMultiSelectMode()
            }
        }
    }

    private fun bulkToggleProtect() {
        if (!ensureCanEdit()) return
        val selected = allMemos.filter { it.id in selectedMemoIds }
        if (selected.isEmpty()) return
        val allProtected = selected.all { it.isProtected }
        val newProtected = !allProtected
        lifecycleScope.launch {
            for (m in selected) {
                if (m.isProtected != newProtected) {
                    memoRepo.updateMemo(m.copy(isProtected = newProtected))
                }
            }
            // モードは抜けず、アイコン状態だけ反転
            refreshProtectIcon()
        }
    }

    private fun bulkDuplicate() {
        if (!ensureCanEdit()) return
        val selected = allMemos.filter { it.id in selectedMemoIds }
        lifecycleScope.launch {
            for (memo in selected) {
                val newId = memoRepo.insertMemo(
                    memo.copy(
                        id = 0L,
                        sortOrder = null,
                        // A copy does not inherit the pin or the reminder (it would fire twice).
                        pinned = false,
                        remindAt = null,
                        createdAt = System.currentTimeMillis(),
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                if (memo.type == MemoType.CHECKLIST) {
                    val items = memoRepo.getChecklistItems(memo.id)
                    memoRepo.replaceChecklistItems(newId, items.map { it.copy(id = 0L, memoId = newId) })
                }
            }
            exitMultiSelectMode()
        }
    }

    private fun startCreate(type: MemoType, templateId: Long? = null) {
        if (!ensureCanEdit()) return
        val intent = when (type) {
            MemoType.TEXT -> Intent(this, EditMemoActivity::class.java)
            MemoType.CHECKLIST -> Intent(this, EditChecklistActivity::class.java)
        }
        if (templateId != null) intent.putExtra(EditMemoActivity.EXTRA_TEMPLATE_ID, templateId)
        // フィルタ中のタグがあればそのタグを初期値に
        (currentSelection as? TagFilterSelection.Specific)?.tagId?.let {
            intent.putExtra(EditMemoActivity.EXTRA_INITIAL_TAG_ID, it)
        }
        startActivity(intent)
    }
}
