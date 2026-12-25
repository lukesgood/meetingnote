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

/** 녹취록에 회의다운 내용이 거의 없어 마인드맵을 만들 수 없음 (오류 보고 대상이 아님) */
class MindMapEmpty : Exception("회의 내용이 적어 마인드맵을 만들지 못했습니다")

/**
 * AI가 쓴 마인드맵 글(제목·들여쓴 글머리표)을 다루는 순수 로직 (단위 테스트 대상).
 *
 *     ## 주제            ← 긴 회의는 '## 큰 주제' 아래 '### 주제'
 *     - 문제: 내용
 *       - 이유·수치·조건
 */
object MindMap {
    /** 한 주제: 이름과 그 아래 글머리표 줄 */
    data class Topic(val name: String, val lines: List<String>)
    /** 큰 주제: 이름(하나뿐이면 null)과 주제 번호(0부터) */
    data class Group(val name: String?, val topics: List<Int>)

    private class Raw(val level: Int, val text: String) { val children = mutableListOf<Raw>() }

    private val headingRe = Regex("^(#{2,6})\\s+(.*)$")
    private val bulletRe = Regex("^(\\s*)(?:[-*•]|\\d+[.)])\\s+(.*)$")
    private val headingNumber = Regex("^\\d+(?:-\\d+)*[.)]\\s+")
    private val groupRe = Regex("^[\\s\\-*]*(\\d+(?:\\s*[,，]\\s*\\d+)*)\\s*(?:[:：]\\s*(.*))?$")
    private val labelRe = Regex("^([^:：()]{1,12})[:：]\\s+\\S")
    private val emptyMarks = setOf("없음", "none", "n/a")

    /** 글머리표는 어떤 제목보다도 아래 단계 */
    private const val BULLET_LEVEL = 10

    private fun clean(s: String) = s.replace("**", "").replace("`", "").trim()
    private fun heading(line: String): Pair<Int, String>? =
        headingRe.find(line.trim())?.let { it.groupValues[1].length to clean(it.groupValues[2]).replace(headingNumber, "") }

    /** 첫 제목 앞의 글(모델이 덧붙인 인사말 등)은 버린다 */
    fun parse(title: String, md: String): MindMapNode {
        val root = Raw(0, clean(title))
        val stack = ArrayDeque(listOf(root))
        for (line in md.lines()) {
            val h = heading(line)
            if (h == null && (stack.size == 1 || line.isBlank())) continue
            val b = if (h == null) bulletRe.find(line) else null
            val node = when {
                h != null -> Raw(h.first, h.second)
                b != null -> Raw(BULLET_LEVEL + b.groupValues[1].replace("\t", "    ").length, bulletText(b.groupValues[2]))
                else -> Raw(BULLET_LEVEL, bulletText(line))
            }
            if (node.text.isEmpty() || node.text.substringAfter(": ").trim('(', ')', '.', ' ').lowercase() in emptyMarks) continue
            while (stack.last().level >= node.level) stack.removeLast()
            stack.last().children += node
            stack.addLast(node)
        }
        root.children.removeAll { it.children.isEmpty() }
        return freeze(root, "0")
    }

    /** "할 일:"처럼 구분만 있는 줄은 쌍점을 떼고, 같은 뜻의 구분은 하나로 ("결정" → "결론") */
    private fun bulletText(s: String): String {
        val t = clean(s).trimEnd(':', '：').trim()
        return if (t == "결정" || t.startsWith("결정:")) "결론" + t.removePrefix("결정") else t
    }

    private fun freeze(n: Raw, id: String): MindMapNode =
        MindMapNode(id, n.text, n.children.mapIndexed { i, c -> freeze(c, "$id.$i") })

    /** "문제: 내용"에서 구분("문제")의 길이. 없으면 0 */
    fun labelLength(text: String): Int = labelRe.find(text)?.groupValues?.get(1)?.length ?: 0

    fun isConclusion(text: String) = labelOf(text) in setOf("결론", "conclusion")
    fun isOpen(text: String) = labelOf(text) in setOf("미결", "open")
    private fun labelOf(text: String) = text.take(labelLength(text)).trim().lowercase()

    /** 구간별 결과에서 주제 목록을 뽑음 (내용이 없는 주제는 제외) */
    fun topics(md: String): List<Topic> {
        val out = mutableListOf<Topic>()
        var name: String? = null
        val lines = mutableListOf<String>()
        fun flush() { name?.let { n -> if (lines.isNotEmpty()) out += Topic(n, lines.toList()) }; lines.clear() }
        for (l in md.lines()) {
            val h = heading(l)
            if (h != null) { flush(); name = h.second } else if (l.isNotBlank()) lines += l.trimEnd()
        }
        flush()
        return out
    }

