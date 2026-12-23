package jp.simplist.memo.backup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import jp.simplist.memo.data.AppSettings
import jp.simplist.memo.data.ChecklistItem
import jp.simplist.memo.data.Memo
import jp.simplist.memo.data.MemoDatabase
import jp.simplist.memo.data.MemoRepository
import jp.simplist.memo.data.MemoType
import jp.simplist.memo.data.Tag
import jp.simplist.memo.data.TagRepository
import jp.simplist.memo.data.Template
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 手動バックアップ・復元の中核 (SPEC §9)。
 * - JSON: メモ + チェック項目 + タグを完全に保持して書き出し / 読み込み。
 * - TXT:  人が読みやすい形式 (タイトル + 本文 / ☑/□ 項目)。エクスポート専用。
 *
 * 保存先は SAF (`ACTION_CREATE_DOCUMENT`) で取得した Uri、
 * 読み込み元も SAF (`ACTION_OPEN_DOCUMENT`) の Uri。
 */
class BackupManager(private val context: Context) {

    private val repo = MemoRepository.get(context)
    private val tagRepo = TagRepository.get(context)
    private val db = MemoDatabase.get(context)
    private val diag = jp.simplist.memo.diagnostic.DiagnosticLogger.get(context)

    /** 書き出した量。件数とバイト数だけ (中身は持たない)。 */
    data class ExportStats(val memos: Int, val items: Int, val tags: Int, val templates: Int, val bytes: Int)

    // === Export ===

    suspend fun exportJson(uri: Uri): ExportStats {
        val memos = db.memoDao().getAllActive()
        val tags = tagRepo.getAll()
        val itemsByMemo = mutableMapOf<Long, List<ChecklistItem>>()
        for (memo in memos) {
            if (memo.type == MemoType.CHECKLIST) {
                itemsByMemo[memo.id] = repo.getChecklistItems(memo.id)
            }
        }

        val templates = db.templateDao().getAll()
        val root = JSONObject().apply {
            put("schema", "simplist-memo")
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            put("tags", JSONArray().also {
                for (t in tags) {
                    it.put(JSONObject().apply {
                        put("id", t.id)
                        put("name", t.name)
                        put("color", t.color)
                        put("sortOrder", t.sortOrder)
                    })
                }
            })
            // 1.0.8: templates are part of the backup too (they used to be lost on a new phone).
            put("templates", JSONArray().also {
                for (t in templates) {
                    it.put(JSONObject().apply {
                        put("type", t.type.name)
                        put("name", t.name)
                        put("title", t.title)
                        put("body", t.body)
                        put("itemsCsv", t.itemsCsv)
                        put("isPreset", t.isPreset)
                        put("sortOrder", t.sortOrder)
                    })
                }
            })
            put("memos", JSONArray().also {
                for (m in memos) {
                    val o = JSONObject().apply {
                        put("id", m.id)
                        put("type", m.type.name)
                        put("title", m.title)
                        put("body", m.body)
                        put("color", m.color)
                        put("priority", m.priority)
                        put("tagId", m.tagId)
                        put("protected", m.isProtected)
                        put("sortOrder", m.sortOrder)
                        put("createdAt", m.createdAt)
                        put("updatedAt", m.updatedAt)
                        put("pinned", m.pinned)
                        put("remindAt", m.remindAt)
                    }
                    if (m.type == MemoType.CHECKLIST) {
                        val items = itemsByMemo[m.id].orEmpty()
                        o.put("items", JSONArray().also { arr ->
                            for (ci in items) {
                                arr.put(JSONObject().apply {
                                    put("text", ci.text)
                                    put("checked", ci.checked)
                                    put("sortOrder", ci.sortOrder)
                                })
                            }
                        })
                    }
                    it.put(o)
                }
            })
        }
        val bytes = root.toString(2).toByteArray(Charsets.UTF_8)
        // 1.0.8 までは開けなかった時に何も書かずに「成功」扱いだった。失敗として上へ返す。
        val os = context.contentResolver.openOutputStream(uri)
            ?: throw java.io.IOException("no output stream")
        os.use { it.write(bytes) }
        return ExportStats(memos.size, itemsByMemo.values.sumOf { it.size }, tags.size, templates.size, bytes.size)
    }

