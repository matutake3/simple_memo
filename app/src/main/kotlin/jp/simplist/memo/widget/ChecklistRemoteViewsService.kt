package jp.simplist.memo.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import jp.simplist.memo.R
import jp.simplist.memo.data.ChecklistItem
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.util.MemoColorUtils
import kotlinx.coroutines.runBlocking

/**
 * チェックリストウィジェットの ListView 用 RemoteViewsService。
 *
 * Intent 経由で memoId を受け取り、その memo の項目を順次 RemoteViews として返す。
 * 各項目のタップ用 fillInIntent には memoId / itemId を入れて、
 * Provider 側でセットした PendingIntentTemplate (ChecklistToggleReceiver) と組み合わさる。
 */
class ChecklistRemoteViewsService : RemoteViewsService() {

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val memoId = intent.getLongExtra(EXTRA_MEMO_ID, 0L)
        return Factory(WidgetUpdater.lightContext(applicationContext), memoId)
    }

    private class Factory(
        private val context: Context,
        private val memoId: Long,
    ) : RemoteViewsFactory {

        private var items: List<ChecklistItem> = emptyList()
        /** チェックボックスの tint 色。メモ色から導出 (色なしはインク系)。reload で更新。 */
        private var checkboxTint: Int = context.getColor(R.color.widget_ink_secondary)

        override fun onCreate() { reload() }

        override fun onDataSetChanged() { reload() }

        private fun reload() {
            if (memoId <= 0L) {
                items = emptyList(); return
            }
            val repo = MemoRepository.get(context)
            // チェック済みは下段に並べる仕様 (アプリ内 EditChecklist と同じソート)
            items = runBlocking { repo.getChecklistItems(memoId) }
                .sortedWith(compareBy({ it.checked }, { it.sortOrder }))
            // チェックボックス色: アプリ内編集画面と同じ darkenForOnSurface でメモ色に追従。
            // 色なし (0) は背景がほぼ白でチェックボックスが埋もれるため、インク系で塗る。
            val color = runBlocking { repo.getMemo(memoId) }?.color ?: 0
            checkboxTint = if (color == 0) {
                context.getColor(R.color.widget_ink_secondary)
            } else {
                MemoColorUtils.darkenForOnSurface(MemoColorUtils.resolve(context, color))
            }
        }

        override fun onDestroy() { items = emptyList() }

        override fun getCount(): Int = items.size

        override fun getViewAt(position: Int): RemoteViews {
            // 項目が減った直後にホーム画面が古い件数で取りに来た時は、空の行を返す
            // (getLoadingView は null なので !! にすると強制終了する)。
            val item = items.getOrNull(position)
                ?: return RemoteViews(context.packageName, R.layout.widget_checklist_item)
            val views = RemoteViews(context.packageName, R.layout.widget_checklist_item)
            // 完了項目はテキストに打ち消し線 + 淡色。RemoteViews は CharSequence を受けるので
            // Spannable で StrikethroughSpan を載せて渡す。
            val text = if (item.checked) {
                SpannableString(item.text).apply {
                    setSpan(StrikethroughSpan(), 0, item.text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else {
                item.text
            }
            views.setTextViewText(R.id.itemText, text)
            views.setImageViewResource(
                R.id.itemCheck,
                if (item.checked) R.drawable.ic_check_box_filled else R.drawable.ic_check_box,
            )
            // 白固定アイコンをメモ色由来の濃色で tint (SRC_ATOP)。色なしでも見えるように。
            views.setInt(R.id.itemCheck, "setColorFilter", checkboxTint)
            views.setTextColor(
                R.id.itemText,
                context.getColor(if (item.checked) R.color.widget_graphite_dim else R.color.widget_ink),
            )
            // チェックボックス + テキスト = チェック反転。
            val toggleFillIn = Intent().apply {
                putExtra(ChecklistToggleReceiver.EXTRA_MEMO_ID, item.memoId)
                putExtra(ChecklistToggleReceiver.EXTRA_ITEM_ID, item.id)
            }
            views.setOnClickFillInIntent(R.id.itemCheck, toggleFillIn)
            views.setOnClickFillInIntent(R.id.itemText, toggleFillIn)
            // 行の右側 (テキストより右の空白 = itemRoot 領域) = 編集画面を開く。
            val openFillIn = Intent().apply {
                putExtra(ChecklistToggleReceiver.EXTRA_MEMO_ID, item.memoId)
                putExtra(ChecklistToggleReceiver.EXTRA_OPEN, true)
            }
            views.setOnClickFillInIntent(R.id.itemRoot, openFillIn)
            return views
        }

        override fun getLoadingView(): RemoteViews? = null
        override fun getViewTypeCount(): Int = 1
        override fun getItemId(position: Int): Long =
            items.getOrNull(position)?.id ?: position.toLong()
        override fun hasStableIds(): Boolean = true
    }

    companion object {
        const val EXTRA_MEMO_ID = "widget_memo_id"
    }
}
