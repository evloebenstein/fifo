package com.fifo.voicepipeline.proactive

/**
 * Costura hacia el modelo que propone las ideas del día (issue #23).
 *
 * El contrato devuelve texto crudo porque la interpretación es dominio del
 * runner: un módulo de datos nunca confía en la forma de lo que dice la nube. El
 * adapter de producción habla con Groq; las pruebas JVM inyectan un doble.
 */
interface ProactiveIdeaPort {

    /**
     * Propone candidatos a partir de [cappedContext] (la ventana ya recortada por
     * la política). `null` significa "no hubo respuesta útil": el fallback honesto
     * es el silencio, no una frase inventada.
     */
    suspend fun proposeIdeaCandidates(cappedContext: String): String?
}
