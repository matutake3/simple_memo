package jp.simplist.memo.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** ユーザー定義のプロンプトテンプレ。プリセット ([PromptPresets]) とは別管理。 */
data class UserPromptTemplate(val id: String, val label: String, val prompt: String)

/**
 * 自作プロンプトテンプレの保存。
 *
 * Room を増やさず ([app_settings] prefs に JSON 配列で持つ。バックアップ対象なので
 * 端末移行でも引き継がれる)。テンプレは少数・小サイズなので prefs で十分。
 */
object PromptTemplateStore {

    private const val PREFS = "app_settings"
    private const val KEY = "ai_prompt_templates"

    fun load(context: Context): List<UserPromptTemplate> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                UserPromptTemplate(id, o.optString("label"), o.optString("prompt"))
            }
        }.getOrDefault(emptyList())
    }

    fun add(context: Context, label: String, prompt: String): UserPromptTemplate {
        val item = UserPromptTemplate(UUID.randomUUID().toString(), label, prompt)
        save(context, load(context) + item)
        return item
    }

    fun update(context: Context, id: String, label: String, prompt: String) {
        save(context, load(context).map { if (it.id == id) it.copy(label = label, prompt = prompt) else it })
    }

    fun delete(context: Context, id: String) {
        save(context, load(context).filterNot { it.id == id })
    }

    private fun save(context: Context, list: List<UserPromptTemplate>) {
        val arr = JSONArray()
        for (t in list) {
            arr.put(JSONObject().put("id", t.id).put("label", t.label).put("prompt", t.prompt))
        }
        prefs(context).edit().putString(KEY, arr.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
