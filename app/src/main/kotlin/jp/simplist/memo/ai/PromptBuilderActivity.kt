package jp.simplist.memo.ai

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.res.ResourcesCompat
import jp.simplist.memo.R
import jp.simplist.memo.databinding.ActivityPromptBuilderBinding
import jp.simplist.memo.ui.ThemedActivity
import jp.simplist.memo.ui.applySystemBarsInsets

/**
 * AI でリストを作るための「プロンプト下書き」画面。
 *
 * 流れ:
 *   1. テンプレ (プリセット or 自作) を選ぶ → 本文を穴埋め編集
 *   2. 「プロンプトをコピー」→ Gemini 等に貼り付け
 *   3. 返ってきた答えをコピーしてこの画面に戻る → 「取り込みますか？」が自動表示
 *      (出ない場合は「クリップボードから取り込む」ボタンで手動取り込み)
 *
 * プロンプトに出力ルールを埋め込んである ([PromptPresets]) ため、答えはノイズの少ない
 * 「1行目=タイトル / 以降=1項目」形式で返り、そのままチェックリストになる。
 *
 * テンプレは「プリセット (固定)」＋「自作 ([PromptTemplateStore] に保存)」。
 * 「＋ 追加」チップで自作テンプレを追加、自作チップ長押しで編集・削除。
 */
class PromptBuilderActivity : ThemedActivity() {

    private lateinit var binding: ActivityPromptBuilderBinding
    private var selectedKey: String = PromptPresets.ALL.first().key

    /** チップ 1 個分のモデル。プリセットと自作を同じ土俵で扱う。 */
    private data class ChipModel(
        val key: String,
        val label: String,
        val prompt: String,
        val user: UserPromptTemplate?,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPromptBuilderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarsInsets()

        binding.backButton.setOnClickListener { finish() }

        buildChips()
        loadPromptForSelected()

        binding.copyButton.setOnClickListener {
            val text = binding.promptEdit.text?.toString().orEmpty()
            if (text.isBlank()) return@setOnClickListener
            AiImport.copyPrompt(this, text)
            Toast.makeText(this, R.string.prompt_builder_copied, Toast.LENGTH_LONG).show()
        }

        binding.importButton.setOnClickListener {
            AiImport.importFromClipboard(this)
        }
    }

    override fun onResume() {
        super.onResume()
        // Gemini から戻ってきたら、クリップボードの答えを取り込み提案する。
        AiImport.maybeOfferImport(this, currentPromptText = binding.promptEdit.text?.toString())
    }

    // === テンプレ (チップ) ===

    /** プリセット + 自作テンプレ を並べたモデル一覧。 */
    private fun currentModels(): List<ChipModel> =
        PromptPresets.ALL.map { ChipModel(it.key, it.label, it.prompt, null) } +
            PromptTemplateStore.load(this).map { ChipModel(USER_PREFIX + it.id, it.label, it.prompt, it) }

    private fun buildChips() {
        binding.presetGroup.removeAllViews()
        val models = currentModels()
        if (models.none { it.key == selectedKey }) selectedKey = models.first().key
        for (m in models) {
            binding.presetGroup.addView(
                makeChip(
                    label = m.label,
                    selected = m.key == selectedKey,
                    onClick = {
                        if (m.key != selectedKey) {
                            selectedKey = m.key
                            buildChips()
                            loadPromptForSelected()
                        }
                    },
                    // 自作テンプレは長押しで編集・削除
                    onLongClick = if (m.user != null) ({ showEditDialog(m.user) }) else null,
                ),
            )
        }
        binding.presetGroup.addView(
            makeChip(
                label = getString(R.string.prompt_tpl_add_chip),
                selected = false,
                onClick = { showEditDialog(null) },
                onLongClick = null,
            ),
        )
    }

    private fun loadPromptForSelected() {
        val prompt = currentModels().firstOrNull { it.key == selectedKey }?.prompt
            ?: PromptPresets.ALL.first().prompt
        binding.promptEdit.setText(prompt)
        binding.promptEdit.setSelection(0) // 先頭表示 (穴埋め部分が見える)
    }

