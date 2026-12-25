package com.meetingnote.app

/**
 * 마인드맵 노드.
 * @param id 트리 안의 위치 ("0.2.1"). 접기 상태를 기억하는 키
 */
data class MindMapNode(val id: String, val text: String, val children: List<MindMapNode> = emptyList()) {
    /** 아래에 달린 노드 수 (접었을 때 숨은 개수 표시용) */
    val descendants: Int get() = children.sumOf { 1 + it.descendants }

    /** 자식이 있는 노드의 id (모두 접기용). [minDepth]: 이 깊이부터 (0 = 가운데 제목, 1 = 항목) */
    fun branchIds(minDepth: Int, depth: Int = 0): Set<String> = buildSet {
        if (children.isNotEmpty() && depth >= minDepth) add(id)
        children.forEach { addAll(it.branchIds(minDepth, depth + 1)) }
    }
}

/**
 * 회의록(마크다운)을 마인드맵 구조로 바꾼다.
 *
 * 모델을 다시 돌리지 않고 회의록의 제목·글머리표 구조를 그대로 쓴다: 기다릴 필요가 없고, 회의록에 없는 내용이
 * 생기지 않으며, 회의록을 고치면 바로 반영된다. 안드로이드에 의존하지 않는 순수 로직 (단위 테스트 대상).
 */
object MindMap {
    private class Raw(val level: Int, val text: String, val heading: Boolean) { val children = mutableListOf<Raw>() }

    private val headingRe = Regex("^(#{1,6})\\s+(.*)$")
    private val bulletRe = Regex("^(\\s*)(?:[-*•]|\\d+[.)])\\s+(.*)$")
    /** 제목 앞 번호: "1. ", "2-1. " */
    private val headingNumber = Regex("^\\d+(?:-\\d+)*[.)]\\s+")
    private val rule = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
    /** "[담당자] 할 일" 또는 "담당자: 할 일" */
    private val ownerRe = Regex("^(?:\\[([^\\[\\]]{1,20})]\\s*[:：]?\\s*|([^\\[\\]:：()]{1,14})[:：]\\s+)(\\S.*)$")
    private val emptyMarks = setOf("없음", "언급 없음", "해당 없음", "none", "not mentioned", "n/a")

    /** 글머리표는 어떤 제목보다도 아래 단계 */
    private const val BULLET_LEVEL = 10

    fun parse(title: String, minutes: String): MindMapNode {
        val root = Raw(0, clean(title), true)
        val stack = ArrayDeque(listOf(root))
        for (line in minutes.lines()) {
            if (line.isBlank() || rule.matches(line)) continue
            val h = headingRe.find(line.trim())
            val b = if (h == null) bulletRe.find(line) else null
            val node = when {
                h != null -> Raw(h.groupValues[1].length, clean(h.groupValues[2]).replace(headingNumber, ""), true)
                b != null -> Raw(BULLET_LEVEL + b.groupValues[1].replace("\t", "    ").length, clean(b.groupValues[2]), false)
                else -> Raw(BULLET_LEVEL, clean(line), false)
            }
            if (node.text.isEmpty() || (!node.heading && isEmptyMark(node.text))) continue
            while (stack.last().level >= node.level) stack.removeLast()
            stack.last().children += node
            stack.addLast(node)
        }
        prune(root)
        dropAgenda(root)
        root.children.filter { isActions(it.text) }.forEach(::groupByOwner)
        return freeze(root, "0")
    }

    private fun clean(s: String) = s.replace("**", "").replace("`", "").trim()
    private fun isEmptyMark(s: String) = s.trim().trimEnd('.').lowercase() in emptyMarks
    private fun isActions(s: String) = listOf("할 일", "조치", "Action").any { s.contains(it) }

    /** 내용이 없는 항목(예: 결정 사항이 '없음')은 빼서 지도를 간결하게 */
    private fun prune(n: Raw) {
        n.children.forEach(::prune)
        n.children.removeAll { it.heading && it.children.isEmpty() }
    }

    /** 공식 양식: '안건' 목록은 '안건별 논의'의 소제목과 겹치므로, 소제목이 안건을 모두 다룰 때만 뺀다 */
    private fun dropAgenda(root: Raw) {
        val agenda = root.children.firstOrNull()?.takeIf { it.text == "회의 안건" || it.text == "Agenda" } ?: return
        val topics = root.children.getOrNull(1)?.children?.count { it.heading } ?: 0
        if (topics >= agenda.children.size) root.children.remove(agenda)
    }

    /** 할 일을 담당자별로 묶음 (담당자 표기가 없는 줄은 그대로) */
    private fun groupByOwner(section: Raw) {
        val out = LinkedHashMap<String, Raw>()
        section.children.forEachIndexed { i, item ->
            val m = if (item.children.isEmpty()) ownerRe.find(item.text) else null
            if (m == null) out["#$i"] = item
            else {
                val owner = m.groupValues[1].ifEmpty { m.groupValues[2] }.trim()
                out.getOrPut("@$owner") { Raw(BULLET_LEVEL, owner, false) }
                    .children += Raw(BULLET_LEVEL + 1, m.groupValues[3].trim(), false)
            }
        }
        section.children.clear()
        section.children += out.values
    }

