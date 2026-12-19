package jp.simplist.memo.diagnostic

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import jp.simplist.memo.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 不具合報告用のオンデバイス・イベントログ (Simple Alarm の DiagnosticLogger を移植)。
 *
 * 報告は匿名で 1 通きり。送った人に聞き返せないので、ログだけで
 * 「流れのどこで」「なぜ」止まったかが分かるように、各経路の入口と結果を対で残す
 * (`save_req` / `save_done`、`backup_start` / `backup_done` など)。
 *
 * ## 書かないもの ★
 * メモの本文・タイトル・タグ名・テンプレート名・ファイル名・フォルダ名は一切書かない。
 * 書いてよいのは ID・件数・文字数・真偽値・例外のクラス名とスタックの行番号だけ。
 * 例外の message は使った値 (ファイル名など) を含み得るので書かない。
 *
 * ## 速度
 * 保存は入力の 500ms ごとに走るので、毎回 1,000 件超の JSON を作り直して書くと
 * 主スレッドが重くなる。メモリ上に保持し、書き出しは専用スレッドにまとめる。
 * 強制終了の直前 (未捕捉例外) だけは [flushNow] で同期的に commit する。
 *
 * INTERNET 権限は使わない。報告はクリップボード + ブラウザに任せる ([ReportSender])。
 */
class DiagnosticLogger private constructor(context: Context) {

