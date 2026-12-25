package com.meetingnote.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MindMapTest {
    /** "텍스트(자식, 자식)" 꼴로 */
    private fun show(n: MindMapNode): String =
        n.text + if (n.children.isEmpty()) "" else n.children.joinToString(", ", "(", ")") { show(it) }

    @Test fun parsesTopicsAndDetails() {
        val md = """
            네, 정리했습니다.
            ## 1. 포털 오픈 연기
            - **문제:** 일정이 빠듯함
              - API가 12월 12일에 나옴
            - 결정: 1월 12일로 변경
            - 할 일:
                - 이대리 – API 일정 확인 (오늘 중)
            - 미결: 없음
            - 할 일: (없음)

            ## 2. 내용 없는 주제
        """.trimIndent()
        assertEquals(
            "주간회의(포털 오픈 연기(문제: 일정이 빠듯함(API가 12월 12일에 나옴), 결론: 1월 12일로 변경, 할 일(이대리 – API 일정 확인 (오늘 중))))",
            show(MindMap.parse("주간회의", md)),
        )
        // 제목 없는 답(회의 내용이 없다는 안내 등)은 빈 지도
        assertTrue(MindMap.parse("T", "녹취록에 논의된 내용이 없습니다.").children.isEmpty())
        assertTrue(MindMap.topics("녹취록에 논의된 내용이 없습니다.").isEmpty())
    }

    @Test fun labels() {
        assertEquals(2, MindMap.labelLength("문제: 일정"))
        assertEquals(3, MindMap.labelLength("할 일: 이대리 – 확인"))
        assertEquals(0, MindMap.labelLength("오전 10:30 회의"))
        assertEquals(0, MindMap.labelLength("그냥 문장"))
        assertTrue(MindMap.isConclusion("Conclusion: Move") && MindMap.isConclusion("결론: 변경"))
        assertTrue(MindMap.isOpen("미결: 도입 여부") && !MindMap.isOpen("문제: 미결 안건"))
    }

    @Test fun groupsKeepEveryTopic() {
        // Gemma 4 E2B의 실제 답: 번호 중복(3)과 누락(13)
        val answer = " 1, 2: 시스템 및 서비스 문제\n3, 5: 결제 관련 이슈 대응\n4, 11: 인력 운영 계획 조정\n6: 보안 관리 강화\n" +
            "7, 8: 교육 및 예산 관련 사항\n9, 10: 인력 채용 및 운영\n12, 14: 내부 시스템 및 문서 개선\n3: API 제공 지연"
        val g = MindMap.parseGroups(answer, 14)
        assertEquals((0 until 14).toList(), g.flatMap { it.topics }.sorted())
        assertEquals(listOf(12), g.last().topics)
        assertEquals("결제 관련 이슈 대응", g.first { 2 in it.topics }.name)
        assertEquals(null, g.first { 5 in it.topics }.name)
        // 엉뚱한 답이나 전부 한 묶음이면 묶지 않음
        for (bad in listOf("", "묶을 수 없습니다", "1, 2, 3: 전체", "7, 9: 없는 번호"))
            assertEquals(listOf(listOf(0), listOf(1), listOf(2)), MindMap.parseGroups(bad, 3).map { it.topics })
    }

    @Test fun assembleKeepsContent() {
        val topics = MindMap.topics("## 1. 가\n- 문제: a\n  - 이유\n## 나\n- b\n## 다\n- c")
        val md = MindMap.assemble(topics, MindMap.parseGroups("1, 3: 큰 주제\n2", 3))
        assertEquals("T(큰 주제(가(문제: a(이유)), 다(c)), 나(b))", show(MindMap.parse("T", md)))
        assertEquals("## 가\n- a", MindMap.dropCutLine("## 가\n- a\n- 끊긴 줄이"))
    }

    @Test fun promptsAreClean() {
        for (en in listOf(true, false)) for (part in listOf(true, false)) {
            val p = MindMapPrompt.map("본문", part, "", en)
            assertTrue(p.endsWith("\n본문"))
            assertFalse("\n    " in p || "FIRST" in p)
        }
        val g = MindMapPrompt.group(MindMap.topics("## 가\n- 문제: a\n## 나\n- b"), false)
        assertTrue(g, g.endsWith("주제 목록:\n1. 가 (문제: a)\n2. 나 (b)"))
    }

    @Test fun inventedTopicsAreDropped() {
        // Gemma 4 E2B가 마이크 테스트에서 실제로 지어낸 주제
        val invented = MindMap.topics("## 예산 집행 검토\n- 배경: 예상치 못한 비용 발생 가능성\n- 문제: 추가 예산 사용 여부 결정 필요\n- 할 일: 김대리 – 비용 절감 방안 검토 (다음 주 금요일)")
        assertTrue(MindMap.grounded(invented, "아 아 마이크 테스트 하나 둘 셋. 잘 들리나요? 네 잘 들립니다.").isEmpty())
        val real = MindMap.topics("## 출시 확정\n- 문제: 버그 12건 중 3건 남음\n- 결론: 출시일은 12월 1일로 확정")
        val said = "발견된 버그 12건 중에 9건을 수정했고 3건 남았습니다. 출시일은 12월 1일로 확정하겠습니다."
        assertEquals(1, MindMap.grounded(real, said).size)
        // 녹취록에 없는 연도만 떼어 냄
        val year = MindMap.topics("## 2024년 출시 확정\n- 결론: 2026년 12월 1일로 확정")
        assertEquals(listOf(MindMap.Topic("출시 확정", listOf("- 결론: 2026년 12월 1일로 확정"))), MindMap.grounded(year, "2026년 12월 1일로 확정하겠습니다."))
        // 한국어 회의를 영어로 정리한 주제는 표현을 비교할 수 없으므로 남김
        val english = MindMap.topics("## Launch confirmed\n- Problem: 3 of 12 bugs remain\n- Conclusion: Launch on December 1")
        assertEquals(1, MindMap.grounded(english, said).size)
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
