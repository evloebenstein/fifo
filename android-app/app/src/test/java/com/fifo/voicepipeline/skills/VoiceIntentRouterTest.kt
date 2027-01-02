package com.fifo.voicepipeline.skills

import com.google.gson.JsonParser
import com.fifo.voicepipeline.data.session.ContinuousListeningState
import com.fifo.voicepipeline.location.FifoNavigationManager
import com.fifo.voicepipeline.location.InMemoryLocationAdapter
import com.fifo.voicepipeline.location.NearbyPlaceMatch
import com.fifo.voicepipeline.network.ToolPayloadFilter
import com.fifo.voicepipeline.pipeline.session.CallAction
import com.fifo.voicepipeline.ui.model.CurrentLocationInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Pruebas unitarias para VoiceIntentRouter y GroqToolCatalog.
 *
 * Valida:
 * 1. Los comandos mecánicos sin ambigüedad (llamadas, linterna, volumen, hora) se resuelven en local.
 * 2. Las consultas conversacionales, de memoria episódica, qué dijo alguien, recetas médicas,
 *    vestimentas o recomendaciones NUNCA son interceptadas localmente (retornan null para Groq LPU).
 * 3. GroqToolCatalog genera esquemas JSON válidos para Groq LPU con soporte GraphRAG.
 */
class VoiceIntentRouterTest {

    private lateinit var router: VoiceIntentRouter
    private lateinit var catalog: GroqToolCatalog
    private lateinit var navigationManager: FifoNavigationManager

    @Before
    fun setUp() {
        navigationManager = FifoNavigationManager(
            locationAdapter = InMemoryLocationAdapter(
                fixedLocation = CurrentLocationInfo(isGpsActive = false)
            ),
            locationManagerProvider = { null }
        )
        router = VoiceIntentRouter(navigationManager)
        catalog = GroqToolCatalog()
    }

    @Test
    fun testSpatialQueriesAreDelegatedToLlm() = runBlocking {
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            fail("Una pregunta de ubicación no debe responderse con un mensaje local enlatado")
            SkillResult(success = false, spokenFeedback = "")
        }

