package com.fifo.voicepipeline.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Prueba de verdad del saludo de Inicio (issue #19).
 *
 * El saludo es una costura pura: solo la palabra según la franja horaria, sin
 * frases de relleno ni el nombre (lo añade la pantalla). Fija los límites
 * 6–11 / 12–19 / resto para que el rediseño no reintroduzca copy inventado.
 */
class HomeGreetingTest {

    @Test
    fun earlyMorningIsNight() {
        assertEquals("Buenas noches", homeGreeting(0))
        assertEquals("Buenas noches", homeGreeting(3))
        assertEquals("Buenas noches", homeGreeting(5))
    }

    @Test
    fun morningBandIsSixToEleven() {
        assertEquals("Buenos días", homeGreeting(6))
        assertEquals("Buenos días", homeGreeting(8))
        assertEquals("Buenos días", homeGreeting(11))
    }

    @Test
    fun afternoonBandIsTwelveToNineteen() {
        assertEquals("Buenas tardes", homeGreeting(12))
        assertEquals("Buenas tardes", homeGreeting(15))
        assertEquals("Buenas tardes", homeGreeting(19))
    }

    @Test
    fun nightBandIsTwentyToTwentyThree() {
        assertEquals("Buenas noches", homeGreeting(20))
        assertEquals("Buenas noches", homeGreeting(22))
        assertEquals("Buenas noches", homeGreeting(23))
    }

    @Test
    fun greetingIsASingleWordWithoutFiller() {
        // Sin coma, sin nombre y sin la sub-frase de relleno eliminada en #19.
        for (hour in 0..23) {
            val greeting = homeGreeting(hour)
            assertEquals(
                "el saludo no debe traer relleno ni puntuación",
                greeting.trim(),
                greeting,
            )
            assertEquals(false, greeting.contains(","))
            assertEquals(false, greeting.contains("lindo"))
            assertEquals(false, greeting.contains("acompañar"))
        }
    }
}