    suspend fun exportTxt(uri: Uri): ExportStats {
        val memos = db.memoDao().getAllActive()
        val sb = StringBuilder()
        for (memo in memos) {
            sb.append("===\n")
            memo.title?.takeIf { it.isNotBlank() }?.let { sb.append(it).append('\n') }
            when (memo.type) {
                MemoType.TEXT -> memo.body?.let { sb.append(it).append('\n') }
                MemoType.CHECKLIST -> {
                    val items = repo.getChecklistItems(memo.id)
                    for (it in items) {
                        sb.append(if (it.checked) "☑" else "□").append(' ').append(it.text).append('\n')
                    }
                }
            }
            sb.append('\n')
        }
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        val os = context.contentResolver.openOutputStream(uri)
            ?: throw java.io.IOException("no output stream")
        os.use { it.write(bytes) }
        return ExportStats(memos.size, 0, 0, 0, bytes.size)
    }

    // === Import ===

    /**
     * 設定済みのバックアップフォルダ (SAF Tree URI) に JSON を直接書く。
     * - ファイル名は simple_memo_yyyyMMdd_HHmm.json
     * - 既存の同名ファイルがあれば上書き
     * - 戻り値: 書き込みに成功したファイルの URI、失敗時 null
     */
    suspend fun exportJsonToTreeUri(treeUri: Uri, auto: Boolean = false): Uri? {
        val kind = if (auto) "auto" else "manual"
        // 失敗した時に「どこで」「なぜ」が 1 行で分かるように、null を返す所は全て理由付きで残す。
        // フォルダ名・ファイル名は書かない (利用者が付けた名前なので)。
        val perm = jp.simplist.memo.diagnostic.ReportState.folderPermission(context, treeUri.toString())
        diag.log("backup_start", "kind" to kind, "perm" to perm)
        val tree = DocumentFile.fromTreeUri(context, treeUri)
        if (tree == null) {
            diag.log("backup_fail", "kind" to kind, "reason" to "tree_null", "perm" to perm)
            return null
        }
        val exists = runCatching { tree.exists() }.getOrNull()
        val canWrite = runCatching { tree.canWrite() }.getOrNull()
        val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val filename = (if (auto) AUTO_PREFIX else MANUAL_PREFIX) + ts + ".json"
        // 同名既存ファイルがあれば削除 (上書き)
        val replaced = try {
            tree.findFile(filename)?.delete()
        } catch (e: Exception) {
            diag.logError("backup_fail", e, "kind" to kind, "reason" to "find_existing", "perm" to perm,
                "exists" to exists, "canWrite" to canWrite)
            throw e
        }
        val file = try {
            tree.createFile("application/json", filename)
        } catch (e: Exception) {
            diag.logError("backup_fail", e, "kind" to kind, "reason" to "create_threw", "perm" to perm,
                "exists" to exists, "canWrite" to canWrite)
            throw e
        }
        if (file == null) {
            diag.log("backup_fail", "kind" to kind, "reason" to "create_null", "perm" to perm,
                "exists" to exists, "canWrite" to canWrite)
            return null
        }
        return try {
            val stats = exportJson(file.uri)
            AppSettings.get(context).lastBackupAt = System.currentTimeMillis()
            var protect: String? = null
            val pruned = if (auto) {
                // 件数が大きく減っていなければ、この回を「守るバックアップ」にする。
                // 減っていたら前の守るバックアップを残したまま整理する (DB が作り直された後に
                // 少ない件数のファイルが毎日増えても、元のメモが入ったファイルは消えない)。
                val settings = AppSettings.get(context)
                if (isHealthyMemoCount(stats.memos, settings.autoBackupKeepMemos)) {
                    settings.autoBackupKeepName = filename
                    settings.autoBackupKeepMemos = stats.memos
                }
                protect = settings.autoBackupKeepName
                pruneAutoBackups(tree, protect)
            } else null
            diag.log("backup_done", "kind" to kind, "memos" to stats.memos, "items" to stats.items,
                "tags" to stats.tags, "templates" to stats.templates, "bytes" to stats.bytes,
                "replaced_same_name" to replaced, "pruned" to pruned,
                "kept_ref" to if (auto) (protect != filename) else null)
            file.uri
        } catch (e: Exception) {
            val cleaned = runCatching { file.delete() }.getOrNull()
            diag.logError("backup_fail", e, "kind" to kind, "reason" to "write", "perm" to perm,
                "partial_deleted" to cleaned)
            null
        }
    }

