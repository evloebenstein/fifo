package com.fifo.voicepipeline.skills

import android.content.Context
import android.location.LocationManager
import android.util.Log
import com.fifo.voicepipeline.data.AppGraph
import com.fifo.voicepipeline.data.context.ConversationContext
import com.fifo.voicepipeline.data.session.InteractionOrigin
import com.fifo.voicepipeline.location.AndroidLocationAdapter
import com.fifo.voicepipeline.location.FifoNavigationManager
import com.fifo.voicepipeline.location.LocationAdapter
import com.fifo.voicepipeline.location.NavigationSessionStore
import com.fifo.voicepipeline.location.SharedPreferencesNavigationSessionStore
import com.fifo.voicepipeline.pipeline.session.UtterancePolicy

/**
 * Registro y despachador central de Skills de Fifo.
 *
 * Actúa como fachada desacoplada para:
 * 1. Registrar y mantener las 14 herramientas nativas del teléfono y mutaciones de BD.
 * 2. Generar el catálogo de herramientas para Groq LPU a través de [GroqToolCatalog].
 * 3. Ejecutar las herramientas solicitadas por el LLM.
 * 4. Despachar intenciones rápidas locales sin ambigüedad mediante [VoiceIntentRouter].
 */
class FifoSkillRegistry(
    private val context: Context,
    /**
     * Composition root (ADR-0049). Las skills reciben solo el módulo que usan;
     * el registro nunca consulta un accessor global (ADR-0051, ADR-0054).
     */
    private val graph: AppGraph = AppGraph.requireInstance(),
    private val groqCatalog: GroqToolCatalog = GroqToolCatalog(),
    private val locationAdapter: LocationAdapter = AndroidLocationAdapter(context) {
        graph.identity.userProfile.value
    },
    /**
     * Persistencia de la ruta activa y su sesión conversacional (ADR-0041).
     * Producción usa `SharedPreferences`; las pruebas pueden inyectar un doble.
     */
    sessionStore: NavigationSessionStore = SharedPreferencesNavigationSessionStore(context),
    /**
     * Motor de navegación compartido por el router, las skills y el pipeline.
     * Se construye una sola vez por registro; no existe un singleton global.
     */
    val navigationManager: FifoNavigationManager = FifoNavigationManager(
        locationAdapter = locationAdapter,
        locationManagerProvider = {
            context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        },
        sessionStore = sessionStore
    ),
    private val intentRouter: VoiceIntentRouter = VoiceIntentRouter(
        navigationManager,
        graph.listening,
        // La única autoridad de telefonía (ADR-0042), con el estado de llamada real:
        // el router ya no decide con sus propias listas de palabras.
        callAction = { text ->
            UtterancePolicy.classifyCallAction(
                text,
                isRinging = graph.telephony.incomingCall.value?.isRinging == true
            )
        },
        // Las ramas del router que no pasan por una skill también dejan rastro: el dueño
        // del registro es el grafo (ADR-0051), así que la costura se inyecta y el router
        // no escribe estado global por su cuenta.
        recordAction = { name, args ->
            graph.interactions.recordAction(name, InteractionOrigin.FAST_PATH, args)
        }
    ),
    /**
     * Contexto conversacional compartido (ADR-0049). Si es `null`, la skill de
     * memoria usa el del grafo; las pruebas pueden inyectar un doble.
     */
    private val conversationContext: ConversationContext? = null
) {

    companion object {
        private const val TAG = "FifoSkillRegistry"
    }

    private val skills = mutableMapOf<String, FifoSkill>()

    /** Último lugar o local consultado (para continuidad conversacional en navegación) */
    var lastQueriedPlace: String = ""

    /** Último tema de conversación activa en el dispositivo */
    var lastTopic: String = ""

    init {
        val promptContext = conversationContext ?: graph.conversationContext
        registerSkill(ReminderSkill(
            identity = graph.identity,
            memory = graph.memory,
            relationalGraph = graph.relationalGraph
        ))
        registerSkill(CalendarSkill(context))
        registerSkill(MapsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navigationManager,
            intentLauncher = { intent -> context.startActivity(intent) }
        ))
        registerSkill(ProfileDatabaseSkill(
            session = graph.session,
            identity = graph.identity,
            memory = graph.memory,
            community = graph.community
        ))
        registerSkill(ContextRecallSkill { query ->
            promptContext.searchDeep(query)
        })
        registerSkill(FindFifoDeviceSkill(
            context = context,
            device = graph.device
        ))
        registerSkill(CurrentLocationSkill(locationAdapter))
        registerSkill(NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navigationManager
        ))
        registerSkill(NavigationSessionSkill(
            locationAdapter = locationAdapter,
            navigationManager = navigationManager
        ))
        registerSkill(PhoneCallSkill(
            context = context,
            telephony = graph.telephony,
            identity = graph.identity,
            relationalGraph = graph.relationalGraph
        ))
        // La única mano que manda mensajes. No recibe `identity`: sin perfil no hay
        // contacto de emergencia al que caerle un SMS (#46).
        registerSkill(SendSmsSkill(
            relationalGraph = graph.relationalGraph,
            contacts = graph.contactSource,
            smsSender = graph.smsSender
        ))
        registerSkill(PhoneDeviceControlSkill(
            context = context,
            device = graph.device
        ))
        registerSkill(ContactsSkill(
            context = context,
            contactsSync = graph.contactsSync,
            relationalGraph = graph.relationalGraph,
            identity = graph.identity
        ))
        registerSkill(WebSearchSkill(context, locationAdapter))
        Log.i(TAG, "Inicializado FifoSkillRegistry con ${skills.size} herramientas.")
    }

    fun registerSkill(skill: FifoSkill) {
        skills[skill.name] = skill
    }

    fun getSkill(name: String): FifoSkill? = skills[name]

    /**
     * Herramientas del prompt: la prosa del catálogo y la forma de cada skill registrada.
     * Pasar `skills.values` es lo que hace imposible que el catálogo anuncie un parámetro
     * que la skill no lee, u oculte uno que sí lee (#46 unidad 3d).
     */
    fun getCompactOpenAiToolsJson(): String = groqCatalog.getCompactToolsJson(skills.values)

    /**
     * Ejecuta una herramienta por nombre con los argumentos recibidos.
     *
     * Es el cuello único por el que pasan las dos vías: el router léxico (por
     * acá con [InteractionOrigin.FAST_PATH]) y el `tool call` del modelo. Registrar
     * aquí, y no en el router, es lo que hace que una acción mecánica sea visible
     * para el agente en los turnos siguientes (#46 unidad 3a).
     */
    suspend fun executeSkill(
        name: String,
        args: Map<String, Any?>,
        origin: InteractionOrigin = InteractionOrigin.MODEL_TOOL
    ): SkillResult {
        if (name == "search_nearby_places") {
            val q = (args["query_hint"] as? String) ?: (args["place_type"] as? String) ?: ""
            if (q.isNotBlank()) lastQueriedPlace = q
        } else if (name == "open_navigation_directions") {
            val d = (args["destination"] as? String) ?: ""
            if (d.isNotBlank()) lastQueriedPlace = d
        }
        val skill = skills[name]
        val result = if (skill != null) {
            try {
                skill.execute(args)
            } catch (e: Exception) {
                Log.e(TAG, "Error ejecutando skill '$name': ${e.message}", e)
                SkillResult(
                    success = false,
                    spokenFeedback = "",
                    data = mapOf(
                        "skill" to name,
                        "error" to "skill_exception",
                        "detail" to (e.javaClass.simpleName ?: "Exception"),
                    )
                )
            }
        } else {
            Log.w(TAG, "Skill no encontrada: '$name'")
            SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf("skill" to name, "error" to "skill_not_found")
            )
        }
        graph.interactions.recordAction(name, origin, args)
        return result
    }

    /**
     * Enrutador de intenciones locales por voz.
     * Resuelve en microsegundos comandos de hardware o llamadas telefónicas.
     * Retorna `null` para cualquier consulta de memoria, anécdotas, recetas o temas conversacionales.
     */
    suspend fun tryExecuteVoiceIntent(transcript: String): SkillResult? {
        return intentRouter.routeFastIntent(transcript) { skillName, args ->
            executeSkill(skillName, args, InteractionOrigin.FAST_PATH)
        }
    }
}