    private val appCtx = context.applicationContext
    private val prefs: SharedPreferences =
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val lock = Any()
    /**
     * Oldest first. Loaded lazily on first use. 2 本に分ける:
     * 入力のたびに出る行 ([isFrequentEvent]) は [noise]、それ以外 (削除・バックアップ・
     * 例外・起動・強制停止) は [events]。1 本だと長く書いた日に保存の行が削除の行を
     * 押し出し、「昨日消えた」の証拠がリング自体から消えていた。
     */
    private var events: ArrayDeque<JSONObject>? = null
    private var noise: ArrayDeque<JSONObject>? = null
    /**
     * 書いた順の通し番号。2 本を混ぜる時に時刻ではなくこれで並べる
     * (端末の時計を変えると時刻順では前後が入れ替わる)。
     */
    private var nextSeq = 0L
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "diag-writer").apply { isDaemon = true } }
    private val writePending = AtomicBoolean(false)

    fun log(event: String, vararg details: Pair<String, Any?>) {
        val now = System.currentTimeMillis()
        val entry = JSONObject()
        runCatching {
            entry.put("t", now)
            entry.put("e", event)
            details.forEach { (k, v) -> entry.put(k, v?.toString() ?: "null") }
        }
        synchronized(lock) {
            ensureLoaded()
            runCatching { entry.put("q", nextSeq++) }
            val buf = if (isFrequentEvent(event, entry.optString("reason"))) noise!! else events!!
            buf.addLast(entry)
            while (buf.size > MAX_PER_RING) buf.removeFirst()
        }
        scheduleWrite()
    }

    /** 例外を 1 行にする。message は書かない (ファイル名などが入り得る)。 */
    fun logError(event: String, t: Throwable, vararg details: Pair<String, Any?>) {
        log(event, *details, "err" to t.javaClass.name, "at" to topFrames(t, 3),
            "cause" to t.cause?.let { "${it.javaClass.simpleName}@${topFrames(it, 1)}" })
    }

    /**
     * プロセス起動のマーカー。前回のイベントからの間隔と、OS が記録した前回の終わり方
     * (強制停止 / メモリ不足 / クラッシュ) を残す。
     */
    fun logProcessStart() {
        recoverCrashSlot()
        val lastTs = prefs.getLong(KEY_LAST_TS, 0L)
        val now = System.currentTimeMillis()
        val seenUpTo = prefs.getLong(KEY_EXIT_SEEN, 0L)
        val exits = ExitReasons.exitsSince(appCtx, seenUpTo)
        for (e in exits.asReversed()) {
            log("prev_exit", "at" to stamp(e.timestamp), "reason" to e.reason, "imp" to e.importance, "desc" to e.description)
        }
        exits.firstOrNull()?.let { prefs.edit().putLong(KEY_EXIT_SEEN, it.timestamp).apply() }
        log(
            "process_create",
            "gap_ms" to if (lastTs > 0L && now > lastTs) now - lastTs else null,
            "start" to ExitReasons.currentStart(appCtx),
            "ver" to BuildConfig.VERSION_CODE,
            "boot_at" to stamp(now - SystemClock.elapsedRealtime()),
            "free_mb" to freeMb(),
        )
    }

    /** アプリのデータ領域の空き (MB)。容量不足で保存・起動が失敗した時の決め手。 */
    fun freeMb(): Long? = runCatching { appCtx.filesDir.usableSpace / (1024 * 1024) }.getOrNull()

    // --- crash slot ---------------------------------------------------------------
    // 容量が 0 になると SharedPreferences は新しいファイルを書けず、クラッシュの行が
    // 残らなかった (12-19 実測: 空き 0 で WorkManager の DB が開けず起動のたびに
    // 強制終了したが、報告には desc=crash が並ぶだけで原因が無かった)。
    // そこで、空きがある時に中身をゼロで埋めた固定長ファイルを確保しておき、
    // クラッシュ時はその場所を上書きする (新しいブロックを要らない)。次の起動で読み戻す。

    private val slotFile get() = java.io.File(appCtx.noBackupFilesDir, "crash_slot.bin")

    private fun prepareSlot() {
        runCatching {
            val f = slotFile
            if (f.length() == SLOT_SIZE.toLong()) return
            java.io.FileOutputStream(f).use { os ->
                os.write(ByteArray(SLOT_SIZE))
                os.fd.sync()
            }
        }
    }

    private fun writeSlot(entry: JSONObject) {
        runCatching {
            val f = slotFile
            if (f.length() != SLOT_SIZE.toLong()) return
            val bytes = entry.toString().toByteArray(Charsets.UTF_8)
            val buf = ByteArray(SLOT_SIZE)
            System.arraycopy(bytes, 0, buf, 0, minOf(bytes.size, SLOT_SIZE - 1))
            java.io.RandomAccessFile(f, "rw").use { raf ->
                raf.seek(0)
                raf.write(buf)
                raf.fd.sync()
            }
        }
    }

    /** 前のプロセスが強制終了した時に slot だけに残った行を、ログへ戻す。 */
    private fun recoverCrashSlot() {
        runCatching {
            val f = slotFile
            if (f.length() == SLOT_SIZE.toLong()) {
                val raw = f.readBytes()
                val len = raw.indexOfFirst { it == 0.toByte() }.let { if (it < 0) raw.size else it }
                if (len > 0) {
                    val entry = JSONObject(String(raw, 0, len, Charsets.UTF_8))
                    val t = entry.optLong("t", -1L)
                    val already = synchronized(lock) {
                        ensureLoaded()
                        events!!.any { it.optLong("t", -2L) == t && it.optString("e") == "crash" }
                    }
                    if (!already) {
                        entry.put("via", "slot")
                        synchronized(lock) {
                            val ev = events!!
                            // 強制終了したプロセスの通し番号は保存できていないことがあるので、今の番号を振って
                            // この起動の最初の行として置く (prev_exit・process_create より前)。
                            entry.put("q", nextSeq++)
                            ev.addLast(entry)
                            while (ev.size > MAX_PER_RING) ev.removeFirst()
                        }
                        scheduleWrite()
                    }
                }
                java.io.RandomAccessFile(f, "rw").use { raf -> raf.seek(0); raf.write(ByteArray(SLOT_SIZE)) }
            }
        }
        prepareSlot()
    }

    /**
     * 未捕捉例外を記録してから元のハンドラへ渡す。apply() ではプロセスと一緒に
     * 消えるので、ここだけ同期 commit。
     */
    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                val entry = JSONObject().apply {
                    put("t", System.currentTimeMillis())
                    put("e", "crash")
                    put("q", synchronized(lock) { ensureLoaded(); nextSeq++ })
                    put("thread", thread.name)
                    put("err", e.javaClass.name)
                    put("at", topFrames(e, 6))
                    e.cause?.let { put("cause", "${it.javaClass.name}@${topFrames(it, 3)}") }
                    freeMb()?.let { put("free_mb", it) }
                }
                // 先に slot へ (容量 0 でも残る)。通常の保存はその後。
                writeSlot(entry)
                synchronized(lock) {
                    ensureLoaded()
                    events!!.addLast(entry)
                    while (events!!.size > MAX_PER_RING) events!!.removeFirst()
                }
                flushNow()
            }
            previous?.uncaughtException(thread, e)
        }
    }

    /** Entries with their timestamps, oldest first. */
    fun entries(): List<Pair<Long, String>> {
        val snapshot = synchronized(lock) { ensureLoaded(); events!!.toList() + noise!!.toList() }
        // 2 本を書いた順に混ぜる。
        return snapshot.sortedWith(ORDER).map { it.optLong("t", 0L) to format(it) }
    }

    fun clear() {
        synchronized(lock) { ensureLoaded(); events!!.clear(); noise!!.clear() }
        scheduleWrite()
    }

    /** 同期書き出し。強制終了の直前用。 */
    fun flushNow() {
        val (ev, no) = serialize()
        prefs.edit().putString(KEY_LOG, ev).putString(KEY_NOISE, no)
            .putLong(KEY_LAST_TS, System.currentTimeMillis()).commit()
    }

    private fun scheduleWrite() {
        if (!writePending.compareAndSet(false, true)) return
        writer.execute {
            writePending.set(false)
            runCatching {
                val (ev, no) = serialize()
                prefs.edit().putString(KEY_LOG, ev).putString(KEY_NOISE, no)
                    .putLong(KEY_LAST_TS, System.currentTimeMillis()).apply()
            }
        }
    }

    private fun serialize(): Pair<String, String> {
        val (ev, no) = synchronized(lock) { ensureLoaded(); events!!.toList() to noise!!.toList() }
        fun json(list: List<JSONObject>) = JSONArray().also { arr -> list.forEach { arr.put(it) } }.toString()
        return json(ev) to json(no)
    }

    /** 保存済みの 2 本を読む。以前のバージョン (1 本だけ) の分も種類で振り分け直す。 */
    private fun ensureLoaded() {
        if (events != null) return
        val all = ArrayList<JSONObject>()
        for (key in arrayOf(KEY_LOG, KEY_NOISE)) {
            val s = prefs.getString(key, null) ?: continue
            runCatching {
                val arr = JSONArray(s)
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { all.add(it) }
            }
        }
        all.sortWith(ORDER)
        nextSeq = (all.maxOfOrNull { it.optLong("q", -1L) } ?: -1L) + 1
        val ev = ArrayDeque<JSONObject>()
        val no = ArrayDeque<JSONObject>()
        for (o in all) {
            (if (isFrequentEvent(o.optString("e"), o.optString("reason"))) no else ev).addLast(o)
        }
        while (ev.size > MAX_PER_RING) ev.removeFirst()
        while (no.size > MAX_PER_RING) no.removeFirst()
        events = ev
        noise = no
    }

    private fun format(entry: JSONObject): String {
        val ts = synchronized(formatter) { formatter.format(Date(entry.optLong("t", 0L))) }
        val parts = mutableListOf<String>()
        val keys = entry.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == "t" || k == "e" || k == "q") continue
            val v = entry.optString(k)
            if (v == "null") continue
            parts.add("$k=$v")
        }
        return "[$ts] ${entry.optString("e", "?")}" + if (parts.isEmpty()) "" else " " + parts.joinToString(" ")
    }

    companion object {
        private const val PREFS = "memo_diag"
        private const val KEY_LOG = "log"
        private const val KEY_NOISE = "log_noise"
        private const val SLOT_SIZE = 4096

        /** 通し番号順。番号の無い行 (以前のバージョンで書いた分) は先頭側に時刻順で並べる。 */
        private val ORDER = compareBy<JSONObject>({ it.optLong("q", -1L) }, { it.optLong("t", 0L) })
        private const val KEY_LAST_TS = "last_ts"
        private const val KEY_EXIT_SEEN = "exit_seen_ts"

        /**
         * 1 本あたりの上限 (2 本で計 2,500 件)。保存は入力中 500ms ごとに 2〜3 行出るが、
         * noise 側に入るので削除・バックアップの行は押し出さない。
         * 報告に載るのは [REPORT_BUDGET_CHARS] に収まる分だけ (events 側が優先)。
         */
        private const val MAX_PER_RING = 1250

        /** 入力のたびに出る行。数が多く、1 行あたりの情報は少ない。 */
        fun isFrequentEvent(event: String, reason: String?): Boolean = when (event) {
            "save_req", "save_done", "edit_open", "edit_dirty", "items_insert", "item_delete" -> true
            "save_skip" -> reason == "unchanged"
            else -> false
        }

        /** morphyca.com の投稿フォームは 50,000 字。利用者が書く分を残す。 */
        const val REPORT_BUDGET_CHARS = 45_000

        private val formatter = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
        private val shortFormatter = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

        fun stamp(epochMs: Long): String =
            if (epochMs <= 0L) "-" else synchronized(shortFormatter) { shortFormatter.format(Date(epochMs)) }

        /** `Class.method:line` を最大 [n] 個。このアプリの行も優先して拾う。 */
        fun topFrames(t: Throwable, n: Int): String {
            val frames = t.stackTrace
            val ours = frames.filter { it.className.startsWith("jp.simplist.memo") }
            val picked = (frames.take(n) + ours.take(n)).distinct().take(n + 2)
            return picked.joinToString(">") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        }

        fun deviceLine(): String =
            "device: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})"

        @Volatile private var INSTANCE: DiagnosticLogger? = null

        /** App.onCreate で作った後なら返す。Context の無い所 (Room のマイグレーション) 用。 */
        fun peek(): DiagnosticLogger? = INSTANCE

        fun get(context: Context): DiagnosticLogger =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: DiagnosticLogger(context).also { INSTANCE = it }
            }
    }
}
