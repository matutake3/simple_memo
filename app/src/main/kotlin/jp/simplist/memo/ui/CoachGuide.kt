package jp.simplist.memo.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.res.ResourcesCompat
import jp.simplist.memo.R

/**
 * 初回の操作ガイド (1.0.8〜)。画面を暗くして、説明するビューだけを明るく抜き、
 * 説明のカードを 1 手ずつ見せる。外部ライブラリは使っていない。
 *
 * 方針:
 *  - 手数は 6 以内。見ただけでは分からない操作 (スワイプで削除、長押し、コピーした文章から作る)
 *    だけを教え、細かい説明は最後に使い方ガイドへ送る。
 *  - どの手でも「スキップ」で終われる。出すのは 1 回だけ (AppSettings.mainGuideShown)。
 *    設定の「操作ガイドをもう一度見る」で出せる。
 *
 * 手を足す・変える時は MainActivity.buildGuideSteps と strings.xml の guide_step_* を変える。
 */
class CoachGuide(
    private val activity: Activity,
    private val steps: List<Step>,
    private val onFinished: () -> Unit,
) {
    /**
     * @param targets 明るく抜くビュー (複数ならまとめて 1 つの枠にする)
     * @param maxHeightDp 枠の高さの上限。一覧のような大きなビューの上の方だけを抜く時に使う
     */
    class Step(
        val targets: List<View>,
        @StringRes val textRes: Int,
        val maxHeightDp: Int? = null,
        /** Shrinks the frame from the left and right (a full-width frame reads as "the whole screen"). */
        val sideInsetDp: Int = 0,
    )

    private var overlay: Overlay? = null
    private var index = 0

    val isShowing: Boolean get() = overlay != null

    fun start() {
        if (overlay != null || steps.isEmpty()) return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val view = Overlay(activity)
        overlay = view
        root.addView(
            view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        index = 0
        view.post { show() }
    }

    /** スキップ・最後まで見た・戻るボタン、のどれでも同じ終わり方をする。 */
    fun dismiss() {
        val view = overlay ?: return
        overlay = null
        (view.parent as? ViewGroup)?.removeView(view)
        onFinished()
    }

    private fun show() {
        val view = overlay ?: return
        val step = steps[index]
        view.bind(
            step = step,
            counter = "${index + 1} / ${steps.size}",
            isLast = index == steps.lastIndex,
            onNext = {
                if (index == steps.lastIndex) dismiss() else { index++; show() }
            },
            onSkip = { dismiss() },
        )
    }

    private class Overlay(context: Context) : FrameLayout(context) {

        private val density = resources.displayMetrics.density
        private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB8000000.toInt() }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            color = 0xFFFFFFFF.toInt()
        }
        private val hole = RectF()
        private val path = Path()

        private val message = TextView(context)
        private val counter = TextView(context)
        private val skip = TextView(context)
        private val next = TextView(context)
        private val card = LinearLayout(context)

        init {
            setWillNotDraw(false)
            // 下の画面には一切タッチを通さない。
            isClickable = true
            isFocusable = true

            val pad = dp(18)
            card.orientation = LinearLayout.VERTICAL
            card.setPadding(pad, pad, pad, dp(10))
            card.background = GradientDrawable().apply {
                setColor(themeColor(com.google.android.material.R.attr.colorSurface))
                cornerRadius = 16f * density
            }

            message.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            message.typeface = ResourcesCompat.getFont(context, R.font.inter_regular)
            message.setTextColor(themeColor(android.R.attr.textColorPrimary))
            message.setLineSpacing(0f, 1.45f)
            card.addView(message, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            counter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            counter.setTextColor(context.getColor(R.color.graphite))
            row.addView(counter, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            styleButton(skip, context.getColor(R.color.ink_secondary))
            skip.setText(R.string.guide_skip)
            row.addView(skip)
            styleButton(next, context.getColor(R.color.accent_sage_dark))
            row.addView(next)
            card.addView(
                row,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                },
            )
            addView(card)
        }

        private fun styleButton(tv: TextView, color: Int) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            tv.typeface = ResourcesCompat.getFont(context, R.font.inter_medium)
            tv.setTextColor(color)
            tv.setPadding(dp(14), dp(10), dp(14), dp(10))
            tv.isClickable = true
            tv.isFocusable = true
            val out = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            tv.setBackgroundResource(out.resourceId)
        }

        fun bind(step: Step, counter: String, isLast: Boolean, onNext: () -> Unit, onSkip: () -> Unit) {
            message.setText(step.textRes)
            this.counter.text = counter
            next.setText(if (isLast) R.string.guide_done else R.string.guide_next)
            skip.visibility = if (isLast) View.GONE else View.VISIBLE
            next.setOnClickListener { onNext() }
            skip.setOnClickListener { onSkip() }

            computeHole(step)
            // 抜いた枠が画面の下半分にあればカードは上、上半分にあれば下に置く。
            val margin = dp(20)
            val lp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            lp.leftMargin = margin
            lp.rightMargin = margin
            if (hole.centerY() > height / 2f) {
                lp.gravity = Gravity.BOTTOM
                lp.bottomMargin = (height - hole.top).toInt() + dp(16)
            } else {
                lp.gravity = Gravity.TOP
                lp.topMargin = hole.bottom.toInt() + dp(16)
            }
            card.layoutParams = lp
            invalidate()
        }

        private fun computeHole(step: Step) {
            val self = IntArray(2)
            getLocationInWindow(self)
            val loc = IntArray(2)
            var first = true
            for (v in step.targets) {
                if (v.width == 0 || v.height == 0) continue
                v.getLocationInWindow(loc)
                val l = (loc[0] - self[0]).toFloat()
                val t = (loc[1] - self[1]).toFloat()
                if (first) {
                    hole.set(l, t, l + v.width, t + v.height)
                    first = false
                } else {
                    hole.union(l, t, l + v.width, t + v.height)
                }
            }
            if (first) {
                // 対象が見つからない時は枠なし (説明だけ出す)。
                hole.set(0f, height / 3f, 0f, height / 3f)
                return
            }
            step.maxHeightDp?.let { max ->
                val maxPx = max * density
                if (hole.height() > maxPx) hole.bottom = hole.top + maxPx
            }
            val inset = 6f * density
            hole.inset(-inset, -inset)
            if (step.sideInsetDp > 0) hole.inset(step.sideInsetDp * density, 0f)
            hole.intersect(0f, 0f, width.toFloat(), height.toFloat())
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val r = 14f * density
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            if (hole.width() > 0f) path.addRoundRect(hole, r, r, Path.Direction.CW)
            canvas.drawPath(path, dimPaint)
            if (hole.width() > 0f) canvas.drawRoundRect(hole, r, r, ringPaint)
        }

        private fun dp(value: Int): Int = (value * density).toInt()

        private fun themeColor(attr: Int): Int {
            val out = TypedValue()
            context.theme.resolveAttribute(attr, out, true)
            return if (out.resourceId != 0) context.getColor(out.resourceId) else out.data
        }
    }
}
