package com.fifo.voicepipeline.skills

import com.fifo.voicepipeline.location.InMemoryLocationAdapter
import com.fifo.voicepipeline.ui.model.CurrentLocationInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * La búsqueda web sin tema (#46 5c).
 *
 * Solo se ejercita la rama que devuelve antes de tocar la red: sin tema no hay consulta
 * que hacer. Las otras ramas (clima, noticias, Wikipedia, DuckDuckGo) salen por OkHttp
 * contra servicios reales y el módulo de pruebas no tiene un transporte inyectable, así
 * que su contrato se cubre con la guarda de forma sobre el fuente, no acá.
 */
class WebSearchSkillTest {

    private val skill = WebSearchSkill(
        InMemoryLocationAdapter(
            fixedLocation = CurrentLocationInfo(
                latitude = -33.4172,
                longitude = -70.6088,
                address = "Av. Vitacura 2909",
                city = "Vitacura",
                isGpsActive = true
            )
        )
    )

    @Test
    fun `sin tema la busqueda devuelve el hecho y no una frase`() = runTest {
        val result = skill.execute(emptyMap())

        assertFalse(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("missing_search_query", result.data["error"])
    }

    @Test
    fun `un tema en blanco tampoco es un tema`() = runTest {
        val result = skill.execute(mapOf("query" to "   ", "search_type" to "news"))

        assertFalse(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("missing_search_query", result.data["error"])
    }
}