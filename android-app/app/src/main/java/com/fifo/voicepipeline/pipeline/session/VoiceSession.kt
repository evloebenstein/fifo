package com.fifo.voicepipeline.pipeline.session

import com.fifo.voicepipeline.data.model.DialogTurn
import com.fifo.voicepipeline.data.memory.JournalEntry
import com.fifo.voicepipeline.data.session.InteractionLedger
import com.fifo.voicepipeline.pipeline.PipelineState
import com.fifo.voicepipeline.skills.FifoSkillRegistry
import com.fifo.voicepipeline.skills.SkillResult
import com.fifo.voicepipeline.telephony.CallSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Intenciones de ciclo de vida e interacción para VoiceSession.
 */
sealed class VoiceSessionIntent {
    data object IncomingCall : VoiceSessionIntent()
    data object CallEnded : VoiceSessionIntent()
    data object PushToTalk : VoiceSessionIntent()
    data object ToggleMicMute : VoiceSessionIntent()
    data object GoToSleep : VoiceSessionIntent()
    data object WakeUpManually : VoiceSessionIntent()
    data class ProcessTextQuery(val query: String) : VoiceSessionIntent()
}

/**
 * Módulo profundo de Sesión de Voz (VoiceSession).
 *
 * Oculta la complejidad de:
 * - Búfer circular de pre-roll (480ms)
 * - Filtrado y blindaje contra eco del altavoz
 * - Máquina de estados conversacionales (TurnOrchestrator)
 * - Barge-in con resolución contextual dual y reanudación natural vía LLM
 * - Eliminación de respuestas automáticas genéricas/hardcodeadas (todo el diálogo fluye por el LLM)
 * - Sanitización de texto para locución (SpeechOutboundEngine)
 * - Transcripción y diálogo cognitivo desacoplados (SpeechCognitionAdapter)
 * - Temporizadores de seguimiento y auto-sueño
 *
 * El llamador interactúa mediante intenciones de alto nivel y observa flujos de estado inmutables.
 */