    /**
     * Keeps only the newest [AUTO_KEEP] automatic backups. Only files this app
     * wrote with [AUTO_PREFIX] are touched: manual exports and anything else
     * the user keeps in the folder are never deleted. (Through 1.0.7 the daily
     * backup added one file per day forever.)
     */
    /** @return "削除した数/対象の数" (失敗した分は差で分かる)。例外なら "err"。 */
    private fun pruneAutoBackups(tree: DocumentFile, protect: String?): String {
        return try {
            val autos = tree.listFiles()
                .filter { f ->
                    val n = f.name ?: return@filter false
                    f.isFile && n.startsWith(AUTO_PREFIX) && n.endsWith(".json")
                }
            val doomed = autoBackupsToDelete(autos.mapNotNull { it.name }, AUTO_KEEP, protect).toSet()
            val old = autos.filter { it.name in doomed }
            val deleted = old.count { runCatching { it.delete() }.getOrDefault(false) }
            "$deleted/${old.size} kept=${autos.size - old.size}"
        } catch (e: Exception) {
            // Pruning is best-effort; the backup itself already succeeded.
            diag.logError("backup_prune_err", e)
            "err"
        }
    }

    companion object {
        private const val MANUAL_PREFIX = "simple_memo_"
        private const val AUTO_PREFIX = "simple_memo_auto_"
        private const val AUTO_KEEP = 7

        /**
         * 前の守るバックアップ ([keptMemos] 件) と比べて、件数が半分未満に減っていないか。
         * 減っていなければ今回のファイルを新しい守るバックアップにする。
         */
        internal fun isHealthyMemoCount(memos: Int, keptMemos: Int): Boolean =
            memos * 2 >= keptMemos

        /** 新しい順に [keep] 個を残し、それより古い物を消す。[protect] の名前は古くても消さない。 */
        internal fun autoBackupsToDelete(names: List<String>, keep: Int, protect: String?): List<String> =
            names.sortedDescending().drop(keep).filter { it != protect }
    }

    enum class ImportMode { OVERWRITE, MERGE }

    /** 読み込みがどの段まで進んだか (read / parse / write / after_write / done)。失敗時の記録用。 */
    @Volatile var importStage: String = "-"
        private set

    private class ParsedTag(val oldId: Long, val name: String, val color: Int, val sortOrder: Int)
    private class ParsedItem(val text: String, val checked: Boolean, val sortOrder: Int)
    private class ParsedMemo(val memo: Memo, val oldTagId: Long?, val items: List<ParsedItem>)

