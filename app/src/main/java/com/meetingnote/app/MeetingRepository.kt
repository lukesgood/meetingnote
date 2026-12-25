package com.meetingnote.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 녹취록 한 문장.
 * @param lang 인식 언어 ("ko"/"en", 모르면 null)
 * @param translation 통역 결과 (통역 모드에서만, 번역 전이면 null)
 */
data class TranscriptLine(
    val startMs: Long, val endMs: Long, val text: String,
    val lang: String? = null, val translation: String? = null,
)

data class Meeting(
    val id: String,
    val title: String,
    val createdAt: Long,
    val durationMs: Long,
    val hasMinutes: Boolean,
    val modelUsed: String? = null,
    /** 녹취록을 만든 음성인식 모델 */
    val sttModel: String? = null,
    val stats: String? = null,
    /** 사용자가 직접 제목을 수정했는지 (자동 제목 생성 여부 판단) */
    val titleEdited: Boolean = false,
    /** 녹음 진행 중 표시. 앱 시작 시 true로 남아 있으면 비정상 종료로 판단 */
    val recording: Boolean = false,
    val recovered: Boolean = false,
    /** 용어 사전으로 교정한 곳 수 (원본은 transcript_raw.json) */
    val termFixes: Int = 0,
    /** 회의 장소 (회의록 머리말) */
    val place: String = "",
    /** 참석자 (쉼표 구분. 회의록 머리말과 담당자·발언자 이름 표기에 사용) */
    val attendees: String = "",
)

/** 회의별 디렉터리: meta.json, audio.wav, transcript.json, minutes.md */
class MeetingRepository(context: Context) {
    val root: File = File(context.getExternalFilesDir(null), "meetings").apply { mkdirs() }

    fun dir(id: String) = File(root, id)
    fun audioFile(id: String) = File(dir(id), "audio.wav")
    fun minutesFile(id: String) = File(dir(id), "minutes.md")
    private fun metaFile(id: String) = File(dir(id), "meta.json")
    private fun transcriptFile(id: String) = File(dir(id), "transcript.json")

    fun create(): Meeting {
        val now = System.currentTimeMillis()
        val id = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        dir(id).mkdirs()
        val title = SimpleDateFormat("M월 d일 (E) HH:mm 회의", Locale.KOREAN).format(Date(now))
        val m = Meeting(id, title, now, 0, false, recording = true)
        save(m)
        return m
    }

    fun save(m: Meeting) {
        val o = JSONObject()
            .put("id", m.id).put("title", m.title).put("createdAt", m.createdAt)
            .put("durationMs", m.durationMs).put("hasMinutes", m.hasMinutes)
            .put("modelUsed", m.modelUsed ?: JSONObject.NULL).put("sttModel", m.sttModel ?: JSONObject.NULL).put("stats", m.stats ?: JSONObject.NULL)
            .put("titleEdited", m.titleEdited).put("recording", m.recording).put("recovered", m.recovered)
            .put("termFixes", m.termFixes)
            .put("place", m.place).put("attendees", m.attendees)
        metaFile(m.id).writeText(o.toString(2))
    }

    fun get(id: String): Meeting? {
        val f = metaFile(id)
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        return Meeting(
            id = o.getString("id"),
            title = o.getString("title"),
            createdAt = o.getLong("createdAt"),
            durationMs = o.optLong("durationMs"),
            hasMinutes = minutesFile(id).exists(),
            modelUsed = o.optString("modelUsed").takeIf { it.isNotEmpty() && it != "null" },
            sttModel = o.optString("sttModel").takeIf { it.isNotEmpty() && it != "null" },
            stats = o.optString("stats").takeIf { it.isNotEmpty() && it != "null" },
            titleEdited = o.optBoolean("titleEdited"),
            recording = o.optBoolean("recording"),
            recovered = o.optBoolean("recovered"),
            termFixes = o.optInt("termFixes"),
            place = o.optString("place"),
            attendees = o.optString("attendees"),
        )
    }

    fun list(): List<Meeting> =
        root.listFiles()?.filter { it.isDirectory }?.mapNotNull { get(it.name) }
            ?.sortedByDescending { it.createdAt } ?: emptyList()

    fun delete(id: String) {
        dir(id).deleteRecursively()
    }

    /** 정밀 인식으로 교체하기 전의 실시간 녹취록 보관 */
    fun backupLiveTranscript(id: String) {
        val f = transcriptFile(id)
        val b = File(dir(id), "transcript_live.json")
        if (f.exists() && !b.exists()) f.copyTo(b)
    }

    /** 용어 교정 전 녹취록 보관 (교정할 때마다 그 직전 녹취록으로 덮어씀) */
    fun backupRawTranscript(id: String) {
        transcriptFile(id).takeIf { it.exists() }?.copyTo(File(dir(id), "transcript_raw.json"), overwrite = true)
    }

