package com.meetingnote.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MindMapTest {
    /** "텍스트(자식, 자식)" 꼴로 */
    private fun show(n: MindMapNode): String =
        n.text + if (n.children.isEmpty()) "" else n.children.joinToString(", ", "(", ")") { show(it) }

    @Test fun standardMinutes() {
        val md = """
            ## 회의 요약
            예산을 **확정**함.

            ## 주요 논의 사항
            - 채널 검토
              - 검색 광고
            - 일정: 12월 5일

            ## 결정 사항
            - 없음

            ## 할 일 (담당자 / 기한)
            - 김팀장: 견적 받기 (금요일)
            - **이대리**: 시안 작성 (기한: 미정)
            - 김팀장: 보고
            - 자료 정리

            ## 다음 회의
            - 언급 없음
        """.trimIndent()
        assertEquals(
            "주간회의(회의 요약(예산을 확정함.), 주요 논의 사항(채널 검토(검색 광고), 일정: 12월 5일), " +
                "할 일 (담당자 / 기한)(김팀장(견적 받기 (금요일), 보고), 이대리(시안 작성 (기한: 미정)), 자료 정리))",
            show(MindMap.parse("주간회의", md)),
        )
    }

    @Test fun formalMinutesDropDuplicateAgenda() {
        val md = "## 1. 회의 안건\n1. 예산\n2. 채용\n\n## 2. 안건별 논의 내용\n### 2-1. 예산\n- 동결함\n### 2-2. 채용\n- 2명\n\n" +
            "## 3. 결정 사항\n- 없음\n\n## 4. 향후 조치 사항\n- [박과장] 공고 (기한: 12월 1일)\n\n## 5. 기타 사항 및 차기 회의\n- 없음"
        assertEquals(
            "T(안건별 논의 내용(예산(동결함), 채용(2명)), 향후 조치 사항(박과장(공고 (기한: 12월 1일))))",
            show(MindMap.parse("T", md)),
        )
        // 논의가 안건을 다 다루지 못했으면(내용이 잘린 경우 등) 안건 목록을 남김
        val cut = "## 1. 회의 안건\n1. 예산\n2. 채용\n\n## 2. 안건별 논의 내용\n### 2-1. 예산\n- 동결함"
        assertEquals("T(회의 안건(예산, 채용), 안건별 논의 내용(예산(동결함)))", show(MindMap.parse("T", cut)))
    }

    @Test fun englishAndFreeText() {
        assertEquals("T(Summary(Ok), Action Items(Kim(Send it)))",
            show(MindMap.parse("T", "## Summary\nOk\n\n## Decisions\n- None\n\n## Action Items\n- Kim: Send it\n")))
        assertEquals("T(제목 없는 글, 둘째 줄)", show(MindMap.parse("T", "제목 없는 글\n---\n- 둘째 줄")))
        assertEquals("T", show(MindMap.parse("T", "  \n")))
    }

    @Test fun timesAreNotOwners() {
        assertEquals("T(할 일(오전 10:30 회의실 예약))", show(MindMap.parse("T", "## 할 일\n- 오전 10:30 회의실 예약")))
    }

    private val sample = MindMap.parse("T", (1..4).joinToString("\n") { s -> "## S$s\n" + (1..s).joinToString("\n") { "- item $it" } })
    private fun layout(collapsed: Set<String> = emptySet(), balanced: Boolean) =
        MindMapLayout.of(sample, collapsed, balanced, 30f, 10f) { _, d -> (if (d == 0) 100f else 80f) to 20f }

    @Test fun boxesNeverOverlap() {
        for (balanced in listOf(true, false)) {
            val b = layout(balanced = balanced).boxes
            assertEquals(1 + sample.descendants, b.size)
            for (i in b.indices) for (j in i + 1 until b.size) {
                val p = b[i]; val q = b[j]
                assertFalse("${p.node.id} ${q.node.id}", p.x < q.x + q.w && q.x < p.x + p.w && p.y < q.y + q.h && q.y < p.y + p.h)
            }
        }
    }

    @Test fun sidesAndCollapse() {
        assertFalse(layout(balanced = false).boxes.any { it.left })
        val both = layout(balanced = true)
        assertTrue(both.boxes.any { it.left } && both.boxes.any { it.depth == 1 && !it.left })
        assertEquals(listOf(0, 1, 2, 3), both.boxes.filter { it.depth == 1 }.map { it.branch })

        val folded = layout(sample.branchIds(1), balanced = true)
        assertEquals(5, folded.boxes.size)
        assertTrue(folded.boxes.filter { it.depth == 1 }.all { it.collapsed })
        assertEquals("0", folded.hit(0f, 0f, 0f)?.node?.id)
        assertEquals(null, folded.hit(9999f, 0f, 8f))
    }
}