    /** 選択中だけ濃色 (selected) チップ、それ以外は淡色 (unselected) チップにする。 */
    private fun makeChip(
        label: String,
        selected: Boolean,
        onClick: () -> Unit,
        onLongClick: (() -> Unit)?,
    ): TextView {
        val density = resources.displayMetrics.density
        val padH = (14f * density).toInt()
        val height = (36f * density).toInt()

        val tv = android.util.TypedValue()
        theme.resolveAttribute(
            if (selected) R.attr.bgChipFilterSelected else R.attr.bgChipFilterUnselected,
            tv,
            true,
        )
        // タグフィルタと同じ配色規約: selected 背景は白系フィルなので文字は濃色 (ink)。
        // スタイリッシュ時のみ selected 背景が ink なので白文字 (paper_stylish)。
        val isStylish = jp.simplist.memo.data.AppSettings.get(this).styleMode ==
            jp.simplist.memo.data.StyleMode.STYLISH
        val textColorRes = when {
            selected && isStylish -> R.color.paper_stylish
            selected -> R.color.ink
            else -> R.color.ink_secondary
        }
        return TextView(this).apply {
            text = label
            setTextColor(getColor(textColorRes))
            textSize = 13f
            typeface = ResourcesCompat.getFont(this@PromptBuilderActivity, R.font.inter_medium)
            gravity = Gravity.CENTER
            setPadding(padH, 0, padH, 0)
            if (tv.resourceId != 0) setBackgroundResource(tv.resourceId)
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height)
            setOnClickListener { onClick() }
            if (onLongClick != null) setOnLongClickListener { onLongClick(); true }
        }
    }

    // === 自作テンプレの追加 / 編集 / 削除 ===

    /** existing == null なら追加 (現在の本文を引き継ぐ)、それ以外は編集 (削除ボタン付き)。 */
    private fun showEditDialog(existing: UserPromptTemplate?) {
        val view = layoutInflater.inflate(R.layout.dialog_prompt_edit, null)
        val labelInput = view.findViewById<EditText>(R.id.labelInput)
        val promptInput = view.findViewById<EditText>(R.id.promptInput)
        promptInput.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        if (existing != null) {
            labelInput.setText(existing.label)
            promptInput.setText(existing.prompt)
        } else {
            // 追加時は、今編集中の本文をそのまま保存できるよう引き継ぐ。
            promptInput.setText(binding.promptEdit.text?.toString().orEmpty())
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) R.string.prompt_tpl_add_title else R.string.prompt_tpl_edit_title)
            .setView(view)
            .setPositiveButton(R.string.action_save, null)
            .setNegativeButton(R.string.action_cancel, null)
        if (existing != null) builder.setNeutralButton(R.string.action_delete, null)
        val dialog = builder.create()
        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val label = labelInput.text?.toString()?.trim().orEmpty()
            val prompt = promptInput.text?.toString()?.trim().orEmpty()
            if (label.isEmpty()) {
                Toast.makeText(this, R.string.prompt_tpl_name_required, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (prompt.isEmpty()) {
                Toast.makeText(this, R.string.prompt_tpl_body_required, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val saved = if (existing == null) {
                PromptTemplateStore.add(this, label, prompt)
            } else {
                PromptTemplateStore.update(this, existing.id, label, prompt)
                existing.copy(label = label, prompt = prompt)
            }
            selectedKey = USER_PREFIX + saved.id
            buildChips()
            loadPromptForSelected()
            dialog.dismiss()
        }

        if (existing != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                AlertDialog.Builder(this)
                    .setMessage(getString(R.string.prompt_tpl_delete_confirm, existing.label))
                    .setPositiveButton(R.string.action_delete) { _, _ ->
                        PromptTemplateStore.delete(this, existing.id)
                        if (selectedKey == USER_PREFIX + existing.id) {
                            selectedKey = PromptPresets.ALL.first().key
                        }
                        buildChips()
                        loadPromptForSelected()
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            }
        }
    }

    companion object {
        /** 自作テンプレの selectedKey 接頭辞 (プリセット key との衝突回避)。 */
        private const val USER_PREFIX = "u:"
    }
}
