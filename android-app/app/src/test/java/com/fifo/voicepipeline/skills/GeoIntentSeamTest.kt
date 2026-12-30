package com.fifo.voicepipeline.skills

import android.location.Location
import com.fifo.voicepipeline.location.FifoNavigationManager
import com.fifo.voicepipeline.location.FifoOrientationHelper
import com.fifo.voicepipeline.location.InMemoryLocationAdapter
import com.fifo.voicepipeline.location.NearbyPlaceMatch
import com.fifo.voicepipeline.location.SpokenRouteGuidance
import com.fifo.voicepipeline.network.ToolPayloadFilter
import com.fifo.voicepipeline.ui.model.CurrentLocationInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * GeoIntentSeam unit tests (ADR-0007).
 *
 * Verifies the navigation state machine and skill flow WITHOUT any Android
 * framework dependency — no Context, no LocationManager, no Geocoder.
 * All hardware is replaced by [InMemoryLocationAdapter].
 */
class GeoIntentSeamTest {

    // ── Fixtures ──────────────────────────────────────────────────────────

    private val vitacuraLocation = CurrentLocationInfo(
        latitude = -33.4172,
        longitude = -70.6088,
        address = "Av. Vitacura 2909",
        city = "Vitacura",
        isGpsActive = true
    )

    private val oxxoNearby = NearbyPlaceMatch(
        name = "OXXO Manquehue",
        road = "Manquehue Norte",
        houseNumber = "1234",
        neighbourhood = "",
        suburb = "Vitacura",
        city = "Vitacura",
        latitude = -33.4155,
        longitude = -70.6070,
        distanceMeters = 230,
        bearing = 15f,
        cardinalDirection = "hacia el norte",
        walkingMinutes = 3,
        drivingMinutes = 1,
        blocks = 2,
        fullAddressText = "Manquehue Norte 1234, Vitacura",
        turnDegrees = 12,
        isFacingTarget = true,
        relativeDirection = "continúa recto"
    )

    private lateinit var locationAdapter: InMemoryLocationAdapter
    private lateinit var navManager: FifoNavigationManager

    @Before
    fun setUp() {
        locationAdapter = InMemoryLocationAdapter(
            fixedLocation = vitacuraLocation,
            nearbyPlacesResult = listOf(oxxoNearby)
        )
        // No LocationManager in JVM tests → pass null provider
        navManager = FifoNavigationManager(
            locationAdapter = locationAdapter,
            locationManagerProvider = { null }
        )
    }

    // ── NavigationManager state machine ───────────────────────────────────

    @Test
    fun `startNavigation sets activeRoute and isNavigating`() {
        navManager.startNavigation(
            name = "OXXO Manquehue",
            latitude = oxxoNearby.latitude,
            longitude = oxxoNearby.longitude,
            fullAddress = oxxoNearby.fullAddressText,
            road = oxxoNearby.road
        )
        assertTrue(navManager.isNavigating)
        assertEquals("OXXO Manquehue", navManager.activeRoute?.name)
    }

    @Test
    fun `stopNavigation clears activeRoute`() {
        navManager.startNavigation("A", 0.0, 0.0, "Addr", "Road")
        navManager.stopNavigation()
        assertFalse(navManager.isNavigating)
        assertNull(navManager.activeRoute)
    }

    @Test
    fun `setPendingDestination stores place for confirmation`() {
        navManager.setPendingDestination(oxxoNearby)
        assertNotNull(navManager.pendingDestination)
        assertEquals("OXXO Manquehue", navManager.pendingDestination?.name)
    }

    @Test
    fun `confirmPendingDestination starts navigation and clears pending`() {
        navManager.setPendingDestination(oxxoNearby)
        val active = navManager.confirmPendingDestination()
        assertNotNull(active)
        assertEquals("OXXO Manquehue", active?.name)
        assertNull(navManager.pendingDestination)
        assertTrue(navManager.isNavigating)
    }

    @Test
    fun `confirmPendingDestination returns null when no pending`() {
        val result = navManager.confirmPendingDestination()
        assertNull(result)
    }

    @Test
    fun `getGuidanceReport returns null when not navigating`() {
        assertNull(navManager.getGuidanceReport(vitacuraLocation))
    }

    @Test
    fun `getGuidanceReport returns report when navigating`() {
        navManager.startNavigation(
            name = "OXXO Manquehue",
            latitude = oxxoNearby.latitude,
            longitude = oxxoNearby.longitude,
            fullAddress = oxxoNearby.fullAddressText,
            road = oxxoNearby.road
        )
        val report = navManager.getGuidanceReport(vitacuraLocation)
        assertNotNull(report)
        assertEquals("OXXO Manquehue", report?.destinationName)
        assertTrue((report?.distanceMeters ?: 0) > 0)
    }

