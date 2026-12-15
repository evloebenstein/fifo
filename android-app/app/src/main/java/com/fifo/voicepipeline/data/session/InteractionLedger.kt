package com.fifo.voicepipeline.data.session

/**
 * Cómo se resolvió una interacción. No es una clasificación de comportamiento:
 * describe el camino que el código ya tomó, no lo que la persona quiso decir.
 */
enum class InteractionOrigin {
    /** El router léxico ejecutó la acción sin pasar por el modelo. */
    FAST_PATH,

    /** El modelo invocó la herramienta. */
    MODEL_TOOL,

    /** El modelo compuso la respuesta sin ejecutar ninguna herramienta. */
    MODEL_TURN
}

/**
 * Un hecho de interacción: qué se hizo, por qué camino y en qué instante.
 *
 * [what] es payload crudo —el nombre de la skill, o las palabras de la persona
 * recortadas—, nunca una frase armada para locutar.
 */
data class Interaction(
    val what: String,
    val origin: InteractionOrigin,
    val atElapsedMs: Long
)

/**
 * Ristra acotada de las últimas interacciones, con reloj monótono.
 *
 * Existe porque el modelo no ve la secuencia: al prompt llegan dos mensajes de
 * historial y las acciones resueltas por el fast-path no se escribían en ningún
 * lado. Sin rastro, tres «¿qué hora es?» en doce segundos son indistinguibles
 * de uno solo, y un «prender» dicho cinco veces es ruido.
 *
 * Reglas que este archivo no puede romper:
 * - **Registra, no interpreta.** Aquí no hay listas de palabras ni umbrales que
 *   decidan si la persona está raro. Los contejos que produce son aritmética
 *   sobre su propia ristra; la inferencia la hace el modelo (issue #46).
 * - **Reloj monótono.** [clock] es `elapsedRealtime`-like: restar wall-clock
 *   convertiría un salto de NTP en una ráfaga inventada o en una pausa falsa.
 * - **No deduplica.** La repetición es justo la señal.
 * - Sin Android y sin persistencia: el registro vive mientras vive el proceso.
 *   Las marcas que sí necesitan sobrevivir al reinicio (la primera interacción del
 *   día) corresponden a #47.
 */
class InteractionLedger(
    private val clock: () -> Long,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val utteranceMaxChars: Int = DEFAULT_UTTERANCE_CHARS
) {
    private val lock = Any()
    private val ring = ArrayDeque<Interaction>()

    /**
     * Registra una acción ejecutada (fast-path o herramienta del modelo).
     *
     * La firma se arma aquí y no en el llamador: el registro es el dueño de la
     * forma de sus hechos. `what` sale como `skill[clave=valor]` usando solo
     * argumentos primitivos, sin listas de palabras — es etiqueta de registro, no
     * comprensión.
     */
    fun recordAction(
        skillName: String,
        origin: InteractionOrigin,
        args: Map<String, Any?> = emptyMap()
    ) {
        append(Interaction(what = actionLabel(skillName, args), origin = origin, atElapsedMs = clock()))
    }

    private fun actionLabel(skillName: String, args: Map<String, Any?>): String {
        val signature = args.entries
            .filter { (_, value) -> value is String || value is Number || value is Boolean }
            .take(MAX_ARGS_IN_LABEL)
            .joinToString(",") { (key, value) -> "$key=$value" }
        return if (signature.isBlank()) {
            skillName
        } else {
            "$skillName[$signature]".take(ACTION_MAX_CHARS)
        }
    }

    /** Registra lo que la persona dijo cuando no hubo herramienta de por medio. */
    fun recordUtterance(text: String, origin: InteractionOrigin = InteractionOrigin.MODEL_TURN) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        append(Interaction(what = trimmed.take(utteranceMaxChars), origin = origin, atElapsedMs = clock()))
    }

    /** Copia inmutable de la ristra, del más antiguo al más nuevo. */
    fun recent(): List<Interaction> = synchronized(lock) { ring.toList() }

    /**
     * Cuántas veces aparece en la ristra lo último que se pidió y cuántos segundos
     * abarca desde la primera hasta la última. Se reporta desde dos apariciones.
     *
     * Cuenta sobre toda la ristra, no sobre una secuencia estrictamente seguida:
     * una ráfaga de «¿qué hora es?» se entremezcla con la entrada de la
     * herramienta que la respondió, y exigir continuidad negaría el patrón justo
     * cuando existe. Dos peticiones a un segundo y dos separadas por cuarenta no
     * significan lo mismo: quien las pesa es el modelo con el intervalo delante.
     */
    fun repeatRun(): RepeatRun? {
        val snapshot = recent()
        if (snapshot.size < MIN_REPEAT) return null
        val last = snapshot.last()
        val positions = snapshot.indices.filter { snapshot[it].what == last.what }
        if (positions.size < MIN_REPEAT) return null
        val spanMs = last.atElapsedMs - snapshot[positions.first()].atElapsedMs
        return RepeatRun(
            what = last.what,
            times = positions.size,
            spanSeconds = (spanMs / 1000L).coerceAtLeast(0L)
        )
    }

    /**
     * La ristra con el intervalo ya restado. La aritmética vive aquí porque el
     * modelo no mide tiempo; la redacción del bloque vive en `ConversationContext`,
     * que es la única ventana.
     */
    fun recentWithAges(): List<InteractionFact> {
        val now = clock()
        return recent().map {
            InteractionFact(
                what = it.what,
                origin = it.origin,
                secondsAgo = ((now - it.atElapsedMs) / 1000L).coerceAtLeast(0L)
            )
        }
    }

    data class InteractionFact(
        val what: String,
        val origin: InteractionOrigin,
        val secondsAgo: Long
    )

    fun clear() {
        synchronized(lock) { ring.clear() }
    }

    private fun append(interaction: Interaction) {
        synchronized(lock) {
            ring.addLast(interaction)
            while (ring.size > capacity) ring.removeFirst()
        }
    }

    data class RepeatRun(val what: String, val times: Int, val spanSeconds: Long)

    companion object {
        const val DEFAULT_CAPACITY = 12
        const val DEFAULT_UTTERANCE_CHARS = 48

        /**
         * Las firmas de acción van más holgadas que las frases: un nombre de skill
         * con su argumento cortado a la mitad deja de ser etiqueta y pasa a ruido.
         */
        const val ACTION_MAX_CHARS = 64
        /** A partir de dos apariciones seguidas ya hay ristra que reportar. */
        const val MIN_REPEAT = 2

        /** Argumentos que entran en la firma: basta el estado que la describe. */
        const val MAX_ARGS_IN_LABEL = 2
    }
}