    private fun freeze(n: Raw, id: String): MindMapNode =
        MindMapNode(id, n.text, n.children.mapIndexed { i, c -> freeze(c, "$id.$i") })
}

/** 배치된 노드. 좌표는 가운데 제목의 중심이 (0, 0) */
data class MindMapBox(
    val node: MindMapNode, val depth: Int,
    /** 몇 번째 항목(가지)에 속하는지 (색 구분용, 가운데 제목은 -1) */
    val branch: Int,
    /** 가운데 제목의 왼쪽에 놓였는지 */
    val left: Boolean,
    val x: Float, val y: Float, val w: Float, val h: Float,
    val parent: MindMapBox?, val collapsed: Boolean,
) {
    val cy get() = y + h / 2
}

class MindMapLayout(val boxes: List<MindMapBox>) {
    val minX = boxes.minOf { it.x }
    val minY = boxes.minOf { it.y }
    val maxX = boxes.maxOf { it.x + it.w }
    val maxY = boxes.maxOf { it.y + it.h }

    /** (x, y)에 있는 노드. 작은 노드도 누르기 쉽게 [slop]만큼 넓게 본다 */
    fun hit(x: Float, y: Float, slop: Float): MindMapBox? =
        boxes.firstOrNull { x in it.x..(it.x + it.w) && y in it.y..(it.y + it.h) }
            ?: boxes.firstOrNull { x in (it.x - slop)..(it.x + it.w + slop) && y in (it.y - slop)..(it.y + it.h + slop) }

    companion object {
        /**
         * @param balanced true면 항목을 좌우로 나눠 놓고(넓은 화면·이미지), false면 오른쪽으로만 펼친다(휴대폰)
         * @param measure 노드 크기 (너비, 높이)
         */
        fun of(
            root: MindMapNode, collapsed: Set<String>, balanced: Boolean, hGap: Float, vGap: Float,
            measure: (MindMapNode, Int) -> Pair<Float, Float>,
        ): MindMapLayout {
            fun kids(n: MindMapNode) = if (n.id in collapsed) emptyList() else n.children
            val sizes = HashMap<String, Pair<Float, Float>>()
            val heights = HashMap<String, Float>()
            // 항목(1단계) 사이는 더 띄워 가지가 구분되게
            fun gap(depth: Int) = if (depth == 0) vGap * 2.5f else vGap
            fun stackHeight(ns: List<MindMapNode>, depth: Int) =
                ns.sumOf { heights.getValue(it.id).toDouble() }.toFloat() + gap(depth) * (ns.size - 1).coerceAtLeast(0)
            fun prepare(n: MindMapNode, depth: Int) {
                val size = measure(n, depth).also { sizes[n.id] = it }
                kids(n).forEach { prepare(it, depth + 1) }
                heights[n.id] = maxOf(size.second, stackHeight(kids(n), depth))
            }
            prepare(root, 0)

            val out = mutableListOf<MindMapBox>()
            fun place(ns: List<MindMapNode>, parent: MindMapBox, left: Boolean, firstBranch: Int) {
                var top = parent.cy - stackHeight(ns, parent.depth) / 2
                ns.forEachIndexed { i, n ->
                    val (w, h) = sizes.getValue(n.id)
                    val total = heights.getValue(n.id)
                    val box = MindMapBox(
                        n, parent.depth + 1, if (parent.depth == 0) firstBranch + i else parent.branch, left,
                        x = if (left) parent.x - hGap - w else parent.x + parent.w + hGap,
                        y = top + (total - h) / 2, w = w, h = h, parent = parent,
                        collapsed = n.id in collapsed && n.children.isNotEmpty(),
                    )
                    out += box
                    place(kids(n), box, left, 0)
                    top += total + gap(parent.depth)
                }
            }
            val (rw, rh) = sizes.getValue(root.id)
            val rootBox = MindMapBox(root, 0, -1, false, -rw / 2, -rh / 2, rw, rh, null, false)
            out += rootBox
            val top = kids(root)
            // 순서를 지키면서 좌우 높이가 가장 비슷해지는 곳에서 나눔 (앞쪽 항목이 오른쪽)
            val split = if (!balanced || top.size < 2) top.size
                else (1 until top.size).minBy { maxOf(stackHeight(top.take(it), 0), stackHeight(top.drop(it), 0)) }
            place(top.take(split), rootBox, left = false, firstBranch = 0)
            place(top.drop(split), rootBox, left = true, firstBranch = split)
            return MindMapLayout(out)
        }
    }
}
