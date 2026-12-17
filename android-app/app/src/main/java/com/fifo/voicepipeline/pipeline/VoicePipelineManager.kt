package com.fifo.voicepipeline.pipeline

import android.content.Context
import android.util.Log
import com.fifo.voicepipeline.BuildConfig
import com.fifo.voicepipeline.audio.*
import com.fifo.voicepipeline.data.model.DialogTurn
import com.fifo.voicepipeline.location.NavigationNotice
import com.fifo.voicepipeline.network.BleConnectionState
import com.fifo.voicepipeline.network.BleVoiceClient
import com.fifo.voicepipeline.network.CloudApiClient
import com.fifo.voicepipeline.network.FifoButtonEvent
import com.fifo.voicepipeline.pipeline.session.*
import com.fifo.voicepipeline.proactive.ProactiveIdeaDispatcher
import com.fifo.voicepipeline.proactive.ProactiveIdeationPolicy
import com.fifo.voicepipeline.proactive.ProactiveIdeationSettings
import com.fifo.voicepipeline.proactive.ProactiveMoment
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Orquestador principal del pipeline de voz FIFO — 100% Bluetooth (BLE).
 *
 * Flujo:
 * 1. Captura de audio:
 *    - Opción A: Micrófono analógico UCC en ESP32-S3 vía Bluetooth LE (BleVoiceClient)
 *    - Opción B: Micrófono integrado del celular (PhoneMicRecorder)
 * 2. Detección de voz (VAD) y fin de frase
 * 3. STT (Whisper Groq u OpenAI)
 * 4. LLM (Groq LPU / Qwen) con respuestas en streaming
 * 5. Salida de audio (Parlante del celular):
 *    - TextToSpeech nativo de Android (gratuito, sin costo)
 *    - O OpenAI TTS vía AudioPlayer si se configura API key
 * 6. Actualización en tiempo real de la pantalla OLED 1.3" I2C del ESP32 vía Bluetooth LE
 */