    @Test
    fun `simulateLocationTick stops navigation on arrival within 25m`() {
        navManager.startNavigation(
            name = "OXXO Manquehue",
            latitude = vitacuraLocation.latitude,   // same coords → 0m distance
            longitude = vitacuraLocation.longitude,
            fullAddress = oxxoNearby.fullAddressText,
            road = oxxoNearby.road
        )

        val arrivalLocation = Location("test").apply {
            latitude = vitacuraLocation.latitude
            longitude = vitacuraLocation.longitude
            speed = 1.2f
        }
        navManager.simulateLocationTick(arrivalLocation)

        // The state machine must stop navigation synchronously on arrival.
        // Note: onAutonomousGuidance fires via Handler.post() which is a no-op
        // in pure JVM tests — speech delivery is tested at the integration level.
        assertFalse("Navigation must stop automatically on arrival", navManager.isNavigating)
        assertNull("Active route must be cleared on arrival", navManager.activeRoute)
    }

    // ── MapsSkill through the seam ────────────────────────────────────────

    @Test
    fun `MapsSkill returns closest OXXO spoken feedback`() = runTest {
        val skill = MapsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(
            mapOf("place_type" to "oxxo", "open_screen_map" to false)
        )

        assertTrue(result.success)
        assertTrue(result.spokenFeedback.contains("OXXO", ignoreCase = true))
        assertTrue(result.spokenFeedback.contains("230m", ignoreCase = true))
    }

    @Test
    fun `MapsSkill sets pending destination after search`() = runTest {
        val skill = MapsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        skill.execute(mapOf("place_type" to "oxxo"))

        assertNotNull(navManager.pendingDestination)
        assertEquals("OXXO Manquehue", navManager.pendingDestination?.name)
    }

    @Test
    fun `MapsSkill does NOT open map intent when openScreen is false`() = runTest {
        var intentLaunched = false
        val skill = MapsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager,
            intentLauncher = { intentLaunched = true }
        )

        skill.execute(mapOf("place_type" to "oxxo", "open_screen_map" to false))

