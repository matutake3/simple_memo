package jp.simplist.memo.ai

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import jp.simplist.memo.R
import jp.simplist.memo.share.SharedTextParser
import jp.simplist.memo.trial.TrialManager
import jp.simplist.memo.ui.EditChecklistActivity

/**
 * AI の回答 (クリップボード) をチェックリストに取り込む補助。
 *
 * 「プロンプトをコピー」した直後だけ [awaiting] を true にし、その後アプリに戻ってきたときに
 * クリップボードが複数行 (= AI の答え) なら取り込みを自動提案する。常時クリップボードを
 * 読むと無関係な内容で何度も尋ねてしまう / クリップボードアクセス通知が頻発するため、
 * 提案する期間をこのフラグで絞っている。
 */
object AiImport {

    /** プロンプトをコピーした直後だけ true。自動提案の対象期間を絞る。 */
    var awaiting = false

    /** 直近で提案 / 取り込み済みのクリップボード内容 (同一内容での再提案を防ぐ)。 */
    private var lastHandledText: String? = null

    fun readClipboardText(context: Context): String? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(context)?.toString()
    }

    fun copyPrompt(context: Context, prompt: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(android.content.ClipData.newPlainText("simple-memo-prompt", prompt))
        awaiting = true
        lastHandledText = null // 新しい答えを取り込めるようにリセット
    }

    /**
     * 自動提案。[awaiting] 中で、クリップボードが「直前にコピーしたプロンプト本体ではない」
     * 複数行テキストのときだけ、取り込み確認ダイアログを出す。
     */
    fun maybeOfferImport(activity: Activity, currentPromptText: String?) {
        if (!awaiting) return
        val text = readClipboardText(activity)?.takeIf { it.isNotBlank() } ?: return
        if (text == currentPromptText) return // まだプロンプトのまま (答えに置き換わっていない)
        if (text == lastHandledText) return
        if (!text.contains('\n')) return // 単一行は対象外
        val parsed = SharedTextParser.parse(text, null, assumeFirstLineTitle = true) ?: return
        lastHandledText = text // 一度提案したら同内容では再提案しない
        AlertDialog.Builder(activity)
            .setTitle(R.string.prompt_import_confirm_title)
            .setMessage(preview(parsed))
            .setPositiveButton(R.string.action_import) { _, _ -> startImport(activity, parsed) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** クリップボードを明示的に取り込む (ボタンからの手動実行)。取り込めなければ Toast。 */
    fun importFromClipboard(activity: Activity): Boolean {
        val text = readClipboardText(activity)
        val parsed = if (text != null) SharedTextParser.parse(text, null, assumeFirstLineTitle = true) else null
        if (parsed == null) {
            Toast.makeText(activity, R.string.prompt_import_none, Toast.LENGTH_SHORT).show()
            return false
        }
        lastHandledText = text
        startImport(activity, parsed)
        return true
    }

    private fun startImport(activity: Activity, parsed: SharedTextParser.Result) {
        if (!TrialManager.get().canCreateMemos()) {
            Toast.makeText(activity, R.string.trial_locked_message, Toast.LENGTH_LONG).show()
            return
        }
        awaiting = false
        val intent = Intent(activity, EditChecklistActivity::class.java).apply {
            putExtra(EditChecklistActivity.EXTRA_SHARED_TITLE, parsed.title)
            putStringArrayListExtra(
                EditChecklistActivity.EXTRA_SHARED_ITEMS,
                ArrayList(parsed.items),
            )
        }
        activity.startActivity(intent)
    }

    /** ダイアログ用プレビュー (タイトル + 先頭数件)。 */
    private fun preview(parsed: SharedTextParser.Result): String {
        val sb = StringBuilder()
        parsed.title?.let { sb.append(it).append('\n') }
        val shown = parsed.items.take(5)
        for (item in shown) sb.append("・").append(item).append('\n')
        val rest = parsed.items.size - shown.size
        if (rest > 0) sb.append("…他 ").append(rest).append(" 件")
        return sb.toString().trimEnd()
    }
}
