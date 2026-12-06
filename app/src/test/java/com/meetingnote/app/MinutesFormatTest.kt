package com.meetingnote.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class MinutesFormatTest {
    private val seoul = TimeZone.getTimeZone("Asia/Seoul")
    // 2026-10-31 14:00 KST
    private val at = 1793422800000L

    @Test fun headerFromMeetingInfo() {
        val h = MinutesFormat.header("3분기 마케팅 주간회의", at, 42 * 60_000L + 15_000, "3층 대회의실", "김팀장, 이대리,박주임", en = false, zone = seoul)
        assertEquals(
            """
            # 회의록: 3분기 마케팅 주간회의

            - **일시:** 2026-10-31 (토) 14:00 (42:15)
            - **장소:** 3층 대회의실
            - **참석자:** 김팀장, 이대리, 박주임
            - **작성:** AI 자동 작성 (기기 내 처리, 검토 필요)
            """.trimIndent(), h,
        )
    }

    @Test fun headerOmitsEmptyFields() {
        val h = MinutesFormat.header("Weekly sync", at, 0, " ", "", en = true, zone = seoul)
        assertEquals("# Minutes: Weekly sync\n\n- **Date:** 2026-10-31 (Sat) 14:00\n- **Prepared by:** AI (on-device, review required)", h)
    }

    @Test fun attendeeListSplitsAndDedupes() {
        assertEquals(listOf("김팀장", "이대리", "박주임"), MinutesFormat.attendeeList(" 김팀장,이대리\n박주임, 김팀장 ,, "))
        assertEquals(emptyList<String>(), MinutesFormat.attendeeList("  "))
    }

    @Test fun attendeesNoteOnlyWhenEntered() {
        assertEquals("", MinutesFormat.attendeesNote("", en = false))
        val ko = MinutesFormat.attendeesNote("김팀장, 이대리", en = false)
        assertTrue(ko.startsWith("참석자: 김팀장, 이대리\n"))
        assertTrue(ko.endsWith("\n"))
        assertTrue(MinutesFormat.attendeesNote("Kim, Lee", en = true).startsWith("Attendees: Kim, Lee\n"))
    }

    @Test fun styleFromKey() {
        assertEquals(MinutesStyle.FORMAL, MinutesStyle.from("formal"))
        assertEquals(MinutesStyle.STANDARD, MinutesStyle.from(null))
        assertEquals(MinutesStyle.STANDARD, MinutesStyle.from("unknown"))
    }

    @Test fun formatsHaveFiveSections() {
        for (style in MinutesStyle.entries) for (en in listOf(false, true)) {
            val body = MinutesFormat.body(style, en)
            assertEquals("$style en=$en", 5, body.lines().count { it.startsWith("## ") })
            assertFalse("들여쓰기가 프롬프트에 섞이면 안 됨", body.lines().any { it.startsWith(" ") })
            assertTrue(MinutesFormat.allSectionsRule(style, en).endsWith("\n"))
        }
        assertEquals("", MinutesFormat.styleRule(MinutesStyle.STANDARD, false))
        assertTrue(MinutesFormat.styleRule(MinutesStyle.FORMAL, false).contains("개조식"))
    }

    @Test fun noHeaderRuleWhenFormalOrAttendees() {
        assertEquals("", MinutesFormat.noHeaderRule(MinutesStyle.STANDARD, " , ", false))
        assertTrue(MinutesFormat.noHeaderRule(MinutesStyle.STANDARD, "김팀장", false).contains("머리말"))
        assertTrue(MinutesFormat.noHeaderRule(MinutesStyle.FORMAL, "", true).contains("header"))
    }

    @Test fun stripsModelWrittenHeader() {
        // Gemma 4 E2B가 참석자 안내를 받고 실제로 붙였던 머리말
        val out = "## 회의록\n\n**참석자:** 김팀장, 이대리\n\n## 회의 요약\n내용\n\n## 주요 논의 사항\n- a"
        assertEquals("## 회의 요약\n내용\n\n## 주요 논의 사항\n- a", MinutesFormat.stripPreamble(out, MinutesStyle.STANDARD, false))
        val ok = "## 1. 회의 안건\n1. a"
        assertEquals(ok, MinutesFormat.stripPreamble(ok, MinutesStyle.FORMAL, false))
        // 양식의 첫 제목이 없으면 건드리지 않음
        assertEquals(out, MinutesFormat.stripPreamble(out, MinutesStyle.FORMAL, false))
    }

    @Test fun firstSectionForTitle() {
        assertEquals("예산을 논의함.", MinutesFormat.firstSection("## 회의 요약\n예산을 논의함.\n\n## 주요 논의 사항\n- a"))
        assertEquals("1. 예산 확정\n2. 채널 검토", MinutesFormat.firstSection("## 1. 회의 안건\n1. 예산 확정\n2. 채널 검토\n\n## 2. 안건별 논의 내용\n### 2-1. 예산\n- a"))
        assertEquals("제목 없는 글", MinutesFormat.firstSection("제목 없는 글\n"))
    }

    @Test fun documentAndLanguage() {
        assertEquals("H\n\n## 회의 요약\n내용", MinutesFormat.document("H", "## 회의 요약\n내용\n"))
        assertEquals("H", MinutesFormat.document("H", null))
        assertTrue(MinutesFormat.isEnglish("## Summary\ntext"))
        assertTrue(MinutesFormat.isEnglish("## 1. Agenda\n1. x"))
        assertFalse(MinutesFormat.isEnglish("## 1. 회의 안건\n1. x"))
        assertFalse(MinutesFormat.isEnglish(null))
    }

    @Test fun previewForHomeCard() {
        assertEquals("예산을 **빼고** 논의함.".replace("**", ""), MinutesFormat.preview("## 회의 요약\n예산을 **빼고**\n논의함.\n\n## 주요 논의 사항\n- a"))
        assertEquals("예산 확정 · 채널 검토", MinutesFormat.preview("## 1. 회의 안건\n1. 예산 확정\n2. 채널 검토\n\n## 2. 안건별 논의 내용\n### 2-1. 예산\n- a"))
        assertEquals("Budget · Channels", MinutesFormat.preview("## 1. Agenda\n1. Budget\n2) Channels\n\n## 2. Discussion"))
        assertEquals("제목 없는 글 둘째 줄", MinutesFormat.preview("제목 없는 글\n- 둘째 줄"))
        // 공식 양식 소제목에 '요약'이 있어도 안건 목록을 보여 줌
        assertEquals("예산 확정 · 채널 검토", MinutesFormat.preview("## 1. 회의 안건\n1. 예산 확정\n2. 채널 검토\n\n## 2. 안건별 논의 내용\n### 2-1. 예산 요약\n- a"))
    }

    @Test fun firstHeadingMatchesFormat() {
        for (style in MinutesStyle.entries) for (en in listOf(false, true))
            assertTrue(MinutesFormat.body(style, en).lines().first().contains(MinutesFormat.firstHeading(style, en)))
    }
}
