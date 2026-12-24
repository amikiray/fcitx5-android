/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import timber.log.Timber
import kotlin.math.abs

/** 语音会话 UI 状态（驱动全键盘覆盖层与工具栏识别中状态）。 */
sealed class VoiceUiState {
    data object Idle : VoiceUiState()
    data class Connecting(val isHold: Boolean) : VoiceUiState()
    data class Listening(
        val isHold: Boolean,
        val cancelArmed: Boolean = false,
        val elapsedSec: Int = 0
    ) : VoiceUiState()
    data object Processing : VoiceUiState()
}

/** 语音成功上屏后的撤回事件（供工具栏展示 6 秒一键撤回芯片）。 */
data class VoiceUndoEvent(
    val committedText: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * 内置语音输入管理器（进程级单例）。
 *
 * 状态机：IDLE → LISTENING → STOPPING(Processing) → IDLE。
 * - 所有状态字段均在主线程读写，彻底消除跨线程竞态；
 * - 经 [VoiceProviderRegistry] 统一创建各引擎；
 * - 集成 [VoiceActivityDetector]（静音预过滤 + Toggle 自动停录）与 [VoicePostProcessPipeline]。
 */
object VoiceInputManager {
    const val BUILTIN_PROVIDER_ID = "builtin_dashscope"
    const val BUILTIN_SF_PROVIDER_ID = "builtin_siliconflow"
    const val BUILTIN_OPENAI_PROVIDER_ID = "builtin_openai_compat"
    const val BUILTIN_VOLC_PROVIDER_ID = "builtin_volc"
    const val BUILTIN_SV_PROVIDER_ID = "builtin_sensevoice"

    private enum class State { IDLE, LISTENING, STOPPING }

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.e(throwable, "Uncaught coroutine exception in VoiceInputManager")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val mainHandler = Handler(Looper.getMainLooper())

    // 以下状态仅在主线程读写
    private var state = State.IDLE
    private var sessionGen = 0
    private var discardFinal = false
    private var holdSession = false
    private var holdCancelArmed = false
    private var capture: VoiceInputAudioCapture? = null
    private var engine: VoiceAsrEngine? = null
    private var stoppingEngine: VoiceAsrEngine? = null
    private var currentVad: VoiceActivityDetector? = null
    private var captureStopJob: Job? = null
    private var elapsedTimerJob: Job? = null
    private var postProcessJob: Job? = null

    // ---- UI 观察流 ----
    private val _uiState = MutableStateFlow<VoiceUiState>(VoiceUiState.Idle)
    val uiState: StateFlow<VoiceUiState> = _uiState.asStateFlow()

    private val _amplitude = MutableSharedFlow<Int>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val amplitude: SharedFlow<Int> = _amplitude.asSharedFlow()

    private val _errors = MutableSharedFlow<String>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    private val _undoEvents = MutableSharedFlow<VoiceUndoEvent>(
        extraBufferCapacity = 2,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val undoEvents: SharedFlow<VoiceUndoEvent> = _undoEvents.asSharedFlow()

    // ---- 公开方法 ----

    fun isBuiltinId(id: String): Boolean = VoiceProviderRegistry.isBuiltinId(id)

    fun isActive(): Boolean = state != State.IDLE

    internal fun isListening(): Boolean = state == State.LISTENING

    internal fun isHoldSession(): Boolean = state == State.LISTENING && holdSession

    internal fun isHoldCancelArmed(): Boolean = holdSession && holdCancelArmed

    /**
     * 更新 Hold 模式下手指是否进入上滑取消区；仅在状态变化时返回 true（便于触发一次触觉反馈）。
     */
    internal fun setHoldCancelArmed(armed: Boolean): Boolean {
        if (!holdSession || state != State.LISTENING || holdCancelArmed == armed) return false
        holdCancelArmed = armed
        val cur = _uiState.value
        if (cur is VoiceUiState.Listening) {
            _uiState.value = cur.copy(cancelArmed = armed)
        }
        return true
    }

    /**
     * 切换语音输入（Toggle）：
     * - IDLE → 前置检查通过后启动 Toggle 会话；缺麦克风权限直接拉起透明权限弹窗；
     * - LISTENING → 结束录音进入识别收尾（Processing）；
     * - STOPPING → 取消在途上传/解码/润色并立即复位。
     */
    fun toggle(service: FcitxInputMethodService): Boolean = when (state) {
        State.IDLE -> tryStartSession(service, isHold = false)
        State.LISTENING -> {
            stopSession(service, cancel = false)
            true
        }
        State.STOPPING -> {
            stopSession(service, cancel = true)
            true
        }
    }

    /**
     * 按住说话入口：仅当当前 IDLE 且成功启动新 Hold 会话时返回 true。
     */
    fun startHold(service: FcitxInputMethodService): Boolean {
        if (state != State.IDLE) {
            toggle(service)
            return false
        }
        return tryStartSession(service, isHold = true)
    }

    /**
     * 停止会话（hold 松手 / 取消按钮 / onStartInput / onFinishInputView / onDestroy）。
     */
    fun stop(service: FcitxInputMethodService, discardFinal: Boolean = false) {
        if (state == State.IDLE) return
        if (!discardFinal && state == State.STOPPING) return
        this.discardFinal = discardFinal
        stopSession(service, cancel = discardFinal)
    }

    fun clearConnectionCache(reason: String = "clear") {
        scope.launch {
            DashscopeRecognitionConnectionCache.clear(reason)
        }
    }

    // ---- 内部实现（主线程） ----

    private fun tryStartSession(service: FcitxInputMethodService, isHold: Boolean): Boolean {
        if (!VoiceInputAudioCapture.hasPermission(service)) {
            _uiState.value = VoiceUiState.Idle
            VoicePermissionActivity.launch(service)
            return false
        }
        val prefs = AppPrefs.getInstance()
        val providerId = prefs.voice.preferredVoiceInput.getValue()
        val provider = VoiceProviderRegistry.findById(providerId)
        if (provider == null) {
            emitError(service.getString(R.string.voice_error_failed))
            _uiState.value = VoiceUiState.Idle
            return false
        }
        val missingMsgRes = provider.validateConfig(service, prefs)
        if (missingMsgRes != null) {
            emitError(service.getString(missingMsgRes))
            _uiState.value = VoiceUiState.Idle
            return false
        }
        startSession(service, prefs, provider, isHold)
        return true
    }

    private fun startSession(
        service: FcitxInputMethodService,
        prefs: AppPrefs,
        provider: VoiceProvider,
        isHold: Boolean
    ) {
        sessionGen++
        val gen = sessionGen
        discardFinal = false
        holdSession = isHold
        holdCancelArmed = false
        stoppingEngine = null
        elapsedTimerJob?.cancel()
        elapsedTimerJob = null
        postProcessJob?.cancel()
        postProcessJob = null

        service.clearVoiceComposingText()
        service.postFcitxJob { reset() }
        state = State.LISTENING
        _uiState.value = VoiceUiState.Connecting(isHold = isHold)

        var syncEngineError: String? = null
        val listener = engineListener(service, gen) { msg -> syncEngineError = msg }
        val engineInstance = provider.createEngine(service, scope, prefs, listener)
        engine = engineInstance

        // Hold 模式禁用静音自动停录（完全由松手决定）；Toggle 模式遵循用户 VAD 配置
        val autoStopMs = if (isHold) 0L else prefs.voice.voiceVadAutoStop.getValue().silenceMs
        val vad = VoiceActivityDetector(autoStopSilenceMs = autoStopMs)
        currentVad = vad

        var lastEmittedRms = Int.MIN_VALUE
        var syncCaptureError: String? = null
        var autoStopTriggered = false
        val captureInstance = VoiceInputAudioCapture(
            context = service,
            audioFocusMode = prefs.voice.voiceAudioFocusMode.getValue(),
            preferBluetoothMic = prefs.voice.voicePreferBluetoothMic.getValue(),
            onPcm = { pcm, _, len, _ ->
                engineInstance.appendPcm(pcm.copyOfRange(0, len))
            },
            onLevel = { rms ->
                if (abs(rms - lastEmittedRms) >= 5 || (rms == 0 && lastEmittedRms != 0)) {
                    lastEmittedRms = rms
                    _amplitude.tryEmit(rms)
                }
            },
            onMetrics = { metrics ->
                if (!autoStopTriggered && vad.onFrame(metrics)) {
                    autoStopTriggered = true
                    mainHandler.post {
                        if (gen != sessionGen || state != State.LISTENING) return@post
                        stopSession(service, cancel = false)
                    }
                }
            },
            onError = { msg ->
                syncCaptureError = msg
                mainHandler.post {
                    if (gen != sessionGen) return@post
                    finishSessionOnMain(
                        service = service,
                        cancelEngine = true,
                        errorMessage = msg
                    )
                }
            }
        )
        capture = captureInstance

        val prevCaptureStop = captureStopJob
        if (prevCaptureStop?.isActive == true) {
            scope.launch(Dispatchers.Main) {
                prevCaptureStop.join()
                if (captureStopJob === prevCaptureStop) {
                    captureStopJob = null
                }
                if (gen != sessionGen) return@launch
                if (state != State.LISTENING) {
                    resetIdleFields()
                    return@launch
                }
                startEngineAndCapture(
                    service = service,
                    gen = gen,
                    isHold = isHold,
                    engineInstance = engineInstance,
                    captureInstance = captureInstance,
                    syncEngineError = { syncEngineError },
                    syncCaptureError = { syncCaptureError }
                )
            }
            return
        }
        captureStopJob = null
        startEngineAndCapture(
            service = service,
            gen = gen,
            isHold = isHold,
            engineInstance = engineInstance,
            captureInstance = captureInstance,
            syncEngineError = { syncEngineError },
            syncCaptureError = { syncCaptureError }
        )
    }

    private fun startEngineAndCapture(
        service: FcitxInputMethodService,
        gen: Int,
        isHold: Boolean,
        engineInstance: VoiceAsrEngine,
        captureInstance: VoiceInputAudioCapture,
        syncEngineError: () -> String?,
        syncCaptureError: () -> String?
    ) {
        if (!runCatching { engineInstance.start() }.isSuccess || !engineInstance.isRunning) {
            if (gen == sessionGen) {
                sessionGen++
                resetIdleFields()
                emitError(syncEngineError() ?: service.getString(R.string.voice_error_failed))
            }
            runCatching { engineInstance.cancel() }
            return
        }

        val captureStarted = runCatching { captureInstance.start() }.getOrDefault(false)
        if (!captureStarted) {
            if (gen == sessionGen) {
                sessionGen++
                resetIdleFields()
                emitError(syncCaptureError() ?: service.getString(R.string.voice_error_failed))
            }
            runCatching { engineInstance.cancel() }
            return
        }

        if (gen == sessionGen && state == State.LISTENING) {
            _uiState.value = VoiceUiState.Listening(
                isHold = isHold,
                cancelArmed = holdCancelArmed,
                elapsedSec = 0
            )
            if (!isHold) {
                startElapsedTimer(gen)
            }
        }
    }

    private fun startElapsedTimer(gen: Int) {
        elapsedTimerJob?.cancel()
        elapsedTimerJob = scope.launch(Dispatchers.Main) {
            var sec = 0
            while (isActive) {
                delay(1000L)
                if (gen != sessionGen || state != State.LISTENING) break
                sec++
                val cur = _uiState.value
                if (cur is VoiceUiState.Listening) {
                    _uiState.value = cur.copy(elapsedSec = sec)
                }
            }
        }
    }

    private fun engineListener(
        service: FcitxInputMethodService,
        gen: Int,
        onErrorDispatched: (String) -> Unit
    ): VoiceAsrEngine.Listener = object : VoiceAsrEngine.Listener {
        override fun onPartial(text: String) {
            mainHandler.post {
                if (gen != sessionGen || state != State.LISTENING) return@post
                service.setVoiceComposingText(text)
            }
        }

        override fun onFinal(text: String) {
            mainHandler.post {
                if (gen != sessionGen) return@post
                if (discardFinal || text.isBlank()) {
                    finishSessionOnMain(service = service, cancelEngine = false, finalText = null)
                    return@post
                }
                val prefs = AppPrefs.getInstance()
                // 本地轻量规整同步执行（<0.1ms），避免无 LLM 时闪现 1ms 的 Processing 状态条
                val locallyCleaned = VoicePostProcessPipeline.applyLocalOnly(text, prefs)
                val llmProcessor = VoicePostProcessPipeline.buildLlmFromPrefs(prefs)
                if (llmProcessor == null) {
                    finishSessionOnMain(
                        service = service,
                        cancelEngine = false,
                        finalText = locallyCleaned
                    )
                    return@post
                }
                // 仅在启用 LLM 润色时切入异步 Processing 态（支持用户随时点击取消）
                elapsedTimerJob?.cancel()
                elapsedTimerJob = null
                val c = capture
                capture = null
                scheduleCaptureStop(c)
                engine = null
                stoppingEngine = null
                state = State.STOPPING
                _uiState.value = VoiceUiState.Processing

                postProcessJob?.cancel()
                postProcessJob = scope.launch {
                    val processed = try {
                        llmProcessor.process(locallyCleaned)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Timber.w(t, "LLM polish failed, falling back to raw text")
                        locallyCleaned
                    }
                    mainHandler.post {
                        if (gen != sessionGen) return@post
                        finishSessionOnMain(
                            service = service,
                            cancelEngine = false,
                            finalText = if (discardFinal) null else processed
                        )
                    }
                }
            }
        }

        override fun onError(message: String) {
            onErrorDispatched(message)
            mainHandler.post {
                if (gen != sessionGen) return@post
                finishSessionOnMain(
                    service = service,
                    cancelEngine = false,
                    errorMessage = message
                )
            }
        }
    }

    private fun finishSessionOnMain(
        service: FcitxInputMethodService,
        cancelEngine: Boolean,
        finalText: String? = null,
        errorMessage: String? = null
    ) {
        sessionGen++
        val c = capture
        val e = engine ?: stoppingEngine
        resetIdleFields()

        val stopCaptureJob = scheduleCaptureStop(c)
        if (cancelEngine && e != null) {
            scope.launch {
                stopCaptureJob?.join()
                e.cancel()
            }
        }

        when {
            errorMessage != null -> {
                service.clearVoiceComposingText()
                emitError(errorMessage)
            }
            finalText.isNullOrBlank() -> {
                service.clearVoiceComposingText()
            }
            else -> {
                service.commitVoiceText(finalText)
                _undoEvents.tryEmit(VoiceUndoEvent(finalText))
            }
        }
    }

    private fun stopSession(service: FcitxInputMethodService, cancel: Boolean) {
        elapsedTimerJob?.cancel()
        elapsedTimerJob = null
        postProcessJob?.cancel()
        postProcessJob = null

        val c = capture
        capture = null
        val e = engine ?: stoppingEngine
        engine = null
        val vad = currentVad
        currentVad = null
        holdSession = false
        holdCancelArmed = false

        // 静音预过滤：非流式文件引擎在采集 ≥300ms 且全段低于死静音阈值时直接跳过上传/解码，
        // 既避免白耗配额，也不误杀安静环境下的轻声细语或极短词
        val noSpeechOnBatchEngine = !cancel &&
            e != null &&
            !e.supportsPartial &&
            vad != null &&
            vad.isPureSilence

        if (cancel || noSpeechOnBatchEngine) {
            stoppingEngine = null
            sessionGen++
            state = State.IDLE
            _uiState.value = VoiceUiState.Idle
            service.clearVoiceComposingText()
            if (noSpeechOnBatchEngine) {
                emitError(service.getString(R.string.voice_error_no_speech))
            }
            val stopCaptureJob = scheduleCaptureStop(c)
            if (e != null) {
                scope.launch {
                    stopCaptureJob?.join()
                    e.cancel()
                }
            }
            return
        }

        state = State.STOPPING
        _uiState.value = VoiceUiState.Processing
        stoppingEngine = e

        val stopCaptureJob = scheduleCaptureStop(c)
        if (e != null) {
            scope.launch {
                stopCaptureJob?.join()
                e.stop()
            }
        }
    }

    private fun resetIdleFields() {
        elapsedTimerJob?.cancel()
        elapsedTimerJob = null
        postProcessJob?.cancel()
        postProcessJob = null
        capture = null
        engine = null
        stoppingEngine = null
        currentVad = null
        holdSession = false
        holdCancelArmed = false
        state = State.IDLE
        _uiState.value = VoiceUiState.Idle
    }

    private fun scheduleCaptureStop(c: VoiceInputAudioCapture?): Job? {
        if (c == null) return null
        val prev = captureStopJob
        val job = scope.launch {
            prev?.join()
            c.stop()
        }
        captureStopJob = job
        return job
    }

    private fun emitError(message: String) {
        _errors.tryEmit(message)
    }
}
