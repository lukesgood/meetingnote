package com.meetingnote.app

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.core.content.ContextCompat
import com.meetingnote.llama.LlamaModel
import com.meetingnote.llama.GenerationStats
import com.meetingnote.whisper.WhisperContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Phase { IDLE, LOADING, RECORDING, FINISHING_STT, TRANSCRIBING_FILE, REFINING, SUMMARIZING, ERROR }

data class EngineState(
    val phase: Phase = Phase.IDLE,
    val meetingId: String? = null,
    val elapsedMs: Long = 0,
    val level: Float = 0f,
    val lines: List<TranscriptLine> = emptyList(),
    /** 아직 인식되지 않은 녹음 길이 */
    val sttBacklogMs: Long = 0,
    /** 녹음 중 알림 (예: 인식이 밀려 실시간 녹취록을 멈춤) */
    val liveNotice: String? = null,
    /** 녹음 중 실시간 인식을 하고 있는지 (설정에서 꺼져 있거나 밀려서 멈추면 false) */
    val liveText: Boolean = true,
    /** 녹음 중 미리 인식: 녹음 앞에서부터 여기까지 녹취록을 만들어 둠 (null이면 미리 인식 안 함) */
    val preRecognizedMs: Long? = null,
    val lastRtf: Double? = null,
    val summaryText: String = "",
    val summaryStage: String = "",
    val message: String? = null,
    /** 한↔영 통역 중 */
    val interpreting: Boolean = false,
    /** 번역 대기 문장 수 */
    val translatePending: Int = 0,
    /** 정밀 인식 진행률 0..1, 남은 시간(초) */
    val refineFraction: Float? = null,
    val refineEtaSec: Int? = null,
    /** 회의록 작성 진행 (단계·진행률·남은 시간) */
    val summary: SummaryUi? = null,
    /** SUMMARIZING 단계에서 회의록이 아니라 마인드맵을 만드는 중 */
    val mindMapping: Boolean = false,
) {
    /** 화면·알림에 쓸 작업 이름 */
    val summaryJob get() = if (mindMapping) "마인드맵 만드는 중" else "회의록 작성 중"
    val busy get() = phase != Phase.IDLE && phase != Phase.ERROR
}

/**
 * 녹음 → 실시간 인식 → 회의록 생성 전체 흐름을 관리하는 싱글턴.
 * 무거운 추론은 전용 단일 스레드에서 순차 실행하여 메모리 사용과 발열을 제어한다
 * (Whisper와 LLM을 동시에 메모리에 올리지 않음).
 */
@OptIn(ExperimentalCoroutinesApi::class)
object MeetingEngine {
    private const val TAG = "MeetingEngine"

    private lateinit var app: Context
    lateinit var repo: MeetingRepository; private set
    lateinit var models: ModelStore; private set
    lateinit var settings: Settings; private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 녹음 화면 오실로스코프 데이터 (녹음 중에만 갱신) */
    private val _scope = MutableStateFlow<ScopeData?>(null)
    val scopeData: StateFlow<ScopeData?> = _scope
    private var scopeAnalyzer = ScopeAnalyzer()

    /** 오실로스코프 TIME/DIV 변경 (녹음 중 즉시 반영, 설정에 저장) */
    fun setScopeTimeDiv(i: Int) { settings.scopeTimeDiv = i; scopeAnalyzer.timeDivIndex = i }
    /**
     * 추론 전용 스레드 하나 (빅코어 4개를 ggml 스레드풀이 사용).
     * 네이티브 쪽에서 호출 스레드를 빅코어에 고정(sched_setaffinity)하므로, 공용 풀(Dispatchers.Default)의
     * 스레드를 빌려 쓰면 고정이 풀리지 않은 채 다른 코루틴으로 돌아가 UI·번역 작업까지 빅코어에 몰린다.
     */
    private val inference = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(null, r, "inference", 8L shl 20).apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state

    private var recorder: AudioRecorder? = null
    private var transcriber: StreamingTranscriber? = null
    private var translator: Translator? = null
    /** 통역용으로 녹음 중 불러 둔 LLM. 녹음이 끝나면 회의록 작성에 그대로 재사용 */
    private var sharedLlm: LlamaModel? = null
    private var sharedLlmSpec: ModelSpec? = null
    private var whisper: WhisperContext? = null
    private var whisperSpec: ModelSpec? = null

    /** Gemma 4는 보조 모델(MTP)이 있으면 추측 생성으로 불러옴 (같은 품질, 생성 약 1.4~2배) */
    private fun loadLlm(spec: ModelSpec, nCtx: Int = 4096, accel: Int = GpuSupport.accel): LlamaModel {
        val draft = ModelCatalog.GEMMA4_MTP.takeIf { spec == ModelCatalog.GEMMA4_E2B && settings.speculative && models.isReady(it) }
        return GpuSupport.guard {
            LlamaModel.load(models.file(spec).path, nCtx = nCtx, threads = settings.threads,
                draftPath = draft?.let { models.file(it).path }, accel = accel)
        }
    }

    /** 기기 점검용 LLM 속도 측정 (예열 후 회의 녹취 요약 입력으로 48토큰 생성) */
    private fun benchLlm(spec: ModelSpec, accel: Int): GenerationStats =
        GpuSupport.guard {
            loadLlm(spec, nCtx = 2048, accel = accel).use { m ->
                m.generate(m.formatChat(null, "안녕하세요", spec.assistantPrefix), maxTokens = 2, temperature = 0f) { true }
                m.generate(m.formatChat(null, DeviceCheck.LLM_BENCH_TEXT, spec.assistantPrefix), maxTokens = 48, temperature = 0f) { true }
            }
        }

    /** 요청한 음성인식 모델을 불러옴. 다른 모델이 올라가 있으면 해제 후 교체 */
    private fun loadWhisper(spec: ModelSpec): WhisperContext {
        whisper?.let { if (whisperSpec == spec) return it }
        releaseWhisper()
        ErrorReporter.trail("Whisper 로드: ${spec.id} (스레드 ${settings.threads})")
        return WhisperContext.load(models.file(spec).path).also { whisper = it; whisperSpec = spec }
    }
    @Volatile private var summarizer: Summarizer? = null
    private var recordedSamples = 0L
    private var processedMs = 0L

    fun init(context: Context) {
        app = context.applicationContext
        GpuSupport.init(app)   // 엔진(llama)을 처음 불러오기 전에 그래픽 칩 판을 쓸지 정함
        repo = MeetingRepository(app)
        models = ModelStore(app)
        settings = Settings(app)
        DeviceCheck.init(app)
        // 앱이 녹음 중 비정상 종료된 경우: WAV 헤더 복구 + 부분 녹취록 유지
        if (!_state.value.busy) repo.recoverUnfinished()
        // 삭제된 기능의 모델 파일 정리 (예: 고정밀 turbo 874MB)
        ModelCatalog.removedFiles.forEach { java.io.File(models.dir, it).delete() }
        // 이전 버전에서 Gemma 4만 받은 경우: 속도 향상용 보조 모델(59MB)을 이어서 받음
        runCatching {
            val mtp = ModelCatalog.GEMMA4_MTP
            if (models.isReady(ModelCatalog.GEMMA4_E2B) && !models.isReady(mtp) && models.progress(mtp) == null) models.download(mtp)
        }
        // 오류 보고용 동작 기록 (단계 변화만, 내용은 남기지 않음)
        scope.launch {
            state.map { it.phase }.distinctUntilChanged().collect { ErrorReporter.trail("단계: $it") }
        }
    }

    // ---------------------------------------------------------------- 기기 점검

