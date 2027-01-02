package com.fifo.voicepipeline.network

import com.fifo.voicepipeline.data.model.DialogTurn
import com.fifo.voicepipeline.location.NavigationNotice
import com.fifo.voicepipeline.location.NavigationNoticeKind
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El fallo del camino de diálogo viaja tipado (issue #46, unidad 2).
 *
 * Antes, saber si Fifo no pudo responder dependía de que la respuesta empezara con
 * «Disculpe». Aquí se prueba el contrato nuevo: el estado sin salida llega como
 * `Unavailable(razón)`, el historial no acumula turnos huérfanos y la única frase
 * armada vive en el propio estado de fallo.
 */
class DialogFailureTypingTest {

    private fun clientWithoutKey() = GroqDialogClient(
        apiKeyProvider = { "" },
        conversationContext = { null },
        androidContext = { null },
        navigationManager = { null },
        identityProvider = { null },
        memoryProvider = { null }
    )

    private fun notice() = NavigationNotice(
        kind = NavigationNoticeKind.APPROACHING_100M,
        destinationName = "la farmacia",
        destinationAddress = "Av. Libertador 123",
        streetName = "calle Los Aromos",
        distanceMeters = 100,
        blocks = 1,
        walkingMinutes = 2,
        relativeInstruction = "siga derecho",
        cardinalDirection = "norte",
        isFacingTarget = true,
        turnDegrees = 8
    )

    @Test
    fun `sin clave el turno llega como estado, no como frase`() = runTest {
        val turn = clientWithoutKey().chat("Fifo, ¿qué hora es?")
        assertTrue(
            "El fallo volvió como texto: alguien volvió a decidir por palabras. Resultado: $turn",
            turn is DialogTurn.Unavailable,
        )
        assertEquals(DialogTurn.Reason.NO_API_KEY, (turn as DialogTurn.Unavailable).reason)
    }

    @Test
    fun `sin clave la reanudacion tambien llega como estado`() = runTest {
        val turn = clientWithoutKey().generateNaturalResumption("Había una vez un pueblo muy hermoso.")
        assertTrue(
            "La reanudación sin modelo volvió a entregar una frase armada, así el llamador no " +
                "puede retomar la frase interrumpida. Resultado: $turn",
            turn is DialogTurn.Unavailable,
        )
        assertEquals(DialogTurn.Reason.NO_API_KEY, (turn as DialogTurn.Unavailable).reason)
    }

    @Test
    fun `un turno sin salida no deja la pregunta huérfana en el historial`() = runTest {
        val client = clientWithoutKey()
        client.chat("Fifo, ¿qué hora es?")
        client.chat("Fifo, ¿cuánto falta?")
        assertFalse(
            "Los turnos fallidos se acumulan en el historial y empujan el 429 que intentaban evitar.",
            client.hasRecentConversation(),
        )
    }

    @Test
    fun `un turno redactado si queda en el historial`() = runTest {
        val client = clientWithoutKey()
        assertFalse(client.hasRecentConversation())
        client.recordTurn("¿qué hora es?", "Son las cinco de la tarde.")
        assertTrue(
            "Si un turno hablado tampoco queda registrado, el rollback de los fallidos borra la conversación entera.",
            client.hasRecentConversation(),
        )
    }

    @Test
    fun `cada estado sin salida tiene locucion de respaldo`() {
        val spoken = DialogTurn.Reason.entries.associateWith {
            DialogTurn.Unavailable(it).fallbackSpeech()
        }
        spoken.forEach { (reason, text) ->
            assertTrue("$reason quedó sin locución de respaldo", text.isNotBlank())
        }
    }

    @Test
    fun `la respaldo distingue lo accionable de lo transitorio`() {
        fun speech(reason: DialogTurn.Reason) = DialogTurn.Unavailable(reason).fallbackSpeech()
        assertNotEquals(speech(DialogTurn.Reason.NO_API_KEY), speech(DialogTurn.Reason.RATE_LIMITED))
        val distintas = DialogTurn.Reason.entries.map { speech(it) }.distinct().size
        assertEquals(
            "Seis estados no pueden sonar a seis frases distintas ni a una sola: " +
                "la clave faltante y la cuota agotada tienen la suya, el resto comparte una.",
            3,
            distintas,
        )
        assertEquals(speech(DialogTurn.Reason.NETWORK), speech(DialogTurn.Reason.TIMEOUT))
        assertEquals(speech(DialogTurn.Reason.SERVICE_ERROR), speech(DialogTurn.Reason.EMPTY_RESPONSE))
    }

    @Test
    fun `el aviso de navegacion prefiere silencio a inventar cuando no hay modelo`() = runTest {
        assertNull(clientWithoutKey().narrateNavigationNotice(notice()))
    }

    @Test
    fun `la ideacion no inventa candidatos cuando no hay modelo`() = runTest {
        assertNull(clientWithoutKey().proposeProactiveIdeas("perfil y rutinas del día"))
    }
}
