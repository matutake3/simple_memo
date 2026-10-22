package jp.simplist.memo.ui.adapters

import android.content.ClipboardManager
import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/**
 * 編集画面用 EditText。2 つの振る舞いを持つ:
 *
 * 1. 空状態でバックスペースが押されたら onBackspaceWhenEmpty を呼ぶ。
 *    ソフトキーボード (Gboard / Samsung / iWnn 等) では「空 EditText に対する KEYCODE_DEL」が
 *    必ずしも setOnKeyListener に飛んでこない。代わりに IME は InputConnection 経由で
 *    deleteSurroundingText / sendKeyEvent を呼ぶため、両方を InputConnectionWrapper で
 *    監視することで主要 IME 全てで動作する。ハードウェアキーボードは onKeyDown 経由で検知。
 *
 * 2. 複数行テキストが貼り付けられたら onMultilinePaste を呼ぶ。
 *    singleLine の EditText に複数行を貼ると改行が空白に潰れて 1 項目になってしまうため、
 *    貼り付け (コンテキストメニュー / IME クリップボード) を横取りして呼び出し側に渡す。
 *    戻り値 true なら通常の貼り付けを行わない (呼び出し側が項目分割などを処理した)。
 */
class BackspaceAwareEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.editTextStyle,
) : AppCompatEditText(context, attrs, defStyleAttr) {

    /**
     * 空状態で Backspace 検知時に呼ばれる。
     * 戻り値 true なら IME へのイベントを消費 (super への伝播を止める)。
     */
    var onBackspaceWhenEmpty: (() -> Boolean)? = null

    /**
     * 改行を含むテキストが貼り付けられたときに呼ばれる。
     * 戻り値 true なら通常の貼り付けを抑止する (呼び出し側で処理済み)。
     */
    var onMultilinePaste: ((CharSequence) -> Boolean)? = null

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            val handler = onMultilinePaste
            if (handler != null) {
                val clip = clipboardText()
                if (clip != null && clip.hasLineBreak() && handler(clip)) return true
            }
        }
        return super.onTextContextMenuItem(id)
    }

    private fun clipboardText(): CharSequence? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(context)
    }

    private fun CharSequence.hasLineBreak(): Boolean = any { it == '\n' || it == '\r' }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return BackspaceWrapper(base)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DEL && text?.isEmpty() == true) {
            if (onBackspaceWhenEmpty?.invoke() == true) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private inner class BackspaceWrapper(target: InputConnection) :
        InputConnectionWrapper(target, true) {

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            // 通常の入力 / 変換確定は改行を含まない。改行入りの一括 commit = IME 経由の貼り付け。
            if (text != null && text.hasLineBreak()) {
                if (onMultilinePaste?.invoke(text) == true) return true
            }
            return super.commitText(text, newCursorPosition)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength == 1 && afterLength == 0 && text?.isEmpty() == true) {
                if (onBackspaceWhenEmpty?.invoke() == true) return false
            }
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN &&
                event.keyCode == KeyEvent.KEYCODE_DEL &&
                text?.isEmpty() == true
            ) {
                if (onBackspaceWhenEmpty?.invoke() == true) return false
            }
            return super.sendKeyEvent(event)
        }
    }
}
