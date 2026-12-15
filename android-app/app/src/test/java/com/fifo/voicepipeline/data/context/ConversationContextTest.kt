package com.fifo.voicepipeline.data.context

import com.fifo.voicepipeline.data.model.ConversationFragment
import com.fifo.voicepipeline.data.model.CurrentLocationInfo
import com.fifo.voicepipeline.data.model.DailyRoutine
import com.fifo.voicepipeline.data.model.DeepContextResult
import com.fifo.voicepipeline.data.model.RelationalContact
import com.fifo.voicepipeline.data.model.UserProfileData
import com.fifo.voicepipeline.data.modules.EpisodicMemoryModule
import com.fifo.voicepipeline.data.modules.InMemoryMemoryStorageAdapter
import com.fifo.voicepipeline.data.modules.InMemoryUserStorageAdapter
import com.fifo.voicepipeline.data.modules.UserIdentityModule
import com.fifo.voicepipeline.data.session.InteractionLedger
import com.fifo.voicepipeline.data.session.InteractionOrigin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar

/**
 * Tabla de verdad del contexto conversacional (ADR-0049, #21).
 *
 * Cubre:
 * - la ventana de prompt (hora, ubicación, navegación y memoria compacta);
 * - el bloque de enriquecimiento (bioAi, interestTags, rutinas y memoria de
 *   contactos) con su presupuesto duro de palabras y su omisión de campos vacíos;
 * - la política de recuperación como guía del sistema, no como locución;
 * - la capa profunda: backend primero y respaldo local;
 * - el estado `no_evidence` cuando no hay nada que recordar.
 */
class ConversationContextTest {

    private lateinit var identity: UserIdentityModule
    private lateinit var memory: EpisodicMemoryModule
    private lateinit var deep: InMemoryDeepContextPort

    private val enrichedProfile = UserProfileData(
        id = "usr_carmen",
        fullName = "Carmen",
        city = "Santiago",
        preferredAddress = "Av. Los Aromos 123",
        estimatedAge = 72,
        bioAi = "Jubilada del colegio San José, viuda, criada en Ñuñoa. " +
            "Cultiva orquídeas desde los veinte y canta en el coro de la parroquia.",
        interestTags = listOf("boleros", "coro parroquial", "yoga suave", "naipes", "nietos")
    )

    @Before
    fun setUp() {
        identity = UserIdentityModule(InMemoryUserStorageAdapter())
        memory = EpisodicMemoryModule(InMemoryMemoryStorageAdapter())
        deep = InMemoryDeepContextPort()
        identity.setUserProfile(
            UserProfileData(
                id = "usr_carmen",
                fullName = "Carmen",
                city = "Santiago",
                preferredAddress = "Av. Los Aromos 123",
                estimatedAge = 72
            )
        )
        memory.loadUserData("usr_carmen")
        memory.addConversationFragment(
            "usr_carmen",
            ConversationFragment(
                id = "frag_1",
                serverConversationId = "conv_1",
                keyTopics = listOf("orquídeas"),
                namedEntities = listOf("Tomás"),
                compactSummary = "Carmen contó cómo cuida sus orquídeas y el cumpleaños de Tomás.",
                primaryTag = "Jardinería"
            )
        )
    }

    private fun build(
        gps: CurrentLocationInfo? = null,
        navigation: String = "",
        interactions: InteractionLedger? = null
    ) = ConversationContext(
        identity = identity,
        memory = memory,
        deepContext = deep,
        location = { gps },
        navigation = { navigation },
        clock = {
            Calendar.getInstance().apply {
                set(2026, Calendar.OCTOBER, 30, 9, 5)
            }
        },
        interactions = interactions
    )

    @Test
    fun `context window includes time, profile, compact memory and recovery guide`() {
        val window = build().buildContextWindow()

        assertTrue(window.contains("HORA ACTUAL: 09:05"))
        assertTrue(window.contains("Carmen"))
        assertTrue(window.contains("Av. Los Aromos 123"))
        assertTrue(window.contains("orquídeas"))
        assertTrue(window.contains("recall_past_context"))
        assertTrue(window.contains("Busca antes de afirmar"))
        // La guía es texto de sistema: no debe contener una respuesta enlatada.
        assertFalse(window.contains("No tengo información sobre eso"))
    }

    @Test
    fun `recovery guide lists the five triggers and the no-invention rule`() {
        val window = build().buildContextWindow()

        listOf("1.", "2.", "3.", "4.", "5.").forEach { trigger ->
            assertTrue("Falta el disparador $trigger", window.contains(trigger))
        }
        assertTrue(window.contains("nunca inventes"))
    }

