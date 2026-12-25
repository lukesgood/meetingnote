package com.meetingnote.app

/**
 * 마인드맵 생성 지시문 (순수 로직).
 *
 * Gemma 4 E2B로 맞춘 형식 (2026-12-26 PC, testdata/meeting_long_ko.txt):
 *  - 규칙만 주면 형식 칸(원인·결론)을 기계적으로 채우고 미룬 안건을 빠뜨림 → 다른 회의로 만든 완성 예시를 보여 줌
 *  - 주제 사이의 영향 관계는 근거 문장을 붙이게 해도 지어내서 묻지 않음 (미룬 이유로 드러나게 함)
 *  - 긴 회의: 구간 메모를 모델이 다시 합치면 거의 베끼기만 하고 조건이 바뀌는 일도 있어, 구간마다 바로 마인드맵 형식으로
 *    쓰게 하고 모델은 '어느 주제끼리 같은 일인지'만 고름
 *  - 내용이 거의 없는 녹음(마이크 테스트)에서는 없는 회의를 통째로 지어냄 → [MindMap.grounded]로 걸러 냄
 *  - 형식이 흔들리면(굵은 글씨, 구분만 있는 줄) 길어져 뒤 주제가 잘림 → 답의 첫머리([PREFIX])를 정해 주고 온도 0 사용
 */
object MindMapPrompt {
    /** 답의 첫머리 */
    const val PREFIX = "## 1. "

    private val introKo = """
        당신은 회의 내용을 분석해 마인드맵으로 구조화하는 전문가입니다. 아래 회의 녹취록을 읽고, 회의록처럼 요약·결정·할 일로 나누지 말고 주제마다 무엇이 문제였고 왜 그렇게 되었는지 흐름이 보이게 정리하세요.

        규칙:
    """.trimIndent()

    private val rulesKo = """
        - 주제마다 배경, 문제, 의견, 결론, 미결, 할 일 중에서 녹취록에 실제로 나온 것만 쓰세요. 여러 의견이 나왔으면 의견을 여러 줄 쓰세요.
        - 결정하지 않고 미룬 것은 결론이 아니라 '미결'에 이유와 함께 쓰세요.
        - 이유·수치·조건은 그 줄 바로 아래에 들여쓴 줄로 쓰세요. 조건은 빠짐없이 정확하게 쓰세요.
        - 글머리표는 '-'만 쓰고 굵은 글씨는 쓰지 마세요. 구분과 내용은 '- 문제: 내용'처럼 한 줄에 쓰세요.
        - 각 줄은 30자 안팎의 짧은 구로 쓰고, 같은 내용을 두 번 쓰지 마세요.
        - 누가 하기로 한 일은 '할 일: 담당자 – 할 일 (기한)'으로 그 일이 나온 주제에 빠짐없이 쓰세요.
        - 녹취록에 없는 내용은 만들지 말고 숫자·날짜·이름은 원문 그대로 쓰세요. 맥락과 무관한 문장(방송 멘트 등)은 무시하세요.
    """.trimIndent()

    private val exampleKo = """
        다른 회의로 만든 예시(형식만 참고하고 내용은 쓰지 말 것):
        ## 1. 매장 이전 두 달 연기
        - 문제: 새 건물 소방 점검 미통과
          - 스프링클러 6곳 재시공 필요
        - 의견: 임시 매장을 열자
          - 월세 200만 원이 더 들어 반대
        - 결론: 이전일을 3월 2일로 변경
        - 할 일: 정과장 – 재점검 신청 (1월 9일)
        ## 2. 직원 충원은 보류
        - 배경: 주말 근무자 2명 부족
        - 미결: 충원 인원
          - 새 매장 크기가 정해져야 판단 가능
    """.trimIndent()

    private val introEn = """
        You are an expert at analyzing meetings and structuring them as mind maps. Read the meeting transcript below and organize it in English. Do not split it into summary/decisions/tasks like meeting minutes; for each topic, show what the problem was, why, and how it was resolved.

        Rules:
    """.trimIndent()