    /**
     * JSON バックアップを読み込む。
     *
     * 順番が大事 (1.0.7 までの不具合):
     *   1. ファイルを最後まで読んで、このアプリのバックアップかどうかを調べ、全件をメモリ上に組み立てる。
     *      ここで 1 件でもおかしければ例外を投げ、DB には一切触らない。
     *   2. 消す・入れるを 1 つのトランザクションで行う。途中で失敗したら全部元に戻る。
     * 以前は「先に全メモ・ゴミ箱・タグを消してから読む」順で、別の JSON や壊れたファイルを
     * 選ぶと消えたまま何も戻らなかった。
     *
     * @throws IllegalArgumentException このアプリのバックアップではない / 壊れている
     */
    suspend fun importJson(uri: Uri, mode: ImportMode): Int {
        diag.log("import_start", "mode" to mode.name.lowercase())
        // どの段で止まったかを残す。例外は呼び出し側 (BackupActivity) が stage と一緒に記録する。
        importStage = "read"
        val text = context.contentResolver.openInputStream(uri)?.use {
            BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
        } ?: throw IllegalArgumentException("cannot open backup file")
        importStage = "parse"

        // --- 1. 読むだけ。DB には触らない ---
        val root = JSONObject(text)
        require(root.optString("schema") == "simplist-memo") { "not a Simple Memo backup" }
        val memosArr = root.optJSONArray("memos")
            ?: throw IllegalArgumentException("backup has no memos array")

        val parsedTags = mutableListOf<ParsedTag>()
        root.optJSONArray("tags")?.let { tagsArr ->
            for (i in 0 until tagsArr.length()) {
                val o = tagsArr.getJSONObject(i)
                parsedTags.add(
                    ParsedTag(
                        oldId = o.optLong("id", 0L),
                        name = o.getString("name"),
                        color = o.optInt("color", 14),
                        sortOrder = o.optInt("sortOrder", 0),
                    ),
                )
            }
        }

        // Absent in backups written before 1.0.8: then templates are left alone.
        val parsedTemplates: List<Template>? = root.optJSONArray("templates")?.let { arr ->
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Template(
                    type = MemoType.valueOf(o.getString("type")),
                    name = o.getString("name"),
                    title = if (o.isNull("title")) null else o.optString("title").takeIf { it.isNotEmpty() },
                    body = if (o.isNull("body")) null else o.optString("body").takeIf { it.isNotEmpty() },
                    itemsCsv = if (o.isNull("itemsCsv")) null else o.optString("itemsCsv").takeIf { it.isNotEmpty() },
                    isPreset = o.optBoolean("isPreset", false),
                    sortOrder = o.optInt("sortOrder", i),
                )
            }
        }
        val now = System.currentTimeMillis()

        val parsedMemos = mutableListOf<ParsedMemo>()
        for (i in 0 until memosArr.length()) {
            val o = memosArr.getJSONObject(i)
            val type = MemoType.valueOf(o.getString("type"))
            val items = mutableListOf<ParsedItem>()
            if (type == MemoType.CHECKLIST) {
                o.optJSONArray("items")?.let { arr ->
                    for (j in 0 until arr.length()) {
                        val io = arr.getJSONObject(j)
                        items.add(
                            ParsedItem(
                                text = io.getString("text"),
                                checked = io.optBoolean("checked", false),
                                sortOrder = io.optInt("sortOrder", j),
                            ),
                        )
                    }
                }
            }
            parsedMemos.add(
                ParsedMemo(
                    memo = Memo(
                        type = type,
                        title = if (o.isNull("title")) null else o.optString("title").takeIf { it.isNotEmpty() },
                        body = if (o.isNull("body")) null else o.optString("body").takeIf { it.isNotEmpty() },
                        color = o.optInt("color", 0),
                        priority = o.optInt("priority", 0),
                        isProtected = o.optBoolean("protected", false),
                        sortOrder = if (o.isNull("sortOrder")) null else o.optInt("sortOrder"),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                        pinned = o.optBoolean("pinned", false),
                        // A reminder whose time has passed would fire the moment it is restored.
                        remindAt = (if (o.isNull("remindAt")) null else o.optLong("remindAt"))
                            ?.takeIf { it > now },
                    ),
                    oldTagId = if (o.isNull("tagId")) null else o.optLong("tagId"),
                    items = items,
                ),
            )
        }