    @Test
    fun `gps location wins over the estimated address`() {
        val window = build(
            gps = CurrentLocationInfo(
                latitude = -33.45,
                longitude = -70.66,
                address = "Providencia",
                city = "Santiago",
                isGpsActive = true
            )
        ).buildContextWindow()

        assertTrue(window.contains("UBICACIÓN GPS ACTUAL: Providencia"))
        assertTrue(window.contains("-33.45, -70.66"))
        assertFalse(window.contains("UBICACIÓN ESTIMADA"))
    }

    @Test
    fun `navigation context is injected when a route is active`() {
        val window = build(navigation = "RUTA ACTIVA: 4 cuadras al norte.").buildContextWindow()

        assertTrue(window.contains("RUTA ACTIVA: 4 cuadras al norte."))
    }

    // ── Enriquecimiento del prompt (#21) ────────────────────────────────────────

    private fun seedEnrichment() {
        identity.setUserProfile(enrichedProfile)
        memory.addTaste("usr_carmen", "Orquídeas")
        memory.addOrUpdateDailyRoutine(
            "usr_carmen",
            DailyRoutine(
                id = "rt_paseo",
                routineName = "Paseo por el parque de la infancia",
                category = "exercise",
                timeAnchor = "morning",
                typicalTimeStr = "07:30",
                confidenceScore = 0.92f
            )
        )
        memory.addOrUpdateDailyRoutine(
            "usr_carmen",
            DailyRoutine(
                id = "rt_medicina",
                routineName = "Losartán con el desayuno",
                category = "medication",
                timeAnchor = "morning",
                typicalTimeStr = "09:00",
                confidenceScore = 0.98f
            )
        )
        memory.addOrUpdateRelationalContact(
            "usr_carmen",
            RelationalContact(
                id = "rc_patricia",
                contactName = "Patricia",
                relationshipRole = "Hija",
                closenessScore = 0.95f,
                contextualMemory = "Enfermera en Concepción; llama todos los domingos y la acompaña al médico."
            )
        )
        memory.addOrUpdateRelationalContact(
            "usr_carmen",
            RelationalContact(
                id = "rc_beto",
                contactName = "Roberto",
                relationshipRole = "Vecino",
                closenessScore = 0.40f,
                contextualMemory = "Le riega las plantas cuando viaja."
            )
        )
    }

    private fun enrichmentBlock(window: String): String {
        val start = window.indexOf("PERFIL ENRIQUECIDO:")
        assertTrue("Falta el bloque PERFIL ENRIQUECIDO", start >= 0)
        val end = window.indexOf("=== POLÍTICA DE RECUPERACIÓN", start)
        assertTrue("El bloque debe cerrar antes de la guía de recuperación", end > start)
        return window.substring(start, end).trim()
    }

    private fun words(text: String): Int =
        if (text.isBlank()) 0 else text.trim().split(Regex("\\s+")).size

    @Test
    fun `enrichment block surfaces bio, tags, routines and contact context`() {
        seedEnrichment()

        val window = build().buildContextWindow()
        val block = enrichmentBlock(window)

        assertTrue(block.contains("Jubilada del colegio San José"))
        assertTrue(block.contains("coro parroquial"))
        assertTrue(block.contains("07:30 Paseo por el parque"))
        assertTrue(block.contains("Patricia"))
        assertTrue(block.contains("Enfermera en Concepción"))
        // El bloque entra después de la memoria compacta y antes de la guía.
        assertTrue(
            window.indexOf("=== CONTEXTO DEL USUARIO ===") < window.indexOf("PERFIL ENRIQUECIDO:")
        )
        assertTrue(
            window.indexOf("PERFIL ENRIQUECIDO:") < window.indexOf("=== POLÍTICA DE RECUPERACIÓN")
        )
    }

    @Test
    fun `enrichment block skips tastes already shown by the compact window`() {
        seedEnrichment()
        // "Orquídeas" ya sale en "Intereses y gustos" de la ventana compacta.
        identity.setUserProfile(enrichedProfile.copy(interestTags = listOf("Orquídeas", "naipes")))

        val window = build().buildContextWindow()
        assertTrue(window.contains("Intereses y gustos: Orquídeas"))

        val tagLine = enrichmentBlock(window).lines().first { it.startsWith("ETIQUETAS:") }

        assertFalse(tagLine.contains("Orquídeas"))
        assertTrue(tagLine.contains("naipes"))
    }