class VoiceSession(
    private val scope: CoroutineScope,
    private val outboundAdapter: AudioOutboundAdapter,
    private val speechSegmenter: SpeechSegmenter = SpeechSegmenter(),
    private val speechOutbound: SpeechOutboundEngine = SpeechOutboundEngine(outboundAdapter),
    private val turnOrchestrator: TurnOrchestrator = TurnOrchestrator(scope, speechOutbound),
    private val speechCognition: SpeechCognitionAdapter = InMemorySpeechCognitionAdapter(),
    private val skillRegistry: FifoSkillRegistry? = null,
    /**
     * Camino mecánico del grafo (#46 unidad 3e): el mismo router que resuelve sin
     * red en el legacy. Se inyecta porque construir el registry pide `Context` y
     * este módulo se prueba en JVM. `null` deja todo el turno en manos del modelo.
     *
     * Devuelve un [SkillResult] con payload, no con la respuesta: si su
     * `spokenFeedback` viene vacío el turno lo redacta el modelo con el hecho ya
     * ejecutado (#46 4d).
     */
    private val fastPath: (suspend (String) -> SkillResult?)? = null,
    private val callState: StateFlow<CallSnapshot>? = null,
    private val onCallAction: ((CallAction) -> Boolean)? = null,
    initialMicMuted: Boolean = false,
    private val memory: SessionMemory? = null,
    /**
     * Ristra de interacciones del grafo (#46 unidad 3a). Se anota el turno aunque
     * no haya herramienta: si el modelo respondió con el reloj del prompt,
     * `executeSkill` nunca corrió y sin esta línea la ráfaga es invisible.
     */
    private val interactions: InteractionLedger? = null,
    private val wakeWordDetector: WakeWordDetector = NoopWakeWordDetector,
    private val speakerIdentityProvider: SpeakerIdentityProvider = NoopSpeakerIdentityProvider,
    private val nowProvider: () -> Long = System::currentTimeMillis
) {
    // ── Estados observables para la UI / Servicios ──────────────
    val state: StateFlow<PipelineState> = turnOrchestrator.state
    val isAwake: StateFlow<Boolean> = turnOrchestrator.isAwake
    /** Dueño único del modo de escucha continua (ADR-0049). */
    val isContinuousListening: StateFlow<Boolean> = turnOrchestrator.isContinuousListening

    /** Delega en el orquestador; la sesión no guarda una copia del modo. */
    fun setContinuousListening(enabled: Boolean) {
        turnOrchestrator.setContinuousListening(enabled)
    }

    private val _rmsLevel = MutableStateFlow(0.0)
    val rmsLevel: StateFlow<Double> = _rmsLevel.asStateFlow()

    private val _transcription = MutableStateFlow("")
    val transcription: StateFlow<String> = _transcription.asStateFlow()

    private val _aiResponse = MutableStateFlow("")
    val aiResponse: StateFlow<String> = _aiResponse.asStateFlow()

    private val _statusMessage = MutableStateFlow("Fifo listo · Diga 'Fifo'")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _isMicMuted = MutableStateFlow(initialMicMuted)
    val isMicMuted: StateFlow<Boolean> = _isMicMuted.asStateFlow()

    /**
     * Última atribución de locutor del turno (ADR-0048). Es solo contexto: no
     * autoriza llamadas, pagos ni datos privados. `UNAVAILABLE` es el valor
     * normal mientras no haya modelo y perfiles enrolados.
     */
    private val _speakerIdentity = MutableStateFlow(
        SpeakerIdentity.unavailable(speakerIdentityProvider.modelId)
    )
    val speakerIdentity: StateFlow<SpeakerIdentity> = _speakerIdentity.asStateFlow()

    /** Evita transcribir dos segmentos en paralelo y abrir dos turnos duplicados. */
    @Volatile
    private var isTranscribing = false

    /**
     * Último candidato acústico aún no consumido por un turno (ADR-0043).
     * Es una referencia: leerla y reemplazarla desde hilos distintos no requiere
     * bloqueo, y solo la consume [processUserUtterance].
     */
    @Volatile
    private var pendingAcousticCandidate: WakeWordDetection? = null

    /**
     * Procesa una intención de alto nivel enviada por la UI o el sistema (telefonía, pantalla).
     */
    fun dispatchIntent(intent: VoiceSessionIntent) {
        when (intent) {
            is VoiceSessionIntent.IncomingCall -> {
                speechOutbound.stopAndCaptureInterrupted()
                turnOrchestrator.wakeUpExplicitly()
                _statusMessage.value = "Llamada telefónica en curso"
            }
            is VoiceSessionIntent.CallEnded -> {
                turnOrchestrator.wakeUpExplicitly()
                _statusMessage.value = "Fifo listo tras llamada"
            }
            is VoiceSessionIntent.PushToTalk -> {
                pushToTalk()
            }
            is VoiceSessionIntent.ToggleMicMute -> {
                toggleMicMute()
            }
            is VoiceSessionIntent.GoToSleep -> {
                sleep()
            }
            is VoiceSessionIntent.WakeUpManually -> {
                turnOrchestrator.wakeUpExplicitly()
                _statusMessage.value = "Te escucho..."
            }
            is VoiceSessionIntent.ProcessTextQuery -> {
                turnOrchestrator.wakeUpExplicitly()
                val query = if (turnOrchestrator.isWakeWord(intent.query)) {
                    intent.query
                } else {
                    "Fifo ${intent.query}"
                }
                processUserUtterance(query)
            }
        }
    }

    /**
     * Alimenta una trama de audio crudo entrante (desde Bluetooth LE o Micrófono del celular).
     *
     * El segmentador hace VAD y pre-roll. La energía (RMS) solo alimenta la boca/OLED:
     * no corta a Fifo. El corte se decide más abajo, con la transcripción ya lista.
     */
    fun onAudioFrameReceived(pcmData: ByteArray): SpeechSegment {
        if (_isMicMuted.value) {
            _rmsLevel.value = 0.0
            return SpeechSegment.Silence(0.0)
        }

        // Hay una transcripción en vuelo: no acumular tramas para un segundo turno.
        if (isTranscribing) {
            speechSegmenter.reset()
            _rmsLevel.value = 0.0
            return SpeechSegment.Silence(0.0)
        }

        // Mientras el LLM piensa no se abre otro turno. La locución sí se puede interrumpir
        // porque su audio también pasa por el segmentador y se evalúa por contenido.
        if (turnOrchestrator.state.value == PipelineState.PROCESSING && !speechOutbound.isSpeaking) {
            speechSegmenter.reset()
            _rmsLevel.value = 0.0
            return SpeechSegment.Silence(0.0)
        }

        evaluateAcousticWakeWord(pcmData)

        val segment = speechSegmenter.processFrame(
            pcmData = pcmData,
            isSpeakingNow = speechOutbound.isSpeaking
        )
        _rmsLevel.value = segment.rms

        when (segment) {
            is SpeechSegment.Started -> {
                if (!speechOutbound.isSpeaking && turnOrchestrator.isAwake.value) {
                    _statusMessage.value = "Escuchando..."
                }
            }
            is SpeechSegment.Ended -> {
                _statusMessage.value = "Transcribiendo..."
                processUserAudio(segment.wavData)
            }
            is SpeechSegment.Continuing, is SpeechSegment.Silence -> Unit
        }

        return segment
    }

    /**
     * Etapa acústica de la cascada de invocación (ADR-0043).
     *
     * Solo corre mientras Fifo duerme: es el único momento en que hace falta y,
     * además, evita que la propia locución ("Fifo contesta" / "Fifo cuelga")
     * dispare el detector. No abre micrófono, no habla y no decide nada: guarda
     * el candidato para que [processUserUtterance] lo confirme con el texto.
     */
    private fun evaluateAcousticWakeWord(pcmData: ByteArray) {
        if (speechOutbound.isSpeaking) return
        if (turnOrchestrator.state.value != PipelineState.SLEEPING) return

        val detection = wakeWordDetector.accept(pcmData, nowProvider()) ?: return
        pendingAcousticCandidate = detection

        // Despertar por acústica no locuta: la frase la compone el LLM cuando
        // llegue la transcripción (regla de respuestas dinámicas).
        turnOrchestrator.wakeUpExplicitly()
        _statusMessage.value = "Te escucho..."
    }

    /**
     * Consume el candidato acústico si sigue vigente y lo invalida para que no
     * se reutilice en un turno posterior.
     */
    private fun consumeAcousticCandidate(now: Long): Boolean {
        val candidate = pendingAcousticCandidate ?: return false
        pendingAcousticCandidate = null
        return now - candidate.detectedAtMillis in 0..ACOUSTIC_CANDIDATE_WINDOW_MS
    }

    /**
     * Descarta la ventana del detector y el candidato pendiente. Se llama al
     * silenciar, al dormir y al reiniciar: un candidato viejo no debe despertar
     * un turno futuro.
     */
    private fun clearAcousticWakeState() {
        pendingAcousticCandidate = null
        wakeWordDetector.reset()
    }

    /**
     * Atribuye el WAV a un perfil con timeout y sin propagar fallos (ADR-0048).
     *
     * Un proveedor lento, sin modelo o con un perfil corrupto no puede romper el
     * turno: en todos esos casos la identidad es `UNAVAILABLE` y el LLM responde
     * con el contexto que sí tiene.
     */
    private suspend fun identifySpeaker(wavData: ByteArray): SpeakerIdentity {
        return try {
            withTimeoutOrNull(SPEAKER_IDENTIFICATION_TIMEOUT_MS) {
                speakerIdentityProvider.identify(wavData, nowProvider())
            } ?: SpeakerIdentity.unavailable(speakerIdentityProvider.modelId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SpeakerIdentity.unavailable(speakerIdentityProvider.modelId)
        }
    }

    /**
     * Reanuda la locución que quedó a medias (#46 unidad 4b).
     *
     * Si el modelo redacta, se le escucha. Si no hay modelo, se retoma la frase
     * interrumpida tal cual: la persona ya sabe de qué se hablaba y una frase de
     * relleno sería habla estática en el único caso que la regla 1 no autoriza.
     */
    private suspend fun resumeInterruptedSpeech(interrupted: String): String {
        return when (val turn = speechCognition.generateNaturalResumption(interrupted)) {
            is DialogTurn.Spoken -> turn.text
            is DialogTurn.Unavailable -> interrupted
        }
    }

    /**
     * Procesa audio completo de usuario (ej. delimitado por VAD).
     */
    fun processUserAudio(wavData: ByteArray) {
        if (isTranscribing) return
        isTranscribing = true
        scope.launch {
            try {
                // Capturar antes de transcribir: la ventana de follow-up aún debe permitir
                // respuestas cortas ("sí", "no", "ok"). No cambiamos a PROCESSING hasta que
                // la transcripción demuestre que hay un turno real; así un ruido ambiental
                // no deja a Fifo atascado pensando.
                val allowShortResponses = turnOrchestrator.shouldAllowShortResponses()
                _statusMessage.value = "Transcribiendo..."

                // La identidad corre en paralelo al STT y con timeout: nunca
                // alarga ni bloquea el turno (ADR-0048).
                val speakerJob = scope.async { identifySpeaker(wavData) }

                val text = speechCognition.transcribe(
                    wavData,
                    allowShortResponses = allowShortResponses
                ).trim()
                _transcription.value = text

                val speaker = speakerJob.await()
                _speakerIdentity.value = speaker

                if (text.isBlank()) {
                    // Si hubo un barge-in y el usuario se quedó en silencio, reanudar mediante LLM
                    if (turnOrchestrator.isWaitingForBargeInResolution) {
                        val interrupted = turnOrchestrator.interruptedSpokenSentence
                        if (!interrupted.isNullOrBlank()) {
                            _statusMessage.value = "Reanudando..."
                            val resumption = resumeInterruptedSpeech(interrupted)
                            turnOrchestrator.clearBargeInResolution()
                            speakResponse(resumption)
                            return@launch
                        }
                    }

                    _statusMessage.value = if (turnOrchestrator.isAwake.value) {
                        "Fifo listo"
                    } else {
                        "Fifo durmiendo · Diga 'Fifo'"
                    }
                    turnOrchestrator.resetAutoSleepTimer()
                    return@launch
                }

                processUserUtterance(text, speaker)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _statusMessage.value = "No pude entender el audio"
            } finally {
                isTranscribing = false
            }
        }
    }

    /**
     * Procesa texto emitido por el usuario (desde STT o campo de texto manual).
     *
     * 100% CERO RESPUESTAS AUTOMÁTICAS HARDCODEADAS:
     * - Si el usuario dice silencio ("cállate", "para"), Fifo calla en silencio absoluto (0 palabras).
     * - Si el usuario pide dormir o despedirse, el LLM genera una despedida empática personalizada y luego duerme.
     * - Si el usuario solo dice "Fifo", el LLM genera un saludo espontáneo y cálido adaptado al usuario.
     * - Toda consulta o charla es resuelta dinámicamente por el LLM con memoria episódica y afecto.
     */
    fun processUserUtterance(
        rawText: String,
        speaker: SpeakerIdentity = SpeakerIdentity.unavailable()
    ) {
        scope.launch {
            val text = rawText.trim()
            if (text.isBlank()) return@launch
            _speakerIdentity.value = speaker

            val now = nowProvider()
            val hasAcousticCandidate = consumeAcousticCandidate(now)
            val isSpeakingNow = turnOrchestrator.state.value == PipelineState.SPEAKING ||
                speechOutbound.isSpeaking
            val isEcho = turnOrchestrator.isEchoOfLastSpokenSentence(text, isSpeakingNow)

            val isFollowUp = turnOrchestrator.expectFollowUp.value
            val isBargeIn = turnOrchestrator.isWaitingForBargeInResolution
            val wakeResolution = UtterancePolicy.resolveWake(text, hasAcousticCandidate)
            val isWakeWord = wakeResolution == WakeResolution.CONFIRMED
            val previousTurn = try {
                memory?.recentTurns(1)?.firstOrNull()
            } catch (_: Exception) {
                null
            }
            val isCorrection = previousTurn != null &&
                ConversationRepairPolicy.isCorrection(text, previousTurn)

            // Silencio gana al escudo de eco: el usuario puede repetir las mismas
            // palabras que acaba de decir Fifo para detenerlo.
            if (turnOrchestrator.isSilenceCommand(text, whileSpeaking = isSpeakingNow || isBargeIn)) {
                interruptAndQuiet()
                return@launch
            }

            // Eco de la propia voz de Fifo: no abre turno y, sobre todo, no corta TTS.
            // Esto también protege el anuncio de timbrado, que contiene las propias
            // frases "Fifo contesta" / "Fifo cuelga": un eco nunca debe contestar una llamada.
            if (isEcho) {
                if (isSpeakingNow) _statusMessage.value = "Eco ignorado"
                return@launch
            }

            // Control de llamada determinista y con palabra de activación completa.
            // Se evalúa después del escudo de eco para no auto-contestar con el propio TTS.
            // El escudo del anuncio lo aplica la propia política (ADR-0042).
            val callSnapshot = callState?.value
            val callAction = if (callSnapshot?.hasCall == true) {
                turnOrchestrator.classifyCallAction(text, callSnapshot.isRinging)
            } else {
                null
            }
            if (callAction != null && onCallAction != null && onCallAction.invoke(callAction)) {
                if (callAction == CallAction.ANSWER || callAction == CallAction.HANGUP) {
                    speechOutbound.stopAndCaptureInterrupted()
                }
                _statusMessage.value = when (callAction) {
                    CallAction.ANSWER -> "Contestando..."
                    CallAction.HANGUP -> "Colgando..."
                    CallAction.CALLER_STATUS -> "Consultando llamada..."
                }
                return@launch
            }

            // Si no dijo "Fifo" y no estamos en follow-up, barge-in ni reparación,
            // descartar audio ambiental. La acústica puede rescatar el turno cuando
            // el ruido se comió la palabra (ADR-0043), pero nunca convierte una
            // transcripción inutilizable en una consulta.
            if (wakeResolution == WakeResolution.RETRY) {
                _statusMessage.value = "Te escucho..."
                turnOrchestrator.wakeUpExplicitly()
                return@launch
            }

            if (wakeResolution == WakeResolution.IGNORE &&
                !isFollowUp && !isBargeIn && !isCorrection
            ) {
                _statusMessage.value = "Audio ambiental descartado"
                return@launch
            }

            // En ventana de follow-up, barge-in o reparación el turno se acepta sin
            // "Fifo", así que la transcripción sigue teniendo que traer al menos una
            // palabra pronunciable: la misma regla estructural del camino legacy, la
            // dueña es la política y no un glosario (#46 unidad 4c).
            if (!UtterancePolicy.isUsableTranscript(text)) {
                _statusMessage.value = "Sin palabras utilizables"
                return@launch
            }

            if (!turnOrchestrator.shouldProcessUtterance(text)) {
                return@launch
            }
            turnOrchestrator.markUtteranceProcessed(text)

            // Una nueva consulta con "Fifo" mientras habla es un barge-in confirmado
            // por el contenido de la transcripción, nunca por el RMS.
            if (isSpeakingNow && isWakeWord && !isBargeIn) {
                turnOrchestrator.onBargeInTriggered()
            }
            val effectiveBargeIn = isBargeIn || (isSpeakingNow && isWakeWord)

            // Evaluar si es orden de reposo ("duérmete", "a dormir")
            val isSleepCommand = turnOrchestrator.isSleepCommand(text)
            val cleanedQuery = turnOrchestrator.extractQuery(text)

            // Reparación ±1: el turno anterior y esta corrección son el contexto.
            // Se corrige el turno anterior y se registra la corrección como un
            // turno nuevo para que la memoria conserve ambos lados del cambio.
            if (isCorrection && previousTurn != null) {
                handleCorrection(previousTurn, text, cleanedQuery, now, isSpeakingNow, speaker)
                return@launch
            }

            // Si fue una interrupción pero solo dijo "Fifo" y nada más, reanudar de forma natural con LLM
            if (effectiveBargeIn && (cleanedQuery.isBlank() || cleanedQuery.equals("fifo", ignoreCase = true))) {
                val interrupted = turnOrchestrator.interruptedSpokenSentence
                if (!interrupted.isNullOrBlank()) {
                    _statusMessage.value = "Reanudando..."
                    val resumption = resumeInterruptedSpeech(interrupted)
                    turnOrchestrator.clearBargeInResolution()
                    speakResponse(resumption)
                    return@launch
                }
            }

            turnOrchestrator.clearBargeInResolution()
            turnOrchestrator.onProcessingStarted()
            _statusMessage.value = "Pensando..."

            // Si el usuario únicamente pronunció la palabra de activación "Fifo" (o "Hola Fifo"),
            // enviamos una indicación al LLM para que salude de forma espontánea, cálida y no genérica.
            val queryForLlm = dialogPromptFor(cleanedQuery)

            // Camino mecánico antes que la red (#46 unidad 3e). Recibe la frase cruda:
            // el localizador necesita la invocación y `extractQuery` la borra. El
            // descanso queda fuera para que la despedida la siga redactando el modelo.
            val mechanical = if (isSleepCommand) null else fastPath?.invoke(text)
            // El camino mecánico entrega hechos, no frases (#46 4d). Con payload se locuta
            // tal cual; con `spokenFeedback` vacío —las ramas del router que no tienen
            // herramienta que las redacte— la acción ya se ejecutó y el hecho lo narra el
            // modelo, sin catálogo de herramientas para que no vuelva a ejecutarla.
            val turn = when {
                mechanical == null ->
                    speechCognition.generateDialogTurn(queryForLlm, skillRegistry, speaker)
                mechanical.spokenFeedback.isNotBlank() ->
                    DialogTurn.Spoken(mechanical.spokenFeedback)
                else ->
                    speechCognition.generateDialogTurn(factPromptFor(queryForLlm, mechanical), null, speaker)
            }
            val response = when (turn) {
                is DialogTurn.Spoken -> turn.text
                is DialogTurn.Unavailable -> turn.fallbackSpeech()
            }

            // El turno se escribe en disco antes de que empiece la locución. Un
            // turno no disponible queda marcado para reparación por su tipo.
            recordTurnSafely(
                userText = text,
                assistantText = response,
                needsRepair = turn is DialogTurn.Unavailable
            )
            interactions?.recordUtterance(text)

            // Una ruta recién confirmada deja la ventana abierta: la persona puede
            // encargar una parada sin volver a decir "Fifo".
            if (mechanical?.data?.get("keep_listening") == true) {
                turnOrchestrator.startFollowUpWindow()
            }

            // Si era una orden de descanso/dormir, habla la despedida empática del LLM y luego va a dormir
            if (isSleepCommand) {
                speakResponse(response) {
                    turnOrchestrator.goToSleep()
                    memory?.requestConsolidation()
                }
            } else {
                speakResponse(response)
            }
        }
    }

    /**
     * Repara el turno anterior con el contexto de la corrección actual.
     *
     * Si el turno original todavía está dentro de la ventana de ~10 s, la
     * corrección se locuta. Si no, se guarda en memoria y se muestra en OLED
     * para no interrumpir al usuario con una corrección tardía.
     */
    private suspend fun handleCorrection(
        previousTurn: JournalEntry,
        rawText: String,
        cleanedQuery: String,
        now: Long,
        isSpeakingNow: Boolean,
        speaker: SpeakerIdentity
    ) {
        val shouldSpeak = ConversationRepairPolicy.canSpeakCorrection(previousTurn, now)
        turnOrchestrator.clearBargeInResolution()

        // Una corrección vigente puede llegar mientras Fifo todavía habla: la
        // nueva respuesta reemplaza a la anterior y no se encola sobre ella.
        // Una corrección tardía no interrumpe la locución en curso.
        if (shouldSpeak) {
            speechOutbound.stopAndCaptureInterrupted()
            turnOrchestrator.onProcessingStarted()
        }
        _statusMessage.value = "Corrigiendo..."

        val repairTurn = try {
            speechCognition.generateRepairTurn(
                correctionText = cleanedQuery.ifBlank { rawText },
                previousUserText = previousTurn.userText,
                previousAssistantText = previousTurn.repairText ?: previousTurn.assistantText,
                speaker = speaker
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val repair = (repairTurn as? DialogTurn.Spoken)?.text

        if (repair.isNullOrBlank()) {
            _statusMessage.value = "No pude corregir eso ahora"
            if (shouldSpeak || !isSpeakingNow) turnOrchestrator.wakeUpExplicitly()
            return
        }

        val repairedAt = nowProvider()
        try {
            memory?.markRepaired(previousTurn.id, repair, repairedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // La corrección hablada no depende de que el diario esté disponible.
        }
        recordTurnSafely(
            userText = rawText,
            assistantText = repair,
            needsRepair = false
        )

        if (shouldSpeak) {
            speakResponse(repair)
        } else {
            _aiResponse.value = repair
            _statusMessage.value = "Corrección guardada"
            if (!isSpeakingNow) turnOrchestrator.wakeUpExplicitly()
        }
    }

    /** La conversación nunca se cae porque el diario no pueda escribir. */
    private fun recordTurnSafely(userText: String, assistantText: String, needsRepair: Boolean) {
        try {
            memory?.recordTurn(userText, assistantText, needsRepair)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // La locución continúa; el turno se reintentará en la próxima sesión
            // solo si el diario alcanzó a persistirlo.
        }
    }

    /**
     * Inicia la locución de la respuesta de Fifo, notificando estados.
     */
    fun speakResponse(
        response: String,
        onRmsUpdate: ((Double) -> Unit)? = null,
        onFinish: (() -> Unit)? = null
    ) {
        _aiResponse.value = response
        turnOrchestrator.onSpeakingStarted(response)
        _statusMessage.value = "Fifo hablando"

        speechOutbound.speak(
            rawText = response,
            onRmsUpdate = { rms ->
                _rmsLevel.value = rms
                onRmsUpdate?.invoke(rms)
            },
            onFinish = {
                _rmsLevel.value = 0.0
                turnOrchestrator.onSpeakingFinished(response)
                _statusMessage.value = if (turnOrchestrator.expectFollowUp.value) {
                    "Fifo esperando tu respuesta..."
                } else {
                    "Fifo listo"
                }
                onFinish?.invoke()
            }
        )
    }

    /**
     * Interrumpe inmediatamente cualquier locución en curso y pone a Fifo en reposo sin emitir palabra.
     */
    fun interruptAndQuiet() {
        speechOutbound.stopAndCaptureInterrupted()
        turnOrchestrator.goToSleep()
        clearAcousticWakeState()
        _statusMessage.value = "Fifo en silencio"
        _rmsLevel.value = 0.0
    }

    /**
     * Activa explícitamente a Fifo al pulsar la pantalla (Push to talk).
     */
    fun pushToTalk() {
        turnOrchestrator.wakeUpExplicitly()
        _statusMessage.value = "Te escucho..."
    }

    /**
     * Alterna el silenciamiento del micrófono.
     */
    fun toggleMicMute() {
        setMicMuted(!_isMicMuted.value)
    }

    /**
     * Fija el silenciamiento del micrófono de forma idempotente.
     */
    fun setMicMuted(muted: Boolean) {
        if (_isMicMuted.value == muted) return
        _isMicMuted.value = muted
        if (muted) {
            interruptAndQuiet()
            speechSegmenter.reset()
            _rmsLevel.value = 0.0
            _statusMessage.value = "Micrófono silenciado"
        } else {
            _statusMessage.value = "Micrófono activo"
        }
    }

    fun sleep() {
        turnOrchestrator.goToSleep()
        clearAcousticWakeState()
        _statusMessage.value = "Fifo durmiendo · Diga 'Fifo'"
        _rmsLevel.value = 0.0
        memory?.requestConsolidation()
    }

    /** Actualiza el texto de estado desde el coordinador de telefonía. */
    fun setCallStatus(message: String) {
        _statusMessage.value = message
    }

    fun resetSession() {
        interruptAndQuiet()
        speechSegmenter.reset()
        _transcription.value = ""
        _aiResponse.value = ""
        _statusMessage.value = "Fifo listo · Diga 'Fifo'"
        memory?.requestConsolidation()
    }

    private companion object {
        /**
         * Vida máxima de un candidato acústico.
         *
         * Se mide desde la detección hasta que llega la transcripción, así que debe
         * cubrir una pregunta larga dicha de una sola vez ("Fifo, ¿puedes decirme
         * qué tiempo va a hacer mañana por la tarde?"), no solo el instante de la
         * palabra. Al dormir, silenciar o reiniciar se descarta igualmente.
         */
        const val ACOUSTIC_CANDIDATE_WINDOW_MS = 8_000L

        /**
         * Presupuesto de la identidad de locutor (ADR-0048).
         *
         * Corre en paralelo al STT, que suele tardar más; el límite solo evita
         * que un modelo lento retrase el turno. Al agotarse, el turno sigue como
         * `UNAVAILABLE` en vez de fallar.
         */
        const val SPEAKER_IDENTIFICATION_TIMEOUT_MS = 400L
    }
}
