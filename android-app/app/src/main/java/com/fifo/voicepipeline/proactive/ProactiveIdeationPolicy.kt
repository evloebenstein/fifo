package com.fifo.voicepipeline.proactive

import com.fifo.voicepipeline.data.model.FifoReminderItem
import com.fifo.voicepipeline.data.model.ProactiveIdea
import com.fifo.voicepipeline.data.model.ProactiveIdeaCandidate
import com.fifo.voicepipeline.pipeline.session.UtterancePolicy
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * Política pura del paso diario de ideación (issue #23).
 *
 * Vive separada del worker y del almacén porque sus tres promesas —cadencia,
 * caducidad e invalidez— son decisiones de dominio, no de Android: el mismo
 * código juzga en JVM y en el teléfono. No redacta nada: solo decide qué
 * candidatos merecen guardarse y cuáles siguen siendo ciertos al entregarlos.
 */
object ProactiveIdeationPolicy {

    /**
     * Ventana de frescura de la idea pendiente.
     *
     * Espejo del plazo de 6 h de la sesión de ruta (ADR-0041): la ideación corre
     * una vez al día y sus dos momentos de entrega (despertar e inicio de ruta)
     * ocurren dentro de la misma jornada de uso. Más allá de 6 h el contexto que
     * la generó ya pudo cambiar y una idea vieja dicha con certeza es peor que
     * ningún silencio.
     */
    const val IDEA_TTL_MILLIS: Long = 6L * 60L * 60L * 1000L

    /** Techo de candidatos por día: el modelo propone, la política recorta. */
    const val MAX_CANDIDATES = 3

    /**
     * Presupuesto del input del paso diario (#23).
     *
     * El bloque de enriquecimiento de #21 cuesta 60 palabras por turno; la
     * reflexión diaria no puede duplicar en un solo disparo lo que el turno
     * conversacional paga fraccionado. 150 palabras acotan la ventana que se
     * entrega al modelo aunque `buildContextWindow()` crezca.
     */
    const val IDEATION_INPUT_MAX_WORDS = 150

    /** Una propuesta de una frase: más larga ya no es un susurro, es un sermón. */
    const val CANDIDATE_MAX_WORDS = 26

    /**
     * Intentos de llamada al modelo por día: **exactamente una**.
     *
     * El presupuesto declarado del feature (#23) es un Groq call diario y el
     * usuario es sensible a costo: un reintento por fallo sería un segundo cobro
     * el mismo día. Por eso el techo no es una convención del worker sino una
     * puerta en [ProactiveIdeationRunner], antes de tocar el puerto y persistida
     * en disco, de modo que sobrevive a Doze, a reinicios y a varias pasadas del
     * programador. Alcanzado el techo, el día se da por cerrado en silencio.
     */
    const val MAX_ATTEMPTS_PER_DAY = 1

    const val KIND_REMINDER = "reminder"
    const val KIND_ROUTE = "route"
    const val KIND_GENERAL = "general"

    private val WHITESPACE = Regex("\\s+")

    /** Clave de día local (yyyy-MM-dd): la misma hasta la medianoche real. */
    fun dayKeyOf(millis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toString()

    /**
     * `true` cuando la idea ya no puede decirse como si fuera de hoy. Compara
     * contra el reloj de la entrega, no contra el de la generación.
     */
    fun isExpired(idea: ProactiveIdea, nowMillis: Long): Boolean =
        nowMillis - idea.generatedAtMillis >= IDEA_TTL_MILLIS

    /** Recorta texto por palabras, sin cortar palabras a medias. */
    fun capWords(text: String, maxWords: Int): String =
        text.trim().split(WHITESPACE).filter { it.isNotBlank() }.take(maxWords).joinToString(" ")

    /**
     * Parsea la respuesta del modelo: acepta el arreglo JSON incluso envuelto en
     * texto o bloques de código, porque los modelos pequeños lo hacen. `null`
     * señala "no hubo estructura parseable", que el runner trata como fallo
     * (silencio), no como lista vacía.
     */
    fun parseCandidates(raw: String): List<ProactiveIdeaCandidate>? {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return try {
            val array = JsonParser.parseString(raw.substring(start, end + 1)).asJsonArray
            array.mapNotNull { element ->
                (element as? JsonObject)?.let { obj ->
                    ProactiveIdeaCandidate(
                        text = obj.stringOrNull("text").orEmpty(),
                        kind = obj.stringOrNull("kind").orEmpty(),
                        ref = obj.stringOrNull("ref").orEmpty()
                    )
                }
            }
        } catch (failure: Throwable) {
            null
        }
    }

    /**
     * Deja solo candidatos hablables: sin texto vacío, sin la palabra de
     * invocación (regla de eco del issue #23: lo que Fifo dice nunca debe volver
     * a despertar a Fifo como comando), recortados a una frase y a [MAX_CANDIDATES].
     */
    fun sanitize(candidates: List<ProactiveIdeaCandidate>): List<ProactiveIdeaCandidate> {
        val kept = ArrayList<ProactiveIdeaCandidate>(MAX_CANDIDATES)
        for (candidate in candidates) {
            if (kept.size >= MAX_CANDIDATES) break
            val text = capWords(candidate.text, CANDIDATE_MAX_WORDS)
            if (text.isBlank()) continue
            if (UtterancePolicy.isWakeWord(text)) continue
            val kind = candidate.kind.trim().lowercase(Locale.ROOT)
                .takeIf { it == KIND_REMINDER || it == KIND_ROUTE } ?: KIND_GENERAL
            kept += candidate.copy(
                text = text,
                kind = kind,
                ref = if (kind == KIND_GENERAL) "" else candidate.ref.trim()
            )
        }
        return kept
    }

    /**
     * Frescura de un candidato contra los hechos actuales del dispositivo.
     *
     * - `reminder`: vivo solo si el recordatorio sigue existiendo y sin marcar
     *   como hecho. Completado o borrado = la idea afirmó algo falso.
     * - `route`: vivo solo si esa ruta es exactamente la activa; una ruta que ya
     *   terminó no se acompaña.
     * - `general`: sin ancla verificable, depende solo de la caducidad.
     */
    fun isCandidateFresh(
        candidate: ProactiveIdeaCandidate,
        reminders: List<FifoReminderItem>,
        activeRouteName: String?
    ): Boolean = when (candidate.kind) {
        KIND_REMINDER -> {
            val ref = candidate.ref
            if (ref.isBlank()) false
            else reminders
                .firstOrNull { it.id == ref || it.title.equals(ref, ignoreCase = true) }
                ?.isCompleted == false
        }
        KIND_ROUTE -> {
            val ref = candidate.ref
            ref.isNotBlank() && activeRouteName?.equals(ref, ignoreCase = true) == true
        }
        else -> true
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString
}
