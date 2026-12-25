package com.meetingnote.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.StyleSpan
import com.meetingnote.app.MindMap
import com.meetingnote.app.MindMapBox
import com.meetingnote.app.MindMapLayout
import com.meetingnote.app.MindMapNode
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sqrt

/** 마인드맵 색 (공유 이미지는 화면 테마와 상관없이 항상 LIGHT) */
class MindMapColors(
    val background: Int, val root: Int, val onRoot: Int, val card: Int, val onCard: Int,
    val branches: IntArray, val onBranch: Int,
) {
    companion object {
        val LIGHT = MindMapColors(
            0xFFFFFFFF.toInt(), 0xFF1A1C20.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFF1A1C20.toInt(),
            longArrayOf(0xFF2456D6, 0xFF0F7A5A, 0xFFAD4E00, 0xFF8038B8, 0xFFB3265A, 0xFF0B6E80).map { it.toInt() }.toIntArray(),
            0xFFFFFFFF.toInt(),
        )
        val DARK = MindMapColors(
            0xFF1A1D23.toInt(), 0xFFE3E4E8.toInt(), 0xFF1A1C20.toInt(), 0xFF252932.toInt(), 0xFFE3E4E8.toInt(),
            longArrayOf(0xFFB3C6FF, 0xFF7FD9B6, 0xFFFFB787, 0xFFDDB8FF, 0xFFFFB1C8, 0xFF86D3E4).map { it.toInt() }.toIntArray(),
            0xFF1A1C20.toInt(),
        )
    }
}

/** 배치 + 노드별 글자 배치 (그릴 때마다 다시 계산하지 않도록) */
class MindMapScene(val layout: MindMapLayout, val texts: Map<String, StaticLayout>)

/**
 * 마인드맵 그리기. 화면(Compose Canvas)과 공유 이미지(Bitmap)가 같은 코드를 쓴다.
 * @param px 1dp의 픽셀 수
 * @param fontScale 시스템 글자 크기 배율
 */
class MindMapRenderer(private val px: Float, private val fontScale: Float, private val colors: MindMapColors) {
    private val padH = 12 * px
    private val padV = 8 * px
    private val badge = 9 * px

    private fun paint(depth: Int, onColor: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = (when (depth) { 0 -> 17f; 1 -> 15f; else -> 13.5f }) * px * fontScale
        typeface = if (depth <= 1) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        color = onColor
    }

