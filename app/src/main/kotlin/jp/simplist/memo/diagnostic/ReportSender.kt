package jp.simplist.memo.diagnostic

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import jp.simplist.memo.BuildConfig
import jp.simplist.memo.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 設定の「不具合を報告」。報告文を作ってクリップボードへ入れ、morphyca.com の
 * 投稿フォームをブラウザで開く (Simple Ad Blocker の openFeedbackPage と同じ流れ)。
 *
 * アプリ自身は何も送らない (INTERNET 権限なし)。利用者が貼り付けて送るかを決める。
 *
 * ## 報告は匿名で 1 通きり ★
 * 聞き返せないので、この 1 通で「どこで」「なぜ」が決まるように作る:
 *   - state: 今の件数・DB・バックアップ先の権限・無料期間・電池の制限
 *   - os exits / starts: OS が記録したプロセスの終わり方 (強制停止・クラッシュ・メモリ不足)
 *   - log: 保存・削除・バックアップ・読み込みの各段の入口と結果
 * フォームの上限 (50,000 字) に収めるため、ログは「入力のたびに出る行」より
 * 「削除・バックアップ・例外」の行を先に残す。
 *
 * メモの本文・タイトル・タグ名はどこにも含まれない (ログに書いていないので経路が無い)。
 */
object ReportSender {

    /** @return false when no browser could be opened (the clipboard is still filled). */
    suspend fun share(context: Context): Boolean {
        val body = withContext(Dispatchers.IO) { build(context) }
        DiagnosticLogger.get(context).log("report_copied", "chars" to body.length)
        if (BuildConfig.DEBUG) {
            android.util.Log.i("MemoReport", "payload: ${body.length} chars")
            body.lineSequence().forEach { android.util.Log.i("MemoReport", it) }
        }
        // ブラウザがフォーカスを奪う前にクリップボードへ書く。逆だと一部ブラウザで貼り付けが拒否される。
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Simple Memo diagnostic", body))
        Toast.makeText(context, R.string.settings_report_browser_hint, Toast.LENGTH_LONG).show()

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(context.getString(R.string.feedback_url)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.settings_report_no_browser, Toast.LENGTH_LONG).show()
            false
        }
    }

    fun build(context: Context): String = buildString {
        // 先頭行からサーバー側がアプリ名を拾う (他アプリと同じ形)。
        appendLine("=== ${context.getString(R.string.app_name)} — diagnostic log ===")
        appendLine(DiagnosticLogger.deviceLine())
        appendLine("app: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}, ${BuildConfig.APPLICATION_ID})")
        appendLine()

        appendLine("-- state --")
        ReportState.lines(context).forEach { appendLine(it) }
        appendLine()

        val exits = ExitReasons.recentExits(context)
        appendLine("-- os exits ${exits.size} --")
        exits.forEach {
            appendLine("[${DiagnosticLogger.stamp(it.timestamp)}] ${it.reason} imp=${it.importance}" +
                (it.description?.let { d -> " desc=$d" } ?: ""))
        }
        val starts = ExitReasons.recentStarts(context)
        if (starts.isNotEmpty()) {
            appendLine("-- os starts ${starts.size} --")
            starts.forEach { appendLine(it) }
        }
        appendLine()

        appendLogWithinBudget(context)
    }

    /**
     * 1) 入力のたびに出る行以外 (削除・バックアップ・読み込み・例外・起動) を新しい順に、
     * 2) 残りの枠を新しい順に埋める。出力は時刻順のまま、飛ばした所に件数を入れる。
     */
    private fun StringBuilder.appendLogWithinBudget(context: Context) {
        val all = DiagnosticLogger.get(context).entries()
        val budget = DiagnosticLogger.REPORT_BUDGET_CHARS - length - 200
        val keep = BooleanArray(all.size)
        var used = 0
        for (pass in 0..1) {
            for (i in all.indices.reversed()) {
                if (keep[i]) continue
                if (pass == 0 && isFrequent(all[i].second)) continue
                val cost = all[i].second.length + 1
                if (used + cost > budget) break
                keep[i] = true
                used += cost
            }
        }
        val kept = keep.count { it }
        appendLine("-- log $kept/${all.size} --")
        var skipped = 0
        for (i in all.indices) {
            if (keep[i]) {
                if (skipped > 0) { appendLine("(… $skipped omitted)"); skipped = 0 }
                appendLine(all[i].second)
            } else {
                skipped++
            }
        }
        if (skipped > 0) appendLine("(… $skipped omitted)")
    }

    /** 入力中に 500ms ごとに出る行。判定はロガーのリング振り分けと同じ。 */
    private fun isFrequent(line: String): Boolean {
        val event = line.substringAfter("] ", "").substringBefore(' ')
        val reason = line.substringAfter(" reason=", "").substringBefore(' ').ifEmpty { null }
        return DiagnosticLogger.isFrequentEvent(event, reason)
    }
}