    /**
     * 주제 묶기 답("1, 4: 큰 주제")을 읽는다. 소형 모델은 번호를 빠뜨리거나 두 번 쓰기도 하므로
     * 처음 나온 것만 쓰고, 빠진 번호는 독립 주제로 살려 내용이 사라지지 않게 한다.
     */
    fun parseGroups(answer: String, count: Int): List<Group> {
        val seen = HashSet<Int>()
        val out = mutableListOf<Group>()
        for (line in answer.lines()) {
            val m = groupRe.find(line.trim()) ?: continue
            val ids = m.groupValues[1].split(',', '，').mapNotNull { it.trim().toIntOrNull()?.minus(1) }
                .filter { it in 0 until count && seen.add(it) }.sorted()
            val name = clean(m.groupValues[2])
            if (ids.size > 1 && name.isNotEmpty()) out += Group(name, ids) else ids.forEach { out += Group(null, listOf(it)) }
        }
        (0 until count).filter { it !in seen }.forEach { out += Group(null, listOf(it)) }
        val sorted = out.sortedBy { it.topics.first() }
        // 전부 한 묶음이면 묶은 의미가 없음
        return if (sorted.size == 1 && count > 1) (0 until count).map { Group(null, listOf(it)) } else sorted
    }

    /** 묶음 + 주제 → 최종 글. 내용은 모델이 다시 쓰지 않고 그대로 옮긴다 (숫자·조건이 바뀌지 않도록) */
    fun assemble(topics: List<Topic>, groups: List<Group>): String = groups.joinToString("\n\n") { g ->
        if (g.name == null) topics[g.topics[0]].let { "## ${it.name}\n" + it.lines.joinToString("\n") }
        else "## ${g.name}\n" + g.topics.joinToString("\n") { i -> "### ${topics[i].name}\n" + topics[i].lines.joinToString("\n") }
    }

    private val tokenRe = Regex("[가-힣]{2,}|[A-Za-z]{3,}|\\d+")
    private val yearRe = Regex("((?:19|20)\\d{2})년\\s*")
    /** 한글은 두 글자씩(조사·어미가 달라도 맞도록), 영어·숫자는 단어 그대로 */
    private fun pieces(s: String): List<String> = tokenRe.findAll(s.lowercase()).flatMap { m ->
        val w = m.value
        if (w[0] in '가'..'힣') (0..w.length - 2).map { w.substring(it, it + 2) } else listOf(w)
    }.toList()

    /**
     * 녹취록에 근거가 있는 주제만 남긴다: 주제에 쓰인 표현이 녹취록에 절반 이상 나와야 함.
     * (2026-12-26 PC: 정상 결과 0.75~0.88, 마이크 테스트에서 지어낸 결과 0.04)
     * 녹취록과 다른 언어로 쓴 주제는 표현을 비교할 수 없어 숫자와 같은 언어의 단어만 보고, 비교할 것이 적으면 남긴다.
     */
    fun grounded(topics: List<Topic>, transcript: String): List<Topic> {
        val source = pieces(transcript).toHashSet()
        val hangul = transcript.count { it in '가'..'힣' }
        val latin = transcript.count { it in 'a'..'z' || it in 'A'..'Z' }
        // 녹취록에 없는 연도를 덧붙이는 일이 있어 떼어 냄 ("2024년 교육 예산" → "교육 예산")
        fun fixYear(s: String) = yearRe.replace(s) { if (it.groupValues[1] in source) it.value else "" }
        return topics.map { t -> Topic(fixYear(t.name), t.lines.map(::fixYear)) }.filter { t ->
            val used = pieces(t.lines.joinToString("\n") { l -> bulletRe.find(l)?.groupValues?.get(2).orEmpty().let { it.drop(labelLength(it)) } })
                .filter { w -> when { w[0] in '가'..'힣' -> hangul > latin / 4; w[0].isDigit() -> true; else -> latin > hangul } }
            used.size < 5 || used.count { it in source } * 2 >= used.size
        }
    }

    /** 생성 한도에 걸려 끊긴 마지막 줄을 버림 */
    fun dropCutLine(md: String): String = md.trimEnd().substringBeforeLast('\n', "")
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
