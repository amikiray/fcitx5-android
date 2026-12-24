/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import timber.log.Timber
import kotlin.math.abs

/**
 * 内置语音输入管理器（进程级单例）。
 *
 * 状态机：IDLE → LISTENING → STOPPING → IDLE。
 * - 所有状态字段（state/sessionGen/capture/engine/stoppingEngine/captureStopJob/discardFinal）
 *   均只在主线程读写，彻底消除 IO 回调线程与主线程的竞态窗口。
 * - 通过 [overlayState]、[amplitude]、[errors] 流向 UI 组件单向广播，
 *   替代零散可变回调，天然兼容窗口重建与生命周期取消。
 */
object VoiceInputManager {
    const val BUILTIN_PROVIDER_ID = "builtin_dashscope"
    const val BUILTIN_SF_PROVIDER_ID = "builtin_siliconflow"
    const val BUILTIN_VOLC_PROVIDER_ID = "builtin_volc"
    const val BUILTIN_SV_PROVIDER_ID = "builtin_sensevoice"

    enum class OverlayState { HIDDEN, CONNECTING, LISTENING }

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
    private var capture: VoiceInputAudioCapture? = null
    private var engine: StreamingAsrEngine? = null
    private var stoppingEngine: StreamingAsrEngine? = null

    /**
     * 仅追踪上一会话 capture.stop()（join 采集线程 ≤300ms），不与引擎网络/JNI 收尾耦合，
     * 使下一会话只在 AudioRecord 真正释放前等待，不被慢网络停止拖住。
     */
    private var captureStopJob: Job? = null

    // ---- UI 观察流 ----
    private val _overlayState = MutableStateFlow(OverlayState.HIDDEN)
    val overlayState: StateFlow<OverlayState> = _overlayState.asStateFlow()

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

    // ---- 公开方法 ----

    fun isBuiltinId(id: String): Boolean =
        id == BUILTIN_PROVIDER_ID ||
            id == BUILTIN_SF_PROVIDER_ID ||
            id == BUILTIN_VOLC_PROVIDER_ID ||
            id == BUILTIN_SV_PROVIDER_ID

    fun isActive(): Boolean = state != State.IDLE

    internal fun isListening(): Boolean = state == State.LISTENING

    /**
     * 切换语音输入：
     * - IDLE → 前置校验通过后启动会话，返回 true；校验失败返回 false。
     * - LISTENING → 正常结束录音并等待终稿，返回 true。
     * - STOPPING → 视为用户主动取消卡住的收尾过程，立即 cancel 并回到 IDLE，返回 true。
     */
    fun toggle(service: FcitxInputMethodService): Boolean = when (state) {
        State.IDLE -> tryStartSession(service)
        State.LISTENING -> {
            stopSession(service, cancel = false)
            true
        }
        State.STOPPING -> {
            // 已在收尾期间再次点击：取消在途上传/解码并立即复位，避免重复调用 engine.stop()
            stopSession(service, cancel = true)
            true
        }
    }

    /**
     * 按住说话入口：仅当当前处于 IDLE 且成功启动新会话时返回 true；
     * 若当前已有活跃会话（如工具栏已开启），则触发停止/取消并返回 false，
     * 避免调用方误置 voiceHoldActive 导致松手时再次触发停止。
     */
    fun startHold(service: FcitxInputMethodService): Boolean {
        if (state != State.IDLE) {
            toggle(service)
            return false
        }
        return tryStartSession(service)
    }

    /**
     * 强制停止（onFinishInputView / onDestroy / onStartInput / hold 松手）。
     * @param discardFinal true 时丢弃最终识别结果并走 engine.cancel()，防止迟到结果落入新输入框。
     */
    fun stop(service: FcitxInputMethodService, discardFinal: Boolean = false) {
        if (state == State.IDLE) return
        if (!discardFinal && state == State.STOPPING) return
        this.discardFinal = discardFinal
        stopSession(service, cancel = discardFinal)
    }

    /** 服务销毁或凭据变更时清理 DashScope 空闲 WebSocket 复用连接。 */
    fun clearConnectionCache(reason: String = "clear") {
        scope.launch {
            DashscopeRecognitionConnectionCache.clear(reason)
        }
    }

    // ---- 内部实现（主线程） ----

    private fun tryStartSession(service: FcitxInputMethodService): Boolean {
        if (!VoiceInputAudioCapture.hasPermission(service)) {
            emitError(service.getString(R.string.voice_error_no_permission))
            _overlayState.value = OverlayState.HIDDEN
            return false
        }
        val prefs = AppPrefs.getInstance()
        val providerId = prefs.voice.preferredVoiceInput.getValue()
        val missingMsgRes = checkMissingConfigMessage(service, prefs, providerId)
        if (missingMsgRes != null) {
            emitError(service.getString(missingMsgRes))
            _overlayState.value = OverlayState.HIDDEN
            return false
        }
        startSession(service, prefs, providerId)
        return true
    }