    private val rulesEn = """
        - Under each topic use only the labels that actually came up: Background, Problem, Opinion, Conclusion, Open, To do. If there were several opinions, write several Opinion lines.
        - If something was postponed without a decision, write it as 'Open' with the reason, not as a Conclusion.
        - Put reasons, numbers and conditions on indented lines directly below. State conditions completely and exactly.
        - Use only '-' bullets and no bold. Put the label and its content on one line, like '- Problem: content'.
        - Keep each line a short phrase of about 12 words. Do not repeat the same content.
        - Write every task someone committed to as 'To do: Owner – task (due)' under the topic it belongs to.
        - Never invent anything not in the transcript; keep numbers, dates and names as stated. Ignore out-of-context lines (broadcast phrases). The transcript may mix Korean and English; write everything in English.
    """.trimIndent()

    private val exampleEn = """
        Example from a different meeting (follow the format only, do not use its content):
        ## 1. Store move delayed two months
        - Problem: New building failed fire inspection
          - 6 sprinklers must be reinstalled
        - Opinion: Open a temporary store
          - Rejected: extra 2,000 dollars rent a month
        - Conclusion: Move on March 2
        - To do: Dana – request re-inspection (Jan 9)
        ## 2. Hiring on hold
        - Background: Short 2 weekend staff
        - Open: How many to hire
          - Depends on the size of the new store
    """.trimIndent()

    private val groupKo = """
        긴 회의를 구간별로 나눠 주제를 뽑은 목록입니다. 앞 구간에서 다루던 바로 그 일을 뒤 구간에서 이어서 다룬 주제끼리만 묶으세요.

        규칙:
        - 분야가 비슷하다는 이유로 묶지 마세요. 같은 일정, 같은 사건, 같은 결정을 다룰 때만 묶으세요.
        - 묶을 것만 한 줄에 하나씩 '번호, 번호: 주제 이름' 형식으로 쓰세요. 묶을 것이 없으면 '없음'만 쓰세요.

        주제 목록:
    """.trimIndent()

    private val groupEn = """
        Below are topics extracted from consecutive parts of one long meeting. Group only topics where a later part continues the very same matter from an earlier part.

        Rules:
        - Do not group topics just because they are in a similar area. Group them only if they are about the same schedule, the same incident or the same decision.
        - Write only the groups, one per line, as 'number, number: topic name' in English. If there is nothing to group, write only 'None'.

        Topics:
    """.trimIndent()

    private const val WHOLE_KO = "- 큰 주제 2~6개를 찾으세요. 주제 이름은 안건명이 아니라 결과가 드러나는 짧은 구로 쓰세요. 내용이 겹치는 주제는 하나로 합치세요."
    private const val PART_KO = "- 이 녹취록은 긴 회의의 일부입니다. 이 부분에 나온 큰 주제 1~4개를 찾고, 모두 합쳐 18줄 이내로 간결하게 쓰세요. 주제 이름은 안건명이 아니라 결과가 드러나는 짧은 구로 쓰세요. 내용이 겹치는 주제는 하나로 합치세요."
    private const val WHOLE_EN = "- Find 2 to 6 main topics. Name each topic with a short phrase that shows the outcome, not just the agenda item. Merge overlapping topics."
    private const val PART_EN = "- This transcript is one part of a long meeting. Find the 1 to 4 main topics in this part and write at most 18 lines in total. Name each topic with a short phrase that shows the outcome, not just the agenda item. Merge overlapping topics."

    /**
     * @param part 긴 회의의 한 구간이면 true
     * @param notes 용어 사전·참석자 안내 (없으면 빈 글)
     */
    fun map(transcript: String, part: Boolean, notes: String, en: Boolean): String = buildString {
        append(if (en) introEn else introKo).append('\n')
        append(if (en) (if (part) PART_EN else WHOLE_EN) else (if (part) PART_KO else WHOLE_KO)).append('\n')
        append(if (en) rulesEn else rulesKo).append("\n\n")
        append(if (en) exampleEn else exampleKo).append("\n\n")
        if (notes.isNotEmpty()) append(notes).append('\n')
        append(if (en) "Here is the meeting transcript.\n" else "다음은 회의 녹취록입니다.\n").append(transcript)
    }

    /** 같은 일을 이어서 다룬 주제끼리 묶기. 이름만으로는 엉뚱하게 묶어서 첫 내용을 함께 보여 준다 */
    fun group(topics: List<MindMap.Topic>, en: Boolean): String =
        (if (en) groupEn else groupKo) + "\n" + topics.mapIndexed { i, t ->
            "${i + 1}. ${t.name} (${t.lines.first().trim().removePrefix("- ").take(40)})"
        }.joinToString("\n")
}
