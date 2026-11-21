package jp.simplist.memo.ui

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * targetSdk 35 (Android 15) で edge-to-edge が自動有効化され、コンテンツが status bar /
 * gesture nav の下に描画される。何もしないとヘッダーが status bar に隠れて
 * 設定アイコン等が押せない。各 Activity の root view にこれを適用し、
 * system bars の領域だけ padding として逃がす。
 */
fun View.applySystemBarsInsets() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        // Under enforced edge-to-edge (Android 15+ with targetSdk 35+) adjustResize no
        // longer shrinks the window, so the keyboard would cover the bottom of a
        // long memo or the last checklist rows. Pad by the keyboard height too.
        // On older versions the system consumes the IME inset before it gets
        // here, so this is 0 there and nothing changes.
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
        insets
    }
}
