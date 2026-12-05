package com.meetingnote.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 회의록 양식 */
enum class MinutesStyle(val key: String) {
    /** 기본: 회의 요약 · 주요 논의 · 결정 · 할 일 · 다음 회의 */
    STANDARD("standard"),
    /** 공식 회의록: 안건 · 안건별 논의 · 결정 · 조치 사항 · 기타, 개조식 문체 */
    FORMAL("formal");

    companion object {
        fun from(key: String?): MinutesStyle = entries.firstOrNull { it.key == key } ?: STANDARD
    }
}

/**
 * 회의록의 형식(모델에게 주는 양식)과 머리말(앱이 직접 채우는 부분).
 *
 * 일시·소요 시간·장소·참석자는 모델이 쓰지 않고 회의 정보로 앱이 채운다 (소형 모델이 날짜·참석자를 지어내지 않도록).
 * 안드로이드에 의존하지 않는 순수 로직 (단위 테스트 대상).
 */
object MinutesFormat {

    private val standardKo = """
        ## 회의 요약
        (자신의 말로 3문장 이내. 녹취록 문장을 그대로 옮기지 말 것)

        ## 주요 논의 사항
        - 항목별로 정리

        ## 결정 사항
        - 참석자가 명시적으로 합의·확정한 내용만 (없으면 '없음')

        ## 할 일 (담당자 / 기한)
        - 담당자: 할 일 (기한) — 누군가 하기로 한 일만 (없으면 '없음')

        ## 다음 회의
        - 일시 (언급이 없으면 '언급 없음')
    """.trimIndent()

    private val standardEn = """
        ## Summary
        (Up to 3 sentences in your own words. Do not copy transcript sentences.)

        ## Key Discussion Points
        - One bullet per topic

        ## Decisions
        - Only what participants explicitly agreed on (write 'None' if there are none)

        ## Action Items (Owner / Due)
        - Owner: task (due) — only tasks someone committed to (write 'None' if there are none)

        ## Next Meeting
        - Date/time ('Not mentioned' if not discussed)
    """.trimIndent()

    private val formalKo = """
        ## 1. 회의 안건
        1. (안건)

        ## 2. 안건별 논의 내용
        ### 2-1. (안건명)
        - (누가 어떤 의견·제안을 했는지, 핵심 사실·수치·일정)

        ## 3. 결정 사항
        - 참석자가 명시적으로 합의·확정한 내용만 (없으면 '없음')

        ## 4. 향후 조치 사항
        - [담당자] 조치 내용 (기한: 날짜) — 누군가 하기로 한 일만, 언급되지 않은 담당자·기한은 '미정' (없으면 '없음')

        ## 5. 기타 사항 및 차기 회의
        - 미해결 사항, 다음 회의 일시 (없으면 '없음')
    """.trimIndent()

    private val formalEn = """
        ## 1. Agenda
        1. (agenda item)

        ## 2. Discussion
        ### 2-1. (agenda item)
        - (who said or proposed what; key facts, numbers, dates)

        ## 3. Decisions
        - Only what participants explicitly agreed on (write 'None' if there are none)

        ## 4. Action Items
        - [Owner] Task (Due: date) — only tasks someone committed to; write 'TBD' for an owner or date not mentioned ('None' if there are none)

        ## 5. Other / Next Meeting
        - Open issues, next meeting date/time ('None' if nothing)
    """.trimIndent()

    /** 모델에게 주는 본문 양식 */
    fun body(style: MinutesStyle, en: Boolean): String = when (style) {
        MinutesStyle.STANDARD -> if (en) standardEn else standardKo
        MinutesStyle.FORMAL -> if (en) formalEn else formalKo
    }

    /** 긴 회의(구간 메모 종합)에서 모든 항목을 빠짐없이 쓰도록 하는 지시문 */
    fun allSectionsRule(style: MinutesStyle, en: Boolean): String = when (style) {
        MinutesStyle.STANDARD ->
            if (en) "Do not copy the notes; merge similar points and rewrite them. Write at most 8 Key Discussion Points, one sentence each.\n" +
                "Write all five sections (Summary, Key Discussion Points, Decisions, Action Items, Next Meeting) with the exact headings (## …) below.\n"
            else "구간 메모를 그대로 옮기지 말고, 비슷한 내용은 하나로 묶어 다시 쓰세요. 주요 논의 사항은 최대 8개, 각 항목은 한 문장으로 쓰세요.\n" +
                "회의 요약, 주요 논의 사항, 결정 사항, 할 일, 다음 회의 다섯 항목을 아래 형식의 제목(## …) 그대로 모두 빠짐없이 쓰세요.\n"
        MinutesStyle.FORMAL ->
            if (en) "Do not copy the notes; merge similar points and rewrite them. Use at most 5 agenda items, with at most 3 one-sentence bullets each.\n" +
                "Write all five sections (1. Agenda, 2. Discussion, 3. Decisions, 4. Action Items, 5. Other / Next Meeting) with the exact headings (## …) below.\n"
            else "구간 메모를 그대로 옮기지 말고, 비슷한 내용은 하나로 묶어 다시 쓰세요. 안건은 최대 5개, 안건별 논의는 각 3줄 이내의 한 문장으로 쓰세요.\n" +
                "1. 회의 안건, 2. 안건별 논의 내용, 3. 결정 사항, 4. 향후 조치 사항, 5. 기타 사항 및 차기 회의 다섯 항목을 아래 형식의 제목(## …) 그대로 모두 빠짐없이 쓰세요.\n"
    }