        diag.log("import_parsed", "chars" to text.length, "memos" to parsedMemos.size,
            "items" to parsedMemos.sumOf { it.items.size }, "tags" to parsedTags.size,
            "templates" to (parsedTemplates?.size ?: -1), "ver" to root.optInt("version", -1))
        importStage = "write"

        // --- 2. 書く。1 トランザクション ---
        val memoDao = db.memoDao()
        val tagDao = db.tagDao()
        val checklistDao = db.checklistDao()
        // 上書きで消えるメモの ID。通知を消すために先に控える。
        val removedIds = if (mode == ImportMode.OVERWRITE) {
            memoDao.getAllActive().map { it.id }
        } else {
            emptyList()
        }

        var delTrash = 0
        var delActive = 0
        var delTags = 0
        var delTemplates = 0
        var insTags = 0
        var insTemplates = 0
        db.withTransaction {
            if (mode == ImportMode.OVERWRITE) {
                delTrash = memoDao.deleteAllTrash()
                for (m in memoDao.getAllActive()) delActive += memoDao.deletePermanently(m.id)
                for (t in tagDao.getAll()) { tagDao.deleteById(t.id); delTags++ }
            }

            // タグ: 同じ名前のタグが既にあればそれを使う。「追加」のたびにタグが重複して
            // 上限 (10) を超えていたのを防ぐ。
            val existingByName = tagDao.getAll().associateBy { it.name }.toMutableMap()
            val tagIdMap = mutableMapOf<Long, Long>()
            for (t in parsedTags) {
                val existing = existingByName[t.name]
                val newId = existing?.id ?: tagDao.insert(
                    Tag(name = t.name, color = t.color, sortOrder = t.sortOrder),
                ).also { id ->
                    insTags++
                    existingByName[t.name] = Tag(id = id, name = t.name, color = t.color, sortOrder = t.sortOrder)
                }
                tagIdMap[t.oldId] = newId
            }

            if (parsedTemplates != null) {
                val templateDao = db.templateDao()
                if (mode == ImportMode.OVERWRITE) {
                    for (t in templateDao.getAll()) { templateDao.deleteById(t.id); delTemplates++ }
                    templateDao.insertAll(parsedTemplates)
                    insTemplates = parsedTemplates.size
                } else {
                    // MERGE: add only templates whose name is not there yet.
                    val names = templateDao.getAll().map { it.name }.toSet()
                    val toAdd = parsedTemplates.filter { it.name !in names }
                    templateDao.insertAll(toAdd)
                    insTemplates = toAdd.size
                }
            }

            for (pm in parsedMemos) {
                val newId = memoDao.insert(pm.memo.copy(tagId = pm.oldTagId?.let { tagIdMap[it] }))
                if (pm.items.isNotEmpty()) {
                    checklistDao.insertAll(
                        pm.items.map {
                            ChecklistItem(memoId = newId, text = it.text, checked = it.checked, sortOrder = it.sortOrder)
                        },
                    )
                }
            }
        }

        importStage = "after_write"
        diag.log("import_written", "mode" to mode.name.lowercase(),
            "del_active" to delActive, "del_trash" to delTrash, "del_tags" to delTags, "del_templates" to delTemplates,
            "ins_memos" to parsedMemos.size, "ins_tags" to insTags, "ins_templates" to insTemplates)

        // 上書きで無くなったメモを指しているウィジェットと通知を、古い表示のまま残さない。
        for (id in removedIds) {
            jp.simplist.memo.notification.ChecklistNotificationsManager.notifyMemoDeleted(context, id)
            jp.simplist.memo.reminder.ReminderScheduler.sync(context, id, null)
        }
        // The rows were written through the DAOs, so the alarms must be set here.
        jp.simplist.memo.reminder.ReminderScheduler.rescheduleAll(context)
        jp.simplist.memo.widget.WidgetUpdater.refreshAll(context)
        importStage = "done"
        return parsedMemos.size
    }
}
