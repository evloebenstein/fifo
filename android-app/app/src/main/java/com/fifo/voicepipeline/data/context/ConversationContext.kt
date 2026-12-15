package com.fifo.voicepipeline.data.context

import com.fifo.voicepipeline.data.model.CurrentLocationInfo
import com.fifo.voicepipeline.data.model.DeepContextResult
import com.fifo.voicepipeline.data.model.UserProfileData
import com.fifo.voicepipeline.data.modules.EpisodicMemoryModule
import com.fifo.voicepipeline.data.modules.UserIdentityModule
import com.fifo.voicepipeline.data.session.InteractionLedger
import com.fifo.voicepipeline.data.session.InteractionOrigin
import com.fifo.voicepipeline.pipeline.session.ConversationContextProvider
import java.util.Calendar
import java.util.Locale

/**
 * Dueño único del contexto conversacional (ADR-0049).
 *
 * Compone en una sola ventana:
 * 1. hora/fecha real;
 * 2. interacciones recientes con su intervalo ya restado (fast-path incluido);
 * 3. ubicación GPS o domicilio estimado;
 * 4. contexto de la ruta activa;
 * 5. memoria episódica compacta (perfil, gustos, contactos, recordatorios, última charla);
 * 6. enriquecimiento del perfil ya sincronizado (bioAi, interestTags, rutinas y
 *    memoria contextual de contactos) como bloque propio y con presupuesto duro;
 * 7. la política de recuperación de memoria como guía del prompt.
 *
 * El bloque 6 existe porque ese material el backend ya lo calcula y lo guarda, pero
 * **no** entra en la ventana compacta de `<80 tokens`: mezclarlo ahí rompería el
 * presupuesto de la capa 1. Por eso se compone aparte, se recorta con
 * [ENRICHMENT_MAX_WORDS] y nunca se inventa: un campo vacío omite su línea.
 *
 * La guía es **texto de sistema**, no una locución: el LLM sigue redactando la
 * respuesta. Los cinco disparadores viven aquí, en un solo lugar.
 *
 * `searchDeep` es la capa 2: el LLM la invoca con `recall_past_context`; nunca
 * se llama antes de hablar ni bloquea el turno.
 */
