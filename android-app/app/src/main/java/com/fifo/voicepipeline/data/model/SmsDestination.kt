package com.fifo.voicepipeline.data.model

/**
 * Un destino posible de un SMS: a quién y a qué número.
 *
 * La skill resuelve candidatos en orden (lo que la persona dictó, el grafo
 * relacional, la libreta del teléfono) y se queda con el primero con número
 * usable. No hay último recurso: si ninguno lo tiene, no se manda nada.
 */
data class SmsDestination(val number: String, val name: String)