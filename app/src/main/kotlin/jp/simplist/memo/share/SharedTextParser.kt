package jp.simplist.memo.share

/**
 * 共有テキスト → チェックリスト変換の純粋ロジック。
 *
 * Gemini などの AI 出力 (箇条書き / 番号付き / 見出し付き) を素直に項目化する。
 * UI / Android 依存を持たないので単体テストしやすい。
 *
 * 方針:
 *   - 行ごとに分割し、空行を捨てる。
 *   - 各行の先頭マーカー (-, *, ・, 1., #, [ ] 等) を 1 つだけ剥がす。
 *   - 「件名 (EXTRA_SUBJECT) があればタイトル」「無ければ、先頭が見出し的で
 *     後続に箇条書きがあるなら先頭行をタイトルに昇格」。それ以外は全行を項目に。
 *   - 結果が項目 0 件なら、タイトル候補 1 行を項目に倒す (1 行共有のフォロー)。
 */
object SharedTextParser {

    /** 1 リストに取り込む項目数の上限。極端な巨大ペーストの暴発を防ぐ。 */
    const val MAX_ITEMS = 100

    data class Result(val title: String?, val items: List<String>)

    /**
     * 行頭の箇条書き / 番号 / 見出し / チェックボックスマーカー。先頭 (^) のみを対象とし、
     * 1 行につき 1 マーカーだけ剥がす。ASCII の記号 (- * +) は後ろに空白がある時だけマーカーと
     * みなす ("-5度" や "*注" を壊さないため)。「・」などの和文の中黒・丸は、AI の答えで
     * 「・鶏むね肉」のように空白なしで書かれるのが普通なので、空白が無くても剥がす。番号マーカーは時刻 ("12:00") の誤検出を避けるため
     * 区切りに ':' を含めない。
     */
    private val LEADING_MARKER = Regex(
        """^\s*(?:[-*+–—]\s+|[・•‣◦●○▪◾▫]\s*|\d{1,3}[.)、．]\s*|[#＃]{1,6}\s*|\[[ xX✓]?]\s*|[□☐☑✅✓]\s*)""",
    )

    private fun isMarkerLine(line: String): Boolean = LEADING_MARKER.containsMatchIn(line)

    private fun stripMarker(line: String): String =
        line.replaceFirst(LEADING_MARKER, "").trim()

    /**
     * @param text    EXTRA_TEXT の本文 (null 可)
     * @param subject EXTRA_SUBJECT (タイトル候補、null 可)
     * @param assumeFirstLineTitle 呼び出し側が「1行目=タイトル」と保証している場合 true。
     *        AI 取り込みは出力ルールで 1 行目をタイトルに固定しているため、記号無しの
     *        きれいなリストでも確実にタイトルを分離できる。
     * @return 取り込み可能な内容が無ければ null。
     */
    fun parse(text: String?, subject: String?, assumeFirstLineTitle: Boolean = false): Result? {
        val lines = text.orEmpty()
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        val subj = subject?.trim()?.takeIf { it.isNotEmpty() }
        val firstIsPlain = !isMarkerLine(lines.first())
        val anyLaterMarker = lines.drop(1).any { isMarkerLine(it) }

        val title: String?
        val bodyLines: List<String>
        when {
            // 件名が来ているならそれをタイトルに、本文は全行を項目候補に。
            subj != null -> {
                title = subj
                bodyLines = lines
            }
            // 呼び出し側が「1行目=タイトル」と保証 (AI 取り込み)。記号無しでも分離できる。
            assumeFirstLineTitle && lines.size >= 2 -> {
                title = stripMarker(lines.first())
                bodyLines = lines.drop(1)
            }
            // 先頭が見出し的 (マーカーなし) で、後続に箇条書きがある典型 AI 出力。
            lines.size >= 2 && firstIsPlain && anyLaterMarker -> {
                title = stripMarker(lines.first())
                bodyLines = lines.drop(1)
            }
            else -> {
                title = null
                bodyLines = lines
            }
        }

        val items = bodyLines
            .map { stripMarker(it) }
            .filter { it.isNotEmpty() }
            .take(MAX_ITEMS)

        // タイトルだけ取れて項目が無い (= 実質 1 行共有) ときは、その行を項目に倒す。
        if (items.isEmpty()) {
            val only = title ?: return null
            return Result(title = null, items = listOf(only))
        }
        return Result(title = title, items = items)
    }

    /**
     * 複数行テキストを項目リストに分割する (タイトル昇格はしない)。
     * 編集画面への複数行ペーストを項目に割るための簡易版。各行の先頭マーカーは剥がす。
     */
    fun splitItems(text: String): List<String> =
        text.replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .map { stripMarker(it) }
            .filter { it.isNotEmpty() }
            .take(MAX_ITEMS)
}