class VoicePipelineManager(
    private val context: Context,
    initialGroqApiKey: String = "",
    initialOpenAiApiKey: String = ""
) {
    companion object {
        private const val TAG = "VoicePipeline"

        /** Plazo del diálogo con el modelo: pasado eso, habla el fallback tipado. */
        private const val DIALOG_TIMEOUT_MS = 20_000L
    }

    var groqApiKey: String = initialGroqApiKey
        private set

    var openAiApiKey: String = initialOpenAiApiKey
        private set

    val hasCloudStt: Boolean
        get() = (if (::cloudClient.isInitialized) (cloudClient.isGroqActive || cloudClient.openAiApiKey.isNotBlank()) else false) ||
                groqApiKey.isNotBlank() || openAiApiKey.isNotBlank()

    // ── Estado observable (para la UI) ──────────────
    private val _state = MutableStateFlow(PipelineState.DISCONNECTED)
    val state: StateFlow<PipelineState> = _state.asStateFlow()

    private val _isAwake = MutableStateFlow(false)
    val isAwake: StateFlow<Boolean> = _isAwake.asStateFlow()

    private val _micSource = MutableStateFlow(MicSource.ESP32)
    val micSource: StateFlow<MicSource> = _micSource.asStateFlow()

    private val _transcription = MutableStateFlow("")
    val transcription: StateFlow<String> = _transcription.asStateFlow()

    private val _aiResponse = MutableStateFlow("")
    val aiResponse: StateFlow<String> = _aiResponse.asStateFlow()

    private val _statusMessage = MutableStateFlow("Fifo desconectado · Conecte por Bluetooth")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0.0)
    val rmsLevel: StateFlow<Double> = _rmsLevel.asStateFlow()

    private val prefs = context.getSharedPreferences("fifo_prefs", Context.MODE_PRIVATE)
    private val _isMicMuted = MutableStateFlow(prefs.getBoolean("is_mic_muted", false))
    val isMicMuted: StateFlow<Boolean> = _isMicMuted.asStateFlow()

    // ── Selección de camino (una sola release) ──────────────
    // El flag se evalúa al iniciar, cuando ya se conocen las claves de STT.
    private var useVoiceSession = false
    private var sessionPipeline: VoiceSessionPipeline? = null
    private val sessionMirrorJobs = mutableListOf<Job>()

    // Temporizador de auto-sueño para Fifo (25 segundos de inactividad)
    private var autoSleepJob: Job? = null

    // Control estricto de activación por palabra clave ("Fifo") y seguimiento conversacional
    private var expectFollowUpQuestion = false
    private var oneShotPushedToTalk = false
    private var lastSpokenSentence = ""

    // Control de interrupción con palabra clave mientras Fifo habla (Barge-in con reanudación natural)
    private var interruptedSpokenSentence: String? = null
    private var isWaitingForBargeInFollowUp = false
    private var bargeInResumeJob: kotlinx.coroutines.Job? = null

    // Control de concurrencia y prevención de respuestas duplicadas
    @Volatile private var isCurrentlyProcessing = false
    private var lastProcessedText = ""
    private var lastProcessedTimestamp = 0L

    // Turnos de la sesión activa para consolidación en SQLite al dormir
    private val activeSessionTurns = mutableListOf<Pair<String, String>>()

    // Buffer circular de pre-roll (15 chunks ~480ms) para que el inicio de 'Fi-' nunca se corte
    private val preRollBuffer = java.util.ArrayDeque<ByteArray>(15)

    // Control de Barge-in sin auto-interrupciones por el propio altavoz
    private var ttsStartTimestamp = 0L
    private var ttsFinishTimestamp = 0L
    private var bargeInConsecutiveFrames = 0
    private var currentTtsJob: kotlinx.coroutines.Job? = null

    // Reconocedor de voz nativo de Google (100% GRATIS, no requiere claves de API)
    private var nativeRecognizer: NativeSpeechRecognizer? = null

    // Gestor de telefonía para detectar llamadas entrantes tipo Alexa
    private var callManager: com.fifo.voicepipeline.telephony.FifoCallManager? = null

    // ── Componentes internos de audio y BLE ──────────
    private val bleClient = BleVoiceClient(
        onAudioReceived = { pcmData ->
            if (useVoiceSession) {
                sessionPipeline?.onBleFrame(pcmData)
            } else {
                handleIncomingAudio(pcmData, MicSource.ESP32)
            }
        },
        onConnectionChanged = { connected ->
            handleBleConnectionChanged(connected)
        },
        onButtonEvent = { event ->
            handleRobotButton(event)
        }
    )

    /**
     * Puente entre la salida de voz del pipeline y el parlante del robot
     * (ADR-0055). El pipeline no conoce BLE: solo pide enviar PCM.
     */
    private val bleSpeakerRoute = object : RobotSpeakerRoute {
        override val isAvailable: Boolean
            get() = bleClient.isConnected
        override fun sendPcm(pcm: ByteArray): Boolean = bleClient.sendSpeakerPcm(pcm)
        override fun flush() {
            bleClient.flushSpeaker()
        }
    }

    val bleConnectionState: StateFlow<BleConnectionState> = bleClient.connectionState

    private val vad = VadProcessor()
    private val pcmBuffer = PcmBuffer()
    private lateinit var cloudClient: CloudApiClient

    // Registro de habilidades nativas del teléfono y mutaciones de BD.
    // Recibe el composition root: cada skill usa solo el módulo que necesita.
    private val appGraph = com.fifo.voicepipeline.data.AppGraph.requireInstance()
    val skillRegistry = com.fifo.voicepipeline.skills.FifoSkillRegistry(
        context = context,
        graph = appGraph,
        conversationContext = appGraph.conversationContext
    )

    // Parlante del celular (solo se crea si el camino legacy se usa)
    private val audioPlayer by lazy { AudioPlayer() }
    private var androidTtsSpeaker: AndroidTtsSpeaker? = null

    // Micrófono del celular (fallback; solo se crea si el camino legacy se usa)
    private val phoneMicRecorder by lazy {
        PhoneMicRecorder(context = context, callState = appGraph.telephony)
    }

    // ── Coroutine scope ─────────────────────────────
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Avisos autónomos pendientes de narrar (ADR-0041). Coalescen al más
     * reciente, esperan sin plazo a que el turno en curso termine y solo se
     * descartan si el destino activo cambió.
     */
    private val navigationNotices = NavigationNoticeDispatcher(
        scope = scope,
        awaitIdle = ::awaitIdleForAutonomousSpeech,
        activeDestination = { skillRegistry.navigationManager.activeRoute },
        narrate = { notice -> cloudClient.narrateNavigationNotice(notice) },
        speak = ::speakNavigation,
        log = { message -> Log.i(TAG, message) }
    )

    /**
     * Entrega proactive de la idea del día (issue #23). Mismas costuras que los
     * avisos de navegación: espera el turno libre sin plazo y habla por
     * `speakNavigation`, así que no abre un segundo camino de TTS ni pisa un
     * turno. La idea la genera el worker de fondo; aquí solo se decide si sigue
     * siendo fresca y cierta en el momento de hablar.
     */
    private val proactiveIdeas = ProactiveIdeaDispatcher(
        scope = scope,
        awaitIdle = ::awaitIdleForAutonomousSpeech,
        store = ProactiveIdeationSettings.store(context),
        isFresh = { candidate ->
            ProactiveIdeationPolicy.isCandidateFresh(
                candidate,
                appGraph.memory.reminders.value,
                skillRegistry.navigationManager.activeRoute?.name
            )
        },
        isSilenced = { skillRegistry.navigationManager.sessionMemory.isPaused() },
        speak = ::speakNavigation,
        log = { message -> Log.i(TAG, message) }
    )

    /** Coleccionador del flanco de despertar; único observador #23 (sin segunda regla de wake). */
    private var proactiveWakeJob: Job? = null

    // ── Módulo profundo de Sesión de Voz (VoiceSession) ──────
    // Solo existe cuando el camino nuevo está activo. No se crea de forma perezosa
    // para que el modo legacy nunca construya una segunda sesión.
    val voiceSession: VoiceSession?
        get() = sessionPipeline?.session

    /**
     * Inicia el pipeline completo:
     * - Conexión Bluetooth automática con el ESP32-S3
     * - Sistema de salida por parlante del celular
     * - Cliente de APIs de nube (Groq LPU + Whisper)
     * - Reconocedor de voz nativo de Google (0 claves requeridas)
     */
    fun start() {
        Log.i(TAG, "Iniciando pipeline de voz FIFO (Groq LPU / Qwen 27B)...")

        // Una ruta guardada sobrevive al cierre de la app: al volver a arrancar,
        // Fifo retoma el destino, los encargos y la pausa (ADR-0041).
        skillRegistry.navigationManager.restorePersistedSession()

        // Flanco ascendente del despertar (issue #23). Se observa el StateFlow del
        // facade, no al orquestador: el legacy escribe `_isAwake` directo y la
        // sesión nueva la espeja, así ambos caminos llegan por la misma regla y
        // nadie agrega un segundo criterio de wake en ningún lado.
        if (proactiveWakeJob == null) {
            proactiveWakeJob = scope.launch {
                var wasAwake = _isAwake.value
                _isAwake.collect { awake ->
                    if (awake && !wasAwake) proactiveIdeas.offer(ProactiveMoment.WAKE)
                    wasAwake = awake
                }
            }
        }

        val effectiveOpenAiKey = if (openAiApiKey.isNotBlank()) openAiApiKey else if (groqApiKey.startsWith("gsk_")) groqApiKey else ""
        cloudClient = CloudApiClient(
            groqApiKey = groqApiKey,
            openAiApiKey = effectiveOpenAiKey,
            context = context,
            navigationManager = skillRegistry.navigationManager
        )

        // El contexto del prompt tiene un solo dueño (ADR-0049): el grafo. La
        // navegación entra como costura porque el motor de rutas lo posee el
        // registro de skills, no el grafo de datos.
        val graph = com.fifo.voicepipeline.data.AppGraph.instanceOrNull()
        cloudClient.contextProvider = graph?.conversationContext
        cloudClient.identity = graph?.identity
        cloudClient.memory = graph?.memory
        if (graph != null) {
            graph.navigationContextProvider = {
                val profile = graph.identity.userProfile.value
                val gps = com.fifo.voicepipeline.location.FifoLocationHelper.getCurrentLocation(
                    context,
                    profile
                )
                skillRegistry.navigationManager.buildSystemPromptContext(gps).orEmpty()
            }
        }

        useVoiceSession = VoicePipelineModeSelector.select(
            flagEnabled = BuildConfig.VOICE_SESSION_ENABLED,
            hasCloudStt = hasCloudStt
        ) == VoicePipelineMode.SESSION

        if (useVoiceSession) {
            Log.i(TAG, "VOICE_SESSION_ENABLED activo: usando VoiceSessionPipeline")
            startVoiceSessionPipeline()
            return
        }

        // El camino legacy conserva su propio estado; no hay puente al orquestador.
        appGraph.listening.handler = null

        // Inicializar reproductor de audio del celular
        audioPlayer.initialize()

        // Inicializar TTS nativo de Android para hablar por el parlante
        androidTtsSpeaker = AndroidTtsSpeaker(
            context = context,
            onStart = {
                ttsStartTimestamp = System.currentTimeMillis()
                bargeInConsecutiveFrames = 0
                _state.value = PipelineState.SPEAKING
                _statusMessage.value = "Hablando..."
                updateEspDisplay(state = "HABLANDO")
            },
            onDone = {
                handleTtsFinished(lastSpokenSentence)
            },
            onError = { err ->
                Log.e(TAG, "Error TTS nativo: $err")
                if (!_isMicMuted.value) {
                    ensureListeningActive()
                }
            }
        )

        // Iniciar reconocedor de voz nativo de Google (100% gratuito, sin claves)
        nativeRecognizer = NativeSpeechRecognizer(
            context = context,
            onReady = {
                if (!_isMicMuted.value && _state.value != PipelineState.SPEAKING && _state.value != PipelineState.PROCESSING) {
                    _statusMessage.value = if (_isAwake.value) "Escuchando... Di tu pregunta" else "Fifo durmiendo · Di 'Fifo' para despertar"
                }
            },
            onRmsChanged = { level ->
                if (_isMicMuted.value) {
                    _rmsLevel.value = 0.0
                    return@NativeSpeechRecognizer
                }
                _rmsLevel.value = level.toDouble()
                if (_state.value == PipelineState.LISTENING) {
                    updateEspDisplay(state = "ESCUCHANDO", level = level)
                }
            },
            onPartialResult = { partial ->
                if (_isMicMuted.value) return@NativeSpeechRecognizer

                // Interrupción instantánea y fluida (Barge-in): "Fifo silencio", "Fifo cállate", "Fifo para", "cállate", etc.
                if (_state.value == PipelineState.SPEAKING || androidTtsSpeaker?.isSpeaking == true || audioPlayer.isPlaying) {
                    if (isSilenceCommand(partial, whileSpeaking = true)) {
                        stopSpeakingSilently()
                        return@NativeSpeechRecognizer
                    }
                    if (isWakeWord(partial)) {
                        Log.i(TAG, "Interrupción instantánea por 'Fifo' en partialResult: '$partial'. Callando a Fifo...")
                        handleBargeInSilenceWait(lastSpokenSentence)
                        return@NativeSpeechRecognizer
                    }
                    return@NativeSpeechRecognizer
                }

                val hasWakeWord = isWakeWord(partial)
                if (hasWakeWord || oneShotPushedToTalk || isWaitingForBargeInFollowUp) {
                    _transcription.value = partial
                    if (_state.value != PipelineState.SPEAKING && _state.value != PipelineState.PROCESSING) {
                        _isAwake.value = true
                        _state.value = PipelineState.LISTENING
                        updateEspDisplay(state = "ESCUCHANDO")
                    }
                }
            },
            onResult = { text ->
                if (_isMicMuted.value) return@NativeSpeechRecognizer

                val isSpeakingNow = _state.value == PipelineState.SPEAKING || androidTtsSpeaker?.isSpeaking == true || audioPlayer.isPlaying
                val isEcho = isEchoOfLastSpokenSentence(text, isSpeakingNow = isSpeakingNow)
                if (isSpeakingNow) {
                    if (isSilenceCommand(text, whileSpeaking = true)) {
                        stopSpeakingSilently()
                        return@NativeSpeechRecognizer
                    }
                    if (isWakeWord(text) && !isEcho) {
                        Log.i(TAG, "Interrupción con nueva consulta 'Fifo' mientras hablaba: $text")
                        interruptedSpokenSentence = lastSpokenSentence
                        androidTtsSpeaker?.stop()
                        audioPlayer.stop()
                        currentTtsJob?.cancel()
                        processUserText(text)
                        return@NativeSpeechRecognizer
                    }
                    Log.d(TAG, "Texto en habla ignorado (no es silencio, es eco o no es 'Fifo'): $text")
                    return@NativeSpeechRecognizer
                }

                if (isEcho && !isWakeWord(text)) {
                    Log.d(TAG, "Texto ignorado por ser eco de Fifo: $text")
                    return@NativeSpeechRecognizer
                }

                processUserText(text)
            },
            onError = { code, msg ->
                Log.d(TAG, "SpeechRecognizer: $msg ($code)")
            },
            onRepeatedFailure = {
                if (!_isMicMuted.value) {
                    Log.i(TAG, "Google SpeechRecognizer en pausa/error. Asegurando PhoneMicRecorder activo.")
                    ensureListeningActive()
                }
            }
        )

        // Inicializar gestor de telefonía inteligente tipo Alexa
        callManager = com.fifo.voicepipeline.telephony.FifoCallManager(
            context = context,
            callState = appGraph.telephony,
            profileProvider = { appGraph.identity.userProfile.value },
            onAnnounceCall = { callerName, _ ->
                scope.launch {
                    _isAwake.value = true
                    _state.value = PipelineState.LISTENING
                    _statusMessage.value = "Llamada de $callerName · Diga 'Fifo contesta' o 'Fifo cuelga'"
                    updateEspDisplay(state = "LLAMADA", transcript = "Llamada entrante", response = callerName)
                    if (!_isMicMuted.value) {
                        ensureCallListeningActive()
                    }
                    val userFirstName = appGraph.identity.userProfile.value.fullName.split(" ").firstOrNull { it.isNotBlank() } ?: ""
                    val callerGreeting = if (userFirstName.isNotBlank()) "¡$userFirstName! " else ""
                    speakResponseChunk("${callerGreeting}Le está llamando $callerName. Diga 'Fifo contesta' o 'Fifo cuelga'.")
                }
            },
            onCommunicationModeChanged = { inCommMode ->
                Log.i(TAG, "Cambio de modo de comunicación detectado: inCommMode=$inCommMode")
                if (!_isMicMuted.value) {
                    if (inCommMode) {
                        ensureCallListeningActive()
                    } else {
                        onCallEnded()
                    }
                }
            }
        )
        callManager?.bindRepositoryActions()
        callManager?.startListening()

        // Iniciar captura según disponibilidad
        if (!_isMicMuted.value) {
            ensureListeningActive()
        } else {
            phoneMicRecorder.stop()
            nativeRecognizer?.stop()
            _statusMessage.value = "Micrófono silenciado (Mute)"
            updateEspDisplay(state = "MUTED", transcript = "", response = "")
        }

        // Observar solicitud de beep / alarma sonora para encontrar a Fifo
        scope.launch {
            appGraph.device.location.collect { devLoc ->
                if (devLoc.isBeeping) {
                    if (bleClient.isConnected) {
                        updateEspDisplay(state = "FIND_ME", transcript = "¡AQUÍ ESTOY!", response = "BEEP", level = 1.0f)
                    }
                    val userFirstName = appGraph.identity.userProfile.value.fullName.split(" ").firstOrNull { it.isNotBlank() } ?: ""
                    val nameClause = if (userFirstName.isNotBlank()) " $userFirstName" else ""
                    androidTtsSpeaker?.speak("¡Aquí estoy$nameClause! Siga el sonido de mi voz.")
                    kotlinx.coroutines.delay(3500)
                    appGraph.device.triggerBeep(false)
                }
            }
        }

        // Escuchar también llamadas entrantes detectadas por el BroadcastReceiver
        com.fifo.voicepipeline.telephony.FifoPhoneCallReceiver.onIncomingCallDetected = { callerName, _ ->
            scope.launch {
                _isAwake.value = true
                _state.value = PipelineState.LISTENING
                _statusMessage.value = "Llamada de $callerName · Diga 'Fifo contesta' o 'Fifo cuelga'"
                updateEspDisplay(state = "LLAMADA", transcript = "Llamada entrante", response = callerName)
                if (!_isMicMuted.value) {
                    ensureCallListeningActive()
                }
                val userFirstName = appGraph.identity.userProfile.value.fullName.split(" ").firstOrNull { it.isNotBlank() } ?: ""
                val callerGreeting = if (userFirstName.isNotBlank()) "¡$userFirstName! " else ""
                speakResponseChunk("${callerGreeting}Le está llamando $callerName. Diga 'Fifo contesta' o 'Fifo cuelga'.")
            }
        }

        // Observar cambios en llamadas entrantes o en curso para mantener captura con VOICE_COMMUNICATION
        scope.launch {
            appGraph.telephony.incomingCall.collect { callInfo ->
                if (callInfo != null) {
                    if (callInfo.isRinging) {
                        ensureCallListeningActive()
                    } else {
                        _statusMessage.value = "Llamada activa · Di 'Fifo cuelga' para terminar"
                        ensureCallListeningActive()
                    }
                } else {
                    onCallEnded()
                }
            }
        }

        // ── Conectar navegación autónoma en tiempo real (Copiloto Waze) ──
        // El manager pertenece al registro de skills; no hay singleton global.
        // El motor solo emite el hecho: la locución la redacta el LLM.
        skillRegistry.navigationManager.onAutonomousGuidance = { notice ->
            handleNavigationNotice(notice)
        }
        skillRegistry.navigationManager.onRouteStarted = {
            proactiveIdeas.offer(ProactiveMoment.ROUTE_START)
        }

        // Iniciar escaneo y conexión BLE con el ESP32-S3
        connectBle()
    }

    /**
     * Construye y arranca el camino nuevo. Es el único lugar que instancia
     * `VoiceSessionPipeline`; el camino legacy no se toca.
     */
    private fun startVoiceSessionPipeline() {
        if (sessionPipeline != null) return
        val pipeline = VoiceSessionPipeline(
            context = context,
            scope = scope,
            cloudClient = cloudClient,
            skillRegistry = skillRegistry,
            graph = appGraph,
            initialMicMuted = _isMicMuted.value,
            speakerRoute = bleSpeakerRoute
        )
        sessionPipeline = pipeline
        mirrorSessionPipeline(pipeline)

        // El orquestador es el dueño del modo continuo. La UI sigue leyendo el
        // espejo del facade hasta que existan state holders (ADR-0049).
        appGraph.listening.handler = { active ->
            pipeline.session.setContinuousListening(active)
        }
        sessionMirrorJobs += scope.launch {
            pipeline.isContinuousListening.collect { active ->
                appGraph.listening.mirror(active)
            }
        }
        // Fijar la ruta BLE antes de empezar la captura evita abrir el micrófono
        // del celular solo para apagarlo en la siguiente transición.
        pipeline.setBleConnected(bleClient.isConnected)
        pipeline.start()

        // La navegación autónoma sigue hablando por el mismo motor de salida.
        skillRegistry.navigationManager.onAutonomousGuidance = { notice ->
            handleNavigationNotice(notice)
        }
        skillRegistry.navigationManager.onRouteStarted = {
            proactiveIdeas.offer(ProactiveMoment.ROUTE_START)
        }

        _micSource.value = MicSource.ESP32
        connectBle()
    }

    private fun mirrorSessionPipeline(pipeline: VoiceSessionPipeline) {
        sessionMirrorJobs += scope.launch {
            pipeline.state.collect { state ->
                _state.value = state
                updateEspDisplay(state = displayStateName(state))
            }
        }
        sessionMirrorJobs += scope.launch {
            pipeline.isAwake.collect { awake -> _isAwake.value = awake }
        }
        sessionMirrorJobs += scope.launch {
            pipeline.transcription.collect { text ->
                _transcription.value = text
                updateEspDisplay(
                    state = displayStateName(_state.value),
                    transcript = text,
                    response = _aiResponse.value
                )
            }
        }
        sessionMirrorJobs += scope.launch {
            pipeline.aiResponse.collect { response ->
                _aiResponse.value = response
                updateEspDisplay(
                    state = displayStateName(_state.value),
                    transcript = _transcription.value,
                    response = response
                )
            }
        }
        sessionMirrorJobs += scope.launch {
            pipeline.statusMessage.collect { message -> _statusMessage.value = message }
        }
        sessionMirrorJobs += scope.launch {
            pipeline.rmsLevel.collect { rms ->
                _rmsLevel.value = rms
                if (_state.value == PipelineState.LISTENING) {
                    updateEspDisplay(state = "ESCUCHANDO", level = rms.toFloat())
                }
            }
        }
        sessionMirrorJobs += scope.launch {
            pipeline.isMicMuted.collect { muted -> _isMicMuted.value = muted }
        }
    }

    private fun displayStateName(state: PipelineState): String = when (state) {
        PipelineState.SPEAKING -> "HABLANDO"
        PipelineState.LISTENING -> "ESCUCHANDO"
        PipelineState.PROCESSING -> "PENSANDO"
        PipelineState.SLEEPING -> "DURMIENDO"
        PipelineState.DISCONNECTED -> "DESCONECTADO"
        PipelineState.ERROR -> "ERROR"
        PipelineState.IDLE -> "LISTO"
    }

    /**
     * Gestos del pulsador físico (ff14).
     *
     * El firmware solo clasifica el gesto; la acción es del camino nuevo, así
     * que el camino legacy los ignora a propósito (ADR-0055).
     */
    private fun handleRobotButton(event: FifoButtonEvent) {
        if (!useVoiceSession) return
        val session = sessionPipeline?.session ?: return

        when (event) {
            FifoButtonEvent.SHORT_PRESS -> {
                Log.i(TAG, "Pulsador: despertar a Fifo")
                session.dispatchIntent(VoiceSessionIntent.PushToTalk)
            }
            FifoButtonEvent.LONG_PRESS -> {
                Log.i(TAG, "Pulsador: alternar silencio del micrófono")
                session.dispatchIntent(VoiceSessionIntent.ToggleMicMute)
            }
        }
    }

    private fun handleBleConnectionChanged(connected: Boolean) {
        if (useVoiceSession) {
            sessionPipeline?.setBleConnected(connected)
            if (connected) {
                Log.i(TAG, "ESP32-S3 conectado por BLE (VoiceSession)")
                _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
                _statusMessage.value = if (_isAwake.value) {
                    "Fifo despierto — le escucho"
                } else {
                    "Fifo en reposo · Diga 'Fifo' para despertar"
                }
                updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
            } else {
                Log.i(TAG, "ESP32-S3 desconectado de BLE (VoiceSession)")
                _state.value = PipelineState.DISCONNECTED
                _statusMessage.value = "Fifo desconectado · Conecte por Bluetooth"
                updateEspDisplay(state = "DESCONECTADO")
            }

            registerBleLocation(connected)
            return
        }

        if (connected) {
            Log.i(TAG, "ESP32-S3 conectado por BLE!")
            _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
            _statusMessage.value = if (_isAwake.value) "Fifo despierto — le escucho" else "Fifo en reposo · Diga 'Fifo' para despertar"
            vad.reset()
            pcmBuffer.clear()
            updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
            ensureListeningActive()

            // Registrar ubicación GPS del celular al conectar
            registerBleLocation(connected = true)
        } else {
            Log.i(TAG, "ESP32-S3 desconectado de BLE")
            _state.value = PipelineState.DISCONNECTED
            _statusMessage.value = "Fifo desconectado · Conecte por Bluetooth"
            vad.reset()
            pcmBuffer.clear()
            ensureListeningActive()

            // Registrar última ubicación GPS conocida del celular al desconectar
            registerBleLocation(connected = false)
        }
    }

    private fun registerBleLocation(connected: Boolean) {
        try {
            val loc = com.fifo.voicepipeline.location.FifoLocationHelper.getCurrentLocation(
                context,
                appGraph.identity.userProfile.value
            )
            appGraph.device.updateConnectionStatus(
                connected = connected,
                latitude = loc.latitude,
                longitude = loc.longitude,
                address = loc.address,
                roomHint = if (connected) "En esta habitación" else "Cerca del lugar de desconexión",
                rssi = if (connected) -60 else null
            )
        } catch (e: Exception) {
            Log.w(TAG, "Error registrando ubicación BLE: ${e.message}")
        }
    }

    /**
     * Intenta escanear y conectar con el ESP32 por BLE.
     */
    fun connectBle() {
        _statusMessage.value = "Buscando Fifo por Bluetooth..."
        bleClient.startScanAndConnect(context)
    }

    /**
     * Cambia la fuente de micrófono entre ESP32 y el celular.
     */
    fun setMicSource(source: MicSource) {
        if (_micSource.value == source) return

        if (useVoiceSession) {
            _micSource.value = source
            sessionPipeline?.setMicSource(source)
            _statusMessage.value = when (source) {
                MicSource.ESP32 -> if (bleClient.isConnected) {
                    "Usando micrófono de Fifo (ESP32)"
                } else {
                    "Buscando micrófono de Fifo por Bluetooth..."
                }
                MicSource.PHONE -> "Usando micrófono integrado del celular"
            }
            return
        }

        _micSource.value = source
        vad.reset()
        pcmBuffer.clear()

        when (source) {
            MicSource.ESP32 -> {
                phoneMicRecorder.stop()
                _statusMessage.value = if (bleClient.isConnected) {
                    "Usando micrófono de Fifo (ESP32)"
                } else {
                    "Buscando micrófono de Fifo por Bluetooth..."
                }
                Log.i(TAG, "Cambiado a micrófono de ESP32")
            }
            MicSource.PHONE -> {
                ensureListeningActive()
                _statusMessage.value = "Usando micrófono integrado del celular"
                Log.i(TAG, "Cambiado a micrófono del celular")
            }
        }
    }

    private fun startPhoneMic(forceCallSource: Boolean? = null) {
        // Detener nativeRecognizer para que no compitan por el hardware del micrófono
        nativeRecognizer?.stop()
        val started = phoneMicRecorder.start(forceCallSource = forceCallSource) { chunk ->
            handleIncomingAudio(chunk, MicSource.PHONE)
        }
        if (!started) {
            _statusMessage.value = "Permiso de micrófono no concedido o error"
        }
    }

    /**
     * Activa el modo de interacción a través del micrófono del celular.
     * En este modo Fifo NO se activa directamente a escuchar; inicia en reposo (SLEEPING)
     * y requiere que el usuario pronuncie la palabra de activación ("Fifo").
     */
    fun talkFromPhone() {
        if (_isMicMuted.value) {
            setMicMuted(false)
        }
        _isAwake.value = false
        oneShotPushedToTalk = false
        expectFollowUpQuestion = false
        _micSource.value = MicSource.PHONE
        _state.value = PipelineState.SLEEPING
        _statusMessage.value = "Modo celular activo · Di 'Fifo' para despertar"
        autoSleepJob?.cancel()

        if (useVoiceSession) {
            sessionPipeline?.talkFromPhone()
            updateEspDisplay(state = "DURMIENDO", transcript = "", response = "")
            return
        }

        vad.reset()
        pcmBuffer.clear()

        ensureListeningActive()
        updateEspDisplay(state = "DURMIENDO", transcript = "", response = "")
    }

    /**
     * Alterna el estado de silencio (mute) del micrófono.
     */
    fun toggleMicMute() {
        setMicMuted(!_isMicMuted.value)
    }

    /**
     * Silencia o activa el micrófono en tiempo real.
     * Cuando está silenciado, desactiva la captura de audio en el celular y en el ESP32,
     * detiene el reconocedor de voz de Google y actualiza la pantalla del robot a MUTED.
     */
    fun setMicMuted(muted: Boolean) {
        _isMicMuted.value = muted
        prefs.edit().putBoolean("is_mic_muted", muted).apply()

        if (useVoiceSession) {
            sessionPipeline?.setMicMuted(muted)
            if (muted) {
                _rmsLevel.value = 0.0
                _state.value = PipelineState.SLEEPING
                _statusMessage.value = "Micrófono silenciado (Mute)"
                updateEspDisplay(state = "MUTED", transcript = "", response = "")
            } else {
                _isAwake.value = false
                _state.value = PipelineState.SLEEPING
                _statusMessage.value = "Fifo en reposo · Diga 'Fifo' para hablar"
                updateEspDisplay(state = "DURMIENDO", transcript = "", response = "")
            }
            return
        }

        if (muted) {
            Log.i(TAG, "Micrófono SILENCIADO por el usuario")
            // Detener cualquier habla o audio activo inmediatamente
            try {
                androidTtsSpeaker?.stop()
                audioPlayer.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Error deteniendo audio al silenciar: ${e.message}")
            }
            nativeRecognizer?.stop()
            phoneMicRecorder.stop()
            pcmBuffer.clear()
            vad.reset()
            _rmsLevel.value = 0.0
            _state.value = PipelineState.SLEEPING
            _statusMessage.value = "Micrófono silenciado (Mute)"
            updateEspDisplay(state = "MUTED", transcript = "", response = "")
        } else {
            Log.i(TAG, "Micrófono REACTIVADO por el usuario")
            _isAwake.value = false
            _state.value = PipelineState.SLEEPING
            vad.reset()
            pcmBuffer.clear()
            autoSleepJob?.cancel()

            ensureListeningActive()
            _statusMessage.value = "Fifo en reposo · Diga 'Fifo' para hablar"
            updateEspDisplay(state = "DURMIENDO", transcript = "", response = "")
        }
    }

    /**
     * Detiene todo el pipeline y libera hardware y recursos.
     */
    fun stop() {
        Log.i(TAG, "Deteniendo pipeline...")

        // El puente al orquestador no sobrevive al pipeline: si queda colgado,
        // la UI seguiría pidiendo escucha continua a una sesión ya detenida.
        appGraph.listening.handler = null
        appGraph.listening.mirror(false)

        if (useVoiceSession) {
            sessionPipeline?.stop()
            sessionPipeline = null
            sessionMirrorJobs.forEach { it.cancel() }
            sessionMirrorJobs.clear()
            bleClient.disconnect()
            scope.cancel()
            _state.value = PipelineState.DISCONNECTED
            _statusMessage.value = "Pipeline detenido"
            return
        }

        bargeInResumeJob?.cancel()
        bargeInResumeJob = null
        isWaitingForBargeInFollowUp = false
        interruptedSpokenSentence = null
        scope.cancel()
        nativeRecognizer?.release()
        nativeRecognizer = null
        phoneMicRecorder.stop()
        phoneMicRecorder.release()
        audioPlayer.release()
        androidTtsSpeaker?.release()
        androidTtsSpeaker = null
        callManager?.stopListening()
        callManager = null
        bleClient.disconnect()
        _state.value = PipelineState.DISCONNECTED
        _statusMessage.value = "Pipeline detenido"
    }

    /**
     * Garantiza que la escucha esté activa según el estado del sistema:
     * 1. Si el micrófono está silenciado por el usuario (Mute): detiene todo.
     * 2. Si hay llamada telefónica celular o VoIP activa: entra en modo llamada con PhoneMicRecorder.
     * 3. En condiciones normales:
     *    - Si el ESP32 no está conectado, o la fuente es el celular, o tenemos STT de nube (Groq Whisper):
     *      Se activa PhoneMicRecorder para capturar el micrófono del celular y audífonos Bluetooth continuamente.
     *      El VAD filtra el silencio y al detectar voz ("Fifo..."), Whisper lo transcribe y despierta a Fifo.
     *    - De lo contrario, si el ESP32 está conectado vía BLE, el audio proviene directamente del robot.
     */
    fun ensureListeningActive() {
        if (useVoiceSession) {
            sessionPipeline?.setBleConnected(bleClient.isConnected)
            return
        }

        if (_isMicMuted.value) {
            phoneMicRecorder.stop()
            nativeRecognizer?.stop()
            _rmsLevel.value = 0.0
            return
        }

        val isCallActive = callManager?.isCommunicationModeActive() == true ||
                appGraph.telephony.incomingCall.value != null

        if (isCallActive) {
            ensureCallListeningActive()
            return
        }

        if (hasCloudStt || _micSource.value == MicSource.PHONE || !bleClient.isConnected) {
            nativeRecognizer?.stop()
            if (!phoneMicRecorder.isRecording) {
                startPhoneMic()
            }
        } else {
            phoneMicRecorder.stop()
            if (nativeRecognizer?.isAvailable() == true) {
                nativeRecognizer?.startContinuousListening()
            }
        }
    }

    /**
     * Asegura que la captura de audio esté activa durante llamadas o videollamadas,
     * priorizando VOICE_RECOGNITION en el micrófono del celular para captura concurrente compartida.
     * En llamadas, NUNCA usa SpeechRecognizer de Google porque Android lo bloquea con ERROR_AUDIO.
     */
    fun ensureCallListeningActive() {
        if (useVoiceSession) {
            // El CaptureArbiter y AndroidTelephonyPort ya gobiernan la ruta de llamada.
            sessionPipeline?.setBleConnected(bleClient.isConnected)
            return
        }

        if (_isMicMuted.value) return
        val isRinging = appGraph.telephony.incomingCall.value?.isRinging == true
        if (expectFollowUpQuestion) {
            _isAwake.value = true
            if (_state.value != PipelineState.SPEAKING && _state.value != PipelineState.PROCESSING) {
                _state.value = PipelineState.LISTENING
                _statusMessage.value = "Le escucho... Puede responder directamente"
            }
        } else {
            _isAwake.value = false
            if (_state.value != PipelineState.SPEAKING && _state.value != PipelineState.PROCESSING) {
                _state.value = if (isRinging) PipelineState.LISTENING else PipelineState.SLEEPING
                _statusMessage.value = if (isRinging) "Llamada entrante · Diga 'contesta' o 'cuelga'" else "Llamada activa · Diga 'Fifo' para hablar"
            }
        }
        nativeRecognizer?.stop()
        phoneMicRecorder.switchToCallMode(inCall = true) { chunk ->
            handleIncomingAudio(chunk, MicSource.PHONE)
        }
    }

    /**
     * Se ejecuta al finalizar o colgar una llamada para restablecer el modo normal de captura.
     */
    private fun onCallEnded() {
        expectFollowUpQuestion = false
        val isCommActive = callManager?.isCommunicationModeActive() == true ||
                appGraph.telephony.incomingCall.value != null
        if (isCommActive) {
            ensureCallListeningActive()
            return
        }
        if (!_isMicMuted.value) {
            ensureListeningActive()
        }
        _isAwake.value = false
        _state.value = PipelineState.SLEEPING
        _statusMessage.value = "Fifo en reposo · Diga 'Fifo' para hablar"
        updateEspDisplay(state = "DURMIENDO", transcript = "", response = "")
    }

    /**
     * Determina si el texto reconocido corresponde a un comando de control de
     * llamada (contestar, colgar, rechazar, consultar quién llama).
     *
     * Delega en [UtterancePolicy] (ADR-0042): la invocación "Fifo" es
     * obligatoria en ambos caminos, también durante el timbrado. "Contesta" a
     * secas no es una orden válida.
     */
    private fun isCallActionCommand(text: String, isRinging: Boolean): Boolean =
        UtterancePolicy.classifyCallAction(text, isRinging) != null

    // ═════════════════════════════════════════════════
    //  Procesamiento de Audio Entrante
    // ═════════════════════════════════════════════════

    /**
     * Procesa cada chunk PCM entrante (del ESP32 o del celular).
     */
    private fun handleIncomingAudio(pcmData: ByteArray, source: MicSource) {
        // Si el micrófono está silenciado, ignorar cualquier audio entrante
        if (_isMicMuted.value) return

        val isCallActive = appGraph.telephony.incomingCall.value != null ||
                (callManager?.isCommunicationModeActive() == true)
        // Si no hay llamada activa y el robot BLE está conectado, respetar la fuente configurada.
        // Si hay llamada o el robot NO está conectado, procesar el mic del celular como fallback.
        if (!isCallActive && source != _micSource.value && bleClient.isConnected) return

        val isSpeakingNow = _state.value == PipelineState.SPEAKING ||
            androidTtsSpeaker?.isSpeaking == true || audioPlayer.isPlaying

        // Si Fifo está procesando en la nube (Groq) y aún no habla, descartar chunks para no superponer turnos
        if (_state.value == PipelineState.PROCESSING && !isSpeakingNow) {
            pcmBuffer.clear()
            synchronized(preRollBuffer) {
                preRollBuffer.clear()
            }
            vad.reset()
            return
        }

        // Mantener buffer circular de pre-roll (15 frames = ~480ms de audio continuo)
        synchronized(preRollBuffer) {
            if (preRollBuffer.size >= 15) {
                preRollBuffer.pollFirst()
            }
            preRollBuffer.addLast(pcmData.clone())
        }

        val result = vad.processChunk(pcmData, isSpeaking = isSpeakingNow)
        _rmsLevel.value = result.rms

        // La interrupción inteligente (Barge-in) se evalúa por contenido una vez transcrito el audio,
        // permitiendo detener a Fifo solo ante comandos explícitos de silencio ("Fifo silencio", "cállate", etc.)
        // o ante una nueva consulta que comience con "Fifo".
        // No cortar TTS por energía acústica (RMS) para evitar falsos cortes por ruidos de fondo o gente hablando alrededor.

        when (result) {
            is VadResult.SpeechStart -> {
                Log.d(TAG, "Voz detectada en $source (RMS: ${result.rms})")
                if (!isSpeakingNow && (_isAwake.value || oneShotPushedToTalk)) {
                    _state.value = PipelineState.LISTENING
                    _statusMessage.value = "Escuchando..."
                    updateEspDisplay(state = "ESCUCHANDO")
                }
                pcmBuffer.clear()
                // Copiar el pre-roll acumulado para que consonantes iniciales suaves como la 'F' de 'Fifo' no se pierdan
                synchronized(preRollBuffer) {
                    while (preRollBuffer.isNotEmpty()) {
                        pcmBuffer.append(preRollBuffer.pollFirst()!!)
                    }
                }
                pcmBuffer.append(pcmData)
            }

            is VadResult.SpeechContinue -> {
                pcmBuffer.append(pcmData)
                if (!isSpeakingNow && (_isAwake.value || oneShotPushedToTalk)) {
                    updateEspDisplay(state = "ESCUCHANDO", level = result.rms.toFloat())
                }
            }

            is VadResult.SpeechPause -> {
                pcmBuffer.append(pcmData)
            }

            is VadResult.SpeechEnd -> {
                Log.i(TAG, "Fin de frase detectado en $source — enviando a Whisper...")
                pcmBuffer.append(pcmData)
                synchronized(preRollBuffer) {
                    preRollBuffer.clear()
                }
                val fullWav = pcmBuffer.toWav()
                pcmBuffer.clear()
                val wasCapturedWhileSpeaking = isSpeakingNow || (System.currentTimeMillis() - ttsFinishTimestamp < 500L)
                processUserAudio(fullWav, wasCapturedWhileSpeaking)
            }

            is VadResult.Silence -> {
                // Silencio normal: preRollBuffer sigue manteniendo los últimos 15 chunks en ventana deslizante
            }
        }
    }

    // ═════════════════════════════════════════════════
    //  Pipeline de IA (Whisper + Groq + TTS)
    // ═════════════════════════════════════════════════

    /**
     * Despierta a Fifo manualmente (por ejemplo, al tocar la pantalla).
     */
    fun wakeUpManually() {
        if (_isMicMuted.value) {
            setMicMuted(false)
        }
        _isAwake.value = true
        _state.value = PipelineState.IDLE
        _statusMessage.value = "Fifo despierto — te escucho"

        if (useVoiceSession) {
            sessionPipeline?.wakeUpManually()
            updateEspDisplay(state = "ESCUCHANDO", transcript = "", response = "")
            return
        }

        ensureListeningActive()
        updateEspDisplay(state = "ESCUCHANDO", transcript = "", response = "")
        resetAutoSleepTimer()
    }

    /**
     * Pone a Fifo a dormir en modo espera.
     */
    fun goToSleep() {
        autoSleepJob?.cancel()
        bargeInResumeJob?.cancel()
        bargeInResumeJob = null
        isWaitingForBargeInFollowUp = false
        interruptedSpokenSentence = null
        expectFollowUpQuestion = false
        oneShotPushedToTalk = false
        _isAwake.value = false
        _state.value = PipelineState.SLEEPING
        _statusMessage.value = if (_isMicMuted.value) "Micrófono silenciado (Mute)" else "Fifo en reposo · Diga 'Fifo' para hablar"
        updateEspDisplay(state = if (_isMicMuted.value) "MUTED" else "DURMIENDO", transcript = "", response = "")

        if (useVoiceSession) {
            sessionPipeline?.goToSleep()
            return
        }

        // Consolidar la información de la sesión en la base de datos relacional SQLite de memoria
        if (activeSessionTurns.isNotEmpty()) {
            val sessionSnapshot = activeSessionTurns.toList()
            activeSessionTurns.clear()
            consolidateSessionIntoMemory(sessionSnapshot)
        }
    }

    /**
     * Reinicia el temporizador de auto-sueño.
     * En modo normal: 25 segundos.
     * En modo de escucha continua ("Fifo, sigue escuchando"): 120 segundos de silencio.
     */
    private fun resetAutoSleepTimer() {
        autoSleepJob?.cancel()
        autoSleepJob = scope.launch {
            val isContinuous = appGraph.listening.active.value
            val timeoutMs = if (isContinuous) 120000L else 25000L
            delay(timeoutMs)
            if (_isAwake.value && _state.value != PipelineState.SPEAKING && _state.value != PipelineState.PROCESSING) {
                if (appGraph.listening.active.value) {
                    Log.i(TAG, "2 minutos de silencio en modo continuo: Fifo descansa")
                    appGraph.listening.request(false)
                }
                Log.i(TAG, "Inactividad: Fifo vuelve a dormir")
                goToSleep()
            }
        }
    }

    /**
     * Temporizador para ventana de respuesta conversacional (14 segundos).
     * Permite que el usuario responda directamente una pregunta de Fifo sin repetir la palabra clave.
     */
    private fun resetFollowUpSleepTimer(timeoutMs: Long = 14000L) {
        autoSleepJob?.cancel()
        autoSleepJob = scope.launch {
            delay(timeoutMs)
            if (_isAwake.value && _state.value != PipelineState.SPEAKING && _state.value != PipelineState.PROCESSING) {
                if (appGraph.listening.active.value) {
                    appGraph.listening.request(false)
                }
                Log.i(TAG, "Ventana de respuesta expirada: Fifo vuelve a reposo silencioso")
                goToSleep()
            }
        }
    }

    /**
     * Detecta órdenes de silencio / callarse ("Fifo silencio", "Fifo cállate",
     * "Fifo para", "cállate", "silencio", etc.).
     *
     * Delega en [UtterancePolicy] (ADR-0042): el legacy y el camino `SESSION`
     * comparten las mismas reglas, así que el modo debug se comporta como la
     * release.
     */
    fun isSilenceCommand(text: String, whileSpeaking: Boolean = false): Boolean =
        UtterancePolicy.isSilenceCommand(text, whileSpeaking)

    /**
     * Detiene inmediatamente la locución de Fifo y lo pone en reposo silencioso.
     */
    fun stopSpeakingSilently() {
        Log.i(TAG, "Deteniendo habla inmediatamente por orden de silencio (Barge-in seamless)")
        bargeInResumeJob?.cancel()
        bargeInResumeJob = null
        isWaitingForBargeInFollowUp = false
        interruptedSpokenSentence = null
        currentTtsJob?.cancel()
        currentTtsJob = null
        androidTtsSpeaker?.stop()
        audioPlayer.stop()
        _state.value = PipelineState.SLEEPING
        _isAwake.value = false
        expectFollowUpQuestion = false
        _statusMessage.value = "Fifo en reposo · Diga 'Fifo' para hablar"
        updateEspDisplay(state = "DURMIENDO", transcript = "", response = "")
        vad.reset()
        pcmBuffer.clear()
        resetAutoSleepTimer()
    }

    /** Detecta la invocación "Fifo" y sus variantes fonéticas ([UtterancePolicy]). */
    private fun isWakeWord(text: String): Boolean = UtterancePolicy.isWakeWord(text)

    /** Quita la invocación y los saludos iniciales de la consulta ([UtterancePolicy]). */
    private fun extractQuery(text: String): String = UtterancePolicy.extractQuery(text)

    /** Órdenes explícitas de despedida o descanso ([UtterancePolicy]). */
    private fun isSleepCommand(textLower: String): Boolean =
        UtterancePolicy.isSleepCommand(textLower)

    /** Saludos que no piden nada ([UtterancePolicy]): la única dueña de esa lista de palabras. */
    private fun isGreetingOnly(text: String): Boolean = UtterancePolicy.isGreetingOnly(text)

    /**
     * Si la transcripción alcanza para abrir turno ([UtterancePolicy]).
     *
     * Estructural y sin diccionario: el facade no decide con listas de palabras si
     * el habla fue ruido (#46 unidad 4c).
     */
    private fun isUsableTranscript(text: String): Boolean = UtterancePolicy.isUsableTranscript(text)

    /**
     * Determina si el texto transcrito es un eco de la propia voz de Fifo.
     * Nunca descarta audio si Fifo terminó y espera respuesta (follow-up o
     * barge-in): "Boleros", "Sí" o "A las ocho" pueden coincidir con la pregunta.
     */
    private fun isEchoOfLastSpokenSentence(text: String, isSpeakingNow: Boolean = false): Boolean =
        UtterancePolicy.isEcho(
            spokenSentence = lastSpokenSentence,
            text = text,
            isSpeakingNow = isSpeakingNow,
            awaitingAnswer = expectFollowUpQuestion || isWaitingForBargeInFollowUp
        )

    /**
     * Reposo tras descartar una transcripción sin palabras utilizables (#46 unidad 4c).
     *
     * Silencio paciente: no se locuta nada —ni una aclaración— para no convertir el
     * ruido ambiente en un bucle de repreguntas. Es el mismo reposo que ya aplicaba
     * el camino del audio, ahora en los dos sitios que consultan la política.
     */
    private fun restAfterUnusableTranscript(query: String, origin: String) {
        Log.i(TAG, "Transcripción descartada por sin palabras utilizables ($origin): '$query'")
        _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
        _statusMessage.value = if (_isAwake.value) "Listo — habla cuando quieras" else "Fifo en reposo · Diga 'Fifo' para hablar"
        updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
    }

    /**
     * Permite actualizar dinámicamente la clave para Groq LPU (Cerebro IA principal).
     */
    fun setGroqApiKey(key: String) {
        val trimmed = key.trim()
        groqApiKey = trimmed
        cloudClient.groqApiKey = trimmed
        // Si no había clave Whisper separada o era Groq, sincronizar también para STT
        if (cloudClient.openAiApiKey.isBlank() || cloudClient.openAiApiKey.startsWith("gsk_")) {
            cloudClient.openAiApiKey = trimmed
        }
        Log.i(TAG, "Nueva API key para Groq configurada: ${trimmed.take(12)}...")
    }

    /**
     * Prueba la conexión con el cerebro de IA configurado (Groq).
     */
    suspend fun testConnection(overrideKey: String? = null): Pair<Boolean, String> {
        return cloudClient.testConnection(overrideKey)
    }

    /**
     * Permite actualizar dinámicamente la clave para STT (OpenAI o Groq) opcional.
     */
    fun setOpenAiApiKey(key: String) {
        cloudClient.openAiApiKey = key.trim()
        Log.i(TAG, "Nueva API key para STT opcional configurada: ${key.take(8)}...")
    }

    /**
     * Permite inyectar texto directamente al pipeline (útil para pruebas en emulador y accesibilidad).
     */
    fun processTextQuery(query: String) {
        if (query.isBlank()) return
        oneShotPushedToTalk = true
        _isAwake.value = true

        if (useVoiceSession) {
            sessionPipeline?.processTextQuery(query)
            return
        }

        processUserText(query)
    }

    /**
     * Procesa texto obtenido por el reconocimiento de voz nativo de Google (100% gratis, sin claves).
     */
    private fun processUserText(rawText: String) {
        if (rawText.isBlank()) return
        Log.i(TAG, "Texto reconocido (Google Voice): $rawText")

        val now = System.currentTimeMillis()
        val textLower = rawText.lowercase().trim()

        // 1. Debounce de 2.5s para evitar responder 2 veces a la misma consulta o callbacks duplicados de Google
        if (textLower == lastProcessedText.trim().lowercase() && (now - lastProcessedTimestamp) < 2500L) {
            Log.d(TAG, "Descartando consulta duplicada recibida en <2.5s: $rawText")
            return
        }

        val isSpeakingNow = _state.value == PipelineState.SPEAKING ||
            androidTtsSpeaker?.isSpeaking == true || audioPlayer.isPlaying

        val hasWakeWord = isWakeWord(textLower)
        val isSilence = isSilenceCommand(rawText, whileSpeaking = isSpeakingNow || isWaitingForBargeInFollowUp)
        val isEcho = isEchoOfLastSpokenSentence(rawText, isSpeakingNow = isSpeakingNow)

        // Si Fifo está hablando actualmente:
        // Solo parar si es comando explícito de silencio o una nueva consulta con "Fifo" que no sea eco
        if (isSpeakingNow) {
            if (isSilence) {
                Log.i(TAG, "Comando de silencio recibido mientras Fifo hablaba: '$rawText'. Callando a Fifo...")
                stopSpeakingSilently()
                return
            }
            if (hasWakeWord && !isEcho) {
                Log.i(TAG, "Interrupción confirmada mientras Fifo hablaba: nueva consulta con 'Fifo' ('$rawText')")
                interruptedSpokenSentence = lastSpokenSentence
                androidTtsSpeaker?.stop()
                audioPlayer.stop()
                currentTtsJob?.cancel()
            } else {
                Log.d(TAG, "Texto ignorado mientras Fifo habla (no es silencio, es eco o no es 'Fifo'): '$rawText'. Fifo continúa hablando.")
                return
            }
        } else {
            if (isSilence) {
                Log.i(TAG, "Comando de silencio recibido: '$rawText'. Callando a Fifo...")
                stopSpeakingSilently()
                return
            }
            if (isEcho && !hasWakeWord) {
                Log.d(TAG, "Texto ignorado por ser eco de Fifo: '$rawText'")
                return
            }
        }

        // 2. Candado de procesamiento concurrente: evitar lanzar dos consultas simultáneas
        if (isCurrentlyProcessing || _state.value == PipelineState.PROCESSING) {
            Log.d(TAG, "Descartando texto mientras Fifo procesa otra consulta: $rawText")
            return
        }

        val isWaitingFollowUp = expectFollowUpQuestion || isWaitingForBargeInFollowUp
        val isContinuous = appGraph.listening.active.value
        val callInfo = appGraph.telephony.incomingCall.value
        val isCommActive = callManager?.isCommunicationModeActive() == true
        val isCallControl = (callInfo != null || isCommActive) && isCallActionCommand(textLower, isRinging = callInfo?.isRinging == true)
        val wasPushed = oneShotPushedToTalk
        oneShotPushedToTalk = false

        // Se debe decir "Fifo" a menos que estemos en ventana de respuesta esperada (Fifo hizo una pregunta), modo continuo, botón o control de llamada
        if (!hasWakeWord && !wasPushed && !isWaitingFollowUp && !isContinuous && !isCallControl) {
            Log.d(TAG, "Audio ignorado: no se detectó 'Fifo' y no se esperaba respuesta directa. Oído: $rawText")
            return
        }

        lastProcessedText = rawText
        lastProcessedTimestamp = now

        // Si estábamos esperando la pregunta de seguimiento, consumirla
        expectFollowUpQuestion = false

        // Si se dijo "Fifo", o respondió en ventana activa, o se presionó el botón:
        _transcription.value = rawText

        // Si es un comando de control de llamada directo ("Fifo contesta", "Fifo cuelga", etc.):
        if (isCallControl) {
            _isAwake.value = true
            scope.launch {
                isCurrentlyProcessing = true
                try {
                    val directResult = skillRegistry.tryExecuteVoiceIntent(textLower)
                    if (directResult != null) {
                        val directFeedback = TextSanitizer.cleanForSpeech(directResult.spokenFeedback)
                        _aiResponse.value = directFeedback
                        _statusMessage.value = "Controlando llamada..."
                        cloudClient.recordTurn(rawText, directFeedback)
                        activeSessionTurns.add(rawText to directFeedback)
                        speakResponseChunk(directFeedback)
                        resetAutoSleepTimer()
                    }
                } finally {
                    isCurrentlyProcessing = false
                }
            }
            return
        }

        scope.launch {
            isCurrentlyProcessing = true
            try {
                // Verificar comandos de dormir o parar la escucha continua. La despedida la
                // redacta el modelo —igual que en `SESSION`— y el turno queda en la ristra
                // antes de que [goToSleep] la consolide; el facade no estrena frases.
                if (isSleepCommand(textLower)) {
                    appGraph.listening.request(false)
                    expectFollowUpQuestion = false
                    speakModelComposed(extractQuery(rawText))
                    goToSleep()
                    return@launch
                }

                // Despertar a Fifo para atender esta consulta
                _isAwake.value = true
                resetAutoSleepTimer()
                _statusMessage.value = "¡Fifo despierto!"
                updateEspDisplay(state = "ESCUCHANDO", transcript = "", response = "")

                val query = extractQuery(rawText)
                if (isGreetingOnly(rawText)) {
                    if (isSpeakingNow || !interruptedSpokenSentence.isNullOrBlank()) {
                        handleBargeInSilenceWait(interruptedSpokenSentence ?: lastSpokenSentence)
                        return@launch
                    }
                    expectFollowUpQuestion = true
                    speakModelComposed(query)
                    return@launch
                }

                // Si el usuario dijo una pregunta o respuesta válida, cancelar la espera y reanudación
                bargeInResumeJob?.cancel()
                bargeInResumeJob = null
                isWaitingForBargeInFollowUp = false
                interruptedSpokenSentence = null

                // La transcripción debe traer al menos una palabra pronunciable. La
                // decisión es de la política léxica, no de un glosario de palabras.
                if (!isUsableTranscript(query)) {
                    restAfterUnusableTranscript(query, "texto")
                    return@launch
                }

                consultGroqAndRespond(query)
            } finally {
                isCurrentlyProcessing = false
            }
        }
    }

    // ═════════════════════════════════════════════════
    //  Pipeline de IA (Whisper + Groq + TTS)
    // ═════════════════════════════════════════════════

    /**
     * Calcula la energía máxima cuadrática media (Peak Window RMS) en ventanas deslizantes de 100ms.
     * Evita que un "Fifo" breve de 300ms con buena energía (400 RMS) sea descartado por promediar 1s de silencio posterior.
     */
    private fun calculatePeakWindowRms(wavData: ByteArray, windowMs: Int = 100): Double {
        if (wavData.size <= 44) return 0.0
        val sampleRate = AudioConfig.SAMPLE_RATE
        val windowSamples = (sampleRate * windowMs) / 1000
        val totalSamples = (wavData.size - 44) / 2
        if (totalSamples <= 0) return 0.0
        if (totalSamples <= windowSamples) {
            return calculateWavRms(wavData)
        }

        var maxWindowRms = 0.0
        val hopSamples = windowSamples / 2
        var startSample = 0

        while (startSample + windowSamples <= totalSamples) {
            var sumSquares = 0.0
            var i = 44 + (startSample * 2)
            val endByte = 44 + ((startSample + windowSamples) * 2)
            while (i < endByte - 1 && i < wavData.size - 1) {
                val sample = (wavData[i].toInt() and 0xFF) or (wavData[i + 1].toInt() shl 8)
                val shortVal = sample.toShort()
                sumSquares += shortVal * shortVal
                i += 2
            }
            val windowRms = Math.sqrt(sumSquares / windowSamples)
            if (windowRms > maxWindowRms) {
                maxWindowRms = windowRms
            }
            startSample += hopSamples
        }
        return maxWindowRms
    }

    /**
     * Calcula el valor cuadrático medio (RMS) global del audio WAV PCM 16-bit.
     */
    private fun calculateWavRms(wavData: ByteArray): Double {
        if (wavData.size <= 44) return 0.0
        var sumSquares = 0.0
        val sampleCount = (wavData.size - 44) / 2
        if (sampleCount == 0) return 0.0
        var i = 44
        while (i < wavData.size - 1) {
            val sample = (wavData[i].toInt() and 0xFF) or (wavData[i + 1].toInt() shl 8)
            val shortVal = sample.toShort()
            sumSquares += shortVal * shortVal
            i += 2
        }
        return Math.sqrt(sumSquares / sampleCount)
    }

    /**
     * Transcribe el audio con Whisper y solicita respuesta a Groq.
     */
    private fun processUserAudio(wavAudio: ByteArray, wasCapturedWhileSpeaking: Boolean = false) {
        if (wavAudio.size < 44 + (AudioConfig.SAMPLE_RATE * AudioConfig.BYTES_PER_SAMPLE / 2)) {
            Log.d(TAG, "Audio demasiado corto (${wavAudio.size} bytes), ignorando")
            _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
            updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
            return
        }

        val peakRms = calculatePeakWindowRms(wavAudio)
        // Descartar solo si ni en su ventana más alta supera 160 RMS (silencio puro o estática leve)
        if (peakRms < 160.0) {
            Log.d(TAG, "Audio con energía pico insuficiente (Peak RMS: ${String.format(java.util.Locale.US, "%.1f", peakRms)}), descartado como silencio.")
            _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
            updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
            return
        }

        val isSpeakingNow = _state.value == PipelineState.SPEAKING ||
            androidTtsSpeaker?.isSpeaking == true || audioPlayer.isPlaying

        scope.launch {
            val isContinuous = appGraph.listening.active.value
            val isCurrentlyAwake = _isAwake.value || oneShotPushedToTalk || isContinuous || expectFollowUpQuestion
            if (isCurrentlyAwake && !isSpeakingNow) {
                _state.value = PipelineState.PROCESSING
                _statusMessage.value = "Pensando..."
                updateEspDisplay(state = "PENSANDO")
            }

            try {
                // Si no hay servicio de STT en la nube (Groq Whisper o OpenAI), no podemos transcribir WAV
                if (!hasCloudStt) {
                    if (!isSpeakingNow) {
                        Log.d(TAG, "Audio omitido: no hay clave Whisper/Groq configurada para transcribir audio.")
                        _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
                        updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
                    }
                    return@launch
                }

                // 1. STT Whisper (Groq LPU o OpenAI) con timeout estricto de 10s
                // Si Fifo esperaba una respuesta (follow-up de pregunta propia o barge-in),
                // permitir palabras cortas como "sí", "no", "ok", "gracias" — son respuestas reales.
                val allowShortResp = expectFollowUpQuestion || isWaitingForBargeInFollowUp
                val transcript = withTimeoutOrNull(10000L) {
                    cloudClient.transcribe(wavAudio, allowShortResponses = allowShortResp)
                } ?: "[TIMEOUT_STT]"


                if (transcript == "[KEY_STT_FALTANTE]") {
                    if (!isSpeakingNow) {
                        Log.d(TAG, "Clave STT no presente para Whisper/Groq.")
                        _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
                        updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
                    }
                    return@launch
                }

                if (transcript == "[TIMEOUT_STT]" || transcript.isBlank() || transcript.startsWith("[") ||
                    CloudApiClient.isWhisperHallucination(transcript, allowShortResponses = allowShortResp)) {
                    if (!isSpeakingNow) {
                        Log.d(TAG, "Audio ignorado: transcripción vacía o alucinación de silencio ($transcript)")
                        _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
                        _statusMessage.value = if (_isAwake.value) "Listo — habla cuando quieras" else "Fifo en reposo · Diga 'Fifo' para hablar"
                        updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
                    }
                    return@launch
                }


                val textLower = transcript.lowercase().trim()
                val hasWakeWord = isWakeWord(textLower)
                val isSpeakingRightNow = isSpeakingNow || _state.value == PipelineState.SPEAKING ||
                    androidTtsSpeaker?.isSpeaking == true || audioPlayer.isPlaying
                val isSilence = isSilenceCommand(transcript, whileSpeaking = isSpeakingRightNow || wasCapturedWhileSpeaking || isWaitingForBargeInFollowUp)
                val isEcho = (isSpeakingRightNow || wasCapturedWhileSpeaking) && isEchoOfLastSpokenSentence(transcript, isSpeakingNow = isSpeakingRightNow)

                // Si Fifo estaba hablando o el audio se grabó durante la locución:
                // Solo parar si es comando explícito de silencio ("Fifo silencio", "cállate", etc.)
                // O si inició una nueva consulta con "Fifo ..." que NO sea un eco del propio altavoz
                if (isSpeakingRightNow || wasCapturedWhileSpeaking) {
                    if (isSilence) {
                        Log.i(TAG, "Interrupción confirmada mientras Fifo hablaba: comando de silencio ('$transcript')")
                        stopSpeakingSilently()
                        return@launch
                    }
                    if ((hasWakeWord || expectFollowUpQuestion || isWaitingForBargeInFollowUp) && !isEcho) {
                        Log.i(TAG, "Interrupción o follow-up confirmado mientras Fifo hablaba: wake=$hasWakeWord, followUp=$expectFollowUpQuestion ('$transcript')")
                        if (interruptedSpokenSentence.isNullOrBlank()) {
                            interruptedSpokenSentence = lastSpokenSentence
                        }
                        currentTtsJob?.cancel()
                        androidTtsSpeaker?.stop()
                        audioPlayer.stop()
                        // Continuar al procesamiento de esta consulta o respuesta
                    } else {
                        Log.d(TAG, "Audio capturado durante o inmediatamente después de locución descartado (eco o ruido de fondo): '$transcript'.")
                        _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
                        _statusMessage.value = if (_isAwake.value) "Listo — habla cuando quieras" else "Fifo en reposo · Diga 'Fifo' para hablar"
                        updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
                        return@launch
                    }
                } else {
                    if (isSilence) {
                        Log.i(TAG, "Comando de silencio recibido vía Whisper: '$transcript'. Callando a Fifo...")
                        stopSpeakingSilently()
                        return@launch
                    }
                }

                val callInfo = appGraph.telephony.incomingCall.value
                val isCommActive = callManager?.isCommunicationModeActive() == true
                val isCallControl = (callInfo != null || isCommActive) && isCallActionCommand(textLower, isRinging = callInfo?.isRinging == true)
                val wasPushed = oneShotPushedToTalk
                oneShotPushedToTalk = false
                val isWaitingFollowUp = expectFollowUpQuestion || isWaitingForBargeInFollowUp

                // Si no se dijo "Fifo", verificar si estábamos en pregunta pendiente formulada por Fifo (follow-up), espera de interrupción, modo continuo, botón táctil o control de llamada
                if (!hasWakeWord && !wasPushed && !isWaitingFollowUp && !isContinuous && !isCallControl) {
                    Log.d(TAG, "Audio ignorado: no se detectó 'Fifo' y no se esperaba respuesta directa. Oído: $transcript")
                    _state.value = PipelineState.SLEEPING
                    _statusMessage.value = "Fifo en reposo · Diga 'Fifo' para hablar"
                    updateEspDisplay(state = "DURMIENDO")
                    return@launch
                }

                expectFollowUpQuestion = false
                _transcription.value = transcript

                // Si es un comando de llamada telefónica activo:
                if (isCallControl) {
                    _isAwake.value = true
                    val directResult = skillRegistry.tryExecuteVoiceIntent(textLower)
                    if (directResult != null) {
                        val directFeedback = TextSanitizer.cleanForSpeech(directResult.spokenFeedback)
                        _aiResponse.value = directFeedback
                        _statusMessage.value = "Controlando llamada..."
                        speakResponseChunk(directFeedback)
                        resetAutoSleepTimer()
                        return@launch
                    }
                }

                if (isSleepCommand(textLower)) {
                    appGraph.listening.request(false)
                    expectFollowUpQuestion = false
                    speakModelComposed(extractQuery(transcript))
                    goToSleep()
                    return@launch
                }

                _isAwake.value = true
                _state.value = PipelineState.PROCESSING
                resetAutoSleepTimer()
                _statusMessage.value = "Pensando..."
                updateEspDisplay(state = "PENSANDO")

                val query = extractQuery(transcript)
                if (isGreetingOnly(transcript)) {
                    if (isSpeakingRightNow || wasCapturedWhileSpeaking || !interruptedSpokenSentence.isNullOrBlank()) {
                        handleBargeInSilenceWait(interruptedSpokenSentence ?: lastSpokenSentence)
                        return@launch
                    }
                    expectFollowUpQuestion = true
                    speakModelComposed(query)
                    return@launch
                }

                // Si el usuario dijo una pregunta o respuesta válida, cancelar la espera y reanudación
                bargeInResumeJob?.cancel()
                bargeInResumeJob = null
                isWaitingForBargeInFollowUp = false
                interruptedSpokenSentence = null

                // Alucinaciones de Whisper y ruido ambiental: misma regla que el camino
                // `SESSION`, sin glosario ni umbral de vocabulario (#46 unidad 4c).
                if (!isUsableTranscript(query)) {
                    restAfterUnusableTranscript(query, "audio")
                    return@launch
                }

                consultGroqAndRespond(query)

            } catch (e: Exception) {
                Log.e(TAG, "Error en pipeline: ${e.message}", e)
                _state.value = if (_isAwake.value) PipelineState.IDLE else PipelineState.SLEEPING
                _statusMessage.value = "Disculpa, ocurrió un error. Intenta de nuevo."
                updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO")
            }
        }
    }

    /**
     * Locución que redacta el modelo (#46 unidad 4a).
     *
     * Es el único camino por el que el facade habla una respuesta conversacional.
     * Antes, el saludo suelto y la despedida se locutaban con frases armadas acá
     * mismo —el facade leía el reloj y elegía al azar— mientras el prompt ya
     * recibe la hora, el período y si la conversación sigue abierta. Ahora esos
     * dos estados pasan por el mismo diálogo que el resto de la conversación y, si
     * no hay modelo, habla el fallback tipado de [DialogTurn.Unavailable]. El turno
     * se anota con la frase de la persona, así que la despedida también entra a la
     * consolidación que hace [goToSleep].
     *
     * [prompt] y [withTools] existen para el turno de un hecho ya ejecutado (#46 4d):
     * el prompt trae el hecho y el catálogo se queda fuera, porque narrar una acción
     * no es repetirla.
     */
    private suspend fun speakModelComposed(
        userText: String,
        prompt: String = dialogPromptFor(userText),
        withTools: Boolean = true
    ) {
        _state.value = PipelineState.PROCESSING
        _statusMessage.value = "Consultando a Groq..."
        updateEspDisplay(state = "PENSANDO", transcript = userText)

        val turn = withTimeoutOrNull(DIALOG_TIMEOUT_MS) {
            cloudClient.chat(prompt, if (withTools) skillRegistry else null)
        } ?: DialogTurn.Unavailable(DialogTurn.Reason.TIMEOUT)

        val reply = TextSanitizer.cleanForSpeech(
            when (turn) {
                is DialogTurn.Spoken -> turn.text
                is DialogTurn.Unavailable -> turn.fallbackSpeech()
            }
        )
        _aiResponse.value = reply
        _statusMessage.value = "Respondiendo..."
        activeSessionTurns.add(userText to reply)
        speakResponseChunk(reply)
    }

    /**
     * Consulta a Groq y reproduce la respuesta mediante voz,
     * ejecutando herramientas nativas del teléfono y mutaciones de BD mediante [skillRegistry].
     */
    private suspend fun consultGroqAndRespond(query: String) {
        // 1. Verificación de intención directa por voz (respuesta ultra-rápida sin latencia)
        val directResult = skillRegistry.tryExecuteVoiceIntent(query)
        if (directResult != null) {
            if (directResult.data?.get("keep_listening") == true) {
                expectFollowUpQuestion = true
                _isAwake.value = true
            }
            val directFeedback = TextSanitizer.cleanForSpeech(directResult.spokenFeedback)
            if (directFeedback.isNotBlank()) {
                Log.i(TAG, "Payload de la skill locutado tal cual: $directFeedback")
                _aiResponse.value = directFeedback
                _statusMessage.value = "Respondiendo..."
                cloudClient.recordTurn(query, directFeedback)
                activeSessionTurns.add(query to directFeedback)
                speakResponseChunk(directFeedback)
            } else {
                // #46 4d: el fast-path entregó un hecho ya ejecutado y registrado, sin
                // herramienta que lo redacte. Lo narra el modelo y el turno se anota con
                // la frase de la persona, no con el prompt.
                Log.i(TAG, "Hecho del fast-path narreado por el modelo: ${directResult.data}")
                speakModelComposed(query, factPromptFor(query, directResult), withTools = false)
            }
            resetAutoSleepTimer()
            return
        }

        // 2. Si no es un comando directo, lo redacta el cerebro de IA (Groq LPU).
        speakModelComposed(query)
        resetAutoSleepTimer()
    }

    /**
     * Reproduce un fragmento de texto por el parlante del celular.
     */
    private fun speakResponseChunk(text: String) {
        val cleanText = TextSanitizer.cleanForSpeech(text)
        if (cleanText.isBlank()) return
        lastSpokenSentence = cleanText

        // Registrar timestamp para evitar auto-interrupción de Barge-in
        ttsStartTimestamp = System.currentTimeMillis()
        bargeInConsecutiveFrames = 0

        // Cancelar jobs de reanudación pendientes si vamos a hablar algo nuevo
        bargeInResumeJob?.cancel()
        bargeInResumeJob = null
        isWaitingForBargeInFollowUp = false

        // Detener nativeRecognizer mientras Fifo habla para evitar ruidos de reconocimiento erráticos
        nativeRecognizer?.stop()
        currentTtsJob?.cancel()
        currentTtsJob = scope.launch {
            _state.value = PipelineState.SPEAKING
            _statusMessage.value = "Hablando..."
            updateEspDisplay(state = "HABLANDO", response = cleanText)

            val openAiKey = cloudClient.openAiApiKey
            if (openAiKey.isNotEmpty() && !openAiKey.startsWith("gsk_")) {
                val pcmAudio = withTimeoutOrNull(8000L) {
                    cloudClient.textToSpeech(cleanText)
                }
                if (pcmAudio != null) {
                    audioPlayer.write(pcmAudio)
                    handleTtsFinished(cleanText)
                } else {
                    androidTtsSpeaker?.speak(cleanText)
                }
            } else {
                androidTtsSpeaker?.speak(cleanText)
            }
        }
    }

    /**
     * Emite una indicación verbal autónoma del acompañante en tiempo real (Estilo Waze o recordatorio proactivo).
     */
    fun speakAutonomousMessage(text: String) {
        val clean = TextSanitizer.cleanForSpeech(text)
        if (clean.isBlank()) return
        scope.launch {
            _isAwake.value = true
            _statusMessage.value = "Fifo guiando..."
            _aiResponse.value = clean
            updateEspDisplay(state = "GUIANDO", response = clean)
            speakResponseChunk(clean)
        }
    }

    /**
     * Encola un aviso autónomo de navegación. La cola, la espera y la narración
     * viven en [NavigationNoticeDispatcher] (ADR-0041): el facade solo entrega
     * el hecho y el dispatcher decide cuándo y cómo locutarlo.
     */
    private fun handleNavigationNotice(notice: NavigationNotice) {
        navigationNotices.dispatch(notice)
    }

    /**
     * Locuta un aviso por el motor del camino activo: `VoiceSession` en
     * `SESSION`, el parlante/TTS legacy en caso contrario. La selección se hace
     * en tiempo de llamada porque el camino nuevo se construye después del
     * registro de skills.
     */
    private fun speakNavigation(speech: String) {
        val session = sessionPipeline?.session
        if (session != null) {
            session.speakResponse(speech)
        } else {
            speakAutonomousMessage(speech)
        }
    }

    /**
     * Espera a que el pipeline no esté en `PROCESSING` ni `SPEAKING` antes de
     * interrumpir con un aviso. No hay plazo: es preferible llegar tarde que
     * perder el acompañamiento o encimarse a una respuesta. Se observa el
     * `StateFlow` en vez de sondear con un temporizador.
     */
    private suspend fun awaitIdleForAutonomousSpeech() {
        _state.first { it != PipelineState.PROCESSING && it != PipelineState.SPEAKING }
    }

    /**
     * Consolida los turnos de la sesión de conversación finalizada en SQLite (memoria persistente).
     */
    private fun consolidateSessionIntoMemory(turns: List<Pair<String, String>>) {
        if (turns.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            try {
                Log.i(TAG, "Iniciando consolidación de memoria de sesión (${turns.size} turnos)...")
                val consolidation = cloudClient.extractSessionMemory(turns) ?: return@launch

                val isoTimestamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.format(java.util.Date())

                val userId = appGraph.identity.userProfile.value.id

                // 1. Guardar fragmento compacto en SQLite (para contexto futuro en LLM)
                val fragment = com.fifo.voicepipeline.ui.model.ConversationFragment(
                    id = "frag_${System.currentTimeMillis()}",
                    serverConversationId = "srv_${System.currentTimeMillis()}",
                    keyTopics = consolidation.keyTopics.ifEmpty { listOf(consolidation.primaryTag) },
                    namedEntities = consolidation.namedEntities,
                    detectedMood = consolidation.detectedMood,
                    compactSummary = consolidation.compactSummary.ifBlank { "Charla sobre ${consolidation.primaryTag}" },
                    primaryTag = consolidation.primaryTag,
                    durationSeconds = (turns.size * 20).coerceAtLeast(30),
                    recordedAt = isoTimestamp
                )
                appGraph.memory.addConversationFragment(userId, fragment)

                // 2. Guardar en past_conversations (Charlas y Recuerdos)
                val pastConv = com.fifo.voicepipeline.ui.model.PastConversationItem(
                    id = "conv_${System.currentTimeMillis()}",
                    title = consolidation.conversationTitle.ifBlank { "Charla sobre ${consolidation.primaryTag}" },
                    date = "Hoy",
                    duration = "${(turns.size * 20).coerceAtLeast(30)} seg",
                    summary = consolidation.compactSummary,
                    tag = consolidation.primaryTag,
                    iconName = when (consolidation.primaryTag.lowercase()) {
                        "deporte", "deportes", "ejercicio", "jiujitsu" -> "air"
                        "familia", "amigos" -> "heart"
                        "comida", "cocina" -> "restaurant"
                        "música", "musica" -> "music"
                        else -> "chat"
                    }
                )
                appGraph.memory.addConversation(userId, pastConv)

                // 3. Guardar en memories si se detectó un recuerdo valioso
                if (!consolidation.memoryTitle.isNullOrBlank() && !consolidation.memoryDetail.isNullOrBlank()) {
                    appGraph.memory.addMemory(
                        userId = userId,
                        emoji = consolidation.memoryEmoji ?: "⭐",
                        title = consolidation.memoryTitle,
                        detail = consolidation.memoryDetail
                    )
                }

                // 4. Guardar gusto si se descubrió un nuevo interés del usuario
                if (!consolidation.newTaste.isNullOrBlank()) {
                    appGraph.memory.addTaste(userId, consolidation.newTaste.trim())
                }

                // 5. Actualizar Grafo Relacional de Contactos Cercanos (Score de cercanía, menciones y memoria de personas)
                if (consolidation.mentionedPersons.isNotEmpty()) {
                    appGraph.relationalGraph.ingestSessionMentions(consolidation.mentionedPersons)
                }

                // 6. Disparar consolidación profunda en el Backend Docker/MySQL (Grafo Relacional, Rutinas, Perfil y Doble Capa)
                val effectiveKey = if (::cloudClient.isInitialized) cloudClient.effectiveGroqKey.ifBlank { groqApiKey } else groqApiKey
                val backendResult = com.fifo.voicepipeline.network.FifoBackendClient.analyzeAndConsolidateSession(
                    userId = userId,
                    turns = turns,
                    durationSeconds = (turns.size * 20).coerceAtLeast(30),
                    primaryTag = consolidation.primaryTag,
                    mentionedPersons = consolidation.mentionedPersons,
                    groqApiKey = effectiveKey.ifBlank { null }
                )

                // 7. Si el backend consolidó datos, inyectar inmediatamente en la memoria viva de celular (sin HTTP redundante)
                if (backendResult != null) {
                    if (!backendResult.updatedBioAi.isNullOrBlank()) {
                        appGraph.session.updateBio(backendResult.updatedBioAi)
                    }
                    if (backendResult.interestTags.isNotEmpty()) {
                        appGraph.session.updateInterestTags(backendResult.interestTags)
                    }
                    backendResult.memoriesAdded.forEach { mem ->
                        appGraph.memory.addMemoryDirect(userId, mem)
                    }
                    backendResult.tasteStoriesAdded.forEach { story ->
                        appGraph.memory.addTasteStoryDirect(userId, story)
                    }
                    backendResult.remindersAdded.forEach { rem ->
                        appGraph.memory.addReminderDirect(userId, rem)
                    }
                    Log.i(TAG, "Backend consolidó sesión: ${backendResult.contactsUpdated.size} contactos actualizados, ${backendResult.memoriesAdded.size} recuerdos vivos, ${backendResult.tasteStoriesAdded.size} gustos en detalle, ${backendResult.remindersAdded.size} recordatorios.")
                }

                Log.i(TAG, "Consolidación de memoria completada y persistida en SQLite y Backend exitosamente!")
            } catch (e: Exception) {
                Log.e(TAG, "Error consolidando memoria de la sesión: ${e.message}", e)
            }
        }
    }

    /**
     * Determina si la frase emitida por Fifo formula una pregunta directa al
     * usuario para quedarse en modo follow-up esperando la respuesta
     * ([UtterancePolicy]).
     */
    private fun isAskingQuestion(text: String): Boolean =
        UtterancePolicy.isAskingQuestion(text)

    /**
     * Maneja la transición de estado cuando termina de hablar por parlante (Android TTS u OpenAI).
     */
    private fun handleTtsFinished(spokenText: String) {
        if (_state.value != PipelineState.SPEAKING) return

        if (isWaitingForBargeInFollowUp) {
            _isAwake.value = true
            _state.value = PipelineState.LISTENING
            _statusMessage.value = "Le escucho..."
            updateEspDisplay(state = "ESCUCHANDO")
            return
        }

        val incomingCall = appGraph.telephony.incomingCall.value
        val isCommActive = callManager?.isCommunicationModeActive() == true
        if (incomingCall != null || isCommActive) {
            _isAwake.value = true
            _state.value = PipelineState.LISTENING
            _statusMessage.value = if (incomingCall?.isRinging == true) {
                "Llamada de ${incomingCall.callerName} · Diga 'contesta' o 'cuelga'"
            } else {
                "Llamada activa · Diga 'Fifo cuelga' para terminar"
            }
            updateEspDisplay(state = "LLAMADA")
            ensureCallListeningActive()
            return
        }

        // Si se usó temporalmente el micrófono del teléfono, volver al micrófono de Fifo solo si el ESP32 está conectado
        if (_micSource.value == MicSource.PHONE && bleClient.isConnected) {
            phoneMicRecorder.stop()
            _micSource.value = MicSource.ESP32
        }

        // Si el robot BLE no está conectado pero tenemos STT en la nube (Groq Whisper) o modo celular,
        // no cortar la escucha: continuar escuchando por el micrófono del celular sin apagar a Fifo.
        if (!bleClient.isConnected && !hasCloudStt && _micSource.value == MicSource.ESP32) {
            _state.value = PipelineState.DISCONNECTED
            _statusMessage.value = "Fifo desconectado · Conecte por Bluetooth"
            return
        }

        val isContinuous = appGraph.listening.active.value
        val isQuestion = isAskingQuestion(spokenText)
        // Permanecer en escucha activa si: Fifo hizo una pregunta, modo continuo, o el pipeline
        // ya había activado expectFollowUpQuestion antes de que el TTS terminara (ej. saludo inicial).
        val wasAlreadyExpectingFollowUp = expectFollowUpQuestion
        val shouldStayAwake = isContinuous || isQuestion || wasAlreadyExpectingFollowUp

        if (shouldStayAwake) {
            expectFollowUpQuestion = true
            _isAwake.value = true
            _state.value = PipelineState.LISTENING
            _statusMessage.value = if (isContinuous) {
                "Escucha continua activa — hable cuando guste"
            } else {
                "Le escucho... Puede responder directamente"
            }
            updateEspDisplay(state = "ESCUCHANDO")
            resetFollowUpSleepTimer(timeoutMs = if (isContinuous) 120000L else 14000L)
        } else {
            expectFollowUpQuestion = false
            _isAwake.value = false
            _state.value = PipelineState.SLEEPING
            _statusMessage.value = if (_isMicMuted.value) {
                "Micrófono silenciado (Mute)"
            } else {
                "Fifo en reposo · Diga 'Fifo' para hablar"
            }
            updateEspDisplay(state = if (_isMicMuted.value) "MUTED" else "DURMIENDO")
        }

        ttsFinishTimestamp = System.currentTimeMillis()
        pcmBuffer.clear()
        synchronized(preRollBuffer) {
            preRollBuffer.clear()
        }
        vad.reset()

        if (!_isMicMuted.value) {
            ensureListeningActive()
        }
    }

    /**
     * Envía actualizaciones a la pantalla OLED 1.3" del ESP32 vía Bluetooth LE.
     */
    private fun updateEspDisplay(
        state: String? = null,
        transcript: String? = null,
        response: String? = null,
        level: Float = 0f
    ) {
        if (!bleClient.isConnected) return

        try {
            bleClient.sendDisplayUpdate(
                state = state ?: "",
                userText = transcript?.take(60) ?: "",
                aiText = response?.take(100) ?: "",
                audioLevel = level
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error enviando datos a pantalla OLED del ESP32: ${e.message}")
        }
    }

    /**
     * Maneja el estado de espera silenciosa tras una interrupción de "Fifo" durante la locución.
     * Fifo se calla de inmediato, escucha con paciencia y espera si el usuario formula una pregunta o da una orden.
     * Si no escucha nada en 5 segundos, reanuda el habla de forma natural y cálida con el LLM.
     */
    private fun handleBargeInSilenceWait(sentenceToResume: String) {
        interruptedSpokenSentence = sentenceToResume
        isWaitingForBargeInFollowUp = true
        expectFollowUpQuestion = false

        currentTtsJob?.cancel()
        currentTtsJob = null
        androidTtsSpeaker?.stop()
        audioPlayer.stop()

        _isAwake.value = true
        _state.value = PipelineState.LISTENING
        _statusMessage.value = "Le escucho..."
        updateEspDisplay(state = "ESCUCHANDO")

        ensureListeningActive()

        bargeInResumeJob?.cancel()
        bargeInResumeJob = scope.launch {
            Log.i(TAG, "Interrupción 'Fifo' detectada: esperando pregunta o respuesta del usuario (5s)...")
            delay(5000L)
            if (isWaitingForBargeInFollowUp && _state.value != PipelineState.PROCESSING && _state.value != PipelineState.SPEAKING) {
                Log.i(TAG, "Tiempo de espera tras interrupción expirado sin consulta: reanudando habla naturalmente...")
                isWaitingForBargeInFollowUp = false
                val toResume = interruptedSpokenSentence ?: sentenceToResume
                interruptedSpokenSentence = null
                if (toResume.isNotBlank()) {
                    resumeInterruptedSpeechNaturally(toResume)
                } else {
                    goToSleep()
                }
            }
        }
    }

    /**
     * Reanuda la locución interrumpida: la redacta el LLM (Groq) y, si el modelo no
     * está disponible, retoma la frase que quedó a medias (#46 unidad 4b).
     */
    private fun resumeInterruptedSpeechNaturally(sentenceToResume: String) {
        scope.launch {
            _state.value = PipelineState.PROCESSING
            _statusMessage.value = "Retomando..."
            updateEspDisplay(state = "PENSANDO")

            val turn = try {
                cloudClient.generateNaturalResumption(sentenceToResume)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error reanudando habla natural: ${e.message}", e)
                DialogTurn.Unavailable(DialogTurn.Reason.NETWORK)
            }
            val cleanSpeech = TextSanitizer.cleanForSpeech(
                when (turn) {
                    is DialogTurn.Spoken -> turn.text
                    is DialogTurn.Unavailable -> sentenceToResume
                }
            )

            _aiResponse.value = cleanSpeech
            _statusMessage.value = "Continuando..."
            speakResponseChunk(cleanSpeech)
            resetAutoSleepTimer()
        }
    }

    /** Limpia el historial de conversación del agente. */
    fun clearConversation() {
        if (useVoiceSession) {
            sessionPipeline?.clearConversation()
        } else {
            cloudClient.clearHistory()
        }
        _transcription.value = ""
        _aiResponse.value = ""
        _statusMessage.value = "Conversación limpiada"
        updateEspDisplay(state = if (_isAwake.value) "LISTO" else "DURMIENDO", transcript = "", response = "")
    }
}