    private fun checkMissingConfigMessage(
        service: FcitxInputMethodService,
        prefs: AppPrefs,
        providerId: String
    ): Int? = when (providerId) {
        BUILTIN_PROVIDER_ID ->
            if (prefs.voice.voiceInputDashscopeApiKey.getValue().isBlank()) {
                R.string.voice_error_no_api_key
            } else null
        BUILTIN_SF_PROVIDER_ID ->
            if (prefs.voice.voiceInputSfApiKey.getValue().isBlank() &&
                BuildConfig.SF_FREE_API_KEY.isBlank()
            ) {
                R.string.voice_error_sf_unavailable
            } else null
        BUILTIN_VOLC_PROVIDER_ID -> {
            val v = prefs.voice
            val missing = if (v.voiceInputVolcUseNewAuth.getValue()) {
                v.voiceInputVolcApiKey.getValue().isBlank()
            } else {
                v.voiceInputVolcAppKey.getValue().isBlank() ||
                    v.voiceInputVolcAccessKey.getValue().isBlank()
            }
            if (missing) R.string.voice_error_volc_unavailable else null
        }
        BUILTIN_SV_PROVIDER_ID ->
            if (!SenseVoiceModelManager.modelFilesExist(service)) {
                R.string.voice_error_sv_model_missing
            } else null
        else -> R.string.voice_error_failed
    }

