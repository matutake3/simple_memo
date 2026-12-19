package jp.simplist.memo.search

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import jp.simplist.memo.R
import jp.simplist.memo.data.Memo
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.data.MemoType
import jp.simplist.memo.data.Tag
import jp.simplist.memo.data.TagRepository
import jp.simplist.memo.databinding.ActivitySearchBinding
import jp.simplist.memo.ui.EditChecklistActivity
import jp.simplist.memo.ui.EditMemoActivity
import jp.simplist.memo.ui.ThemedActivity
import jp.simplist.memo.ui.adapters.TagFilterRowBinder
import jp.simplist.memo.ui.adapters.TagFilterSelection
import jp.simplist.memo.ui.applySystemBarsInsets
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * インクリメンタルサーチ画面 (DESIGN_SPEC §7-D)。
 * - 入力 250ms debounce で検索発火 (IME コンポーズ対策、確定後の文字を主対象)。
 * - title / body / checklist item の text を部分一致 (大文字小文字区別なし)。
 * - 1.0.8〜: タグで絞り込める。「ゴミ箱も探す」でゴミ箱のメモも対象にできる
 *   (ゴミ箱のメモは開く前に「元に戻しますか」と尋ねる)。編集画面から戻ると結果を取り直す。
 */
class SearchActivity : ThemedActivity() {

    private lateinit var binding: ActivitySearchBinding
    private lateinit var adapter: SearchResultAdapter
    private lateinit var repo: MemoRepository
    private lateinit var tagBinder: TagFilterRowBinder

    private var debounceJob: Job? = null
    private var searchJob: Job? = null
    private var selection: TagFilterSelection = TagFilterSelection.All
    private var tags: List<Tag> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarsInsets()
        repo = MemoRepository.get(this)

        adapter = SearchResultAdapter { hit -> onHitClicked(hit) }
        binding.resultList.layoutManager = LinearLayoutManager(this)
        binding.resultList.adapter = adapter

        binding.backButton.setOnClickListener { finish() }
        binding.closeButton.setOnClickListener { finish() }
        binding.clearButton.setOnClickListener {
            binding.searchEdit.setText("")
            binding.searchEdit.requestFocus()
        }

        tagBinder = TagFilterRowBinder(
            container = binding.tagFilterRow,
            showAdd = false,
            onSelected = { sel ->
                selection = sel
                tagBinder.bind(tags, selection)
                runSearch()
            },
        )
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TagRepository.get(this@SearchActivity).observeAll().collect { list ->
                    tags = list
                    // 選んでいたタグが消えた時は「すべて」に戻す。
                    val sel = selection
                    if (sel is TagFilterSelection.Specific && list.none { it.id == sel.tagId }) {
                        selection = TagFilterSelection.All
                    }
                    tagBinder.bind(tags, selection)
                }
            }
        }

        binding.includeTrashCheck.setOnCheckedChangeListener { _, _ -> runSearch() }

        binding.searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                binding.clearButton.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                debounceJob?.cancel()
                debounceJob = lifecycleScope.launch {
                    delay(250)
                    runSearch()
                }
            }
        })
        binding.searchEdit.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        // 編集画面で内容を変えたり削除したりして戻ってきた時に、古い結果を見せない。
        runSearch()
    }

    private fun onHitClicked(hit: SearchHit) {
        if (!hit.inTrash) {
            openMemo(hit.memo)
            return
        }
        AlertDialog.Builder(this)
            .setMessage(R.string.search_restore_confirm)
            .setPositiveButton(R.string.action_restore) { _, _ ->
                lifecycleScope.launch {
                    repo.restoreFromTrash(hit.memo.id, src = "search")
                    openMemo(hit.memo)
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun openMemo(memo: Memo) {
        val intent = when (memo.type) {
            MemoType.TEXT -> Intent(this, EditMemoActivity::class.java)
            MemoType.CHECKLIST -> Intent(this, EditChecklistActivity::class.java)
        }.apply { putExtra(EditMemoActivity.EXTRA_MEMO_ID, memo.id) }
        startActivity(intent)
    }

    private fun runSearch() {
        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            val q = binding.searchEdit.text?.toString().orEmpty().trim()
            if (q.isEmpty()) {
                adapter.submitList(emptyList())
                binding.resultsCount.text = ""
                return@launch
            }
            val active = repo.getAllActive()
            val trash = if (binding.includeTrashCheck.isChecked) repo.getAllTrash() else emptyList()
            val candidates = (active + trash).filter { memo ->
                when (val sel = selection) {
                    TagFilterSelection.All, TagFilterSelection.Add -> true
                    TagFilterSelection.Untagged -> memo.tagId == null
                    is TagFilterSelection.Specific -> memo.tagId == sel.tagId
                }
            }
            val hits = mutableListOf<SearchHit>()
            for (memo in candidates) {
                val combined = buildString {
                    memo.title?.let { append(it).append('\n') }
                    memo.body?.let { append(it).append('\n') }
                    if (memo.type == MemoType.CHECKLIST) {
                        for (item in repo.getChecklistItems(memo.id)) {
                            append(item.text).append('\n')
                        }
                    }
                }
                val idx = combined.indexOf(q, ignoreCase = true)
                if (idx >= 0) {
                    hits.add(SearchHit(memo, combined, idx, q.length, inTrash = memo.deletedAt != null))
                }
            }
            adapter.submitList(hits)
            binding.resultsCount.text = getString(R.string.search_results_count, hits.size)
        }
    }
}
