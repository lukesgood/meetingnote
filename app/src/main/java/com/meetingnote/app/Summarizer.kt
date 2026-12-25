package com.meetingnote.app

import com.meetingnote.llama.GenerationStats
import com.meetingnote.llama.LlamaModel

/** 사용자가 회의록 작성을 중단함 (오류가 아님) */
class SummaryCancelled : Exception("회의록 작성을 중단했습니다")

/**
 * 온디바이스 LLM 회의록 생성.
 *
 * - 녹취록이 짧으면 한 번에 회의록 생성
 * - 길면 Map-Reduce: 구간별 요약 메모 → 메모들을 합쳐 최종 회의록
 *   (n_ctx 4096 안에서 동작하도록 실제 토큰 수로 분할)
 * - 지시문은 user 턴에 포함 (소형 모델에서 system 프롬프트보다 형식 준수가 좋았음)
 */
class Summarizer(
    private val llm: LlamaModel,
    private val spec: ModelSpec,
    private val nCtx: Int = 4096,
    vocabulary: String = "",
    /** 회의록 언어: "ko" 한국어, "en" 영어 (녹취록이 한·영 혼합이어도 이 언어로 작성) */
    private val lang: String = "ko",
    /** 회의록 양식 (기본 / 공식 회의록) */
    private val style: MinutesStyle = MinutesStyle.STANDARD,
    /** 참석자 (쉼표 구분). 담당자·발언자 이름 표기에 사용 */
    private val attendees: String = "",
    /** 진행률·남은 시간 추정 (화면 표시용) */
    val tracker: SummaryTracker = SummaryTracker(30.0, 6.0),
) {
    private val en get() = lang == "en"
    data class Progress(val stage: String, val step: Int, val total: Int)

    private val terms = vocabulary.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    /** 음성인식 오류 교정용 용어 안내 */
    private val termsNote get() = when {
        terms.isEmpty() -> ""
        en -> "Reference terms (correct spelling): ${terms.joinToString(", ")}\n" +
            "If the transcript contains words that sound like these terms but were misrecognized, use the spelling above.\n"
        else -> "참고 용어(정확한 표기): ${terms.joinToString(", ")}\n" +
            "녹취록에서 이 용어와 발음이 비슷하게 잘못 인식된 단어는 위 표기로 고쳐 쓰세요.\n"
    }

    private val attendeesNote = MinutesFormat.attendeesNote(attendees, lang == "en")
    private val minutesFormat get() = MinutesFormat.body(style, en)

    private fun finalPrompt(body: String, isNotes: Boolean): String {
        if (en) return buildString {
            val what = if (isNotes) "section notes of a meeting" else "meeting transcript"
            append("You are an expert minute-taker. Read the $what below and write meeting minutes in English using the format below.\n")
            append("The transcript may mix Korean and English; write everything in English.\n")
            append("Never invent anything not in the transcript; keep numbers, dates and owners exactly as stated.\n")
            append("The transcript comes from speech recognition, so some words may be wrong — interpret them from context.\n")
            append("Ignore sentences unrelated to the meeting flow (broadcast phrases, out-of-context lines) as recognition errors.\n")
            append("Do not turn simple questions, confirmations or remarks into decisions or action items.\n")
            append("If there is almost no meeting content (mic test, brief chat), say so in one sentence in the ${MinutesFormat.firstHeading(style, true)} section and write 'None' for the other sections.\n")
            if (isNotes) {
                // 긴 회의: 메모를 그대로 옮기면 길이 한도에 걸려 뒤 항목(결정·할 일·다음 회의)이 잘림 (2026-11-20, 31분 회의)
                append(MinutesFormat.allSectionsRule(style, true))
            }
            append(MinutesFormat.styleRule(style, true)).append(MinutesFormat.noHeaderRule(style, attendees, true))
            append(termsNote).append(attendeesNote)
            append("\n").append(minutesFormat).append("\n\n")
            append("Here is the $what.\n")
            append(body)
        }
        val what = if (isNotes) "회의를 구간별로 정리한 메모" else "회의 녹취록"
        // 들여쓰기 공백이 프롬프트에 섞이지 않도록 줄 단위로 조립 (불필요한 토큰 절약)
        return buildString {
            append("당신은 회의록 작성 전문가입니다. 아래 $what 를 읽고 다음 형식의 한국어 회의록을 작성하세요.\n")
            append("녹취록에 없는 내용은 절대 만들지 말고, 숫자·날짜·담당자는 원문 그대로 쓰세요.\n")
            append("녹취록은 음성인식 결과라 일부 단어가 틀릴 수 있으니 문맥에 맞게 해석하세요.\n")
            append("회의 흐름과 무관한 문장(방송 멘트, 앞뒤 맥락 없이 튀는 문장)은 음성인식 오류로 보고 무시하세요.\n")
            append("단순한 질문·확인·혼잣말을 결정 사항이나 할 일로 바꾸지 마세요.\n")
            append("회의다운 내용이 거의 없으면(마이크 테스트, 짧은 잡담 등) ${MinutesFormat.firstHeading(style, false)}에 그 사실을 한 문장으로 쓰고 나머지 항목은 '없음'으로 쓰세요.\n")
            if (isNotes) {
                // 긴 회의: 메모를 그대로 옮기면 길이 한도에 걸려 뒤 항목(결정·할 일·다음 회의)이 잘림 (2026-11-20, 31분 회의)
                append(MinutesFormat.allSectionsRule(style, false))
            }
            append(MinutesFormat.styleRule(style, false)).append(MinutesFormat.noHeaderRule(style, attendees, false))
            append(termsNote).append(attendeesNote)
            append("\n").append(minutesFormat).append("\n\n")
            append("다음은 $what 입니다.\n")
            append(body)
        }
    }

    private fun mapPrompt(part: String, idx: Int, total: Int) = if (en) buildString {
        append("Below is part ($idx/$total) of a meeting transcript (may mix Korean and English). In English, list only the key discussion points, ")
        append("decisions, action items (owner/due) and schedule from this part as bullets (-), at most 10 lines, each a short single sentence. Mention each item once. ")
        append("Do not invent anything; keep numbers and dates as stated. Ignore out-of-context lines (broadcast phrases) as recognition errors.\n")
        append(termsNote).append(attendeesNote)
        append("\n").append(part)
    } else buildString {
        append("다음은 회의 녹취록의 일부($idx/$total)입니다. 이 부분에서 나온 핵심 논의, 결정 사항, 할 일(담당자/기한), 일정만 ")
        append("글머리표(-)로 최대 10줄 이내로 간결하게 정리하세요. 각 줄은 짧은 한 문장으로 쓰세요. 같은 내용은 한 번만 쓰세요. ")
        append("녹취록에 없는 내용은 만들지 마세요. 숫자와 날짜는 원문 그대로 쓰세요. ")
        append("맥락과 무관한 문장(방송 멘트 등)은 음성인식 오류이므로 무시하세요.\n")
        append(termsNote).append(attendeesNote)
        append("\n").append(part)
    }

    /**
     * 최종 회의록 생성 한도. 공식 양식은 안건별 논의가 더해져 더 길다
     * (2026-12-05 PC, 안건 4개 회의: 기본 한도 900에서는 911토큰이 필요해 끝이 잘림 → 1100)
     */
    private val maxOut = if (style == MinutesStyle.FORMAL) 1100 else 900
    /** 최종 회의록 예상 생성 토큰 (남은 시간 추정용) */
    private val finalGen = if (style == MinutesStyle.FORMAL) 600 else 380
    /** 참석자 안내·공식 양식으로 지시문이 길어진 만큼 녹취록 예산에서 뺀다 (기본 양식·참석자 없음이면 0) */
    private val extraTokens by lazy {
        val notes = attendeesNote + MinutesFormat.styleRule(style, en) + MinutesFormat.noHeaderRule(style, attendees, en)
        val formatDiff = if (style == MinutesStyle.STANDARD) 0
            else (llm.countTokens(minutesFormat) - llm.countTokens(MinutesFormat.body(MinutesStyle.STANDARD, en))).coerceAtLeast(0)
        (if (notes.isEmpty()) 0 else llm.countTokens(notes)) + formatDiff
    }
    private val singlePassBudget get() = nCtx - maxOut - 400 - extraTokens
    private val chunkBudget get() = nCtx - 600 - 300 - (if (attendeesNote.isEmpty()) 0 else llm.countTokens(attendeesNote))

    fun summarize(
        transcript: List<TranscriptLine>,
        onProgress: (Progress) -> Unit,
        onText: (String) -> Unit,
    ): Pair<String, List<GenerationStats>> {
        val stats = mutableListOf<GenerationStats>()
        val full = transcript.joinToString("\n") { it.text }
        require(full.isNotBlank()) { "녹취록이 비어 있습니다" }

        val allLines = transcript.indices
        if (llm.countTokens(full) <= singlePassBudget) {
            val final = SummaryTracker.Step(SummaryTracker.Kind.FINAL, "회의록 작성", llm.countTokens(finalPrompt(full, false)), finalGen, allLines)
            tracker.plan(listOf(final, SummaryTracker.Step(SummaryTracker.Kind.TITLE, "제목", 150, 16)))
            onProgress(Progress("회의록 작성", 1, 1))
            val out = MinutesFormat.stripPreamble(run(finalPrompt(full, false), maxOut, stats, onText, final), style, en)
            return out to stats
        }

        // Map: 토큰 예산에 맞춰 녹취록 분할 (문장 단위)
        val ranges = splitRanges(transcript.map { it.text }, chunkBudget)
        val chunks = ranges.map { r -> r.joinToString("") { transcript[it].text + "\n" } }
        val readSteps = chunks.mapIndexed { i, part ->
            SummaryTracker.Step(SummaryTracker.Kind.READ, "구간 ${i + 1}", llm.countTokens(mapPrompt(part, i + 1, chunks.size)), 200, ranges[i])
        }
        val final = SummaryTracker.Step(SummaryTracker.Kind.FINAL, "회의록 작성", chunks.size * 220 + 700, finalGen)
        tracker.plan(readSteps + final + SummaryTracker.Step(SummaryTracker.Kind.TITLE, "제목", 150, 16))
        val notes = chunks.mapIndexed { i, part ->
            onProgress(Progress("구간 요약", i + 1, chunks.size + 1))
            onText("") // 화면 초기화 신호
            run(mapPrompt(part, i + 1, chunks.size), 300, stats, onText, readSteps[i])
        }

        // Reduce: 메모가 길면 한 번 더 압축
        var merged = notes.mapIndexed { i, n -> "[구간 ${i + 1}]\n$n" }.joinToString("\n\n")
        if (llm.countTokens(merged) > singlePassBudget) {
            val groups = splitByTokens(notes, chunkBudget)
            val steps = groups.map { g -> SummaryTracker.Step(SummaryTracker.Kind.COMPRESS, "메모 압축", llm.countTokens(g), 200).also { tracker.insertBeforeFinal(it) } }
            merged = groups.mapIndexed { i, g ->
                onProgress(Progress("메모 압축", i + 1, groups.size))
                onText("")
                run(mapPrompt(g, i + 1, groups.size), 300, stats, onText, steps[i])
            }.joinToString("\n\n")
        }
        onProgress(Progress("회의록 작성", chunks.size + 1, chunks.size + 1))
        onText("")
        val out = MinutesFormat.stripPreamble(run(finalPrompt(merged, true), maxOut, stats, onText, final), style, en)
        return out to stats
    }

    /**
     * 내용 중심 마인드맵: 녹취록을 다시 읽어 주제마다 문제·이유·의견·결론·미결의 흐름으로 정리한 글 ([MindMap.parse] 형식).
     * 긴 회의는 구간별로 만든 뒤, 같은 일을 다루는 주제끼리 묶을 번호만 모델에게 묻고 내용은 그대로 합친다.
     * @throws MindMapEmpty 회의다운 내용이 없을 때
     */
    fun mindMap(transcript: List<TranscriptLine>, onText: (String) -> Unit): Pair<String, List<GenerationStats>> {
        val stats = mutableListOf<GenerationStats>()
        val full = transcript.joinToString("\n") { it.text }
        if (full.length < MAP_MIN_CHARS) throw MindMapEmpty()
        val notes = termsNote + attendeesNote
        fun budget(part: Boolean, out: Int) = nCtx - out - 64 - llm.countTokens(MindMapPrompt.map("", part, notes, en))
        /** 생성 한도까지 쓴 경우 끊긴 마지막 줄은 버림 */
        fun write(prompt: String, max: Int, step: SummaryTracker.Step, show: (String) -> Unit): String {
            val out = run(prompt, max, stats, show, step, prefix = MindMapPrompt.PREFIX, temperature = 0f)
            return if (stats.last().genTokens >= max - 1) MindMap.dropCutLine(out) else out
        }

        if (llm.countTokens(full) <= minOf(budget(false, MAP_OUT), MAP_IN)) {
            val prompt = MindMapPrompt.map(full, false, notes, en)
            val step = SummaryTracker.Step(SummaryTracker.Kind.FINAL, "마인드맵", llm.countTokens(prompt), 700, transcript.indices)
            tracker.plan(listOf(step))
            val topics = MindMap.grounded(MindMap.topics(write(prompt, MAP_OUT, step, onText)), full).ifEmpty { throw MindMapEmpty() }
            return MindMap.assemble(topics, topics.indices.map { MindMap.Group(null, listOf(it)) }) to stats
        }

        val ranges = splitRanges(transcript.map { it.text }, minOf(budget(true, MAP_PART_OUT), MAP_IN))
        // 구간 경계에서 논의가 끊겨 결론을 놓치지 않게 앞 구간의 끝 몇 문장을 겹쳐 읽음
        val texts = ranges.map { r -> ((r.first - MAP_OVERLAP).coerceAtLeast(0)..r.last).joinToString("\n") { transcript[it].text } }
        val prompts = texts.map { MindMapPrompt.map(it, true, notes, en) }
        val steps = prompts.mapIndexed { i, p ->
            SummaryTracker.Step(SummaryTracker.Kind.READ, "구간 ${i + 1}", llm.countTokens(p), 600, ranges[i])
        }
        val group = SummaryTracker.Step(SummaryTracker.Kind.FINAL, "주제 묶기", 200 + 40 * 3 * ranges.size, 30)
        tracker.plan(steps + group)
        val topics = mutableListOf<MindMap.Topic>()
        prompts.forEachIndexed { i, p ->
            onText("")
            topics += MindMap.grounded(MindMap.topics(write(p, MAP_PART_OUT, steps[i], onText)), texts[i])
        }
        if (topics.isEmpty()) throw MindMapEmpty()
        onText("")
        val answer = if (topics.size < 3) "" else run(MindMapPrompt.group(topics, en), 40 + 20 * topics.size, stats, {}, group, temperature = 0f)
        return MindMap.assemble(topics, MindMap.parseGroups(answer, topics.size)) to stats
    }

    @Volatile private var cancelled = false

    /** 중단 요청: 진행 중인 단계를 멈추고 남은 단계(구간 요약·종합)도 시작하지 않는다 */
    fun cancel() { cancelled = true; llm.cancel() }

    /** 회의록의 첫 항목(기본 양식은 '회의 요약', 공식 양식은 '회의 안건')으로 짧은 제목 생성 (프롬프트를 짧게 유지해 수 초 내 완료) */
    fun makeTitle(minutes: String): String? {
        val summary = MinutesFormat.firstSection(minutes).take(400)
        if (summary.isBlank()) return null
        val formal = style == MinutesStyle.FORMAL
        val prompt = if (en)
            "Based on this meeting ${if (formal) "agenda" else "summary"}, reply with a single short English title (max 8 words). " +
                "No quotes or explanation, only the title.\n\n$summary"
        else "다음 회의 ${if (formal) "안건" else "요약"}을 보고 회의 제목을 20자 이내의 한국어 명사구 하나로만 답하세요. " +
                "따옴표나 설명 없이 제목만 쓰세요.\n\n$summary"
        val t = run(prompt, 32, mutableListOf(), {}, tracker.step(SummaryTracker.Kind.TITLE))
            .lineSequence().firstOrNull { it.isNotBlank() }
            ?.trim()?.trim('"', '\'', '“', '”', '*', '#', ' ')?.removePrefix("제목:")?.removePrefix("Title:")?.trim()
        return t?.takeIf { it.length in 2..60 }
    }

    private fun run(
        user: String, maxTokens: Int, stats: MutableList<GenerationStats>, onText: (String) -> Unit,
        step: SummaryTracker.Step? = null,
        /** 답의 첫머리로 정해 줄 글 (결과에 포함) */
        prefix: String = "",
        temperature: Float = 0.2f,
    ): String {
        // 네이티브의 중단 플래그는 다음 호출에서 초기화되므로(중단해도 다음 구간이 이어서 실행됨) 여기서 직접 확인
        if (cancelled) throw SummaryCancelled()
        val prompt = llm.formatChat(null, user, spec.assistantPrefix + prefix)
        step?.let { tracker.begin(it, llm.countTokens(prompt)) }
        val sb = StringBuilder(prefix)
        val st = try {
            llm.generate(
                prompt, maxTokens = maxTokens, temperature = temperature, repeatPenalty = 1.05f,
                onPrompt = if (step != null) { d, t -> tracker.onPrompt(d, t) } else null,
            ) {
                if (step != null) tracker.onToken()
                sb.append(it)
                onText(stripThink(sb.toString()))
                !cancelled
            }
        } catch (e: IllegalStateException) {
            if (cancelled) throw SummaryCancelled() else throw e
        }
        // 생성 도중 멈추면 잘린 글이 정상 결과처럼 돌아오므로 완성본으로 쓰지 않는다
        if (cancelled) throw SummaryCancelled()
        if (step != null) tracker.end(st)
        stats += st
        return stripThink(sb.toString()).trim()
    }

    /**
     * 균등 분할: 예산을 넘지 않는 최소 조각 수를 구한 뒤 조각 크기를 고르게 맞춘다.
     * (예: 3600토큰 → 3200+400 대신 1800+1800. 긴 프롬프트일수록 토큰당 처리 속도가 떨어지므로 유리)
     */
    /** splitByTokens와 같은 분할을 줄 번호 범위로 (진행 화면에서 지금 읽는 구간 표시용) */
    private fun splitRanges(lines: List<String>, budget: Int): List<IntRange> {
        val counts = lines.map { llm.countTokens(it) + 1 }
        val total = counts.sum()
        val n = (total + budget - 1) / budget
        val target = if (n <= 1) budget else (total + n - 1) / n
        val out = mutableListOf<IntRange>()
        var start = 0; var curTok = 0
        for (i in lines.indices) {
            if (curTok + counts[i] > target && i > start && out.size < n - 1) {
                out += start until i; start = i; curTok = 0
            }
            curTok += counts[i]
        }
        if (start < lines.size) out += start until lines.size
        return out
    }

    private fun splitByTokens(lines: List<String>, budget: Int): List<String> {
        val counts = lines.map { llm.countTokens(it) + 1 }
        val total = counts.sum()
        val n = (total + budget - 1) / budget
        val target = if (n <= 1) budget else (total + n - 1) / n
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var curTok = 0
        for ((line, t) in lines.zip(counts)) {
            if (curTok + t > target && cur.isNotEmpty() && out.size < n - 1) {
                out += cur.toString(); cur.clear(); curTok = 0
            }
            cur.append(line).append('\n'); curTok += t
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    companion object {
        /** 마인드맵 생성 한도: 회의 전체 / 긴 회의의 한 구간 */
        private const val MAP_OUT = 1200
        private const val MAP_PART_OUT = 800
        /** 한 번에 읽는 녹취록 토큰. 더 길면 출력 한도 안에 뒤쪽 주제가 들어가지 못해 구간을 나눔 */
        private const val MAP_IN = 2000
        /** 구간끼리 겹쳐 읽는 문장 수 */
        private const val MAP_OVERLAP = 8
        /** 이보다 짧은 녹취록은 만들지 않음 (마이크 테스트 등) */
        private const val MAP_MIN_CHARS = 150
        private val thinkRe = Regex("(?s)<think>.*?(</think>|$)")
        fun stripThink(s: String) = s.replace(thinkRe, "").trimStart()
    }
}