    private fun startSession(
        service: FcitxInputMethodService,
        prefs: AppPrefs,
        providerId: String
    ) {
        sessionGen++
        val gen = sessionGen
        discardFinal = false
        stoppingEngine = null
        service.clearVoiceComposingText()
        service.postFcitxJob { reset() }
        state = State.LISTENING
        _overlayState.value = OverlayState.CONNECTING

        var syncEngineError: String? = null
        val listener = engineListener(service, gen) { msg -> syncEngineError = msg }
        val engineInstance: StreamingAsrEngine = when (providerId) {
            BUILTIN_PROVIDER_ID -> {
                val apiKey = prefs.voice.voiceInputDashscopeApiKey.getValue()
                val model = prefs.voice.voiceInputDashscopeModel.getValue().modelId
                val lang = prefs.voice.voiceInputDashscopeLanguage.getValue()
                val languages = lang.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                DashscopeStreamAsrEngine(
                    context = service,
                    scope = scope,
                    apiKey = apiKey,
                    model = model,
                    languages = languages,
                    keepDialect = false,
                    disfluencyRemoval = true,
                    prompt = "",
                    wsRealtimeUrl = "wss://maas.qianwenaiapi.com/api-ws/v1/realtime",
                    wsInferenceUrl = "wss://maas.qianwenaiapi.com/api-ws/v1/inference",
                    listener = listener
                )
            }
            BUILTIN_SF_PROVIDER_ID -> {
                SiliconFlowFileAsrEngine(
                    context = service,
                    scope = scope,
                    userApiKey = prefs.voice.voiceInputSfApiKey.getValue(),
                    model = prefs.voice.voiceInputSfModel.getValue().modelId,
                    listener = listener
                )
            }
            BUILTIN_VOLC_PROVIDER_ID -> {
                val v = prefs.voice
                VolcFileAsrEngine(
                    context = service,
                    scope = scope,
                    auth = VolcAuthValues(
                        useNewAuth = v.voiceInputVolcUseNewAuth.getValue(),
                        apiKey = v.voiceInputVolcApiKey.getValue(),
                        appKey = v.voiceInputVolcAppKey.getValue(),
                        accessKey = v.voiceInputVolcAccessKey.getValue()
                    ),
                    model = v.voiceInputVolcModel.getValue(),
                    enableDdc = v.voiceInputVolcDdc.getValue(),
                    listener = listener
                )
            }
            BUILTIN_SV_PROVIDER_ID -> {
                SenseVoiceFileAsrEngine(
                    context = service,
                    scope = scope,
                    listener = listener
                )
            }
            else -> {
                emitError(service.getString(R.string.voice_error_failed))
                _overlayState.value = OverlayState.HIDDEN
                state = State.IDLE
                return
            }
        }
        engine = engineInstance

        var lastEmittedRms = Int.MIN_VALUE
        var syncCaptureError: String? = null
        val captureInstance = VoiceInputAudioCapture(
            context = service,
            onPcm = { pcm, _, len, _ ->
                engineInstance.appendPcm(pcm.copyOfRange(0, len))
            },
            onLevel = { rms ->
                if (abs(rms - lastEmittedRms) >= 5 || (rms == 0 && lastEmittedRms != 0)) {
                    lastEmittedRms = rms
                    _amplitude.tryEmit(rms)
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
                    // 等待旧采集释放期间会话已被停止：未启动的引擎不会有回调，直接收口
                    capture = null
                    engine = null
                    stoppingEngine = null
                    state = State.IDLE
                    _overlayState.value = OverlayState.HIDDEN
                    return@launch
                }
                startEngineAndCapture(
                    service = service,
                    gen = gen,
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
            engineInstance = engineInstance,
            captureInstance = captureInstance,
            syncEngineError = { syncEngineError },
            syncCaptureError = { syncCaptureError }
        )
    }

    private fun startEngineAndCapture(
        service: FcitxInputMethodService,
        gen: Int,
        engineInstance: StreamingAsrEngine,
        captureInstance: VoiceInputAudioCapture,
        syncEngineError: () -> String?,
        syncCaptureError: () -> String?
    ) {
        if (!runCatching { engineInstance.start() }.isSuccess || !engineInstance.isRunning) {
            if (gen == sessionGen) {
                // 递增 sessionGen 使同步 onError 排队的 post 失效，由此处统一发一次精确提示（不漏弹也不双弹）
                sessionGen++
                capture = null
                engine = null
                stoppingEngine = null
                state = State.IDLE
                _overlayState.value = OverlayState.HIDDEN
                emitError(syncEngineError() ?: service.getString(R.string.voice_error_failed))
            }
            runCatching { engineInstance.cancel() }
            return
        }

        val captureStarted = runCatching { captureInstance.start() }.getOrDefault(false)
        if (!captureStarted) {
            if (gen == sessionGen) {
                sessionGen++
                capture = null
                engine = null
                stoppingEngine = null
                state = State.IDLE
                _overlayState.value = OverlayState.HIDDEN
                emitError(syncCaptureError() ?: service.getString(R.string.voice_error_failed))
            }
            runCatching { engineInstance.cancel() }
            return
        }

        if (gen == sessionGen && state == State.LISTENING) {
            _overlayState.value = OverlayState.LISTENING
        }
    }

    private fun engineListener(
        service: FcitxInputMethodService,
        gen: Int,
        onErrorDispatched: (String) -> Unit
    ): StreamingAsrEngine.Listener = object : StreamingAsrEngine.Listener {
        override fun onPartial(text: String) {
            mainHandler.post {
                if (gen != sessionGen || state != State.LISTENING) return@post
                service.setVoiceComposingText(text)
            }
        }

        override fun onFinal(text: String) {
            mainHandler.post {
                if (gen != sessionGen) return@post
                val shouldDiscard = discardFinal
                finishSessionOnMain(
                    service = service,
                    cancelEngine = false,
                    finalText = if (shouldDiscard) null else text
                )
            }
        }

        override fun onError(message: String) {
            // 同步记录具体错误供 startEngineAndCapture 回滚分支发出（异步报错则由 post 路径处理）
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

    /**
     * 统一在主线程完成会话终结：递增 [sessionGen] 拦截同代二次回调、
     * 清空会话字段、异步停采集（并按需 cancel 引擎）、收起覆盖层并上屏/报错。
     */
    private fun finishSessionOnMain(
        service: FcitxInputMethodService,
        cancelEngine: Boolean,
        finalText: String? = null,
        errorMessage: String? = null
    ) {
        sessionGen++
        state = State.IDLE
        _overlayState.value = OverlayState.HIDDEN

        val c = capture
        capture = null
        val e = engine ?: stoppingEngine
        engine = null
        stoppingEngine = null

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
            }
        }
    }

    private fun stopSession(service: FcitxInputMethodService, cancel: Boolean) {
        state = State.STOPPING
        _overlayState.value = OverlayState.HIDDEN

        val c = capture
        capture = null
        val e = engine ?: stoppingEngine
        engine = null

        if (cancel) {
            stoppingEngine = null
            sessionGen++
            state = State.IDLE
            service.clearVoiceComposingText()
        } else {
            stoppingEngine = e
        }

        val stopCaptureJob = scheduleCaptureStop(c)
        if (e != null) {
            scope.launch {
                stopCaptureJob?.join()
                if (cancel) e.cancel() else e.stop()
            }
        }
    }

    /**
     * 串行调度 capture.stop()，并把新句柄接到 [captureStopJob] 尾部：
     * 保证快速连续取消/重开时，上一会话未释放完的 AudioRecord 句柄永不丢失。
     */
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
