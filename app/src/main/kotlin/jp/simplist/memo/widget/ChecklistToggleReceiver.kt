package jp.simplist.memo.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.ui.EditChecklistActivity
import jp.simplist.memo.ui.EditMemoActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * チェックリストウィジェットの項目タップで起動される BroadcastReceiver。
 *
 * fillInIntent で memoId / itemId を受け取り、DB を反転 → ウィジェット更新を依頼。
 * 行の右側 (テキストより右の空白) タップ時は EXTRA_OPEN を立てて受け取り、
 * チェック反転ではなく編集画面を開く。
 * 重要点 (SPEC §15.4):
 *   - トライアル切れでもチェック ON/OFF 操作は無料継続。買い物中に困らないように。
 *   - したがって TrialManager.canEditMemos() はチェックしない。
 */
class ChecklistToggleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TOGGLE) return
        val memoId = intent.getLongExtra(EXTRA_MEMO_ID, 0L)
        if (memoId <= 0L) return

        // 行の右側 (空白) タップ → チェック反転せず編集画面を開く。
        if (intent.getBooleanExtra(EXTRA_OPEN, false)) {
            val openIntent = Intent(context, EditChecklistActivity::class.java).apply {
                putExtra(EditMemoActivity.EXTRA_MEMO_ID, memoId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(openIntent)
            return
        }

        val itemId = intent.getLongExtra(EXTRA_ITEM_ID, 0L)
        if (itemId <= 0L) return

        val pendingResult = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                val repo = MemoRepository.get(context)
                val items = repo.getChecklistItems(memoId)
                val target = items.find { it.id == itemId } ?: return@launch
                // setItemChecked の中でウィジェット / 通知への broadcast を行う。
                repo.setItemChecked(itemId, !target.checked)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE = "jp.simplist.memo.widget.action.TOGGLE_CHECK"
        const val EXTRA_MEMO_ID = "memoId"
        const val EXTRA_ITEM_ID = "itemId"
        /** true なら行の右側タップ = 編集画面を開く (チェック反転しない)。 */
        const val EXTRA_OPEN = "open"
    }
}