    @Test
    fun `enrichment block stays within its word budget with maximal fields`() {
        identity.setUserProfile(
            enrichedProfile.copy(
                bioAi = "Carmen Gloria es profesora jubilada. ".repeat(12) + "COLA_BIO_NO_PERTENECE",
                interestTags = (1..12).map { "gusto $it con varias palabras extra del perfil" }
            )
        )
        (1..8).forEach { index ->
            memory.addOrUpdateDailyRoutine(
                "usr_carmen",
                DailyRoutine(
                    id = "rt_$index",
                    routineName = "rutina $index con muchas palabras dentro",
                    timeAnchor = "morning",
                    typicalTimeStr = "0$index:00",
                    confidenceScore = 0.5f + index / 100f
                )
            )
        }
        (1..6).forEach { index ->
            memory.addOrUpdateRelationalContact(
                "usr_carmen",
                RelationalContact(
                    id = "rc_$index",
                    contactName = "Contacto $index",
                    relationshipRole = "Amigo",
                    closenessScore = 0.30f + index / 100f,
                    contextualMemory = "recuerdo " + "muy detallado ".repeat(30) + "COLA_CONTACTO_NO_PERTENECE"
                )
            )
        }

        val block = enrichmentBlock(build().buildContextWindow())

        assertTrue("El bloque tiene ${words(block)} palabras", words(block) <= 60)
        assertTrue(block.contains("PERFIL ENRIQUECIDO:"))
        // Ningún campo llega al prompt sin recortar, aunque el backend lo mande enorme.
        assertFalse(block.contains("COLA_BIO_NO_PERTENECE"))
        assertFalse(block.contains("extra"))
        assertFalse(block.contains("dentro"))
        assertFalse(block.contains("COLA_CONTACTO_NO_PERTENECE"))
    }

    @Test
    fun `enrichment block is omitted entirely when every enrichment field is blank`() {
        identity.setUserProfile(
            enrichedProfile.copy(bioAi = "   ", interestTags = listOf("", "  ", "\t"))
        )

        val window = build().buildContextWindow()

        assertFalse(window.contains("PERFIL ENRIQUECIDO:"))
        assertFalse(window.contains("BIO:"))
        assertFalse(window.contains("ETIQUETAS:"))
        assertFalse(window.contains("RUTINAS:"))
        assertFalse(window.contains("CONTACTOS:"))
    }

    @Test
    fun `enrichment block omits only the labels of blank fields`() {
        identity.setUserProfile(enrichedProfile.copy(bioAi = "", interestTags = emptyList()))
        memory.addOrUpdateRelationalContact(
            "usr_carmen",
            RelationalContact(
                id = "rc_patricia",
                contactName = "Patricia",
                relationshipRole = "Hija",
                closenessScore = 0.9f,
                contextualMemory = "Llama los domingos."
            )
        )

        val block = enrichmentBlock(build().buildContextWindow())

        assertTrue(block.contains("Patricia: Llama los domingos."))
        assertFalse(block.contains("BIO:"))
        assertFalse(block.contains("ETIQUETAS:"))
        assertFalse(block.contains("RUTINAS:"))
    }

    @Test
    fun `enrichment keeps the recovery guide and the rest of the window intact`() {
        seedEnrichment()

        val window = build(
            gps = CurrentLocationInfo(
                latitude = -33.45,
                longitude = -70.66,
                address = "Providencia",
                city = "Santiago",
                isGpsActive = true
            ),
            navigation = "RUTA ACTIVA: 4 cuadras al norte."
        ).buildContextWindow()

        assertTrue(window.contains("HORA ACTUAL: 09:05"))
        assertTrue(window.contains("UBICACIÓN GPS ACTUAL: Providencia"))
        assertTrue(window.contains("RUTA ACTIVA: 4 cuadras al norte."))
        assertTrue(window.contains("orquídeas"))
        assertTrue(window.contains("=== POLÍTICA DE RECUPERACIÓN DE MEMORIA ==="))
        assertTrue(window.contains("recall_past_context"))
        assertTrue(window.endsWith("nunca inventes."))
        // El orden es el contrato: temporal → ubicación → ruta → compacto → enriquecido → guía.
        val order = listOf(
            "HORA ACTUAL",
            "UBICACIÓN GPS ACTUAL",
            "RUTA ACTIVA",
            "=== CONTEXTO DEL USUARIO ===",
            "PERFIL ENRIQUECIDO:",
            "=== POLÍTICA DE RECUPERACIÓN"
        ).map { window.indexOf(it) }
        assertTrue("Orden inesperado: $order", order.all { it >= 0 } && order == order.sorted())
    }

    private fun interactionBlock(window: String): String = window.lines()
        .filter {
            it.startsWith("INTERACCIONES RECIENTES:") || it.startsWith("PEDIDO REPETIDO:")
        }
        .joinToString("\n")

    @Test
    fun `la ventana omite el bloque cuando no hay registro`() {
        assertFalse(build().buildContextWindow().contains("INTERACCIONES RECIENTES"))

        val vacio = InteractionLedger(clock = { 0L })
        assertFalse(
            "un registro sin entradas no debe gastar prompt",
            build(interactions = vacio).buildContextWindow().contains("INTERACCIONES RECIENTES")
        )
    }