        assertNull(router.routeFastIntent("Fifo, ¿dónde estoy?", executor))
        assertNull(router.routeFastIntent("¿en qué calle estoy?", executor))
        assertNull(router.routeFastIntent("¿dónde estamos?", executor))
    }

    @Test
    fun testActiveNavigationQueriesAreDelegatedToLlm() = runBlocking {
        navigationManager.startNavigation(
            name = "Farmacia Los Aromos",
            latitude = -33.43,
            longitude = -70.62,
            fullAddress = "Av. Providencia 123",
            road = "Av. Providencia"
        )
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            fail("La orientación activa la redacta el LLM con el contexto espacial, no el fast-path")
            SkillResult(success = false, spokenFeedback = "")
        }

        assertNull(router.routeFastIntent("¿dónde voy?", executor))
        assertNull(router.routeFastIntent("¿cuánto falta?", executor))
        assertNull(router.routeFastIntent("me desvié", executor))
        assertNull(router.routeFastIntent("¿y ahora?", executor))
        // La ruta sigue activa: delegar la redacción no cancela el acompañamiento.
        assertTrue(navigationManager.isNavigating)
    }

    /**
     * Confirmar un destino pendiente no tiene herramienta que lo redacte, así que la
     * rama anota el hecho en la ristra y lo entrega en `data` con `spokenFeedback` vacío:
     * la frase la compone el modelo con la ruta ya iniciada (#46 4d).
     */
    @Test
    fun testPendingDestinationConfirmationUsesInjectedNavigationManager() = runBlocking {
        navigationManager.setPendingDestination(
            NearbyPlaceMatch(
                name = "Farmacia Los Aromos",
                road = "Av. Providencia",
                houseNumber = "123",
                neighbourhood = "Providencia",
                suburb = "Providencia",
                city = "Santiago",
                latitude = -33.43,
                longitude = -70.62,
                distanceMeters = 180,
                bearing = 90f,
                cardinalDirection = "hacia el oriente",
                walkingMinutes = 2,
                drivingMinutes = 1,
                blocks = 1,
                fullAddressText = "Av. Providencia 123, Providencia",
                turnDegrees = 90,
                isFacingTarget = false,
                relativeDirection = "gira a la derecha"
            )
        )
        val recorded = mutableListOf<String>()
        val annotated = VoiceIntentRouter(
            navigationManager,
            recordAction = { name, args -> recorded += "$name${args["destination"] ?: ""}" }
        )
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            fail("Confirmar una ruta no pasa por una skill: no hay herramienta que la redacte")
            SkillResult(success = true, spokenFeedback = "ok")
        }

        val result = annotated.routeFastIntent("sí, guíame", executor)

        assertNotNull(result)
        assertTrue(navigationManager.isNavigating)
        assertNull(navigationManager.pendingDestination)
        assertEquals("Farmacia Los Aromos", navigationManager.activeRoute?.name)
        assertEquals("", result?.spokenFeedback)
        assertEquals("Farmacia Los Aromos", result?.data?.get("navigation_started"))
        assertEquals(true, result?.data?.get("keep_listening"))
        assertEquals(listOf("start_navigationFarmacia Los Aromos"), recorded)
    }

    @Test
    fun testCancelNavigationUsesInjectedNavigationManager() = runBlocking {
        navigationManager.startNavigation(
            name = "Farmacia Los Aromos",
            latitude = -33.43,
            longitude = -70.62,
            fullAddress = "Av. Providencia 123",
            road = "Av. Providencia"
        )
        val recorded = mutableListOf<String>()
        val annotated = VoiceIntentRouter(navigationManager, recordAction = { name, _ -> recorded += name })
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            SkillResult(success = true, spokenFeedback = "ok")
        }

        val result = annotated.routeFastIntent("cancela la ruta", executor)

        assertNotNull(result)
        assertFalse(navigationManager.isNavigating)
        assertEquals("", result?.spokenFeedback)
        assertEquals("Farmacia Los Aromos", result?.data?.get("navigation_cancelled"))
        assertEquals(listOf("stop_navigation"), recorded)
    }

    @Test
    fun testTelephonyFollowsInjectedClassificationOnly() = runBlocking {
        var executedSkill: String? = null
        var executedArgs: Map<String, Any?>? = null
        val seen = mutableListOf<String>()

        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { name, args ->
            executedSkill = name
            executedArgs = args
            SkillResult(success = true, spokenFeedback = "Acción ejecutada")
        }

        // La decisión la toma un doble: el router solo traduce CallAction a argumentos.
        var decision: CallAction? = CallAction.HANGUP
        val decidingRouter = VoiceIntentRouter(navigationManager, callAction = { text ->
            seen += text
            decision
        })

        decidingRouter.routeFastIntent("Fifo, corta la llamada", executor)
        assertEquals("manage_phone_call", executedSkill)
        assertEquals("hangup", executedArgs?.get("action"))

        decision = CallAction.ANSWER
        executedSkill = null
        decidingRouter.routeFastIntent("Fifo, contesta", executor)
        assertEquals("answer", executedArgs?.get("action"))

        decision = CallAction.CALLER_STATUS
        executedSkill = null
        decidingRouter.routeFastIntent("Fifo, quién llama", executor)
        assertEquals("status", executedArgs?.get("action"))

        // El router entrega la transcripción normalizada, no una reescrita por rama.
        assertEquals(listOf("fifo, corta la llamada", "fifo, contesta", "fifo, quién llama"), seen)
    }

    @Test
    fun testRouterWithoutCallClassificationNeverTouchesTelephony() = runBlocking {
        var executed = false
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            executed = true
            SkillResult(success = true, spokenFeedback = "ok")
        }

        // Sin clasificación (pruebas JVM, o grafo sin llamada) ninguna frase de llamada
        // ejecuta nada: antes de delegar, el router tenía listas propias que sí lo hacían.
        for (phrase in listOf(
            "contesta la llamada",
            "corta",
            "cuelga",
            "quién llama",
            "no contestes"
        )) {
            val result = router.routeFastIntent(phrase, executor)
            assertNull("«$phrase» no debe resolver una acción de llamada sin clasificador", result)
        }
        assertFalse("Se ejecutó una skill fuera de la clasificación inyectada", executed)
    }

    @Test
    fun testHardwareControlsExecuteLocally() = runBlocking {
        var executedSkill: String? = null
        var executedArgs: Map<String, Any?>? = null

        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { name, args ->
            executedSkill = name
            executedArgs = args
            SkillResult(success = true, spokenFeedback = "Hardware ejecutado")
        }

        // Linterna
        val flashResult = router.routeFastIntent("enciende la linterna", executor)
        assertNotNull(flashResult)
        assertEquals("control_device_hardware", executedSkill)
        assertEquals("flashlight", executedArgs?.get("feature"))
        assertEquals("on", executedArgs?.get("state"))

        // Volumen
        val volResult = router.routeFastIntent("baja el volumen", executor)
        assertNotNull(volResult)
        assertEquals("control_device_hardware", executedSkill)
        assertEquals("volume", executedArgs?.get("feature"))
        assertEquals("down", executedArgs?.get("state"))

        // Hora directa
        val timeResult = router.routeFastIntent("¿qué hora es?", executor)
        assertNotNull(timeResult)
        assertEquals("control_device_hardware", executedSkill)
        assertEquals("time", executedArgs?.get("feature"))
    }

    /**
     * El descanso y el silencio no son del router. Quien invoca se los pide a
     * `UtterancePolicy` y los cierra el dueño de la escucha —`TurnOrchestrator.goToSleep`
     * en `SESSION`, `listening.request(false)` en el facade— y la despedida la redacta el
     * modelo con el turno anotado. Una rama acá duplicaba ese dueño, locutaba «Fifo
     * descansando.» y dejaba el descanso fuera de la ristra (#46 4d).
     */
    @Test
    fun testSleepAndSilenceAreNotOwnedByTheRouter() = runBlocking {
        val listening = ContinuousListeningState()
        listening.mirror(true)
        val recorded = mutableListOf<String>()
        val annotated = VoiceIntentRouter(
            navigationManager,
            listening,
            recordAction = { name, _ -> recorded += name }
        )
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            fail("El descanso no ejecuta ninguna skill: lo cierra quien invoca")
            SkillResult(success = true, spokenFeedback = "ok")
        }

        assertNull(router.routeFastIntent("Fifo descansa", executor))
        assertNull(router.routeFastIntent("silencio", executor))
        assertNull(annotated.routeFastIntent("duérmete", executor))
        assertTrue("el router apagó la escucha continua", listening.active.value)
        assertTrue("el router anotó un descanso que no es suyo: $recorded", recorded.isEmpty())
    }

    /**
     * «Modo continuo» tampoco tiene herramienta: el router pide la escucha, anota el
     * hecho y lo entrega vacío para que el modelo lo narre con la acción ya hecha.
     */
    @Test
    fun testContinuousListeningReturnsTheFactAndLeavesItsTrace() = runBlocking {
        val listening = ContinuousListeningState()
        val recorded = mutableListOf<String>()
        val annotated = VoiceIntentRouter(
            navigationManager,
            listening,
            recordAction = { name, _ -> recorded += name }
        )
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            fail("El modo continuo no pasa por una skill: no hay herramienta que lo redacte")
            SkillResult(success = true, spokenFeedback = "ok")
        }

        val result = annotated.routeFastIntent("Fifo, modo continuo", executor)

        assertNotNull(result)
        assertTrue("la escucha continua no se pidió", listening.active.value)
        assertEquals("", result?.spokenFeedback)
        assertEquals("on", result?.data?.get("continuous_listening"))
        assertEquals(listOf("continuous_listening"), recorded)
    }

    /**
     * Los hechos de las tres ramas sin herramienta sobreviven al filtro que ve el modelo
     * (#46 5e). `factPromptFor` manda el payload por `ToolPayloadFilter`, así que una clave
     * no publicada es un encargo sin hecho: al modelo se le pide narrar que la ruta empezó
     * y no se le dice hacia dónde. La bandera de la ventana no es un hecho y no se narra.
     */
    @Test
    fun testRouterFactsSurviveTheFilterTheModelSees() = runBlocking {
        val listening = ContinuousListeningState()
        val annotated = VoiceIntentRouter(navigationManager, listening)
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            fail("Estas ramas no pasan por una skill: no hay herramienta que las redacte")
            SkillResult(success = true, spokenFeedback = "ok")
        }

        val continuo = ToolPayloadFilter.compact(
            annotated.routeFastIntent("Fifo, modo continuo", executor)!!.data
        )
        assertEquals("el modo continuo no llegó al modelo: $continuo", "on", continuo["continuous_listening"])

        navigationManager.setPendingDestination(
            NearbyPlaceMatch(
                name = "Farmacia Los Aromos",
                road = "Av. Providencia",
                houseNumber = "123",
                neighbourhood = "Providencia",
                suburb = "Providencia",
                city = "Santiago",
                latitude = -33.43,
                longitude = -70.62,
                distanceMeters = 180,
                bearing = 90f,
                cardinalDirection = "hacia el oriente",
                walkingMinutes = 2,
                drivingMinutes = 1,
                blocks = 1,
                fullAddressText = "Av. Providencia 123, Providencia",
                turnDegrees = 90,
                isFacingTarget = false
            )
        )
        val iniciada = ToolPayloadFilter.compact(
            annotated.routeFastIntent("sí, guíame", executor)!!.data
        )
        assertEquals(
            "el destino de la ruta no llegó al modelo: $iniciada",
            "Farmacia Los Aromos",
            iniciada["navigation_started"],
        )
        assertFalse(
            "la bandera de la ventana se le mostró al modelo como si fuera un hecho: $iniciada",
            iniciada.containsKey("keep_listening"),
        )

        val cancelada = ToolPayloadFilter.compact(
            annotated.routeFastIntent("cancela la ruta", executor)!!.data
        )
        assertEquals(
            "qué ruta se canceló no llegó al modelo: $cancelada",
            "Farmacia Los Aromos",
            cancelada["navigation_cancelled"],
        )
    }

    /**
     * Las ramas que sí pasan por una skill ya dejaron su rastro en `executeSkill`: anotar
     * otra vez duplica la interacción y hace que el agente crea que la persona repitió.
     */
    @Test
    fun testBranchesThatExecuteASkillDoNotRecordTwice() = runBlocking {
        val recorded = mutableListOf<String>()
        val annotated = VoiceIntentRouter(navigationManager, recordAction = { name, _ -> recorded += name })
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            SkillResult(success = true, spokenFeedback = "Hardware ejecutado")
        }

        assertNotNull(annotated.routeFastIntent("enciende la linterna", executor))
        assertNotNull(annotated.routeFastIntent("¿qué hora es?", executor))
        assertTrue("una skill anotada dos veces: $recorded", recorded.isEmpty())
    }

    @Test
    fun testConversationalMemoryQueriesNeverInterceptedLocally() = runBlocking {
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            fail("Nunca debe ejecutar un skill local ante consultas de memoria o conversacionales")
            SkillResult(success = false, spokenFeedback = "")
        }

        // 1. Restaurante con María el año pasado y estado de apertura
        val q1 = router.routeFastIntent("Fifo, ¿te acuerdas del restaurante al que fui el año pasado con María? ¿Sigue abierto?", executor)
        assertNull("Pregunta sobre restaurante pasado debe ir a Groq", q1)

        // 2. Qué dijo la doctora sobre la receta médica
        val q2 = router.routeFastIntent("¿Te acuerdas qué me dijo la doctora que tenía que hacer con la receta de las pastillas?", executor)
        assertNull("Pregunta sobre indicación de doctora debe ir a Groq", q2)

        // 3. Vestimenta o ropa que llevaba una persona
        val q3 = router.routeFastIntent("¿Te mencioné qué ropa llevaba puesta mi nieta en el paseo?", executor)
        assertNull("Pregunta sobre ropa/vestimenta debe ir a Groq", q3)

        // 4. Nombre olvidado de un lugar o local
        val q4 = router.routeFastIntent("¿Cómo era que se llamaba ese local de pastas al que fuimos?", executor)
        assertNull("Pregunta de nombre olvidado debe ir a Groq", q4)

        // 5. Recomendaciones abiertas
        val q5 = router.routeFastIntent("Recomiéndame qué puedo almorzar hoy algo rico", executor)
        assertNull("Petición de recomendación debe ir a Groq", q5)

        // 6. Dudas sobre conversaciones pasadas
        val q6 = router.routeFastIntent("¿Qué opinas de lo que hablamos ayer de las plantas?", executor)
        assertNull("Opinión sobre charla pasada debe ir a Groq", q6)
    }

    @Test
    fun testGroqToolCatalogProducesValidCompactJson() {
        val jsonStr = catalog.getCompactToolsJson(SkillSchemasFromSource.skills())
        assertNotNull("JSON no debe ser nulo", jsonStr)
        assertTrue("JSON debe tener contenido", jsonStr.isNotBlank())

        val parsed = JsonParser.parseString(jsonStr)
        assertTrue("Debe parsearse como un JsonArray", parsed.isJsonArray)
        val arr = parsed.asJsonArray
        assertTrue("Debe contener al menos 10 herramientas", arr.size() >= 10)

        // Validar presencia de recall_past_context y web_search
        val toolNames = arr.map {
            it.asJsonObject.getAsJsonObject("function").get("name").asString
        }
        assertTrue("Debe contener recall_past_context", toolNames.contains("recall_past_context"))
        assertTrue("Debe contener web_search", toolNames.contains("web_search"))
        assertTrue("Debe contener manage_phone_call", toolNames.contains("manage_phone_call"))
        assertTrue("Debe contener control_device_hardware", toolNames.contains("control_device_hardware"))

        // Validar que recall_past_context tenga descripción rica GraphRAG
        val recallTool = arr.first { it.asJsonObject.getAsJsonObject("function").get("name").asString == "recall_past_context" }
        val desc = recallTool.asJsonObject.getAsJsonObject("function").get("description").asString
        assertTrue("Debe mencionar memoria profunda o grafo", desc.contains("memoria profunda") || desc.contains("grafo"))
    }
    /**
     * Órdenes mecánicas reales: conservan el camino rápido. Son las frases que la persona
     * dice todos los días, y cada una se resuelve sin esperar al modelo.
     */
    @Test
    fun testMechanicalCommandsKeepTheirFastPath() = runBlocking {
        val seen = mutableListOf<String>()
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, args ->
            seen += "${args["feature"] ?: "-"}|${args["state"] ?: "-"}"
            SkillResult(success = true, spokenFeedback = "ok")
        }

        router.routeFastIntent("enciende la linterna", executor)
        router.routeFastIntent("apaga la luz", executor)
        router.routeFastIntent("¿me puedes bajar el volumen?", executor)
        router.routeFastIntent("más fuerte", executor)
        router.routeFastIntent("¿cuánta batería queda?", executor)
        router.routeFastIntent("dime la hora", executor)
        router.routeFastIntent("¿qué día es hoy?", executor)
        router.routeFastIntent("la linterna", executor)

        assertEquals(
            listOf(
                "flashlight|on", "flashlight|off", "volume|down", "volume|up",
                "battery|-", "time|-", "time|-", "flashlight|on"
            ),
            seen
        )
    }

    @Test
    fun testDeviceLocatorAnswersWhenCalledByName() = runBlocking {
        val executed = mutableListOf<String>()
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { name, _ ->
            executed += name
            SkillResult(success = true, spokenFeedback = "pitido")
        }

        // La forma interrogativa es el comando: se busca al propio Fifo.
        assertNotNull(router.routeFastIntent("¿Dónde estás, Fifo?", executor))
        // «¿dónde está el control remoto?» no es una orden al robot.
        assertNull(router.routeFastIntent("¿dónde está el control remoto que compramos?", executor))

        assertEquals(listOf("find_fifo_device"), executed)
    }

    /**
     * La invocación acompaña la orden, no la encabeza: «Fifo, ¿dónde estás?» tiene que
     * sonar igual que «¿Dónde estás, Fifo?». Antes la rama pedía los tokens contiguos
     * `donde estas fifo`, así que la invocación al inicio —la forma natural— se iba al
     * modelo. La cota de palabras separa buscar al robot de buscar un lugar.
     */
    @Test
    fun testDeviceLocatorIgnoresInvocationPosition() = runBlocking {
        val executed = mutableListOf<String>()
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { name, _ ->
            executed += name
            SkillResult(success = true, spokenFeedback = "pitido")
        }

        assertNotNull(router.routeFastIntent("Fifo, ¿dónde estás?", executor))
        assertNotNull(router.routeFastIntent("Fifo donde estas", executor))
        assertNotNull(router.routeFastIntent("¿Dónde estás, Fifo?", executor))
        assertNotNull(router.routeFastIntent("Fifo suena", executor))
        assertNotNull(router.routeFastIntent("Fifo, te perdí", executor))

        // Un lugar no es el robot, aunque la frase empiece con la invocación.
        assertNull(router.routeFastIntent("Fifo, ¿dónde está la farmacia?", executor))
        assertNull(router.routeFastIntent("Fifo, la tele suena más fuerte que la radio", executor))

        assertEquals(List(5) { "find_fifo_device" }, executed)
    }

    /**
     * La familia de errores que ya no ocurre: mencionar un dispositivo dentro de una
     * narración o de una pregunta sobre otra cosa. Antes el router decidía con `contains`,
     * así que «apagaste» era «apaga» y cualquier hora activaba el lector de reloj; hoy
     * esas frases llegan al modelo, que tiene la hora, la batería y las mismas herramientas.
     */
    @Test
    fun testDeviceWordsInsideNarrativesDelegateToTheModel() = runBlocking {
        val ejecutadas = mutableListOf<String>()
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, args ->
            ejecutadas += args["feature"]?.toString() ?: "dispositivo"
            SkillResult(success = true, spokenFeedback = "ok")
        }

        val narratives = listOf(
            "¿Apagaste la luz cuando te fuiste?",
            "¿la linterna?",
            "¿A qué hora llega Carmen?",
            "A qué hora llega Carmen",
            "El volumen de la tele está altísimo",
            "La tele suena más fuerte que la radio",
            "La batería del auto se agotó camino al club",
            "No encuentro la linterna que usamos en el apagón",
            "¿Sabes si prendí la luz del pasillo?",
            "Ayer a esta hora llovía mucho",
            "¿Recuerdas qué hora era cuando llegamos?"
        )
        for (phrase in narratives) {
            assertNull("«$phrase» menciona un dispositivo, no lo pide",
                router.routeFastIntent(phrase, executor))
        }
        assertTrue("algo se ejecutó igual: $ejecutadas", ejecutadas.isEmpty())
    }

    /**
     * Qué se delega a propósito: la despedida suelta es conversación y el sueño explícito
     * no es del router, que antes lo respondía con «Fifo descansando.». El modelo las
     * responde y el `InteractionLedger` deja el rastro (#46 3a, 4d).
     */
    @Test
    fun testFarewellsAndExplicitSleepAreAllDelegated() = runBlocking {
        val executor: suspend (String, Map<String, Any?>) -> SkillResult = { _, _ ->
            SkillResult(success = true, spokenFeedback = "ok")
        }

        assertNull(router.routeFastIntent("listo fifo", executor))
        assertNull(router.routeFastIntent("chao", executor))
        assertNull(router.routeFastIntent("Fifo, hasta luego", executor))
    }
}
