package jp.simplist.memo.data

import android.content.Context
import jp.simplist.memo.notification.ChecklistNotificationsManager
import jp.simplist.memo.reminder.ReminderScheduler
import jp.simplist.memo.widget.WidgetUpdater
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Memo / ChecklistItem の薄い Repository。DAO へのアクセスを singleton でまとめる。
 * Room DAO は Context 渡しで取得し、Application スコープで保持。
 *
 * 副作用:
 *   - 書き込み系メソッドは内容変更後に WidgetUpdater.notifyMemoChanged および
 *     ChecklistNotificationsManager.notifyMemoChanged を呼ぶ。
 *     ホーム画面ウィジェットとロック画面通知がアプリ内編集にリアルタイム追従する。
 */
class MemoRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val db = MemoDatabase.get(context)
    private val memoDao = db.memoDao()
    private val checklistDao = db.checklistDao()

    /** memo 内容変更を widget / 通知に伝える共通ヘルパ。 */
    private fun broadcastChange(memoId: Long) {
        WidgetUpdater.notifyMemoChanged(appContext, memoId)
        ChecklistNotificationsManager.notifyMemoChanged(appContext, memoId)
    }
    private fun broadcastDelete(memoId: Long) {
        WidgetUpdater.notifyMemoDeleted(appContext, memoId)
        ChecklistNotificationsManager.notifyMemoDeleted(appContext, memoId)
    }

    /**
     * DB 書き込み + ウィジェット/通知への broadcast を NonCancellable で囲む。
     *
     * 編集画面は debounce 保存に失敗した分を onPause で保存するが、その保存は
     * Activity の lifecycleScope で走るため、入力直後にホームへ抜けると
     * Activity 破棄でスコープがキャンセルされ、DB 保存後・broadcast 手前で中断し得る。
     * 結果「タイトルは保存されたのにウィジェットが更新されない」(実機 Pixel で再現) を招く。
     * 書き込みと broadcast を NonCancellable で一体化し、一度入ったら必ず完走させる。
     */
    private suspend fun <T> guarded(block: suspend () -> T): T =
        withContext(NonCancellable) { block() }

    /**
     * 項目が新規入力 / 更新されたら、その text が入力候補 blacklist にあれば自動で外す。
     * 「もう一度書いた = やっぱり使いたい」のシグナルとして、永久 block を回避する。
     */
    private fun unblacklistIfPresent(text: String) {
        AppSettings.get(appContext).clearFromSuggestionBlacklist(text)
    }

    fun observeActive(mode: ListSortMode): Flow<List<Memo>> = when (mode) {
        ListSortMode.UPDATED -> memoDao.observeByUpdated()
        ListSortMode.CREATED -> memoDao.observeByCreated()
        ListSortMode.TITLE -> memoDao.observeByTitle()
        ListSortMode.PRIORITY -> memoDao.observeByPriority()
        ListSortMode.CUSTOM -> memoDao.observeByCustom()
    }

    fun observeTrash(): Flow<List<Memo>> = memoDao.observeTrash()
    fun observeMemo(id: Long): Flow<Memo?> = memoDao.observeById(id)
    fun observeChecklistItems(memoId: Long): Flow<List<ChecklistItem>> =
        checklistDao.observeForMemo(memoId)

    suspend fun getMemo(id: Long): Memo? = memoDao.getById(id)
    suspend fun getAllActive(): List<Memo> = memoDao.getAllActive()
    suspend fun getChecklistItems(memoId: Long): List<ChecklistItem> =
        checklistDao.getForMemo(memoId)

    /** 全リスト横断で頻度順の項目テキスト (入力候補用)。 */
    suspend fun getFrequentChecklistTexts(limit: Int = 20): List<String> =
        checklistDao.getFrequentTexts(limit)

    suspend fun insertMemo(memo: Memo): Long = guarded {
        val id = memoDao.insert(memo)
        ReminderScheduler.sync(appContext, id, memo.remindAt)
        id
    }
    suspend fun updateMemo(memo: Memo) = guarded {
        memoDao.update(memo.copy(updatedAt = System.currentTimeMillis()))
        // Every whole-row write re-syncs the alarm, so the alarm can never
        // disagree with the remindAt column.
        ReminderScheduler.sync(appContext, memo.id, memo.remindAt)
        broadcastChange(memo.id)
    }
    suspend fun setPinned(id: Long, pinned: Boolean) = memoDao.setPinned(id, pinned)
    /** Called by ReminderReceiver after the notification was posted. */
    suspend fun clearReminder(id: Long) = memoDao.setRemindAt(id, null)
    suspend fun getMemosWithReminders(): List<Memo> = memoDao.getWithReminders()
    suspend fun getAllTrash(): List<Memo> = memoDao.getAllTrash()
    fun observeAllChecklistItems(): Flow<List<ChecklistItem>> = checklistDao.observeAll()
    suspend fun uncheckAllItems(memoId: Long) = guarded {
        checklistDao.uncheckAllFor(memoId)
        broadcastChange(memoId)
    }
    suspend fun moveToTrash(id: Long) = guarded {
        memoDao.moveToTrash(id)
        broadcastDelete(id)
    }
    suspend fun restoreFromTrash(id: Long) = guarded {
        memoDao.restore(id)
        broadcastChange(id)
    }
    suspend fun deletePermanently(id: Long) = guarded {
        memoDao.deletePermanently(id)
        broadcastDelete(id)
    }
    suspend fun purgeExpired(retentionMs: Long) {
        val threshold = System.currentTimeMillis() - retentionMs
        memoDao.purgeExpired(threshold)
        // purge した個別 id は分からないが、影響を受けたウィジェット / 通知は
        // 次の onUpdate (またはユーザー操作) で空状態を表示する。
    }
    suspend fun deleteAllTrash() = memoDao.deleteAllTrash()
    suspend fun restoreAllTrash() = memoDao.restoreAllTrash()
    suspend fun applyManualOrder(orderedIds: List<Long>) = memoDao.applyManualOrder(orderedIds)
    suspend fun clearManualOrders() = memoDao.clearSortOrders()
    suspend fun clearTagFromMemos(tagId: Long) = memoDao.clearTagFromMemos(tagId)

    suspend fun insertChecklistItem(item: ChecklistItem): Long = guarded {
        val id = checklistDao.insert(item)
        unblacklistIfPresent(item.text)
        broadcastChange(item.memoId)
        id
    }
    suspend fun insertChecklistItems(items: List<ChecklistItem>): List<Long> = guarded {
        val ids = checklistDao.insertAll(items)
        items.forEach { unblacklistIfPresent(it.text) }
        items.firstOrNull()?.let { broadcastChange(it.memoId) }
        ids
    }
    suspend fun updateChecklistItem(item: ChecklistItem) = guarded {
        checklistDao.update(item)
        unblacklistIfPresent(item.text)
        broadcastChange(item.memoId)
    }
    suspend fun deleteChecklistItem(id: Long) = guarded {
        val memoId = checklistDao.getMemoIdFor(id)
        checklistDao.deleteById(id)
        memoId?.let { broadcastChange(it) }
    }
    suspend fun deleteCheckedItems(memoId: Long) = guarded {
        checklistDao.deleteCheckedFor(memoId)
        broadcastChange(memoId)
    }
    suspend fun setChecklistItemText(id: Long, text: String) = guarded {
        checklistDao.setText(id, text)
        unblacklistIfPresent(text)
        checklistDao.getMemoIdFor(id)?.let { broadcastChange(it) }
    }
    suspend fun setItemChecked(id: Long, checked: Boolean) = guarded {
        checklistDao.setChecked(id, checked)
        // memoId はこの API のシグネチャに無いので逆引き。widget / 通知の即時反映に必要。
        checklistDao.getMemoIdFor(id)?.let { broadcastChange(it) }
    }
    suspend fun replaceChecklistItems(memoId: Long, items: List<ChecklistItem>) = guarded {
        checklistDao.replaceForMemo(memoId, items)
        items.forEach { unblacklistIfPresent(it.text) }
        broadcastChange(memoId)
    }
    suspend fun applyChecklistOrder(orderedIds: List<Long>) = guarded {
        checklistDao.applyOrder(orderedIds)
        orderedIds.firstOrNull()?.let { checklistDao.getMemoIdFor(it) }?.let { broadcastChange(it) }
    }

    companion object {
        @Volatile private var INSTANCE: MemoRepository? = null

        fun get(context: Context): MemoRepository = INSTANCE ?: synchronized(this) {
            INSTANCE ?: MemoRepository(context.applicationContext).also { INSTANCE = it }
        }
    }
}
