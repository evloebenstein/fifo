package com.fifo.voicepipeline.data.model

/**
 * Un turno de diálogo: o el modelo redactó, o el camino no estaba disponible.
 * El fallo viaja como tipo; ningún consumidor lo adivina por el texto.
 */
sealed interface DialogTurn {

    data class Spoken(val text: String) : DialogTurn

    data class Unavailable(val reason: Reason) : DialogTurn {
        /** Único texto estático del camino de diálogo, y solo cuando el modelo no redactó. */
        fun fallbackSpeech(): String = when (reason) {
            Reason.NO_API_KEY ->
                "Todavía no tengo configurada la clave del motor de voz. Puede agregarla en su perfil."
            Reason.RATE_LIMITED ->
                "El motor de voz está atendiendo muchas consultas. Pregúnteme otra vez en unos segundos."
            else ->
                "No pude conectarme con el motor de voz. Volvamos a intentarlo en un momento."
        }
    }

    enum class Reason {
        NO_API_KEY,
        RATE_LIMITED,
        SERVICE_ERROR,
        EMPTY_RESPONSE,
        NETWORK,
        TIMEOUT
    }
}