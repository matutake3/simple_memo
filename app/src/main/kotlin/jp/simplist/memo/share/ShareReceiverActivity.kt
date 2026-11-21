package jp.simplist.memo.share

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import jp.simplist.memo.R
import jp.simplist.memo.trial.TrialManager
import jp.simplist.memo.ui.EditChecklistActivity

/**
 * 外部アプリ (Gemini / Keep / ブラウザ等) からの「共有」テキストをチェックリストとして
 * 取り込む入口。
 *
 * フロー:
 *   ACTION_SEND (text/plain) を受信
 *     → [SharedTextParser] で行を項目にパース
 *     → EditChecklistActivity に取り込み内容 (タイトル + 項目) を渡して開く
 *   ここでは DB に書き込まず、編集画面側の新規シード経路 (テンプレと同じ) で insert する。
 *   ユーザーは編集画面で内容を確認・修正してから保存できる。
 *
 * 自前の UI は持たない透過トランポリン。これにより EditChecklistActivity は
 * exported=false を維持できる (CLAUDE.md のセキュリティ方針)。
 * AppCompat テーマ制約を避けるため素の [Activity] を継承する (Toast のみで足りる)。
 */
class ShareReceiverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rawText = if (
            intent?.action == Intent.ACTION_SEND &&
            intent.type?.startsWith("text/") == true
        ) {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        } else {
            null
        }
        val subject = intent?.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()

        val parsed = SharedTextParser.parse(rawText, subject)
        if (parsed == null) {
            Toast.makeText(this, R.string.share_empty, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 共有から初めてアプリを使う人もいるので、ここでも無料期間の時計を始める。
        TrialManager.get().startIfNeeded()

        // トライアル切れ後は新規作成不可。閲覧・共有は無料継続だが取り込み (= 作成) は弾く。
        if (!TrialManager.get().canCreateMemos()) {
            Toast.makeText(this, R.string.trial_locked_message, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val next = Intent(this, EditChecklistActivity::class.java).apply {
            putExtra(EditChecklistActivity.EXTRA_SHARED_TITLE, parsed.title)
            putStringArrayListExtra(
                EditChecklistActivity.EXTRA_SHARED_ITEMS,
                ArrayList(parsed.items),
            )
        }
        startActivity(next)
        finish()
    }
}