    private val _checking = MutableStateFlow<String?>(null)
    /** 기기 점검 진행 문구 (null = 점검 중 아님) */
    val checking: StateFlow<String?> = _checking

    /** 점검 중에는 녹음·인식·요약을 시작하지 않음 (같은 CPU·메모리를 써서 결과와 동작 모두 망가짐) */
    private fun checkingBlocks(): Boolean {
        if (_checking.value == null) return false
        _state.value = EngineState(Phase.ERROR, message = "기기 점검 중입니다. 끝난 뒤(약 30초) 다시 시도해 주세요.")
        return true
    }

    private class CheckInterrupted(msg: String) : Exception(msg)

    /** 앱이 화면 앞에 있는지 (뒤로 가면 시스템이 느린 코어로 옮겨 실측값이 틀어짐) */
    private fun inForeground(): Boolean =
        android.app.ActivityManager.RunningAppProcessInfo().also { android.app.ActivityManager.getMyMemoryState(it) }
            .importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND

    /** 실측 점검: 음성인식 10초 처리 시간, 내려받은 요약 모델별 처리 속도 */
    fun runDeviceCheck() {
        if (_state.value.busy || _checking.value != null) return
        _checking.value = "준비 중…"
        ErrorReporter.trail("기기 점검 시작")
        scope.launch(inference) {
            try {
                releaseSharedLlm()
                val bg = CheckInterrupted("점검 중 앱이 화면에서 벗어나 결과를 저장하지 않았습니다. 화면을 켠 채로 다시 점검해 주세요.")
                if (!inForeground()) throw bg
                var rtf: Double? = null
                if (missingSttModels().isEmpty()) {
                    _checking.value = "음성인식 속도 측정 중…"
                    val w = loadWhisper(settings.whisper)
                    val pcm = DeviceCheck.loadSample()
                    val audioCtx = ((pcm.size * 50L / AudioRecorder.SAMPLE_RATE + 64 + 63) / 64 * 64).toInt()
                    var best = Long.MAX_VALUE
                    repeat(2) {   // 첫 실행은 메모리 적재 등으로 느려 두 번 중 빠른 쪽
                        val t0 = System.currentTimeMillis()
                        w.transcribe(pcm.copyOf(), threads = settings.threads, language = "ko", beamSize = 5,
                            vadModelPath = models.file(ModelCatalog.VAD).path,
                            audioCtx = if (settings.trimEncoder) audioCtx else 0,
                            temperatureInc = LIVE_TEMPERATURE_INC)   // 실시간 인식과 같은 조건으로 측정
                        best = minOf(best, System.currentTimeMillis() - t0)
                    }
                    rtf = best / (pcm.size * 1000.0 / AudioRecorder.SAMPLE_RATE)
                    releaseWhisper()
                    if (!inForeground()) throw bg
                    Log.i("DeviceCheck", "stt ${best}ms rtf=%.3f".format(rtf))
                }
                // 정밀 모델(turbo)을 실시간 인식에 쓸 수 있는지: 같은 조건으로 측정
                var turboRtf: Double? = null
                if (models.isReady(ModelCatalog.REFINER) && models.isReady(ModelCatalog.VAD)) {
                    _checking.value = "정밀 모델 속도 측정 중…"
                    turboRtf = benchStt(ModelCatalog.REFINER)
                    if (!inForeground()) throw bg
                    Log.i("DeviceCheck", "turbo rtf=%.3f".format(turboRtf))
                }
                val llm = mutableMapOf<String, DeviceCheck.LlmBench>()
                val accelLog = ArrayList<String>()
                fun fmt(name: String, g: GenerationStats?) = "$name " + (g?.let {
                    "%d ms (읽기 %.0f / 쓰기 %.1f tok/s)".format(it.promptMs + it.genMs, it.promptTps, it.genTps) } ?: "실패")
                for (spec in ModelCatalog.llms.filter { models.isReady(it) && DeviceCheck.ramOkFor(it) }) {
                    _checking.value = "${spec.title.substringBefore(" (")} 속도 측정 중…"
                    var st = benchLlm(spec, accel = GpuSupport.CPU)
                    if (!inForeground()) throw bg
                    Log.i("DeviceCheck", "${spec.id} prompt ${st.promptTokens}tok/${st.promptMs}ms gen ${st.genTokens}tok/${st.genMs}ms " +
                        "-> %.1f / %.2f tok/s".format(st.promptTps, st.genTps))
                    // 가속 판 엔진이면 지원하는 그래픽 칩·AI 칩으로도 재서, CPU보다 확실히(10% 이상) 빠른 것 중 가장 빠른 장치를 쓴다
                    accelLog += fmt("CPU", st)
                    if (GpuSupport.engineLoaded) {
                        val cpuMs = st.promptMs + st.genMs
                        var best = GpuSupport.CPU; var bestMs = cpuMs * 0.9; var bestSt = st
                        val cands = listOfNotNull(GpuSupport.GPU.takeIf { GpuSupport.supported }, GpuSupport.NPU.takeIf { GpuSupport.npuSupported })
                        for (a in cands) {
                            _checking.value = "${spec.title.substringBefore(" (")} ${GpuSupport.accelName(a)} 속도 측정 중…"
                            val g = runCatching { benchLlm(spec, accel = a) }.onFailure { Log.e("DeviceCheck", "accel $a bench failed", it) }.getOrNull()
                            if (!inForeground()) throw bg
                            val ms = g?.let { it.promptMs + it.genMs }
                            Log.i("DeviceCheck", "${GpuSupport.accelName(a)}: ${g?.let { "prompt %.1f / gen %.2f tok/s, %dms".format(it.promptTps, it.genTps, ms) } ?: "failed"} (cpu ${cpuMs}ms)")
                            ErrorReporter.trail("${GpuSupport.accelName(a)} 점검: ${ms ?: "실패"}ms (CPU ${cpuMs}ms)")
                            accelLog += fmt(GpuSupport.accelName(a), g)
                            if (g != null && g.genTokens >= 8 && ms!! < bestMs) { best = a; bestMs = ms.toDouble(); bestSt = g }
                        }
                        GpuSupport.accel = best
                        st = bestSt
                    }
                    if (st.promptMs > 0 && st.genMs > 0 && st.genTokens >= 8) {
                        llm[spec.id] = DeviceCheck.LlmBench(st.promptTps, st.genTps)
                    }
                }
                DeviceCheck.bench = DeviceCheck.Bench(rtf, llm, System.currentTimeMillis(), settings.threads, turboRtf)
                DeviceCheck.accelLog = accelLog.joinToString(" · ")
                ErrorReporter.trail("기기 점검 완료")
            } catch (e: Throwable) {
                Log.e("DeviceCheck", "check failed", e)
                if (e !is CheckInterrupted) ErrorReporter.recordError(e)
                runCatching { releaseWhisper() }
                _state.update { it.copy(phase = Phase.ERROR, message = "기기 점검 실패: ${e.message ?: e}") }
            } finally {
                _checking.value = null
            }
        }
    }

    /** 점검용 10초 음성을 실시간 인식과 같은 조건으로 두 번 인식해 빠른 쪽의 처리 배율 */
    private fun benchStt(spec: ModelSpec): Double {
        val w = loadWhisper(spec)
        val pcm = DeviceCheck.loadSample()
        val audioCtx = ((pcm.size * 50L / AudioRecorder.SAMPLE_RATE + 64 + 63) / 64 * 64).toInt()
        var best = Long.MAX_VALUE
        try {
            repeat(2) {
                val t0 = System.currentTimeMillis()
                w.transcribe(pcm.copyOf(), threads = settings.threads, language = "ko", beamSize = 5,
                    vadModelPath = models.file(ModelCatalog.VAD).path,
                    audioCtx = if (settings.trimEncoder) audioCtx else 0,
                    temperatureInc = LIVE_TEMPERATURE_INC)
                best = minOf(best, System.currentTimeMillis() - t0)
            }
        } finally { releaseWhisper() }
        return best / (pcm.size * 1000.0 / AudioRecorder.SAMPLE_RATE)
    }

    /**
     * 실시간 인식 모델.
     *  - 통역 중: small (번역 모델과 큰 코어를 나눠 써야 해서)
     *  - 설정이 small/turbo면 그대로 (turbo 모델이 없으면 small)
     *  - 자동: turbo 모델이 있고 기기 점검에서 충분히 빠르면 turbo
     * small은 실제 회의(원거리 마이크)에서 글자 오류가 많아 (2026-11-19 회의 36%) 가능하면 turbo를 쓴다.
     */
    fun liveSttSpec(): ModelSpec {
        val turbo = ModelCatalog.REFINER
        if (settings.interpret) {
            // 통역 중: 번역 모델과 큰 코어를 나눠 쓰므로, 둘을 합친 부하가 기기 점검 기준 안일 때만 turbo
            return if (settings.liveModel != "small" && models.isReady(turbo) &&
                DeviceCheck.interpretTurboOk(interpreterSpec())) turbo else settings.whisper
        }
        return when (settings.liveModel) {
            "small" -> settings.whisper
            "turbo" -> if (models.isReady(turbo)) turbo else settings.whisper
            else -> if (models.isReady(turbo) && DeviceCheck.turboLiveOk()) turbo else settings.whisper
        }
    }

    private var slowChunks = 0
    @Volatile private var liveStopped = false

    /**
     * 실시간 인식이 계속 밀리면(인식 대기 40초 초과가 조각 2개 연속) 실시간 인식을 멈춘다. 녹음은 계속.
     * 발열로 느려지는 긴 회의 대비. 기본 모델로 바꾸는 방식은 한국어 오인식이 많아 화면 녹취록이 오히려 방해가 됐다
     * (2026-11-23 태블릿 시험). 회의 후 녹음 전체를 정밀 모델로 인식해 녹취록을 만든다.
     * 통역 중에는 멈추지 않는다 (번역에 필요). 추론 스레드(조각 처리 콜백)에서 호출된다.
     */
    private fun pauseLiveIfBehind(backlogMs: Long) {
        val t = transcriber ?: return
        if (settings.interpret || liveStopped) return
        slowChunks = if (backlogMs > liveFallbackBacklogMs) slowChunks + 1 else 0
        if (slowChunks < 2) return
        liveStopped = true
        t.stop { runCatching { releaseWhisper() } }   // 메모리·발열 줄이기: 실시간 인식 모델 해제
        _state.update { it.copy(liveText = false, sttBacklogMs = 0,
            liveNotice = "인식이 밀려 실시간 녹취록을 멈췄습니다. 녹음은 계속되며, 회의가 끝나면 녹음 전체로 정확한 녹취록을 만듭니다.") }
        Log.i(TAG, "live STT fell behind (${backlogMs / 1000}s) -> live transcript paused")
        ErrorReporter.trail("실시간 인식 중단 (인식 대기 ${backlogMs / 1000}초)")
    }
    /** 전환 기준 (테스트: --el live_fallback_ms 0 으로 낮춰 바로 전환되게 할 수 있음, 저장하지 않음) */
    @Volatile var liveFallbackBacklogMs = 40_000L

    /** 회의 후 녹음 전체 인식에 쓰는 모델: 정밀 모델이 있으면 정밀, 없으면 기본 */
    fun postSttSpec(): ModelSpec = if (models.isReady(ModelCatalog.REFINER)) ModelCatalog.REFINER else settings.whisper

    /** 이번 녹음의 실시간 인식 모델 (정밀 인식 생략 판단용). 실시간 인식을 안 하면 null */
    var liveSpec: ModelSpec? = null
        private set

    fun missingSttModels(spec: ModelSpec = settings.whisper) = listOf(spec, ModelCatalog.VAD).filterNot { models.isReady(it) }

    /** 통역 모델 (Gemma 4) */
    fun interpreterSpec(): ModelSpec = ModelCatalog.INTERPRETER

    private val interpreterMissingMessage get() =
        "실시간 통역에는 ${ModelCatalog.INTERPRETER.title.substringBefore(" (")} 모델이 필요합니다. 설정 > 통역에서 내려받거나 통역을 꺼 주세요."

    /** 시작 전에 필요한 모델 확인: 없으면 오류 상태로 두고 false */
    private fun checkModels(sttSpec: ModelSpec): Boolean {
        val missing = missingSttModels(sttSpec)
        val msg = when {
            missing.isNotEmpty() -> "음성인식 모델이 필요합니다: ${missing.joinToString { it.title }}"
            settings.interpret && !models.isReady(interpreterSpec()) -> interpreterMissingMessage
            else -> return true
        }
        _state.value = EngineState(Phase.ERROR, message = msg)
        return false
    }

    // ---------------------------------------------------------------- 녹음

    fun startRecording() {
        if (_state.value.busy || checkingBlocks()) return
        // 실시간 녹취록: 통역 중이거나 설정에서 켰을 때만. 끄면 녹음만 하고 회의 후 녹음 전체를 인식
        val live = settings.interpret || settings.liveTranscript
        val sttSpec = if (live) liveSttSpec() else postSttSpec()
        if (!checkModels(sttSpec)) return
        liveSpec = if (live) sttSpec else null
        liveStopped = false
        ErrorReporter.trail(if (live) "실시간 인식 모델: ${sttSpec.id}" else "실시간 인식 끔 (회의 후 ${sttSpec.id})")
        val meeting = repo.create().copy(sttModel = sttSpec.title).also { repo.save(it) }
        _state.value = EngineState(Phase.LOADING, meetingId = meeting.id, liveText = live,
            message = if (live) "음성인식 모델 불러오는 중…" else "녹음 준비 중…")
        startService()

        scope.launch(inference) {
            try {
                if (settings.interpret) startInterpreter()
                recordedSamples = 0; processedMs = 0
                val t = if (!live) null else StreamingTranscriber(
                    scope = CoroutineScope(inference),
                    initialWhisper = loadWhisper(sttSpec),
                    vadPath = models.file(ModelCatalog.VAD).path,
                    threads = settings.threads,
                    vocabulary = settings.vocabulary,
                    language = if (settings.interpret) "" else "ko",
                    trimEncoder = settings.trimEncoder,
                    onLines = { lines -> appendLines(lines) },
                    onChunkDone = { audioMs, procMs ->
                        processedMs += audioMs
                        val backlog = (recordedSamples * 1000 / AudioRecorder.SAMPLE_RATE - processedMs).coerceAtLeast(0)
                        _state.update {
                            it.copy(
                                lastRtf = if (procMs > 0) procMs.toDouble() / audioMs else it.lastRtf,
                                sttBacklogMs = backlog,
                            )
                        }
                        pauseLiveIfBehind(backlog)
                    },
                )
                slowChunks = 0
                transcriber = t
                scopeAnalyzer = ScopeAnalyzer().also { it.timeDivIndex = settings.scopeTimeDiv }; _scope.value = null
                val r = AudioRecorder(
                    repo.audioFile(meeting.id),
                    onFrames = { f ->
                        recordedSamples += f.size
                        t?.feed(f)
                        _scope.value = scopeAnalyzer.push(f)
                    },
                    onLevel = { lv ->
                        val elapsed = recordedSamples * 1000 / AudioRecorder.SAMPLE_RATE
                        _state.update {
                            it.copy(level = lv, elapsedMs = elapsed,
                                sttBacklogMs = if (t == null || liveStopped) 0 else (elapsed - processedMs).coerceAtLeast(0))
                        }
                    },
                )
                recorder = r
                r.start()
                recordingActive = true
                _state.update { it.copy(phase = Phase.RECORDING, message = null) }
                // 실시간 녹취록을 끈 녹음: 화면에 보이지 않게 녹음 파일을 앞에서부터 정밀 인식해 둔다.
                // 회의가 끝나면 아직 인식 안 한 뒷부분만 남아 기다리는 시간이 크게 준다 (결과는 회의 후 정밀 인식과 같은 방식)
                if (!live && settings.preRecognize) {
                    refineShown = false
                    _state.update { it.copy(preRecognizedMs = 0) }
                    preRefine = scope.async { refineInternal(meeting.id, sttSpec, growing = { recordingActive }) }
                }
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    /** 통역 준비: 통역 모델(interpreterSpec)을 불러와 번역기 생성 (추론 스레드에서 호출) */
    private fun startInterpreter(): Translator {
        val spec = interpreterSpec()
        require(models.isReady(spec)) { interpreterMissingMessage }
        val prevMessage = _state.value.message
        _state.update { it.copy(message = "통역 모델 불러오는 중…") }
        ErrorReporter.trail("통역 모델 로드: ${spec.id}")
        val llm = sharedLlm?.takeIf { sharedLlmSpec == spec }
            ?: run { releaseSharedLlm(); loadLlm(spec) }
                .also { sharedLlm = it; sharedLlmSpec = spec }
        return Translator(llm, spec, CoroutineScope(inference)) { tr -> updateLine(tr) }
            .also { translator = it; _state.update { s -> s.copy(interpreting = true, message = prevMessage) } }
    }

    /** 번역 결과를 해당 문장에 반영하고 저장 */
    private fun updateLine(l: TranscriptLine) {
        val st = _state.updateAndGet { s ->
            s.copy(
                lines = s.lines.map { if (it.startMs == l.startMs && it.text == l.text) l else it },
                translatePending = translator?.pendingCount ?: 0,
            )
        }
        st.meetingId?.let { runCatching { repo.saveTranscript(it, st.lines) } }
    }

    /** 남은 번역 마무리 */
    private suspend fun finishInterpreter() {
        val t = translator ?: return
        _state.update { it.copy(phase = Phase.FINISHING_STT, message = "남은 번역 마무리 중…") }
        t.finish(); translator = null
        _state.update { it.copy(translatePending = 0) }
    }

    private fun releaseSharedLlm() {
        sharedLlm?.close(); sharedLlm = null; sharedLlmSpec = null
    }

    /** 인식 결과 추가 + 즉시 저장 (비정상 종료 시에도 녹취록 보존) */
    private fun appendLines(lines: List<TranscriptLine>) {
        translator?.submit(lines)
        val st = _state.updateAndGet { it.copy(lines = it.lines + lines, translatePending = translator?.pendingCount ?: 0) }
        st.meetingId?.let { runCatching { repo.saveTranscript(it, st.lines) } }
    }

    fun setPaused(paused: Boolean) { recorder?.paused = paused }
    val isPaused get() = recorder?.paused == true

    fun stopRecording(autoSummarize: Boolean = true) {
        val r = recorder ?: return
        val id = _state.value.meetingId ?: return
        _state.update { it.copy(phase = Phase.FINISHING_STT, message = "남은 음성 인식 중…") }
        scope.launch {
            val pre = preRefine; preRefine = null
            try {
                finishRecording(r, id, pre, autoSummarize)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 저장·인식 중 예외 (2026-12-08: 녹음 중 회의 폴더가 지워져 녹취록 저장에서 앱이 종료됐음).
                // 앱을 죽이지 않고, 미리 인식 작업을 멈추고 모델을 정리한 뒤 오류로 표시한다.
                // inference는 단일 스레드라 releaseWhisper는 미리 인식의 현재 구간이 끝난 뒤 실행되고, 취소된 작업은 다음 단계로 넘어가지 않는다
                pre?.cancel()
                runCatching { withContext(inference) { releaseWhisper() } }
                fail(e)
            }
        }
    }

    /** 녹음 종료 후 처리: 남은 인식 → 녹취록 저장 → 정밀 인식 → 회의록 */
    private suspend fun finishRecording(r: AudioRecorder, id: String, pre: kotlinx.coroutines.Deferred<Boolean>?, autoSummarize: Boolean) {
        r.stop(); recorder = null
        recordingActive = false
        transcriber?.finish(); transcriber = null
        finishInterpreter()
        if (repo.get(id) == null) {
            // 녹음 중에 회의가 삭제됨: 저장·인식·요약 없이 정리하고 홈으로 (meetingId를 비워 삭제된 회의 화면으로 가지 않게)
            ErrorReporter.trail("녹음 중 회의 삭제됨")
            pre?.cancel()
            withContext(inference) { releaseWhisper(); releaseSharedLlm() }
            _state.value = EngineState()
            return
        }
        val lines = _state.value.lines
        repo.saveTranscript(id, lines)
        repo.get(id)?.let { repo.save(it.copy(durationMs = r.samplesWritten * 1000 / AudioRecorder.SAMPLE_RATE, recording = false)) }
        applyTermFixes(id)
        if (pre == null) releaseWhisper()     // 미리 인식 중이면 그쪽이 모델을 쓰고 있음 (끝나면 스스로 해제)
        // 실시간 인식을 안 했거나 도중에 멈췄으면 녹음 전체 인식은 필수 (정밀 모델 없으면 기본 모델)
        val liveFull = liveSpec != null && !liveStopped
        val refine = if (!liveFull && !settings.interpret) true
            else shouldRefine(lines, liveTurbo = liveSpec == ModelCatalog.REFINER)
        // 회의록 먼저 보기: 정밀 인식을 기다리지 않고 실시간 녹취록으로 먼저 작성하고, 정밀 인식 뒤 다시 작성
        val quick = liveFull && refine && autoSummarize && settings.quickMinutes && lines.isNotEmpty() && models.isReady(settings.llm)
        // 먼저 만드는 회의록이 실패하거나 중단돼도 정밀 인식은 계속한다 (녹취록 정확도가 더 중요)
        val first = if (quick) summarizeInternal(id, finish = false) else SummaryResult.FAILED
        var refined = false
        try {
            refined = when {
                pre != null -> {
                    // 녹음 중 미리 인식한 작업에 남은 부분을 맡기고 진행을 화면에 표시
                    refineShown = true
                    _state.update { it.copy(phase = Phase.REFINING, message = "남은 부분 인식 중…", preRecognizedMs = null) }
                    try { pre.await() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) {
                        Log.e(TAG, "pre-recognition failed, refining from start", e); ErrorReporter.recordError(e)
                        runCatching { withContext(inference) { releaseWhisper() } }
                        refineInternal(id, postSttSpec())
                    }
                }
                refine -> refineInternal(id, if (liveFull) ModelCatalog.REFINER else postSttSpec())
                else -> false
            }
        } catch (e: Throwable) {
            // 정밀 인식이 실패해도 실시간 녹취록으로 회의록은 만든다
            Log.e(TAG, "refine failed", e); ErrorReporter.recordError(e)
            runCatching { releaseWhisper() }
            _state.update { it.copy(refineFraction = null, refineEtaSec = null, message = null) }
        }
        val finalLines = _state.value.lines
        when {
            // 사용자가 요약을 중단했으면 정밀 인식 뒤에도 다시 쓰지 않음
            first == SummaryResult.CANCELLED -> { releaseSharedLlm(); finishIdle() }
            // 녹취록이 그대로면 먼저 만든 회의록 유지
            first == SummaryResult.DONE && !refined -> { releaseSharedLlm(); finishIdle() }
            autoSummarize && finalLines.isNotEmpty() -> summarizeInternal(id)
            else -> { releaseSharedLlm(); finishIdle() }
        }
    }

    /**
     * 용어 사전으로 녹취록 교정 (삼촌리처치 → 삼성리서치 등). 녹취록이 확정될 때마다(녹음 종료·정밀 인식·파일 인식) 호출.
     * 고친 곳이 있으면 원본을 transcript_raw.json에 보관하고 회의 정보에 고친 곳 수를 남긴다.
     */
    private fun applyTermFixes(id: String) {
        val terms = TermCorrector.parseTerms(settings.vocabulary)
        if (terms.isEmpty()) return
        runCatching {
            val r = TermCorrector.correct(repo.loadTranscript(id), terms)
            if (r.fixes.isEmpty()) { repo.get(id)?.let { repo.save(it.copy(termFixes = 0)) }; return }
            repo.backupRawTranscript(id)
            repo.saveTranscript(id, r.lines)
            repo.get(id)?.let { repo.save(it.copy(termFixes = r.fixes.size)) }
            if (_state.value.meetingId == id) _state.update { it.copy(lines = r.lines) }
            Log.i(TAG, "term fixes: " + r.fixes.joinToString { "${it.from}→${it.to}" })
            ErrorReporter.trail("용어 교정 ${r.fixes.size}곳")
        }.onFailure { Log.e(TAG, "term fix failed", it) }
    }

    /** 용어 교정 되돌리기 */
    fun undoTermFixes(id: String) {
        if (_state.value.busy) return
        if (repo.restoreRawTranscript(id)) repo.get(id)?.let { repo.save(it.copy(termFixes = 0)) }
    }

    // ------------------------------------------------- 파일에서 인식 (가져오기/재인식)

    /** @param sttSpec 사용할 음성인식 모델 */
    fun transcribeFile(meetingId: String, thenSummarize: Boolean = true, sttSpec: ModelSpec = settings.whisper) {
        if (_state.value.busy || checkingBlocks()) return
        if (!checkModels(sttSpec)) return
        _state.value = EngineState(Phase.TRANSCRIBING_FILE, meetingId = meetingId, message = "음성 파일 인식 중…")
        startService()
        // 파일 인식(가져오기·다시 인식)은 실시간 표시가 필요 없으므로 바로 정밀 인식
        if (shouldRefine(repo.loadTranscript(meetingId))) {
            scope.launch {
                try {
                    val totalMs = wavSampleCount(repo.audioFile(meetingId)) * 1000L / AudioRecorder.SAMPLE_RATE
                    repo.get(meetingId)?.let { repo.save(it.copy(durationMs = totalMs, recording = false, recovered = false)) }
                    refineInternal(meetingId)
                    if (thenSummarize && _state.value.lines.isNotEmpty()) summarizeInternal(meetingId) else finishIdle()
                } catch (e: Throwable) {
                    fail(e)
                }
            }
            return
        }
        scope.launch {
            try {
                val w = withContext(inference) {
                    loadWhisper(sttSpec).also { if (settings.interpret) startInterpreter() }
                }
                val audio = repo.audioFile(meetingId)
                val totalMs = wavSampleCount(audio) * 1000L / AudioRecorder.SAMPLE_RATE
                repo.get(meetingId)?.let { repo.save(it.copy(durationMs = totalMs, recording = false, recovered = false, sttModel = sttSpec.title)) }
                processedMs = 0
                val t = StreamingTranscriber(
                    scope = CoroutineScope(inference), initialWhisper = w,
                    vadPath = models.file(ModelCatalog.VAD).path, threads = settings.threads,
                    vocabulary = settings.vocabulary,
                    language = if (settings.interpret) "" else "ko",
                    trimEncoder = settings.trimEncoder,
                    onLines = { lines -> appendLines(lines) },
                    onChunkDone = { audioMs, procMs ->
                        processedMs += audioMs
                        _state.update {
                            it.copy(elapsedMs = processedMs, sttBacklogMs = totalMs - processedMs,
                                lastRtf = if (procMs > 0) procMs.toDouble() / audioMs else it.lastRtf)
                        }
                    },
                )
                // 녹음과 동일한 분할 로직을 쓰기 위해 100ms 단위로 스트리밍 공급 (메모리 사용 일정)
                readWavBlocks(audio, AudioRecorder.SAMPLE_RATE / 10) { block ->
                    while (t.pendingChunks >= 2) Thread.sleep(200)
                    t.feed(block)
                }
                t.finish()
                finishInterpreter()
                repo.saveTranscript(meetingId, _state.value.lines)
                applyTermFixes(meetingId)
                releaseWhisper()
                if (thenSummarize && _state.value.lines.isNotEmpty()) summarizeInternal(meetingId) else { releaseSharedLlm(); finishIdle() }
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    // ------------------------------------------------- 외부 음성 파일 가져오기

    fun importAudio(uri: android.net.Uri, displayName: String?) {
        if (_state.value.busy) return
        val m = repo.create()
        _state.value = EngineState(Phase.TRANSCRIBING_FILE, meetingId = m.id, message = "음성 파일 변환 중…")
        startService()
        scope.launch(Dispatchers.IO) {
            try {
                AudioImporter.decodeToWav(app, uri, repo.audioFile(m.id)) { p ->
                    _state.update { it.copy(message = "음성 파일 변환 중… ${(p * 100).toInt()}%") }
                }
                displayName?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }?.let {
                    repo.get(m.id)?.let { mm -> repo.save(mm.copy(title = it.take(40))) }
                }
                _state.value = EngineState()
                transcribeFile(m.id, thenSummarize = true)
            } catch (e: Throwable) {
                repo.delete(m.id)
                fail(e)
            }
        }
    }

    // ------------------------------------------------- 회의 후 정밀 인식

    /** 정밀 인식 대상: 설정이 켜져 있고 모델이 있으며, 통역 회의가 아님(번역이 실시간 녹취 문장에 붙어 있음) */
    /** @param liveTurbo 방금 녹음의 실시간 인식을 정밀 모델로 했는지 (가져온 파일·다시 인식은 false) */
    private fun shouldRefine(lines: List<TranscriptLine>, liveTurbo: Boolean = false) =
        settings.refine && models.isReady(ModelCatalog.REFINER) && !settings.interpret && lines.none { it.translation != null } &&
            // 실시간 인식을 이미 정밀 모델로 했으면 생략 옵션
            !(settings.skipRefineAfterTurbo && liveTurbo)

    /**
     * 녹음 전체를 정밀 모델(large-v3-turbo)로 다시 인식해 녹취록을 교체한다.
     * 실시간 인식(짧은 조각 + 앞 문장 문맥)과 달리 최대 5분 단위로 길게 넣고 앞 구간 결과를 문맥으로 넘기지 않아
     * 작은 목소리·숫자·직함 오인식과 환각 반복이 크게 줄었다 (2026-11-17 실제 회의 녹음 비교).
     * 원래 실시간 녹취록은 transcript_live.json으로 보관.
     */
    /**
     * @param growing 녹음 중 미리 인식: 녹음 파일이 아직 자라는 동안 true를 돌려주는 함수. 그동안은 화면에 진행을 표시하지 않고
     *   5분 블록이 찰 때마다 인식하며, 파일 끝에 닿으면 기다린다. 녹음이 끝나면(false) 남은 부분을 처리하고 마친다.
     *   진행 표시는 [refineShown]이 true가 된 뒤부터.
     * @return 녹취록을 정밀 인식 결과로 바꿨는지
     */
    private suspend fun refineInternal(id: String, spec: ModelSpec = ModelCatalog.REFINER, growing: (() -> Boolean)? = null): Boolean = withContext(inference) {
        val audio = repo.audioFile(id)
        val sr = AudioRecorder.SAMPLE_RATE
        if (growing == null && wavSampleCount(audio) < sr) return@withContext false
        if (growing == null) refineShown = true
        if (refineShown) _state.update { it.copy(phase = Phase.REFINING, message = "정밀 인식 모델 불러오는 중…", refineFraction = 0f, refineEtaSec = null) }
        ErrorReporter.trail(if (growing != null) "녹음 중 미리 인식 시작 (${spec.id})" else "정밀 인식 시작: ${wavSampleCount(audio) / sr}초")
        releaseSharedLlm()
        val w = loadWhisper(spec)
        val vocab = settings.vocabulary.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString(", ").take(150).ifEmpty { null }
        val maxBlock = 5 * 60 * sr
        val buf = ShortArray(maxBlock + sr)
        var len = 0
        var offset = 0L
        val out = ArrayList<TranscriptLine>()
        var lastKey = ""
        val t0 = System.currentTimeMillis()
        var busyMs = 0L           // 실제 인식에 쓴 시간 (녹음 중 기다린 시간 제외) → 남은 시간 추정
        var busySamples = 0L

        fun progress(done: Double) {
            val total = wavSampleCount(audio).coerceAtLeast(1)
            if (growing != null && growing()) {
                _state.update { it.copy(preRecognizedMs = done.toLong() * 1000 / sr) }
                return
            }
            if (!refineShown) return
            val f = (done / total).toFloat().coerceIn(0f, 1f)
            val rate = if (busySamples > sr * 20) busyMs.toDouble() / busySamples else null   // ms per sample
            val eta = rate?.let { ((total - done) * it / 1000).toInt() }
            _state.update { it.copy(phase = Phase.REFINING, refineFraction = f, refineEtaSec = eta,
                message = "정밀 인식 중 ${(f * 100).toInt()}% (녹음 ${formatTime(done.toLong() * 1000 / sr)} / ${formatTime(total * 1000 / sr)})") }
        }

        fun process(n: Int) {
            val pcm = FloatArray(n) { buf[it] / 32768f }
            // 작은 목소리 보정: 실시간 인식과 같은 원리를 블록 단위로 적용 (VAD가 작은 말소리를 버리지 않도록)
            val gain = Loudness.blockGain(pcm, sr)
            if (gain > 1.05f) for (k in pcm.indices) pcm[k] = (pcm[k] * gain).coerceIn(-1f, 1f)
            val base = offset
            val tStart = System.currentTimeMillis()
            val r = w.transcribe(pcm, threads = settings.threads, language = "ko", beamSize = 5,
                initialPrompt = vocab, vadModelPath = models.file(ModelCatalog.VAD).path,
                noContext = true, carryInitialPrompt = settings.refineVocabulary,
                vadThreshold = REFINE_VAD_THRESHOLD, vadPadMs = REFINE_VAD_PAD_MS,
                onProgress = { pct -> progress(base + n * pct / 100.0) })
            busyMs += System.currentTimeMillis() - tStart; busySamples += n
            val offMs = base * 1000 / sr
            for (seg in r.segments) {
                val text = Repetition.collapse(seg.text)
                val key = Repetition.normalize(text)
                // 앞 구간 문맥을 넘기지 않아 '베끼기' 반복 위험이 낮으므로 바로 앞 문장과 같을 때만 제거
                // (최근 5문장 비교는 "맞습니다" 같은 정상적인 반복 대답까지 지움)
                if (Hallucination.isLikely(text, seg.noSpeechProb, seg.avgProb) || (key.length >= 2 && key == lastKey)) continue
                out += TranscriptLine(offMs + seg.startMs, offMs + seg.endMs, text, lang = "ko")
                if (key.length >= 2) lastKey = key
            }
            System.arraycopy(buf, n, buf, 0, len - n)
            len -= n; offset += n
            progress(offset.toDouble())
        }

        /** 블록 끝 20초 안에서 가장 조용한 100ms 지점 (말을 자르지 않도록) */
        fun quietCut(): Int {
            val frame = sr / 10
            var best = len; var bestE = Double.MAX_VALUE
            var i = len - 20 * sr
            while (i + frame <= len) {
                var e = 0.0
                for (j in i until i + frame) { val v = buf[j].toDouble(); e += v * v }
                if (e < bestE) { bestE = e; best = i + frame / 2 }
                i += frame / 2
            }
            return best
        }

        progress(0.0)
        // 파일을 앞에서부터 읽음. 녹음 중이면 끝에 닿았을 때 기다렸다 이어 읽음 (녹음기는 버퍼 없이 바로 씀)
        java.io.RandomAccessFile(audio, "r").use { raf ->
            var pos = 44L
            val bytes = ByteArray(sr / 10 * 2)
            while (true) {
                val live = growing?.invoke() == true
                val avail = raf.length() - pos
                if (avail < bytes.size) {
                    if (live) { kotlinx.coroutines.delay(500); continue }
                    if (avail >= 2) {
                        // 녹음 끝: 남은 조각
                        val n = (avail / 2).toInt()
                        raf.seek(pos); raf.readFully(bytes, 0, n * 2); pos += n * 2
                        for (i in 0 until n) buf[len + i] = ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort()
                        len += n
                    }
                    break
                }
                raf.seek(pos); raf.readFully(bytes); pos += bytes.size
                val n = bytes.size / 2
                for (i in 0 until n) buf[len + i] = ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort()
                len += n
                if (len >= maxBlock) process(quietCut())
            }
        }
        if (len > sr / 2) process(len)
        releaseWhisper()

        if (out.isNotEmpty()) {
            repo.backupLiveTranscript(id)
            repo.saveTranscript(id, out)
            repo.get(id)?.let { repo.save(it.copy(sttModel =
                if (spec == ModelCatalog.REFINER) "${spec.title.substringBefore(" (")} (정밀 인식)" else spec.title)) }
            _state.update { it.copy(lines = out) }
            applyTermFixes(id)
        }
        val sec = (System.currentTimeMillis() - t0) / 1000
        Log.i(TAG, "refine done: ${wavSampleCount(audio) / sr}s audio in ${sec}s (busy ${busyMs / 1000}s), ${out.size} lines" +
            if (growing != null) ", started during recording" else "")
        ErrorReporter.trail("정밀 인식 완료: ${sec}초, ${out.size}문장")
        _state.update { it.copy(refineFraction = null, refineEtaSec = null, message = null, preRecognizedMs = null) }
        out.isNotEmpty()
    }
    /** 정밀 인식 진행을 화면에 표시할지 (녹음 중 미리 인식하는 동안은 false) */
    @Volatile private var refineShown = true
    @Volatile private var recordingActive = false
    /** 녹음 중 미리 인식 작업 (실시간 녹취록을 끈 녹음) */
    private var preRefine: kotlinx.coroutines.Deferred<Boolean>? = null

    // ---------------------------------------------------------------- 요약

    fun summarize(meetingId: String) {
        if (_state.value.busy || checkingBlocks()) return
        _state.value = EngineState(Phase.SUMMARIZING, meetingId = meetingId, lines = repo.loadTranscript(meetingId))
        startService()
        scope.launch { summarizeInternal(meetingId) }
    }

    /** 녹취록을 다시 읽어 내용 중심 마인드맵을 만든다 (회의록과 별개) */
    fun makeMindMap(meetingId: String) {
        if (_state.value.busy || checkingBlocks()) return
        _state.value = EngineState(Phase.SUMMARIZING, meetingId = meetingId, lines = repo.loadTranscript(meetingId), mindMapping = true)
        startService()
        scope.launch {
            withContext(inference) {
                val spec = settings.llm
                if (!models.isReady(spec)) {
                    _state.update { it.copy(phase = Phase.ERROR, message = "요약 모델이 없습니다: ${spec.title}") }
                    return@withContext
                }
                var llm: LlamaModel? = null
                try {
                    _state.update { it.copy(summary = SummaryUi()) }
                    ErrorReporter.trail("마인드맵: 모델 로드 ${spec.id}")
                    releaseSharedLlm()
                    llm = loadLlm(spec)
                    writeMindMap(meetingId, llm, spec)
                    finishIdle()
                } catch (e: SummaryCancelled) {
                    ErrorReporter.trail("마인드맵 중단")
                    finishIdle()
                } catch (e: MindMapEmpty) {
                    _state.update { it.copy(phase = Phase.ERROR, message = e.message) }
                } catch (e: Throwable) {
                    fail(e)
                } finally {
                    llm?.close()
                    _state.update { it.copy(summary = null) }
                }
            }
        }
    }

    /** 불러 둔 모델로 마인드맵을 만들어 저장 */
    private suspend fun writeMindMap(id: String, llm: LlamaModel, spec: ModelSpec) {
        val t0 = System.currentTimeMillis()
        val speed = DeviceCheck.llmSpeed(spec)
        val s = Summarizer(llm, spec, vocabulary = settings.vocabulary, lang = settings.minutesLang,
            attendees = repo.get(id)?.attendees.orEmpty(),
            tracker = SummaryTracker(speed.promptTps, speed.genTps, mindMap = true)).also { summarizer = it }
        _state.update { it.copy(mindMapping = true, summaryText = "", summaryStage = "마인드맵 만드는 중") }
        val ticker = summaryTicker(t0)
        try {
            val (md, stats) = s.mindMap(repo.loadTranscript(id)) { txt -> _state.update { it.copy(summaryText = txt) } }
            repo.saveMindMap(id, md)
            Log.i(TAG, "mind map done: ${(System.currentTimeMillis() - t0) / 1000}s, ${stats.sumOf { it.genTokens }} tokens")
        } finally {
            ticker.cancel()
            summarizer = null
        }
    }

    /** 진행 화면 갱신 (0.3초마다 추정치 계산: 네이티브 보고 사이를 속도로 보간) */
    private fun summaryTicker(t0: Long) = scope.launch {
        while (true) {
            kotlinx.coroutines.delay(300)
            summarizer?.let { sm -> _state.update { it.copy(summary = sm.tracker.snapshot().copy(startedAt = t0)) } }
        }
    }

    fun cancel() {
        summarizer?.cancel()
    }

    /**
     * @param finish 끝나면 대기 상태로 돌아갈지 (회의록 먼저 보기에서는 뒤에 정밀 인식이 이어지므로 false)
     *   false면 오류·중단 시에도 대기·오류 상태로 바꾸지 않고, 쓰다 만 글을 화면에서 지운다
     * @return 회의록을 끝까지 작성해 저장했는지, 중단했는지, 실패했는지
     */
    private suspend fun summarizeInternal(id: String, finish: Boolean = true): SummaryResult = withContext(inference) {
        val spec = settings.llm
        if (!models.isReady(spec)) {
            if (finish) _state.update { it.copy(phase = Phase.ERROR, message = "요약 모델이 없습니다: ${spec.title}") }
            return@withContext SummaryResult.FAILED
        }
        val t0 = System.currentTimeMillis()
        _state.update { it.copy(phase = Phase.SUMMARIZING, mindMapping = false, summaryText = "", summaryStage = "요약 모델 불러오는 중…", message = null,
            summary = SummaryUi(startedAt = t0)) }
        val transcript = repo.loadTranscript(id).ifEmpty { _state.value.lines }
        var llm: LlamaModel? = null
        val ticker = summaryTicker(t0)
        try {
            ErrorReporter.trail("요약 모델 로드: ${spec.id}, 녹취 ${transcript.size}문장, 스레드 ${settings.threads}")
            // 통역용으로 이미 불러 둔 모델이 있으면 재사용 (다시 불러오는 시간 절약)
            llm = sharedLlm?.takeIf { sharedLlmSpec == spec }?.also { sharedLlm = null; sharedLlmSpec = null }
                ?: run { releaseSharedLlm(); loadLlm(spec) }
            val speed = DeviceCheck.llmSpeed(spec)
            val s = Summarizer(llm, spec, vocabulary = settings.vocabulary, lang = settings.minutesLang,
                style = settings.minutesStyle, attendees = repo.get(id)?.attendees.orEmpty(),
                tracker = SummaryTracker(speed.promptTps, speed.genTps)).also { summarizer = it }
            val (minutes, stats) = s.summarize(
                transcript,
                onProgress = { p ->
                    ErrorReporter.trail("요약: ${p.stage} ${p.step}/${p.total}")
                    _state.update { it.copy(summaryStage = if (p.total > 1) "${p.stage} (${p.step}/${p.total})" else p.stage) }
                },
                onText = { txt -> _state.update { it.copy(summaryText = txt) } },
            )
            val totalSec = (System.currentTimeMillis() - t0) / 1000
            val genTok = stats.sumOf { it.genTokens }
            val genMs = stats.sumOf { it.genMs }
            val statText = "총 ${totalSec}초 · 생성 ${genTok}토큰 (%.1f tok/s)".format(if (genMs > 0) genTok * 1000.0 / genMs else 0.0)
            repo.saveMinutes(id, minutes)
            // 사용자가 제목을 바꾸지 않았으면 회의록으로 제목 자동 생성
            val before = repo.get(id)
            val autoTitle = if (before != null && !before.titleEdited) {
                _state.update { it.copy(summaryStage = "제목 만드는 중…") }
                runCatching { s.makeTitle(minutes) }.getOrNull()?.let { t ->
                    val date = if (settings.minutesLang == "en")
                        java.text.SimpleDateFormat("MMM d", java.util.Locale.ENGLISH).format(java.util.Date(before.createdAt))
                    else java.text.SimpleDateFormat("M월 d일", java.util.Locale.KOREAN).format(java.util.Date(before.createdAt))
                    "$date · $t"
                }
            } else null
            // 제목 생성(수 초) 동안 사용자가 회의 정보를 바꿨을 수 있으므로 저장 직전에 다시 읽어 요약 결과 항목만 바꾼다
            repo.updateSummaryResult(id, modelUsed = spec.title, stats = statText, autoTitle = autoTitle)
            Log.i(TAG, "summary done: $statText")
            // 회의록 먼저 보기의 첫 회의록(finish = false)은 곧 녹취록이 바뀌므로 건너뜀. 실패해도 회의록은 이미 저장됨
            if (finish && settings.autoMindMap) {
                ticker.cancel()
                try { writeMindMap(id, llm, spec) }
                catch (e: SummaryCancelled) { throw e }
                catch (e: MindMapEmpty) { ErrorReporter.trail("마인드맵: 내용 부족") }
                catch (e: Exception) { Log.e(TAG, "mind map failed", e); ErrorReporter.recordError(e) }
            }
            if (finish) finishIdle()
            SummaryResult.DONE
        } catch (e: SummaryCancelled) {
            // 사용자가 중단: 쓰다 만 회의록을 완성본처럼 저장하지 않고, 오류로도 기록하지 않음
            ErrorReporter.trail("요약 중단")
            if (finish) finishIdle() else _state.update { it.copy(summaryText = "") }
            SummaryResult.CANCELLED
        } catch (e: Throwable) {
            if (finish) fail(e)
            else {
                // 뒤에 정밀 인식이 이어지므로 오류 화면으로 바꾸지 않고 기록만 남김
                Log.e(TAG, "quick summary failed", e); ErrorReporter.recordError(e)
                _state.update { it.copy(summaryText = "") }
            }
            SummaryResult.FAILED
        } finally {
            ticker.cancel()
            summarizer = null
            llm?.close()
            _state.update { it.copy(summary = null) }
        }
    }

    // ---------------------------------------------------------------- 공통

    private fun releaseWhisper() {
        whisper?.close(); whisper = null; whisperSpec = null
    }

    private enum class SummaryResult { DONE, CANCELLED, FAILED }

    private fun finishIdle() {
        _state.update { it.copy(phase = Phase.IDLE, message = null) }
    }

    private fun fail(e: Throwable) {
        Log.e(TAG, "error", e)
        scope.launch(inference) {
            runCatching { translator?.finish() }; translator = null
            releaseSharedLlm()
        }
        ErrorReporter.recordError(e)
        recorder?.stop(); recorder = null
        _state.update { it.copy(phase = Phase.ERROR, message = e.message ?: e.toString()) }
    }

    fun clearError() {
        if (_state.value.phase == Phase.ERROR) _state.value = EngineState()
    }

    private fun startService() {
        ContextCompat.startForegroundService(app, Intent(app, MeetingService::class.java))
    }
}

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 추측 생성 사용 (보조 모델이 있을 때). 문제가 생기면 끌 수 있도록 설정으로 둠 */
    var speculative: Boolean
        get() = prefs.getBoolean("speculative", true)
        set(v) = prefs.edit().putBoolean("speculative", v).apply()

    /** 회의록 모델 (Gemma 4 하나) */
    val llm: ModelSpec get() = ModelCatalog.LLM

    /** 용어 사전: 회사명·인명·전문용어 (쉼표 구분). 음성인식 힌트와 회의록 표기 교정에 사용 */
    /** 음성인식 모델 (고정밀 turbo 옵션은 실사용 오인식이 많아 삭제) */
    val whisper: ModelSpec get() = ModelCatalog.WHISPER

    var vocabulary: String
        get() = prefs.getString("vocabulary", "") ?: ""
        set(v) = prefs.edit().putString("vocabulary", v.trim()).apply()

    /** Snapdragon 870: 빅코어(A77) 4개 사용 시 가장 빠름 (8스레드는 오히려 느림) */
    var threads: Int
        get() = prefs.getInt("threads", DeviceInfo.recommendedThreads)
        set(v) = prefs.edit().putInt("threads", v).apply()

    /** 한국어 ↔ 영어 실시간 통역 */
    var interpret: Boolean
        get() = prefs.getBoolean("interpret", false)
        set(v) = prefs.edit().putBoolean("interpret", v).apply()
    /** 회의록 언어: "ko" / "en" */
    var minutesLang: String
        get() = prefs.getString("minutes_lang", "ko") ?: "ko"
        set(v) = prefs.edit().putString("minutes_lang", v).apply()
    /** 회의록 양식: 기본 / 공식 회의록(안건별 논의, 개조식) */
    var minutesStyle: MinutesStyle
        get() = MinutesStyle.from(prefs.getString("minutes_style", null))
        set(v) = prefs.edit().putString("minutes_style", v.key).apply()
    /** 상세 화면에서 회의록을 마인드맵으로 보기 (마지막 선택을 기억) */
    var mindMapView: Boolean
        get() = prefs.getBoolean("mind_map_view", false)
        set(v) = prefs.edit().putBoolean("mind_map_view", v).apply()
    /** 회의록을 만든 뒤 마인드맵도 이어서 만들기 (그만큼 오래 걸리므로 기본은 끔) */
    var autoMindMap: Boolean
        get() = prefs.getBoolean("auto_mind_map", false)
        set(v) = prefs.edit().putBoolean("auto_mind_map", v).apply()
    /** 회의 후 정밀 인식 (large-v3-turbo 모델이 있을 때) */
    var refine: Boolean
        get() = prefs.getBoolean("refine", true)
        set(v) = prefs.edit().putBoolean("refine", v).apply()
    /** 정밀 인식에도 용어 사전을 인식 힌트로 적용 (실험: 문장이 길게 뭉칠 수 있어 기본은 끔) */
    var refineVocabulary: Boolean
        get() = prefs.getBoolean("refine_vocabulary", false)
        set(v) = prefs.edit().putBoolean("refine_vocabulary", v).apply()
    /** 실시간 인식 모델: "auto"(기기 속도에 따라 turbo) / "small" / "turbo" */
    var liveModel: String
        get() = prefs.getString("live_model", "auto") ?: "auto"
        set(v) = prefs.edit().putString("live_model", v).apply()
    /** 실시간 녹취록을 끈 녹음에서 녹음하는 동안 미리 정밀 인식 (회의 후 기다리는 시간 단축. 끄면 회의 후 한 번에) */
    var preRecognize: Boolean
        get() = prefs.getBoolean("pre_recognize", true)
        set(v) = prefs.edit().putBoolean("pre_recognize", v).apply()
    /** 녹음 중 실시간 녹취록 (기본 끔: 녹음만 하고 회의 후 녹음 전체를 정밀 인식. 통역 중에는 항상 켬) */
    var liveTranscript: Boolean
        get() = prefs.getBoolean("live_transcript", false)
        set(v) = prefs.edit().putBoolean("live_transcript", v).apply()
    /** 실시간 인식을 정밀 모델(turbo)로 했으면 회의 후 정밀 인식 생략 (회의록이 빨리 나옴) */
    var skipRefineAfterTurbo: Boolean
        get() = prefs.getBoolean("skip_refine_after_turbo", false)
        set(v) = prefs.edit().putBoolean("skip_refine_after_turbo", v).apply()
    /** 회의록 먼저 보기: 정밀 인식 전에 실시간 녹취록으로 회의록을 먼저 만들고, 정밀 인식 뒤 다시 작성 */
    var quickMinutes: Boolean
        get() = prefs.getBoolean("quick_minutes", false)
        set(v) = prefs.edit().putBoolean("quick_minutes", v).apply()
    /** 짧은 조각 인코더 창 축소 (실측: 정확도 동일, 조각당 처리 7.2s → 2.0s) */
    var trimEncoder: Boolean
        get() = prefs.getBoolean("trim_encoder", true)
        set(v) = prefs.edit().putBoolean("trim_encoder", v).apply()

    /** 통역 자막 글자 크기 (sp) */
    var captionSize: Int
        get() = prefs.getInt("caption_size", 30)
        set(v) = prefs.edit().putInt("caption_size", v).apply()

    // 오실로스코프 손잡이 (0..10 단계, TIME/DIV는 TimeDiv 인덱스)
    var scopeIntensity: Int
        get() = prefs.getInt("scope_intensity", 7)
        set(v) = prefs.edit().putInt("scope_intensity", v).apply()
    var scopeFocus: Int
        get() = prefs.getInt("scope_focus", 7)
        set(v) = prefs.edit().putInt("scope_focus", v).apply()
    var scopeTimeDiv: Int
        get() = prefs.getInt("scope_timediv", TimeDiv.DEFAULT)
        set(v) = prefs.edit().putInt("scope_timediv", v).apply()
}