        assertFalse("Intent must not be launched in voice-only mode", intentLaunched)
    }

    @Test
    fun `MapsSkill launches map intent when openScreen is true`() = runTest {
        var intentLaunched = false
        val skill = MapsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager,
            intentLauncher = { intentLaunched = true }
        )

        skill.execute(mapOf("place_type" to "oxxo", "open_screen_map" to true))

        assertTrue("Intent must be launched when openScreen=true", intentLaunched)
    }

    // ── NavigationDirectionsSkill confirmation flow ───────────────────────

    @Test
    fun `NavigationDirectionsSkill confirms pending destination on affirmative`() = runTest {
        // Set up pending destination first (as MapsSkill would do)
        navManager.setPendingDestination(oxxoNearby)

        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("destination" to "sí"))

        assertTrue(result.success)
        assertTrue(navManager.isNavigating)
        assertTrue(result.spokenFeedback.contains("OXXO", ignoreCase = true))
    }

    @Test
    fun `NavigationDirectionsSkill asks for destination when none given`() = runTest {
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("destination" to "algun lado"))

        assertFalse(result.success)
        assertTrue(result.data["needs_destination"] == true)
        // La pregunta la redacta el modelo: la habilidad entrega el hecho (#46 5c).
        assertEquals("", result.spokenFeedback)
        assertEquals("missing_destination", result.data["error"])
        assertFalse("Sin destino no arranca ninguna ruta", navManager.isNavigating)
    }

    @Test
    fun `NavigationDirectionsSkill preserves adapter guidance for a named destination`() = runTest {
        val expectedRoute = SpokenRouteGuidance(
            destination = "Consultorio Dra. Rojas",
            distanceMeters = 1850,
            walkingMinutes = 25,
            drivingMinutes = 5,
            cardinalDirection = "hacia el nororiente",
            turnDegrees = 48,
            isFacingTarget = false,
            relativeDirection = "gire levemente a la derecha",
            spokenGuidance = "El consultorio queda a 1.9 kilómetros.",
            destinationLat = -33.4050,
            destinationLon = -70.5800
        )
        locationAdapter.spokenRouteGuidanceResult = expectedRoute
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("destination" to "Consultorio Dra. Rojas"))

        assertTrue(result.success)
        assertEquals(expectedRoute.distanceMeters, result.data["distance_meters"])
        assertEquals(expectedRoute.walkingMinutes, result.data["walking_minutes"])
        assertEquals(expectedRoute.destinationLat, navManager.activeRoute?.latitude)
        assertEquals(expectedRoute.destinationLon, navManager.activeRoute?.longitude)
    }

    // ── El mapa que no abrió no se anuncia (#46 5g) ───────────────────────

    private fun routeGuidanceFixture() = SpokenRouteGuidance(
        destination = "Consultorio Dra. Rojas",
        distanceMeters = 1850,
        walkingMinutes = 25,
        drivingMinutes = 5,
        cardinalDirection = "hacia el nororiente",
        turnDegrees = 48,
        isFacingTarget = false,
        relativeDirection = "gire levemente a la derecha",
        spokenGuidance = "El consultorio queda a 1.9 kilómetros.",
        destinationLat = -33.4050,
        destinationLon = -70.5800
    )

    @Suppress("UNCHECKED_CAST")
    private fun modelFacts(result: SkillResult): Map<String, Any?> =
        ToolPayloadFilter.toolPayload(result)["data"] as Map<String, Any?>

    @Test
    fun `NavigationDirectionsSkill no anuncia una ruta abierta cuando el mapa no abrio`() = runTest {
        locationAdapter.spokenRouteGuidanceResult = routeGuidanceFixture()
        locationAdapter.externalNavigationResult = Pair(false, "Error al abrir la aplicación de mapas")
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(
            mapOf("destination" to "Consultorio Dra. Rojas", "open_screen_map" to true)
        )
        val facts = modelFacts(result)

        assertFalse("el mapa no abrió: el éxito no puede ser true", result.success)
        assertEquals(
            "la frase de respaldo anunciaba una ruta abierta que no existe",
            "",
            ToolPayloadFilter.toolPayload(result)["fallback_phrase"]
        )
        assertEquals(false, facts["screen_opened"])
        assertEquals("map_app_unavailable", facts["error"])
        assertTrue(
            "el fallo no tiene razón que narrar",
            (facts["detail"] as String).isNotBlank()
        )
        assertFalse(
            "el puerto devuelve una oración cuando falla, no un nombre de app: $facts",
            "app_used" in facts
        )
        assertEquals(
            "la guía sigue siendo cierta y el modelo la necesita para responder",
            1850,
            facts["distance_meters"]
        )
    }

    @Test
    fun `NavigationDirectionsSkill no anuncia la pantalla al confirmar un destino pendiente`() = runTest {
        navManager.setPendingDestination(oxxoNearby)
        locationAdapter.externalNavigationResult = Pair(false, "Error al abrir la aplicación de mapas")
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("destination" to "sí", "open_screen_map" to true))
        val facts = modelFacts(result)

        assertFalse(result.success)
        assertEquals("", ToolPayloadFilter.toolPayload(result)["fallback_phrase"])
        assertEquals(false, facts["screen_opened"])
        assertEquals("map_app_unavailable", facts["error"])
        assertFalse("app_used" in facts)
        assertEquals(
            "el mapa no abrió, pero el rumbo sigue siendo cierto y el modelo lo necesita",
            0,
            facts["turn_degrees"]
        )
    }

    @Test
    fun `NavigationDirectionsSkill no anuncia la pantalla al buscar un local`() = runTest {
        locationAdapter.externalNavigationResult = Pair(false, "Error al abrir la aplicación de mapas")
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("destination" to "oxxo", "open_screen_map" to true))
        val facts = modelFacts(result)

        assertFalse(result.success)
        assertEquals("", ToolPayloadFilter.toolPayload(result)["fallback_phrase"])
        assertEquals(false, facts["screen_opened"])
        assertEquals("map_app_unavailable", facts["error"])
        assertFalse("app_used" in facts)
        assertEquals("Manquehue Norte 1234, Vitacura", facts["destination"])
        assertEquals(12, facts["turn_degrees"])
        assertEquals("hacia el norte", facts["cardinal_direction"])
    }

    @Test
    fun `NavigationDirectionsSkill publica la app y la pantalla cuando el mapa si abrio`() = runTest {
        locationAdapter.spokenRouteGuidanceResult = routeGuidanceFixture()
        locationAdapter.externalNavigationResult = Pair(true, "Google Maps")
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(
            mapOf("destination" to "Consultorio Dra. Rojas", "open_screen_map" to true)
        )
        val facts = modelFacts(result)

        assertTrue(result.success)
        assertEquals(true, facts["screen_opened"])
        assertEquals("Google Maps", facts["app_used"])
        assertFalse("un éxito no lleva razón de fallo", "error" in facts)
        assertEquals(48, facts["turn_degrees"])
        assertEquals(false, facts["facing_target"])
    }

    @Test
    fun `MapsSkill publica lo que paso con la pantalla y no lo que se pidio`() = runTest {
        val skill = MapsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager,
            intentLauncher = { throw IllegalStateException("sin app de mapas") }
        )

        val result = skill.execute(mapOf("place_type" to "oxxo", "open_screen_map" to true))
        val facts = modelFacts(result)

        assertEquals(
            "screen_opened publicaba el parámetro open_screen_map, no el resultado del intent",
            false,
            facts["screen_opened"]
        )
        assertEquals("map_app_unavailable", facts["error"])
        assertTrue("la búsqueda sí encontró el local", result.success)
    }

    @Test
    fun `MapsSkill no anuncia una busqueda abierta cuando no hay resultados ni mapa`() = runTest {
        locationAdapter.nearbyPlacesResult = emptyList()
        val skill = MapsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager,
            intentLauncher = { throw IllegalStateException("sin app de mapas") }
        )

        val result = skill.execute(mapOf("place_type" to "oxxo", "open_screen_map" to true))

        assertEquals(
            "la frase decía «abierta en el mapa» con el mapa sin abrir",
            "",
            ToolPayloadFilter.toolPayload(result)["fallback_phrase"]
        )
        assertEquals(false, modelFacts(result)["screen_opened"])
    }

    // ── El rumbo es un número, no una oración (#46 5h) ────────────────────

    @Test
    fun `NavigationDirectionsSkill publica el giro al confirmar un destino pendiente`() = runTest {
        navManager.setPendingDestination(oxxoNearby)
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("destination" to "sí"))
        val facts = modelFacts(result)

        // Sin brújula ni GPS en el JVM el rumbo calculado es cero: el teléfono apunta al destino.
        assertEquals(0, facts["turn_degrees"])
        assertEquals(true, facts["facing_target"])
        assertEquals("hacia el norte", facts["cardinal_direction"])

        val respaldo = FifoOrientationHelper.getRelativeTurnInstruction(0f, 0f).instruction
        assertTrue(
            "la oración de respaldo tiene que seguir existiendo para el modo sin modelo",
            (ToolPayloadFilter.toolPayload(result)["fallback_phrase"] as String).contains(respaldo)
        )
        assertFalse(
            "la oración viajó como dato y el modelo la repite en vez de componer el giro: $facts",
            facts.containsValue(respaldo)
        )
    }

    @Test
    fun `NavigationDirectionsSkill publica el giro del local encontrado`() = runTest {
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("destination" to "oxxo"))
        val facts = modelFacts(result)

        assertEquals(12, facts["turn_degrees"])
        assertEquals(true, facts["facing_target"])
        assertEquals("hacia el norte", facts["cardinal_direction"])
        assertFalse(
            "la oración del local volvió al payload: $facts",
            facts.containsValue(oxxoNearby.relativeDirection)
        )
    }

    @Test
    fun `NavigationDirectionsSkill publica el giro de la ruta hablada`() = runTest {
        locationAdapter.spokenRouteGuidanceResult = routeGuidanceFixture()
        val skill = NavigationDirectionsSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("destination" to "Consultorio Dra. Rojas"))
        val facts = modelFacts(result)

        assertEquals(48, facts["turn_degrees"])
        assertEquals(false, facts["facing_target"])
        assertEquals("hacia el nororiente", facts["cardinal_direction"])
        assertFalse(
            "la indicación relativa se publicó como oración en vez de número: $facts",
            facts.containsValue("gire levemente a la derecha")
        )
    }

    @Test
    fun `NavigationSessionSkill publica el giro y no la oracion de respaldo`() = runTest {
        navManager.startNavigation(
            name = "OXXO Manquehue",
            latitude = oxxoNearby.latitude,
            longitude = oxxoNearby.longitude,
            fullAddress = oxxoNearby.fullAddressText,
            road = oxxoNearby.road
        )
        val skill = NavigationSessionSkill(
            locationAdapter = locationAdapter,
            navigationManager = navManager
        )

        val result = skill.execute(mapOf("action" to "status"))
        val facts = modelFacts(result)

        assertEquals(true, facts["route_active"])
        assertEquals(0, facts["turn_degrees"])
        assertEquals(true, facts["facing_target"])
        assertEquals("hacia el norte", facts["cardinal_direction"])
        assertFalse(
            "la sesión de ruta volvió a mandar la oración armada: con el número delante el " +
                "modelo la repetía en vez de reorientar (#46 5h). Payload: $facts",
            "relative_instruction" in facts
        )
    }
}