    /** 양식별 문체·머리말 지시문 (기본 양식은 없음) */
    fun styleRule(style: MinutesStyle, en: Boolean): String = when {
        style != MinutesStyle.FORMAL -> ""
        en -> "Use a formal, objective minutes tone: short phrases, no filler or small talk. " +
            "Do not write a title, date or attendee header; start with the first heading below.\n"
        else -> "공식 회의록 문체(개조식)로 쓰세요: 문장은 '~함', '~하기로 함', '~예정', '~필요'로 간결하게 끝맺고 잡담·감탄사·반복 발언은 빼세요. " +
            "제목·일시·참석자 머리말은 쓰지 말고 아래 첫 제목부터 시작하세요.\n"
    }

    /** 참석자 입력을 이름 목록으로 (쉼표·줄바꿈 구분) */
    fun attendeeList(attendees: String): List<String> =
        attendees.split(',', '\n', '，', '、').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 참석자 안내: 화자 분리가 없으므로 담당자·발언자 표기를 이 이름에 맞추게 한다 */
    fun attendeesNote(attendees: String, en: Boolean): String {
        val names = attendeeList(attendees)
        return when {
            names.isEmpty() -> ""
            en -> "Attendees: ${names.joinToString(", ")}\n" +
                "When the transcript mentions these people, spell their names exactly as above for speakers and owners. " +
                "The transcript has no speaker labels, so do not guess who said or owns something unless it is clear from the text.\n"
            else -> "참석자: ${names.joinToString(", ")}\n" +
                "녹취록에 이 사람들이 언급되면 발언자·담당자 이름을 위 표기대로 쓰세요. " +
                "녹취록에는 화자 표시가 없으니, 누가 말했거나 맡았는지 내용으로 분명하지 않으면 추측해서 이름을 붙이지 마세요.\n"
        }
    }

    /**
     * 회의록 머리말. 모델이 아니라 회의 정보로 채운다. 입력하지 않은 장소·참석자는 줄을 생략.
     * @param zone 테스트용 (기본은 기기 시간대)
     */
    fun header(
        title: String, createdAt: Long, durationMs: Long, place: String, attendees: String,
        en: Boolean, zone: TimeZone = TimeZone.getDefault(),
    ): String {
        val date = SimpleDateFormat(if (en) "yyyy-MM-dd (EEE) HH:mm" else "yyyy-MM-dd (E) HH:mm", if (en) Locale.ENGLISH else Locale.KOREAN)
            .apply { timeZone = zone }.format(Date(createdAt))
        val names = attendeeList(attendees)
        return buildString {
            append(if (en) "# Minutes: " else "# 회의록: ").append(title.trim()).append("\n\n")
            append(if (en) "- **Date:** " else "- **일시:** ").append(date)
            if (durationMs > 0) append(" (").append(formatTime(durationMs)).append(")")
            append("\n")
            if (place.isNotBlank()) append(if (en) "- **Place:** " else "- **장소:** ").append(place.trim()).append("\n")
            if (names.isNotEmpty()) append(if (en) "- **Attendees:** " else "- **참석자:** ").append(names.joinToString(", ")).append("\n")
            append(if (en) "- **Prepared by:** AI (on-device, review required)" else "- **작성:** AI 자동 작성 (기기 내 처리, 검토 필요)")
        }
    }

    /** 머리말 + 본문 (공유·복사용) */
    fun document(header: String, minutes: String?): String =
        if (minutes.isNullOrBlank()) header else header + "\n\n" + minutes.trim()

    /** 회의록의 첫 항목 본문 (기본 양식의 '회의 요약', 공식 양식의 '회의 안건'). 제목 생성에 사용 */
    fun firstSection(minutes: String): String {
        val lines = minutes.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") }
        if (start < 0) return minutes.trim()
        return lines.drop(start + 1).takeWhile { !it.startsWith("## ") }.joinToString("\n").trim()
    }

    /** 회의록 본문이 영어 양식인지 (머리말 언어를 본문에 맞추기 위함. 설정을 바꾼 뒤에도 예전 회의는 그대로) */
    fun isEnglish(minutes: String?): Boolean =
        minutes?.lineSequence()?.firstOrNull { it.startsWith("## ") }
            ?.let { h -> h.none { it in '가'..'힣' } } ?: false
}