    /** 용어 교정 되돌리기: 보관한 원본으로 녹취록을 되돌림 */
    fun restoreRawTranscript(id: String): Boolean {
        val b = File(dir(id), "transcript_raw.json")
        if (!b.exists()) return false
        b.copyTo(transcriptFile(id), overwrite = true); b.delete()
        return true
    }

    fun saveTranscript(id: String, lines: List<TranscriptLine>) {
        val arr = JSONArray()
        lines.forEach {
            val o = JSONObject().put("s", it.startMs).put("e", it.endMs).put("t", it.text)
            it.lang?.let { l -> o.put("l", l) }
            it.translation?.let { tr -> o.put("tr", tr) }
            arr.put(o)
        }
        transcriptFile(id).writeText(arr.toString())
    }

    fun loadTranscript(id: String): List<TranscriptLine> {
        val f = transcriptFile(id)
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            TranscriptLine(
                o.getLong("s"), o.getLong("e"), o.getString("t"),
                lang = o.optString("l").takeIf { it.isNotEmpty() },
                translation = o.optString("tr").takeIf { it.isNotEmpty() },
            )
        }
    }

    /**
     * 녹음 중 앱이 종료된 회의 복구: WAV 헤더(녹음 종료 시 기록)를 실제 파일 크기로 다시 쓰고
     * 30초마다 저장된 부분 녹취록은 그대로 둔다.
     */
    fun recoverUnfinished() {
        list().filter { it.recording }.forEach { m ->
            val f = audioFile(m.id)
            val samples = if (f.exists()) (f.length() - 44).coerceAtLeast(0) / 2 else 0
            if (samples > 0) {
                java.io.RandomAccessFile(f, "rw").use { raf ->
                    val dataLen = samples * 2
                    val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    h.put("RIFF".toByteArray()).putInt(minOf(36 + dataLen, 0xFFFFFFFFL).toInt()).put("WAVE".toByteArray())
                    h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                        .putInt(AudioRecorder.SAMPLE_RATE).putInt(AudioRecorder.SAMPLE_RATE * 2).putShort(2).putShort(16)
                    h.put("data".toByteArray()).putInt(minOf(dataLen, 0xFFFFFFFFL).toInt())
                    raf.seek(0); raf.write(h.array())
                }
                save(m.copy(recording = false, recovered = true, durationMs = samples * 1000 / AudioRecorder.SAMPLE_RATE))
            } else {
                delete(m.id)
            }
        }
    }

    /**
     * 회의 정보 수정. 녹음·요약 중에도 호출되므로 저장된 최신 값을 다시 읽어 해당 항목만 바꾼다.
     * 제목이 바뀌면 자동 제목 생성을 끈다.
     */
    @Synchronized
    fun updateInfo(id: String, title: String, place: String, attendees: String) {
        val m = get(id) ?: return
        val t = title.trim().ifEmpty { m.title }
        save(m.copy(title = t, titleEdited = m.titleEdited || t != m.title, place = place.trim(),
            attendees = MinutesFormat.attendeeList(attendees).joinToString(", ")))
    }

    /**
     * 회의록 작성 결과 저장. 회의 정보 수정([updateInfo])과 겹쳐도 덮어쓰지 않도록 최신 값을 다시 읽어 해당 항목만 바꾼다.
     * [autoTitle]은 그 사이 사용자가 제목을 바꾸지 않았을 때만 적용.
     */
    @Synchronized
    fun updateSummaryResult(id: String, modelUsed: String, stats: String, autoTitle: String?) {
        val m = get(id) ?: return
        save(m.copy(hasMinutes = true, modelUsed = modelUsed, stats = stats,
            title = if (autoTitle != null && !m.titleEdited) autoTitle else m.title))
    }

    /** 머리말(회의 정보) + 회의록 본문. 머리말 언어는 본문 언어를 따름 (회의록이 없으면 [en]) */
    fun minutesDocument(m: Meeting, minutes: String? = loadMinutes(m.id), en: Boolean = false): String =
        MinutesFormat.document(
            MinutesFormat.header(m.title, m.createdAt, m.durationMs, m.place, m.attendees,
                en = if (minutes.isNullOrBlank()) en else MinutesFormat.isEnglish(minutes)),
            minutes,
        )

    /** AI가 만든 마인드맵 글 */
    private fun mindMapFile(id: String) = File(dir(id), "mindmap.md")
    fun loadMindMap(id: String): String? = mindMapFile(id).takeIf { it.exists() }?.readText()
    fun saveMindMap(id: String, text: String) = mindMapFile(id).writeText(text)
    /** 마인드맵을 만든 뒤 녹취록이 바뀌었는지 (다시 인식, 용어 교정 등) */
    fun mindMapOutdated(id: String) = mindMapFile(id).let { it.exists() && transcriptFile(id).lastModified() > it.lastModified() }

    fun loadMinutes(id: String): String? = minutesFile(id).takeIf { it.exists() }?.readText()
    fun saveMinutes(id: String, text: String) = minutesFile(id).writeText(text)
}

fun formatTime(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    else "%02d:%02d".format(s / 60, s % 60)
}