class ConversationContext(
    private val identity: UserIdentityModule,
    private val memory: EpisodicMemoryModule,
    private val deepContext: DeepContextPort,
    private val location: () -> CurrentLocationInfo? = { null },
    private val navigation: () -> String = { "" },
    private val clock: () -> Calendar = { Calendar.getInstance() },
    /**
     * Ristra de interacciones recientes (#46 unidad 3a). Es opcional porque el
     * contexto también se construye en pruebas y en el camino legacy sin registro.
     */
    private val interactions: InteractionLedger? = null
) : ConversationContextProvider {

    override fun buildContextWindow(): String = buildString {
        append(buildTemporalContext()).append("\n")

        val interactionBlock = buildInteractionBlock()
        if (interactionBlock.isNotBlank()) {
            append(interactionBlock).append("\n")
        }

        val current = identity.userProfile.value
        val gps = location()
        if (gps != null && gps.isGpsActive) {
            append("UBICACIÓN GPS ACTUAL: ${gps.address} (${gps.city}). ")
            append("Coordenadas: ${gps.latitude}, ${gps.longitude}. Busca y guía siempre desde ${gps.city}.\n")
        } else if (current.preferredAddress.isNotBlank()) {
            append("UBICACIÓN ESTIMADA: ${current.preferredAddress} (${current.city}).\n")
        }

        val navigationContext = navigation()
        if (navigationContext.isNotBlank()) {
            append(navigationContext).append("\n")
        }

        val compactMemory = memory.buildCompactContextWindow(current, maxFragments = 1)
        if (compactMemory.isNotBlank()) {
            append(compactMemory).append("\n")
        }

        val enrichment = buildEnrichmentContext(current)
        if (enrichment.isNotBlank()) {
            append(enrichment).append("\n")
        }

        append(MEMORY_RECOVERY_GUIDE)
    }.trim()

    /**
     * Capa 2: backend primero, índice local como respaldo.
     *
     * Solo se invoca cuando el LLM pide detalle con `recall_past_context`. El
     * borrado remoto aún no existe en el backend; el filtro local se documenta
     * como hueco conocido en ADR-0049.
     */
    suspend fun searchDeep(query: String): DeepContextResult {
        val userId = identity.userProfile.value.id
        val remote = runCatching { deepContext.search(userId, query) }.getOrNull()
        if (remote != null && remote.relevantExcerpts.isNotEmpty()) {
            return remote
        }
        return memory.searchDeepLocal(query)
    }

    /**
     * Bloque de enriquecimiento del perfil para el system prompt (#21).
     *
     * El backend ya calcula y sincroniza `bioAi`, `interestTags`, las rutinas
     * diarias y la memoria contextual de los contactos, pero nada de eso llegaba
     * al modelo: la ventana compacta tiene un presupuesto propio (<80 tokens) que
     * no debe crecer. Por eso se compone un bloque aparte, después de la memoria
     * compacta y antes de la guía de recuperación.
     *
     * Reglas:
     * - Solo LEE estado ya cargado (`identity.userProfile`, `memory.dailyRoutines`,
     *   `memory.relationalContacts`, `memory.tastes`): sin red, sin bloqueos.
     * - Es payload del prompt, no una frase para locutar; el LLM redacta.
     * - Presupuesto duro de [ENRICHMENT_MAX_WORDS] palabras para todo el bloque:
     *   las líneas entran por prioridad (bio, etiquetas, rutinas, contactos) y la
     *   que desborda se recorta o se descarta. Así el costo extra por turno queda
     *   acotado aunque el backend devuelva campos enormes.
     * - Un campo vacío omite su línea completa: sin etiquetas huecas y sin
     *   inventar nada.
     */
    private fun buildEnrichmentContext(profile: UserProfileData): String {
        // La ventana compacta ya muestra los 4 primeros gustos en "Intereses y
        // gustos"; repetirlos aquí sería pagar tokens dos veces por lo mismo.
        val compactTastes = memory.tastes.value
            .mapNotNull { it.trim().ifBlank { null } }
            .take(COMPACT_TASTE_LIMIT)
            .map { it.lowercase(Locale.ROOT) }
            .toSet()

        val bio = profile.bioAi.trim().take(BIO_MAX_CHARS).trim()
        val tags = profile.interestTags
            .mapNotNull { it.trim().ifBlank { null } }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .filter { it.lowercase(Locale.ROOT) !in compactTastes }
            .take(TAG_MAX_ITEMS)
            .joinToString(", ") { takeWords(it, TAG_MAX_WORDS) }
        val routines = memory.dailyRoutines.value
            .filter { it.isActive && it.routineName.isNotBlank() }
            .sortedByDescending { it.confidenceScore }
            .take(ROUTINE_MAX_ITEMS)
            .joinToString("; ") { routine ->
                val whenLabel = routine.typicalTimeStr?.trim()?.ifBlank { null }
                    ?: routine.timeAnchor.trim()
                "$whenLabel ${takeWords(routine.routineName, ROUTINE_NAME_MAX_WORDS)}".trim()
            }
        val contacts = memory.relationalContacts.value
            .mapNotNull { contact ->
                contact.contextualMemory?.trim()?.ifBlank { null }?.let { contact to it }
            }
            .sortedByDescending { it.first.closenessScore }
            .take(CONTACT_MAX_ITEMS)
            .joinToString("; ") { (contact, note) ->
                "${contact.contactName.trim()}: ${note.take(CONTACT_NOTE_MAX_CHARS)}"
            }

        val candidateLines = listOfNotNull(
            bio.ifBlank { null }?.let { "BIO:" to it },
            tags.ifBlank { null }?.let { "ETIQUETAS:" to it },
            routines.ifBlank { null }?.let { "RUTINAS:" to it },
            contacts.ifBlank { null }?.let { "CONTACTOS:" to it }
        )
        if (candidateLines.isEmpty()) return ""

        var budget = ENRICHMENT_MAX_WORDS - wordCount(ENRICHMENT_HEADER)
        val kept = ArrayList<String>(candidateLines.size)
        for ((label, body) in candidateLines) {
            val labelWords = wordCount(label)
            if (budget <= labelWords) continue
            val line = "$label $body"
            if (wordCount(line) <= budget) {
                kept += line
                budget -= wordCount(line)
                continue
            }
            val room = budget - labelWords
            if (room < LINE_MIN_WORDS) continue
            val trimmed = takeWords(body, room)
            if (trimmed.isBlank()) continue
            kept += "$label $trimmed"
            budget -= labelWords + wordCount(trimmed)
        }
        if (kept.isEmpty()) return ""

        return (listOf(ENRICHMENT_HEADER) + kept).joinToString("\n")
    }

    /**
     * Bloque de interacciones recientes (#46 unidad 3a).
     *
     * Al prompt llegan dos mensajes de historial (`GroqDialogClient.takeLast(2)`),
     * así que sin este bloque no hay secuencia que razonar: tres «¿qué hora es?»
     * seguidos se ven como uno solo, y un «prender» repetido es ruido. Los
     * intervalos y el conteo llegan restados desde la ledger —el modelo no mide
     * tiempo ni cuenta— y las etiquetas son payload del system prompt, texto que
     * el modelo lee, nunca una frase para locutar.
     *
     * No hay umbrales de comportamiento aquí: se informa la ráfaga y el modelo
     * decide si le dice algo a la persona o no.
     */
    private fun buildInteractionBlock(): String {
        val ledger = interactions ?: return ""
        val facts = ledger.recentWithAges()
        if (facts.isEmpty()) return ""

        val lines = ArrayList<String>(2)
        val kept = ArrayList<String>(INTERACTION_MAX_ITEMS)
        var used = wordCount(INTERACTION_HEADER)
        for (fact in facts.asReversed()) {
            val line = "hace ${fact.secondsAgo} s '${fact.what}' [${originLabel(fact.origin)}]"
            val cost = wordCount(line) + SEPARATOR_WORDS
            if (used + cost > INTERACTION_MAX_WORDS) break
            used += cost
            kept += line
            if (kept.size == INTERACTION_MAX_ITEMS) break
        }
        if (kept.isNotEmpty()) {
            lines += "$INTERACTION_HEADER ${kept.joinToString("; ")}"
        }

        ledger.repeatRun()?.let { run ->
            lines += "$REPEAT_HEADER '${run.what}' ${run.times} veces en ${run.spanSeconds} s."
        }
        return lines.joinToString("\n")
    }

    private fun originLabel(origin: InteractionOrigin): String = when (origin) {
        InteractionOrigin.FAST_PATH -> "rapido"
        InteractionOrigin.MODEL_TOOL -> "herramienta"
        InteractionOrigin.MODEL_TURN -> "modelo"
    }

    private fun buildTemporalContext(): String {
        val now = clock()
        val hour = now.get(Calendar.HOUR_OF_DAY)
        val minute = now.get(Calendar.MINUTE)
        val timeFormatted = String.format(Locale.US, "%02d:%02d", hour, minute)
        val dayOfWeek = when (now.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "Lunes"
            Calendar.TUESDAY -> "Martes"
            Calendar.WEDNESDAY -> "Miércoles"
            Calendar.THURSDAY -> "Jueves"
            Calendar.FRIDAY -> "Viernes"
            Calendar.SATURDAY -> "Sábado"
            else -> "Domingo"
        }
        val dayOfMonth = now.get(Calendar.DAY_OF_MONTH)
        val month = when (now.get(Calendar.MONTH)) {
            0 -> "Enero"; 1 -> "Febrero"; 2 -> "Marzo"; 3 -> "Abril"; 4 -> "Mayo"; 5 -> "Junio"
            6 -> "Julio"; 7 -> "Agosto"; 8 -> "Septiembre"; 9 -> "Octubre"; 10 -> "Noviembre"; else -> "Diciembre"
        }
        val year = now.get(Calendar.YEAR)
        val (period, greeting) = when (hour) {
            in 6..11 -> "Mañana" to "Buenos días"
            in 12..19 -> "Tarde" to "Buenas tardes"
            else -> "Noche" to "Buenas noches"
        }
        return "HORA ACTUAL: $timeFormatted hrs ($period, saludo: '$greeting'). " +
            "Hoy es $dayOfWeek, $dayOfMonth de $month de $year."
    }

    private companion object {
        /** Presupuesto del bloque de interacciones: cota propia, no pide prestado al de 60 (#21). */
        const val INTERACTION_HEADER = "INTERACCIONES RECIENTES:"
        const val REPEAT_HEADER = "PEDIDO REPETIDO:"
        const val INTERACTION_MAX_WORDS = 30
        const val INTERACTION_MAX_ITEMS = 5

        /** Palabras que gasta el `"; "` entre líneas de una misma lista. */
        const val SEPARATOR_WORDS = 1

        /** Presupuesto duro del bloque de enriquecimiento (#21): costo extra por turno. */
        const val ENRICHMENT_MAX_WORDS = 60
        const val ENRICHMENT_HEADER = "PERFIL ENRIQUECIDO:"

        const val BIO_MAX_CHARS = 140
        const val TAG_MAX_ITEMS = 5
        const val TAG_MAX_WORDS = 3
        const val ROUTINE_MAX_ITEMS = 2
        const val ROUTINE_NAME_MAX_WORDS = 4
        const val CONTACT_MAX_ITEMS = 2
        const val CONTACT_NOTE_MAX_CHARS = 80

        /** Espejo del `take(4)` de gustos en `buildCompactContextWindow`. */
        const val COMPACT_TASTE_LIMIT = 4

        /** Por debajo de esto una línea no aporta nada y se descarta entera. */
        const val LINE_MIN_WORDS = 4

        val WHITESPACE = Regex("\\s+")

        private fun wordCount(text: String): Int =
            if (text.isBlank()) 0 else text.trim().split(WHITESPACE).size

        private fun takeWords(text: String, limit: Int): String =
            text.trim().split(WHITESPACE).filter { it.isNotBlank() }.take(limit).joinToString(" ")

        /**
         * Política de recuperación (ADR-0049). Es una guía del system prompt, no
         * una frase enlatada: describe cuándo buscar y qué hacer si no hay
         * evidencia. `recall_past_context` apunta aquí en una sola línea para
         * no duplicar la lista.
         */
        val MEMORY_RECOVERY_GUIDE = """
            === POLÍTICA DE RECUPERACIÓN DE MEMORIA ===
            Busca antes de afirmar. Invoca 'recall_past_context' cuando:
            1. La pregunta quede abierta o inconclusa y el contexto no traiga evidencia.
            2. Falte un detalle que el usuario espera que recuerdes (nombre, fecha, lugar, dosis, receta).
            3. Estés por afirmar, insinuar o sugerir algo sobre el pasado.
            4. El usuario corrija o dude de algo que dijiste.
            5. Haya una laguna o pida precisión sobre una charla anterior.
            Si `context_status` es `fallback` (o `synthesis_engine` es `deterministic`) los datos
            son reales pero nadie los interpretó: cita solo lo explícito y no presentes como
            relación lo que el registro no afirma. Si `information_gaps` trae algo, di qué falta.
            Si la búsqueda no devuelve evidencia, dilo con honestidad; nunca inventes.
        """.trimIndent()
    }
}