    fun scene(root: MindMapNode, collapsed: Set<String>, balanced: Boolean): MindMapScene {
        val texts = HashMap<String, StaticLayout>()
        val layout = MindMapLayout.of(root, collapsed, balanced, hGap = 36 * px, vGap = 10 * px) { n, depth ->
            val p = paint(depth, when (depth) { 0 -> colors.onRoot; 1 -> colors.onBranch; else -> colors.onCard })
            val maxW = (if (depth == 0) 180 else if (depth == 1) 160 else 240) * px * fontScale
            // "문제: 내용"의 구분은 굵게
            val label = if (depth >= 2) MindMap.labelLength(n.text) else 0
            val bold = StyleSpan(Typeface.BOLD)
            val labelExtra = if (label == 0) 0f else n.text.substring(0, label + 1).let { l ->
                TextPaint(p).apply { typeface = Typeface.DEFAULT_BOLD }.measureText(l) - p.measureText(l) }
            val text = SpannableString(wrapWords(n.text, p, maxW, labelExtra))
            if (label > 0) text.setSpan(bold, 0, label + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val w = ceil(min(maxW, Layout.getDesiredWidth(text, p))).toInt() + 1
            val t = StaticLayout.Builder.obtain(text, 0, text.length, p, w)
                .setLineSpacing(0f, 1.1f).setIncludePad(false)
                .setAlignment(if (depth == 0) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL).build()
            texts[n.id] = t
            (t.width + padH * 2) to (t.height + padV * 2)
        }
        return MindMapScene(layout, texts)
    }

    /**
     * 띄어쓰기에서만 줄을 바꾼다 (안드로이드 기본 동작은 한글을 글자 단위로 끊어 "주간회/의"처럼 나뉨).
     * 한 단어가 [maxW]보다 길면 그 단어만 StaticLayout이 글자 단위로 끊는다.
     */
    private fun wrapWords(text: String, p: TextPaint, maxW: Float, firstLineExtra: Float): String {
        val out = StringBuilder()
        var line = ""
        for (word in text.split(' ').filter { it.isNotEmpty() }) {
            val next = if (line.isEmpty()) word else "$line $word"
            val extra = if (out.isEmpty()) firstLineExtra else 0f
            if (line.isNotEmpty() && p.measureText(next) + extra > maxW) { out.append(line).append('\n'); line = word } else line = next
        }
        return out.append(line).toString()
    }

    fun draw(canvas: Canvas, scene: MindMapScene) {
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val path = Path()
        for (b in scene.layout.boxes) {
            val p = b.parent ?: continue
            val x0 = if (b.left) p.x else p.x + p.w
            val x1 = if (b.left) b.x + b.w else b.x
            val mid = (x0 + x1) / 2
            line.color = branch(b)
            line.strokeWidth = (if (b.depth == 1) 2.5f else 1.5f) * px
            path.rewind(); path.moveTo(x0, p.cy); path.cubicTo(mid, p.cy, mid, b.cy, x1, b.cy)
            canvas.drawPath(path, line)
        }
        val r = RectF()
        for (b in scene.layout.boxes) {
            r.set(b.x, b.y, b.x + b.w, b.y + b.h)
            val radius = (if (b.depth == 0) 16 else 10) * px
            fill.color = when (b.depth) { 0 -> colors.root; 1 -> branch(b); else -> colors.card }
            canvas.drawRoundRect(r, radius, radius, fill)
            if (b.depth >= 2) {
                // 결론은 옅은 색으로 채우고, 미결은 점선 테두리로 구별
                if (MindMap.isConclusion(b.node.text)) {
                    fill.color = branch(b) and 0x00FFFFFF or 0x2E000000
                    canvas.drawRoundRect(r, radius, radius, fill)
                }
                line.color = branch(b); line.strokeWidth = 1.2f * px
                if (MindMap.isOpen(b.node.text)) { line.strokeWidth = 1.8f * px; line.pathEffect = DashPathEffect(floatArrayOf(5 * px, 4 * px), 0f) }
                canvas.drawRoundRect(r, radius, radius, line)
                line.pathEffect = null
            }
            scene.texts.getValue(b.node.id).let { t ->
                canvas.save(); canvas.translate(b.x + padH, b.y + padV); t.draw(canvas); canvas.restore()
            }
            if (b.collapsed) drawBadge(canvas, b, fill, line)
        }
    }

    /** 접힌 노드: 바깥쪽 끝에 숨은 개수 */
    private fun drawBadge(canvas: Canvas, b: MindMapBox, fill: Paint, line: Paint) {
        val label = "+${b.node.descendants}"
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11 * px; typeface = Typeface.DEFAULT_BOLD; color = branch(b); textAlign = Paint.Align.CENTER
        }
        val half = maxOf(badge, tp.measureText(label) / 2 + 5 * px)
        val cx = if (b.left) b.x - half - 3 * px else b.x + b.w + half + 3 * px
        val r = RectF(cx - half, b.cy - badge, cx + half, b.cy + badge)
        fill.color = colors.card; canvas.drawRoundRect(r, badge, badge, fill)
        line.color = branch(b); line.strokeWidth = 1.2f * px; canvas.drawRoundRect(r, badge, badge, line)
        canvas.drawText(label, cx, b.cy - (tp.ascent() + tp.descent()) / 2, tp)
    }

    private fun branch(b: MindMapBox) = colors.branches[b.branch.coerceAtLeast(0) % colors.branches.size]

    companion object {
        /** 공유 이미지 최대 픽셀 수 (ARGB 64MB). 넘으면 줄여서 그림 */
        private const val MAX_PIXELS = 16_000_000f

        /** 모두 펼친 마인드맵 전체를 이미지로 */
        fun bitmap(root: MindMapNode): Bitmap {
            val px = 2f
            val renderer = MindMapRenderer(px, 1f, MindMapColors.LIGHT)
            val scene = renderer.scene(root, emptySet(), balanced = true)
            val l = scene.layout
            val margin = 32 * px
            val w = l.maxX - l.minX + margin * 2
            val h = l.maxY - l.minY + margin * 2
            val s = min(1f, sqrt(MAX_PIXELS / (w * h)))
            val bmp = Bitmap.createBitmap((w * s).toInt().coerceAtLeast(1), (h * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            Canvas(bmp).apply {
                drawColor(MindMapColors.LIGHT.background)
                scale(s, s); translate(margin - l.minX, margin - l.minY)
                renderer.draw(this, scene)
            }
            return bmp
        }
    }
}
