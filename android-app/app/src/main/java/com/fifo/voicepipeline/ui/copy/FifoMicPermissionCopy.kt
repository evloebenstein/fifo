package com.fifo.voicepipeline.ui.copy

/**
 * Fuente única de verdad del texto del permiso de micrófono en segundo plano (issue #36).
 *
 * Antes de esta unidad, la misma instrucción vivía redactada de tres maneras distintas en
 * tres superficies (onboarding, `BackgroundMicGuideDialog` y la fila de Perfil). Para un
 * adulto mayor eso no es refuerzo: son tres instrucciones diferentes y termina abandonando.
 *
 * Reglas:
 * - el literal del ajuste (`Permitir siempre`) se escribe **una sola vez** aquí; las
 *   superficies componen su frase sobre estas constantes;
 * - [INSTRUCTION] es la única frase explicativa que se repite en pantalla; se muestra
 *   completa en el onboarding, que es donde corresponde;
 * - nada de esto se locuta: son cadenas **en pantalla**. Lo hablado lo escribe el LLM
 *   (AGENTS.md: prohibido agregar generadores de frases).
 *
 * `MicPermissionCopyContractTest` es la guardia de forma del fuente que falla si aparece
 * una segunda copia literal en una superficie.
 */
object FifoMicPermissionCopy {

    /** Nombre del ajuste tal como lo muestra Android. Único literal del repo. */
    const val PERMIT_ALWAYS: String = "Permitir siempre"

    /** Título corto de la superficie de micrófono continuo. */
    const val TITLE: String = "Micrófono continuo 24/7"

    /**
     * Instrucción autoritativa: qué hay que tocar y para qué. ≤12 palabras.
     */
    const val INSTRUCTION: String =
        "Para escucharte con la pantalla apagada, pon el micrófono en «$PERMIT_ALWAYS»."

    /** Aviso específico de Xiaomi / POCO, donde el sistema silencia el micrófono al salir. */
    const val XIAOMI_NOTICE: String =
        "En Xiaomi o POCO, activa también «Inicio automático»."

    /** Etiqueta de la acción: lleva a los ajustes de la app de Fifo. */
    const val OPEN_SETTINGS_ACTION: String = "Abrir ajustes de Fifo"
}