    @Test
    fun `la ventana lista cada interaccion con su antiguedad y su origen`() {
        var now = 0L
        val ledger = InteractionLedger(clock = { now })
        ledger.recordAction("get_current_time", InteractionOrigin.FAST_PATH)
        now = 2_000
        ledger.recordUtterance("cuanto falta")
        now = 4_000
        ledger.recordAction("get_current_time", InteractionOrigin.MODEL_TOOL)
        now = 5_000

        val block = interactionBlock(build(interactions = ledger).buildContextWindow())

        assertTrue(block, block.contains("hace 5 s 'get_current_time' [rapido]"))
        assertTrue(block, block.contains("hace 3 s 'cuanto falta' [modelo]"))
        assertTrue(block, block.contains("hace 1 s 'get_current_time' [herramienta]"))
        // Lo más reciente entra primero: si el presupuesto no alcanza, se cae lo viejo.
        assertTrue(
            block,
            block.indexOf("[herramienta]") < block.indexOf("[modelo]") &&
                block.indexOf("[modelo]") < block.indexOf("[rapido]")
        )
    }

    @Test
    fun `la ventana avisa el pedido repetido con su conteo y su intervalo`() {
        var now = 0L
        val ledger = InteractionLedger(clock = { now })
        repeat(3) {
            ledger.recordUtterance("que hora es", InteractionOrigin.FAST_PATH)
            now += 3_000
        }

        val block = interactionBlock(build(interactions = ledger).buildContextWindow())

        assertTrue(block, block.contains("PEDIDO REPETIDO: 'que hora es' 3 veces en 6 s."))
    }

    @Test
    fun `el bloque de interacciones respeta su presupuesto y cae por el mas viejo`() {
        var now = 0L
        val ledger = InteractionLedger(clock = { now })
        repeat(8) { i ->
            ledger.recordAction("skill_$i", InteractionOrigin.FAST_PATH)
            now += 1_000
        }

        val window = build(interactions = ledger).buildContextWindow()
        val block = interactionBlock(window)
        val listLine = block.lines().first { it.startsWith("INTERACCIONES RECIENTES:") }

        assertTrue(listLine, words(listLine) <= 30)
        assertEquals(
            "el presupuesto corta la lista, no la silencia",
            4,
            Regex("hace \\d+ s '").findAll(listLine).count()
        )
        assertTrue(listLine, listLine.contains("skill_7"))
        assertFalse(listLine, listLine.contains("skill_0"))
    }

    @Test
    fun `searchDeep prefers the backend response`() = runTest {
        deep.respondWith(
            DeepContextResult(
                relevantExcerpts = listOf("Extracto del servidor sobre orquídeas."),
                foundEntities = listOf("Tomás"),
                synthesizedContext = "Contexto remoto",
                conversationsSearched = 3
            )
        )

        val result = build().searchDeep("orquídeas")

        assertEquals("Contexto remoto", result.synthesizedContext)
        assertEquals(listOf("usr_carmen" to "orquídeas"), deep.calls)
    }

    @Test
    fun `searchDeep falls back to the local index when the backend is unavailable`() = runTest {
        deep.respondWith(null)

        val result = build().searchDeep("orquídeas")

        assertTrue(result.relevantExcerpts.isNotEmpty())
        assertTrue(result.relevantExcerpts.any { it.contains("orquídeas") })
    }

    @Test
    fun `searchDeep falls back to local when the backend has no excerpts`() = runTest {
        deep.respondWith(
            DeepContextResult(
                relevantExcerpts = emptyList(),
                foundEntities = emptyList(),
                synthesizedContext = "",
                conversationsSearched = 0
            )
        )

        val result = build().searchDeep("orquídeas")

        assertTrue(result.relevantExcerpts.any { it.contains("orquídeas") })
    }

    @Test
    fun `searchDeep returns no evidence when neither layer matches`() = runTest {
        deep.respondWith(null)

        val result = build().searchDeep("astronomía telescopio")

        assertTrue(result.relevantExcerpts.isEmpty())
    }

    @Test
    fun `el bloque completo cabe en su cota de peor caso`() {
        var now = 0L
        val ledger = InteractionLedger(clock = { now })
        // Peor caso: la misma etiqueta larga repetida, lista al presupuesto y rafaga activa.
        val longText = "no se donde deje la receta de los ravioles que hice el martes con tomas"
        repeat(8) {
            ledger.recordUtterance(longText, InteractionOrigin.FAST_PATH)
            now += 1_000
        }

        val block = interactionBlock(build(interactions = ledger).buildContextWindow())
        val measured = words(block)

        assertTrue("bloque de peor caso medido en $measured palabras: $block", measured <= 46)
    }
}
