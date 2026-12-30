package com.fifo.voicepipeline.ui

import com.fifo.voicepipeline.data.model.CommunityActivityItem
import com.fifo.voicepipeline.data.modules.CommunityModule
import com.fifo.voicepipeline.data.modules.InMemoryCommunityStorageAdapter
import com.fifo.voicepipeline.data.modules.NoopCommunityRemote
import com.fifo.voicepipeline.network.ToolPayloadFilter
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Contrato "nada inventado" (issue #24).
 *
 * Dos capas, cada una honesta sobre lo que puede probar:
 *
 * 1. **Guardas de forma del fuente.** Leen el `.kt` y buscan los patrones que
 *    esta tarea borró: el sembrado de actividades, los cupos y las distancias
 *    escritos como literal, el borrador de «propón un encuentro» con cupos,
 *    fecha y distancia inventados, el interruptor nocturno sin cable y el toast que
 *    afirmaba una entrega inexistente. No ejecutan la app: solo impiden que el
 *    contenido inventado vuelva sin que nadie lo note. Son la misma técnica que
 *    `UiLegibilityContractTest`.
 * 2. **Pruebas de comportamiento.** Construyen `CommunityModule` sobre un
 *    almacén vacío o con filas reales y miran el estado que la pantalla lee.
 *    Estas sí demuestran que «Comunidad (N)» cuenta filas que existen y que
 *    crear un encuentro no publica cupos ni cercanía calculados por nadie.
 *
 * La valla de forma no sustituye a la de comportamiento: si alguien mueve el
 * literal a otra pantalla, la guarda 1 no lo ve; las de comunidad y de crear
 * actividades sí siguen cubriendo el hecho.
 */
class NoFabricatedContentContractTest {

    /** Las cuatro actividades que Fifo fabricaba: nadie las creó. */
    private val fabricatedIds = setOf("act_fifo_01", "act_comm_02", "act_user_03", "act_comp_04")

    // ── 1. guardas de forma ─────────────────────────────────────────────

    @Test
    fun `UserSession no vuelve a llamar a un sembrado de comunidad`() {
        val hits = codeLines("data/session/UserSession.kt")
            .filter { it.contains(Regex("seedDefault\\w*")) }
        assertTrue(
            "UserSession vuelve a sembrar contenido de comunidad: $hits. " +
                "Las actividades de alguien que no está en ningún grupo no se inventan (issue #24).",
            hits.isEmpty(),
        )
    }

    @Test
    fun `CommunityActivityDao no vuelve a definir un sembrado`() {
        val hits = codeLines("data/local/CommunityActivityDao.kt")
            .filter { it.contains(Regex("fun\\s+seedDefault\\w*")) }
        assertTrue(
            "CommunityActivityDao redefinió una función de sembrado: $hits. " +
                "El DAO solo lee y escribe lo que la persona o el backend crean.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `CommunityActivityDao no escribe cupos como literal`() {
        val hits = codeLines("data/local/CommunityActivityDao.kt")
            .filter { it.contains(Regex("\"Quedan\\s+\\d+\\s+cupos\"")) }
        assertTrue(
            "CommunityActivityDao fija un conteo de cupos en una literal: $hits. " +
                "La única frase de cupos permitida es la que formatea `remaining` desde la columna " +
                "del cursor (\"Quedan \$remaining cupos\"), que sí tiene origen real.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `CommunityActivityDao no escribe distancias como literal`() {
        val hits = codeLines("data/local/CommunityActivityDao.kt")
            .filter { it.contains(Regex("\"A\\s+\\d+(\\.\\d+)?\\s*(km|m)\"")) }
        assertTrue(
            "CommunityActivityDao inventa una distancia: $hits. " +
                "Un `A 450 m` sin columna real de distancia le dice a una persona mayor que tiene " +
                "el encuentro a la vuelta de la casa cuando nadie lo midió.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `CommunityModule no vuelve a restar cupos al crear`() {
        val hits = codeLines("data/modules/CommunityModule.kt")
            .filter { it.contains(Regex("spotsMax\\s*-\\s*1")) }
        assertTrue(
            "CommunityModule vuelve a deducir cupos por resta al crear ($hits). " +
                "Al crear no se sabe quién más asiste: se publica `spotsMax` y `spotsTaken`, no una " +
                "cantidad inventada. El alta real de inscritos llega por `toggleJoinActivity`.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `ActivitySuggestionPolicy no vuelve a inventar cupos en el borrador`() {
        val hits = codeLines("data/modules/ActivitySuggestionPolicy.kt")
            .filter {
                it.contains(Regex("\"Quedan\\s+\\d+\\s+cupos\"")) ||
                    it.contains(Regex("spotsMax\\s*=\\s*[1-9]")) ||
                    it.contains(Regex("spotsTaken\\s*=\\s*[1-9]"))
            }
        assertTrue(
            "El borrador de actividad vuelve a declarar una disponibilidad que nadie contó: $hits. " +
                "Un borrador no tiene lista de asistentes: `spotsLabel` va vacío y `spotsMax`/`spotsTaken` " +
                "en 0 (= sin declarar). El conteo real lo escribe `CommunityActivityDao` desde su columna " +
                "y `toggleJoinActivity` al inscribir a alguien.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `ActivitySuggestionPolicy no vuelve a inventar una distancia`() {
        val hits = codeLines("data/modules/ActivitySuggestionPolicy.kt")
            .filter { it.contains(Regex("\"A\\s+\\d+(\\.\\d+)?\\s*(km|m)\"")) || it.contains("Cerca de ti") }
        assertTrue(
            "El borrador de actividad vuelve a prometer una cercanía que nadie midió: $hits. " +
                "Nadie calcula la distancia al proponer el encuentro; `distanceLabel` vacío es la " +
                "respuesta honesta y la pantalla la oculta (issue #24).",
            hits.isEmpty(),
        )
    }

    @Test
    fun `ActivitySuggestionPolicy no vuelve a fijar una fecha en el borrador`() {
        val hits = codeLines("data/modules/ActivitySuggestionPolicy.kt")
            .filter {
                it.contains(Regex("dateLabel\\s*=\\s*\"[^\"]*\\d")) ||
                    // Ninguna cadena del borrador puede contener una hora o un día de la
                    // semana: cubriría también que alguien rebautice la constante honesta.
                    it.contains(Regex("\"[^\"]*\\d{1,2}:\\d{2}")) ||
                    it.contains(
                        Regex(
                            "\"[^\"]*(?i)(s[aá]bado|domingo|lunes|martes|mi[eé]rcoles|jueves|viernes)",
                        ),
                    )
            }
        assertTrue(
            "El borrador vuelve a afirmar un día u hora que la persona nunca eligió: $hits. " +
                "`dateLabel` es obligatoria en el modelo, así que el borrador dice lo que es " +
                "(`UNCONFIRMED_DATE_LABEL`) en lugar de inventar una cita; esa etiqueta pertenece a " +
                "la tarjeta del borrador, no al campo editable del formulario.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `ActivitiesScreen no vuelve a prellenar una fecha inventada`() {
        val hits = codeLines("ui/screens/ActivitiesScreen.kt")
            .filter { it.contains(Regex("\"Próximo[^\"]*\\d")) || it.contains(Regex("generatedDate\\s*=\\s*\"[^\"]*\\d")) }
        assertTrue(
            "El diálogo de crear encuentro vuelve a estrenarse con un día y hora que nadie eligió: $hits. " +
                "El campo «Fecha y hora» es editable y su etiqueta ya dice qué falta; prellenarlo con " +
                "«Próximo sábado · 16:30» publica una cita falsa si la persona solo toca Publicar.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `ActivitiesScreen oculta una fecha o distancia vacia en la tarjeta`() {
        val source = readSource("ui/screens/ActivitiesScreen.kt")
        for (accessor in listOf("act.dateLabel", "act.distanceLabel")) {
            val offenders = unguardedRenders(source, accessor)
            assertTrue(
                "$accessor se escribe en la UI sin estar dentro de un `isNotBlank()` (líneas " +
                    "${offenders.joinToString(", ")}). Un valor vacío debe no renderizar: un icono de " +
                    "calendario sin texto o un « · » colgando es exactamente el ruido que deja una " +
                    "promesa vacía (issue #24).",
                offenders.isEmpty(),
            )
        }
    }

    @Test
    fun `FriendsScreen no afirma que Fifo entrego un saludo`() {
        val hits = codeLines("ui/screens/FriendsScreen.kt")
            .filter { it.contains("envió tu saludo") }
        assertTrue(
            "FriendsScreen vuelve a prometer una entrega que no ocurre: $hits. " +
                "No hay ningún envío de saludo en la app ni en el backend; afirmarlo es mentirle " +
                "a la persona usuaria (issue #24).",
            hits.isEmpty(),
        )
    }

    @Test
    fun `ProfileScreen no revive el interruptor de silencio nocturno sin cable`() {
        val hits = codeLines("ui/screens/ProfileScreen.kt")
            .filter { it.contains("nightQuietHours") }
        assertTrue(
            "ProfileScreen volvió a declarar nightQuietHours: $hits. " +
                "El estado no llegaba al pipeline ni a `UtterancePolicy`, así que el interruptor " +
                "prometía un silencio que Fifo no guarda. O se cablea de verdad o no aparece.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `VoiceIntentRouter no vuelve a decidir telefonia con palabras propias`() {
        val router = codeLines("skills/VoiceIntentRouter.kt")
        val vocabulary = router.filter { it.contains(Regex("\"[^\"]*llamada")) }
        assertTrue(
            "El router volvió a decidir con su propio vocabulario de llamadas: $vocabulary. " +
                "`UtterancePolicy.classifyCallAction` es la única autoridad (ADR-0042) y exige " +
                "invocación; una segunda lista puede contestar o colgar sin que nadie llamara a Fifo.",
            vocabulary.isEmpty(),
        )
        // La delegación es un solo sitio: tres acciones mapeadas, no tres ramas independientes.
        val dispatch = router.filter { it.contains("manage_phone_call") }
        assertEquals(
            "Se multiplicó el despacho de telefonía en el router (${dispatch.size}): $dispatch",
            3,
            dispatch.size,
        )

        // El bloque de despacho no puede contener ninguna prueba sobre el texto: si aparece
        // una, volvió a haber una segunda autoridad aunque use el nombre de la inyectada.
        val start = router.indexOfFirst { it.contains("callAction(text)") }
        assertTrue("El router dejó de consultar la clasificación inyectada en `callAction(text)`.", start >= 0)
        var depth = 0
        val block = ArrayList<String>()
        for (line in router.drop(start)) {
            block += line
            depth += line.count { it == '{' } - line.count { it == '}' }
            if (block.size > 1 && depth <= 0) break
        }
        val lexical = block.filter { it.contains("text.contains(") || it.contains("text in ") }
        assertTrue(
            "El despacho de llamadas volvió a matcher palabras: $lexical. La decisión entra " +
                "ya clasificada; acá solo se mapea `CallAction` a argumentos.",
            lexical.isEmpty(),
        )
        // Y los tres despachos son los del bloque: una regla léxica en otra rama no puede
        // llegar a `manage_phone_call` aunque conserve el mismo nombre de skill.
        assertTrue(
            "Hay despacho de telefonía fuera del bloque delegado: ${(dispatch - block.toSet())}. " +
                "Eso es una segunda autoridad otra vez.",
            block.containsAll(dispatch),
        )

        // El grafo tiene que cablear la autoridad; si se cae el argumento, el parámetro por
        // defecto (`{ null }`) desactiva el fast-path de llamadas en silencio, sin prueba roja.
        val registry = codeLines("skills/FifoSkillRegistry.kt")
        val wiring = registry.filter { it.contains("callAction =") }
        assertEquals(
            "El router se construye sin delegar la clasificación de llamadas (${wiring.size}): $wiring",
            1,
            wiring.size,
        )
        assertTrue(
            "El registro ya no pasa el estado de llamada real a `classifyCallAction`: sin " +
                "`isRinging` desde el grafo, contestar durante el timbrado se confunde con " +
                "colgar una llamada activa.",
            registry.any { it.contains("isRinging") && it.contains("graph.telephony") },
        )
    }

    /**
     * La superficie de despacho del fast-path está cerrada. Los ocho `executeSkill(...)`
     * estaban verificados a mano; esta guarda fija lo que la mano revisaba.
     *
     * Importa porque el fast-path corre **sin el modelo**: lo que despacha una rama acá se
     * ejecuta sin consentimiento hablado, sin redacción y sin que el agente reconozca la
     * intención más allá de la frase. Un `send_sms` en el router mandaría un texto
     * fabricando el consentimiento que exige ADR-0060, y una perilla nueva encendería
     * hardware que el modelo no sabe que pidió.
     */
    @Test
    fun `el fast-path solo despacha las manos mecánicas cerradas`() {
        val despachos = dispatchedHands(codeWithoutComments("skills/VoiceIntentRouter.kt"))
        assertEquals(
            "La superficie de despacho del fast-path cambió (${despachos.size} sitios): " +
                "${despachos.sorted()}. El conjunto cerrado es `control_device_hardware` " +
                "(battery/flashlight/time/volume), `find_fifo_device` y `manage_phone_call` " +
                "(answer/hangup/status). El fast-path corre sin el modelo: una mano añadida aquí se " +
                "ejecuta sin consentimiento, sin redacción y sin que el agente vea la intención, y " +
                "`send_sms` saltaría `has_explicit_consent` (ADR-0060). Si la orden es mecánica de " +
                "verdad, sumala a esta lista con su motivo; si necesita juicio, dejala que la " +
                "despache el modelo con la herramienta publicada.",
            listOf(
                "control_device_hardware:battery",
                "control_device_hardware:flashlight",
                "control_device_hardware:time",
                "control_device_hardware:volume",
                "find_fifo_device:-",
                "manage_phone_call:answer",
                "manage_phone_call:hangup",
                "manage_phone_call:status",
            ),
            despachos.sorted(),
        )
    }

    /**
     * Un fallo del camino mecánico viaja como hecho, no como oración (#46 5a).
     *
     * Las manos del fast-path son `control_device_hardware`, `find_fifo_device` y
     * `manage_phone_call`, y lo que devuelven se locuta **tal cual** cuando traen payload.
     * Con `success = false` y una frase escrita, la persona escucha una oración fija ante un
     * fallo que el modelo podría contar con contexto —y el `catch` de la habilidad ya perdió
     * el dato si nadie lo pone en `data`. El encargo de 4d es el mismo: `spokenFeedback` vacío
     * con la razón en `data`, y el modelo narra por `factPromptFor`.
     *
     * No es una prohibición global: los éxitos del camino mecánico siguen locutándose
     * directos, que es por lo que existe el fast-path (latencia).
     */
    @Test
    fun `un fallo del camino mecánico no trae oración`() {
        val mecanicas = listOf(
            "skills/PhoneDeviceControlSkill.kt",
            "skills/FindFifoDeviceSkill.kt",
            "skills/PhoneCallSkill.kt",
        )
        val offenders = mutableListOf<String>()
        for (relative in mecanicas + FAILURE_FUNNELS) {
            for ((index, block) in balancedCalls(codeWithoutComments(relative), "SkillResult(").withIndex()) {
                if (!block.contains("success = false")) continue
                val payload = Regex("spokenFeedback\\s*=\\s*\"([^\"]*)\"").find(block)
                if (payload != null && payload.groupValues[1].isNotBlank()) {
                    offenders += "$relative#${index + 1}: ${payload.groupValues[1]}"
                }
            }
        }
        assertEquals(
            "Un fallo del fast-path vuelve con oración armada ($offenders.size): $offenders. Esas " +
                "habilidades las despacha el router sin pasar por el modelo, así que el payload se " +
                "locuta literal: la persona escucha la misma frase fija sin el dato del fallo. " +
                "Dejalo con `spokenFeedback = \"\"` y la razón en `data` (la razón tiene que estar " +
                "además en el filtro de `compactData`, si no el modelo no la ve). La oración escrita " +
                "solo corresponde a un estado de fallback tipado —sin red, sin cuota—, que es " +
                "`DialogTurn.Unavailable`, no un resultado de habilidad (ADR-0059).",
            emptyList<String>(),
            offenders,
        )
    }

    /**
     * La razón de un fallo tiene que llegar al modelo, y el filtro que corre en producción
     * tiene que ser el mismo que lee esta guarda (#46 5a/5d).
     *
     * Si `error` no está en la lista, el modelo recibe `success = false` sin nada y rellena
     * el hueco solo —peor que la oración fija, porque la mentira la compone cada vez. Y si
     * el embudo vuelve a filtrar con una lista propia, esta guarda leería un contrato que
     * ya no es el que viaja.
     */
    @Test
    fun `la razon del fallo no la descarta el filtro de herramientas`() {
        val published = publishedToolKeys()
        assertEquals(
            "el filtro de claves del resultado de herramienta descartó la razón del fallo: " +
                "${FAILURE_FACT_KEYS - published}. Un `success = false` sin `error` ni `detail` " +
                "no es un hecho narrable: el modelo ve el bool vacío y se inventa la explicación. " +
                "Sumala a `ToolPayloadFilter.PUBLISHED_KEYS` (no borres la aserción).",
            FAILURE_FACT_KEYS,
            FAILURE_FACT_KEYS.intersect(published),
        )
        assertTrue(
            "el embudo dejó de usar el dueño del filtro: una segunda lista inline se desalinea " +
                "de este contrato sin que nada se ponga rojo (#46 5d/5f).",
            codeWithoutComments("network/GroqDialogClient.kt")
                .contains("ToolPayloadFilter.toolPayload(result)"),
        )
    }

    /**
     * Las habilidades convertidas devuelven su hecho, y ese hecho tiene que llegar entero
     * (#46 5c/5d).
     *
     * Borrar la oración no basta: un `success = false` con `data` vacío —o con claves que
     * el filtro descarta— le deja al modelo un hueco que rellena solo, y esa mentira la
     * compone cada vez en vez de repetirse fija. Es el mismo defecto que 5a midió en el
     * camino mecánico, acá medido sobre habilidades que sí pasan por el modelo.
     *
     * `SendSmsSkill` es el caso que 5d cerró: no tenía oración, pero su razón viajaba en
     * `outcome` y ninguna de sus cinco claves estaba publicada, así que el modelo recibía
     * un objeto vacío lo mismo si el mensaje salió que si faltó consentimiento.
     *
     * El conteo por archivo es parte del contrato: `ReminderSkill` tiene tres bloques para
     * cuatro fallos porque `complete` y `delete` comparten el helper `notFound`, y dos de
     * esos bloques son los datos que faltan (`title`, `time_str`) que antes se inventaban.
     * Si alguien borra una rama de fallo para pasar la guarda, el conteo se cae.
     */
    @Test
    fun `todo fallo de las habilidades convertidas lleva un hecho que el filtro publica`() {
        val published = publishedToolKeys()
        val offenders = mutableListOf<String>()
        val counts = mutableMapOf<String, Int>()
        for (relative in CONVERTED_SKILLS) {
            var n = 0
            for ((index, block) in balancedCalls(codeWithoutComments(relative), "SkillResult(").withIndex()) {
                if (!block.contains("success = false")) continue
                n++
                val keys = Regex("\"([a-z_]+)\"\\s+to\\s").findAll(block)
                    .map { it.groupValues[1] }.toSet()
                if ("error" !in keys) {
                    offenders += "$relative#${index + 1}: fallo sin `error` ($keys)"
                }
                val hidden = keys - published
                if (hidden.isNotEmpty()) {
                    offenders += "$relative#${index + 1}: claves que el filtro descarta ($hidden)"
                }
            }
            counts[relative] = n
        }
        assertEquals(
            "un fallo de las habilidades convertidas no es narrable: $offenders. La razón va en " +
                "`error` (y `detail` si hay excepción) y toda clave del payload tiene que estar en " +
                "el filtro de `compactData`; si no, el modelo recibe el bool vacío y compone la " +
                "explicación solo (#46 5a/5c).",
            emptyList<String>(),
            offenders,
        )
        assertEquals(
            "cambió el número de ramas de fallo por archivo: $counts. Borrar una rama para pasar " +
                "la guarda no es arreglarla: el fallo tiene que seguir existiendo como hecho.",
            CONVERTED_FAILURE_BLOCKS,
            counts,
        )
    }

    /**
     * Los tres caminos que le muestran un resultado al modelo usan el mismo dueño (#46 5e/5f).
     *
     * Medido sobre `91aa709`: la primera ronda de herramientas filtraba, la segunda
     * (encadenada) mandaba `res.data` crudo y `factPromptFor` tenía su propia lista de
     * exclusión. El mismo payload llegaba distinto según el camino, así que lo que el modelo
     * veía dependía de por dónde entraba la persona. La guarda de cableado de 5d no lo veía:
     * busca `compact(result.data)` y la segunda ronda usa `res`.
     *
     * 5f subió un nivel: el sobre completo (`success`, la frase como respaldo y los hechos
     * de `data` **más** `additionalData`) lo arma `toolPayload`, y la mezcla la hace `facts`.
     * Por eso la guarda pide el sobre en las dos rondas y la mezcla en la costura, y prohíbe
     * que la suma vuelva a escribirse a mano en cualquiera de los dos archivos.
     *
     * La prohibición de serializar crudo es la parte que muerde ante un camino nuevo en el
     * embudo: un cuarto sitio ahí que mande `data` sin filtrar pone esto rojo aunque nadie
     * toque los tres conocidos. Un archivo nuevo no lo cubre: esta guarda lee dos archivos.
     */
    @Test
    fun `los tres caminos que hablan con el modelo usan el mismo filtro`() {
        val funnel = codeWithoutComments("network/GroqDialogClient.kt")
        val seam = codeWithoutComments("pipeline/session/SpeechCognitionSeam.kt")
        val missing = mutableListOf<String>()
        if (!funnel.contains("ToolPayloadFilter.toolPayload(result)")) {
            missing += "GroqDialogClient: primera ronda de herramientas"
        }
        if (!funnel.contains("ToolPayloadFilter.toolPayload(res)")) {
            missing += "GroqDialogClient: segunda ronda (encadenada)"
        }
        if (!seam.contains("ToolPayloadFilter.facts(result)")) {
            missing += "SpeechCognitionSeam: narración del hecho del fast-path"
        }
        assertEquals(
            "un camino dejó de usar el dueño del filtro: $missing. Sin eso el modelo recibe el " +
                "payload crudo por ese camino y filtrado por los otros, y el mismo hecho cambia " +
                "según por dónde entró la persona (#46 5e).",
            emptyList<String>(),
            missing,
        )
        val raw = Regex("\"data\"\\s+to\\s+(?:res|result)\\.data\\b")
        assertTrue(
            "una serialización manda `data` crudo al modelo: " +
                "${raw.findAll(funnel).map { it.value }.toList()}. Tiene que pasar por " +
                "`ToolPayloadFilter.compact`.",
            raw.findAll(funnel).none(),
        )
        assertTrue(
            "la narración del hecho volvió a leer `result.data` sin filtrar: este camino usa el " +
                "mismo dueño que el de herramientas (#46 5e).",
            !seam.contains("result.data.entries"),
        )
        val merge = "result.data + result.additionalData"
        assertTrue(
            "la mezcla de `data` y `additionalData` se escribió a mano fuera del dueño: el " +
                "embudo o la costura vuelven a decidir por su cuenta qué contexto ve el modelo. " +
                "La suma vive en `ToolPayloadFilter.facts` (#46 5f).",
            !funnel.contains(merge) && !seam.contains(merge),
        )
    }

    /**
     * El modelo tiene que saber que la frase de la habilidad es un respaldo (#46 5f).
     *
     * Medido sobre `1c8e72d`: las 36 plantillas de éxito ya eran solo fallback en el camino
     * de herramientas —`lastSpokenFallback` se locuta únicamente si el follow-up no devuelve
     * texto—, pero el sobre le entregaba al modelo una oración lista bajo el nombre
     * `spoken_feedback` y **ningún prompt la mencionaba**. Con los hechos además fuera del
     * filtro, lo más barato para el modelo era repetirla: el defecto no era la frase, era
     * pedirle implícitamente que la dijera.
     *
     * La guarda pide las dos mitades: el nombre del campo y la instrucción. Sin la
     * instrucción, renombrar el campo no cambia nada.
     */
    @Test
    fun `el prompt le dice al modelo que la frase de la habilidad es respaldo`() {
        val client = codeWithoutComments("network/GroqDialogClient.kt")
        assertTrue(
            "el prompt dejó de nombrar `fallback_phrase`: el modelo recibe una oración armada " +
                "sin saber qué es y la repite (#46 5f).",
            client.contains("fallback_phrase"),
        )
        val instruccion = client.lines().filter { it.contains("fallback_phrase") && it.contains("NO es tu respuesta") }
        assertTrue(
            "el prompt nombra el respaldo pero no encarga no repetirlo: sin la instrucción el " +
                "modelo sigue locutando la plantilla de la habilidad (#46 5f).",
            instruccion.isNotEmpty(),
        )
        assertTrue(
            "el prompt volvió a dictar la oración del respaldo: encarga redactar con los hechos, " +
                "no repetir la frase.",
            instruccion.all { it.contains("no la repitas") },
        )
        assertFalse(
            "volvió `spoken_feedback` al embudo: ese nombre le presenta al modelo la frase de la " +
                "habilidad como si fuera la respuesta (#46 5f).",
            client.contains("spoken_feedback"),
        )
    }

    /**
     * Lo que una habilidad promete al LLM tiene que llegarle (#46 5f).
     *
     * `SkillResult.additionalData` está declarado como «datos adicionales de contexto para que
     * el LLM use en su respuesta» y no tenía **ningún lector en todo `src`**: los titulares
     * completos, el extracto de Wikipedia y los snippets web morían en la habilidad. Una
     * promesa que nadie cumple es peor que no prometerla, porque el que escribe la habilidad
     * cree que ese contexto ya viaja.
     *
     * La guarda lee las claves de cada `additionalData = mapOf(...)` de `src/main` y exige que
     * el filtro las publique. No ejecuta la habilidad: prueba que la clave prometida no se
     * descarta en el camino.
     */
    @Test
    fun `toda clave que una habilidad promete al LLM esta publicada`() {
        val root = sourceRoot()
            ?: throw IllegalStateException(
                "No se localizó el fuente de la app; fije -Dfifo.source.root o FIFO_SOURCE_ROOT.",
            )
        val published = publishedToolKeys()
        val promesas = mutableListOf<Pair<String, String>>()
        for (file in root.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val relative = file.relativeTo(root).path.replace('\\', '/')
            val code = codeWithoutComments(relative)
            for (block in balancedCalls(code, "additionalData = mapOf(")) {
                for (key in Regex("\"([a-zA-Z_]+)\"\\s+to\\s").findAll(block).map { it.groupValues[1] }) {
                    promesas += relative to key
                }
            }
        }
        assertTrue(
            "el barrido no encontró ningún `additionalData`: o se borró el contrato de contexto " +
                "o esta guarda dejó de leerlo. Las tres familias de `WebSearchSkill` lo usan.",
            promesas.isNotEmpty(),
        )
        val ocultas = promesas.filter { (_, key) -> key !in published }
        assertEquals(
            "una habilidad promete contexto al LLM que el filtro descarta: $ocultas. Sumá la clave " +
                "a `ToolPayloadFilter.PUBLISHED_KEYS` o dejá de prometerla; si no, quien escribe la " +
                "habilidad cree que ese dato ya viaja y el modelo recibe solo la frase (#46 5f).",
            emptyList<Pair<String, String>>(),
            ocultas,
        )
    }

    /**
     * Un éxito también tiene que ser narrable (#46 5f).
     *
     * Es el espejo de la guarda de fallos: si un `success = true` manda claves que el filtro
     * descarta, el modelo recibe el bool y la frase enlatada, y lo más barato es repetirla.
     * El barrido es de todo `src/main` y solo mira las claves de **primer nivel** de `data`:
     * `id` viaja anidado dentro de `reminders` y sí llega, porque el filtro decide sobre el
     * primer nivel.
     *
     * Las exclusiones están declaradas con su razón, no toleradas en silencio. Lo que esta
     * guarda no ve: los `success` calculados (cuatro sitios) y los `data` no literales
     * (`snapshot()`, `payload`), que no se pueden leer del fuente.
     */
    @Test
    fun `todo exito publica sus hechos o declara la exclusion`() {
        val root = sourceRoot()
            ?: throw IllegalStateException(
                "No se localizó el fuente de la app; fije -Dfifo.source.root o FIFO_SOURCE_ROOT.",
            )
        val published = publishedToolKeys()
        val offenders = mutableListOf<String>()
        var sitios = 0
        for (file in root.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val relative = file.relativeTo(root).path.replace('\\', '/')
            val code = codeWithoutComments(relative)
            for ((index, block) in balancedCalls(code, "SkillResult(").withIndex()) {
                if (!block.contains("success = true")) continue
                sitios++
                val hidden = topLevelDataKeys(block) - published - SUCCESS_KEY_EXCLUSIONS.keys
                if (hidden.isNotEmpty()) {
                    offenders += "$relative#${index + 1}: $hidden"
                }
            }
        }
        assertTrue("el barrido no encontró ningún éxito literal en ${root.path}", sitios > 0)
        assertEquals(
            "un éxito manda hechos que el filtro descarta: $offenders. El modelo recibe " +
                "`success = true` con `data` vacío y la frase de la habilidad, así que la repite en " +
                "vez de contar el hecho (#46 5f). Publicá la clave o declará la exclusión con su " +
                "razón en `SUCCESS_KEY_EXCLUSIONS`.",
            emptyList<String>(),
            offenders,
        )
        assertFalse(
            "`keep_listening` se publicó: la lee el pipeline para abrir la ventana de seguimiento, " +
                "no es un hecho que valga la pena narrar (ADR-0064).",
            "keep_listening" in published,
        )
        assertFalse(
            "`icon` se publicó: es presentación de la UI, no un hecho (#46 5f).",
            "icon" in published,
        )
    }

    /**
     * La pantalla abierta es un hecho, no el parámetro que la pidió (#46 5g).
     *
     * Los tres sitios de `NavigationDirectionsSkill` que abren el mapa escribían
     * `"screen_opened" to true` a mano al lado de un `success` calculado del puerto, y
     * `MapsSkill` publicaba `openScreen` —el argumento— como si fuera el resultado del
     * intent. Con la app sin abrir, el modelo recibía un hecho falso y la frase de
     * respaldo anunciaba una ruta abierta que no existía.
     *
     * El barrido de fallos literales no lo veía porque el `success` es calculado, y el
     * trinquete de oraciones tampoco porque la frase vive en una variable. Por eso esta
     * guarda es estática sobre el cableado y el comportamiento se prueba en
     * `GeoIntentSeamTest` con el fallo inyectado en el puerto.
     *
     * El vocabulario del fallo tiene un solo dueño: `mapLaunchFacts`. Dos skills
     * escribiendo su propio `error` para el mismo hecho es el defecto que 5e cerró con
     * el filtro de claves, un nivel más abajo.
     */
    @Test
    fun `la pantalla abierta es un hecho y no el parametro que la pidio`() {
        val nav = codeWithoutComments("skills/NavigationDirectionsSkill.kt")
        val maps = codeWithoutComments("skills/MapsSkill.kt")
        assertFalse(
            "NavigationDirectionsSkill volvió a escribir `screen_opened = true` a mano: con el " +
                "mapa sin abrir el modelo recibe un hecho falso (#46 5g).",
            nav.contains("\"screen_opened\" to true"),
        )
        assertFalse(
            "MapsSkill volvió a publicar `open_screen_map` como resultado del intent: lo que se " +
                "pidió no es lo que pasó (#46 5g).",
            maps.contains("\"screen_opened\" to openScreen"),
        )
        assertEquals(
            "los tres sitios que abren el mapa tienen que pedirle el hecho al dueño",
            3,
            Regex("mapLaunchFacts\\(").findAll(nav).count(),
        )
        assertEquals(
            "MapsSkill dejó de pedirle el hecho al dueño",
            1,
            Regex("mapLaunchFacts\\(").findAll(maps).count(),
        )
        assertTrue(
            "el dueño del hecho no declara la razón del fallo",
            codeWithoutComments("skills/MapLaunchFacts.kt")
                .contains("\"error\" to \"map_app_unavailable\""),
        )
        assertFalse(
            "NavigationDirectionsSkill escribió su propio vocabulario de fallo: el dueño es " +
                "`mapLaunchFacts` (#46 5g).",
            nav.contains("map_app_unavailable"),
        )
        assertFalse(
            "MapsSkill escribió su propio vocabulario de fallo: el dueño es `mapLaunchFacts` " +
                "(#46 5g).",
            maps.contains("map_app_unavailable"),
        )
    }

    /**
     * El rumbo es un número y la oración queda de respaldo (#46 5h).
     *
     * `RelativeTurnInfo.differenceDegrees` se calculaba en cada guía y no lo leía nadie en
     * el árbol: los cuatro caminos que hablan de orientación —la herramienta, la sesión de
     * ruta, el system prompt de la ruta activa y el aviso autónomo— mandaban `instruction`,
     * una oración armada. Con la oración delante y ningún número, lo más barato para el
     * modelo era repetirla; el prompt de la ruta activa hasta le daba una plantilla de
     * ejemplo con la indicación adentro.
     *
     * La guarda es estática sobre el cableado. Que el número llegue al modelo lo prueba
     * `GeoIntentSeamTest` sobre los seis sitios con rumbo y la sesión de ruta.
     *
     * Los nueve sitios del productor se cuentan aquí y no con una prueba de comportamiento:
     * sin brújula ni `Location.distanceBetween` el giro calculado en el JVM vale 0, así que
     * fijarlo a mano en 0 sobrevivió a la primera pasada de sondas (N7). Las pruebas de
     * comportamiento inyectan el giro distinto más abajo, donde ya no hay hardware.
     */
    @Test
    fun `el rumbo viaja como numero y la oracion queda de respaldo`() {
        val nav = codeWithoutComments("skills/NavigationDirectionsSkill.kt")
        val session = codeWithoutComments("skills/NavigationSessionSkill.kt")
        val manager = codeWithoutComments("location/FifoNavigationManager.kt")
        val dialog = codeWithoutComments("network/GroqDialogClient.kt")
        val filter = codeWithoutComments("network/ToolPayloadFilter.kt")

        assertEquals(
            "los seis sitios con rumbo de la guía tienen que pedirle el rumbo al dueño",
            6,
            Regex("orientationFacts\\(").findAll(nav).count(),
        )
        assertEquals(
            "la guía tiene siete retornos: seis con rumbo y `missing_destination`, que no tiene " +
                "destino al que apuntar. Un retorno nuevo tiene que decidir si lleva rumbo",
            7,
            Regex("return SkillResult\\(").findAll(nav).count(),
        )
        assertEquals(
            "la sesión de ruta dejó de pedirle el rumbo al dueño",
            1,
            Regex("orientationFacts\\(").findAll(session).count(),
        )
        assertFalse(
            "la sesión de ruta volvió a publicar la oración armada (#46 5h)",
            session.contains("relative_instruction"),
        )
        assertFalse(
            "el prompt de la ruta activa volvió a interpolar la oración: el modelo la repite " +
                "en vez de componer el giro (#46 5h)",
            manager.contains("report.relativeInstruction"),
        )
        assertFalse(
            "NavigationGuidanceReport volvió a declarar la oración: el informe lleva hechos",
            manager.contains("val relativeInstruction: String"),
        )
        assertTrue(
            "el prompt de la ruta activa no manda el giro en grados",
            manager.contains("report.turnDegrees"),
        )
        assertTrue(
            "el aviso autónomo no manda el giro en grados",
            dialog.contains("notice.turnDegrees"),
        )
        assertFalse(
            "el aviso autónomo volvió a mandar la oración de respaldo como dato (#46 5h)",
            dialog.contains("notice.relativeInstruction"),
        )
        assertFalse(
            "el filtro volvió a listar claves de rumbo sin productor: `cardinalDirection`, " +
                "`turn`, `heading` y `relative_instruction` no las produce nadie (#46 5h)",
            Regex("\"(cardinalDirection|turn|heading|relative_instruction)\"").containsMatchIn(filter),
        )
        assertTrue(
            "el filtro no publica el giro en grados y si apunta al destino",
            filter.contains("\"turn_degrees\"") && filter.contains("\"facing_target\""),
        )
        assertTrue(
            "el dueño del rumbo no declara las tres claves",
            codeWithoutComments("skills/OrientationFacts.kt").let { owner ->
                owner.contains("\"cardinal_direction\" to") &&
                    owner.contains("\"turn_degrees\" to") &&
                    owner.contains("\"facing_target\" to")
            },
        )

        for ((file, sites) in listOf(
            "location/FifoLocationHelper.kt" to 3,
            "location/FifoNavigationManager.kt" to 6,
        )) {
            val producer = codeWithoutComments(file)
            for ((field, value) in listOf(
                "turnDegrees" to "turnInfo.differenceDegrees",
                "isFacingTarget" to "turnInfo.isFacingTarget",
            )) {
                assertEquals(
                    "$file: los $sites sitios que llenan $field tienen que leer el giro calculado",
                    sites,
                    Regex("$field = ${Regex.escape(value)}").findAll(producer).count(),
                )
                assertEquals(
                    "$file: un sitio escribe $field con otra expresión en vez del giro calculado",
                    sites,
                    Regex("$field = ").findAll(producer).count(),
                )
            }
        }
    }

    /**
     * Ningún fallo de `src/main` devuelve una oración armada (#46 5c).
     *
     * El trinquete se midió tres veces: 19 fallos con oración en 5 archivos antes de 5b, 7 en 4
     * después, 0 en 0 ahora. La tabla queda vacía y el barrido sigue siendo del árbol completo,
     * no solo de `skills/`: una frase escrita en un `catch` de la red o del pipeline cuenta igual.
     *
     * Lo que esta guarda no ve: una oración construida en una variable. Para eso están las
     * pruebas de comportamiento de cada habilidad y la guarda de claves publicables. Los
     * cuatro sitios que calculan el éxito tienen las suyas desde 5g (`GeoIntentSeamTest`
     * inyecta el fallo del mapa y del intent).
     */
    @Test
    fun `el trinquete de fallos con oracion no crece`() {
        val root = sourceRoot()
        assertTrue("no se localizó el fuente de la app", root != null)
        val scanned = root!!.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        assertTrue("el barrido no encontró ni un archivo Kotlin en ${root.path}", scanned.isNotEmpty())

        val offenders = mutableListOf<String>()
        for (file in scanned) {
            val relative = file.relativeTo(root).path.replace('\\', '/')
            val code = codeWithoutComments(relative)
            for (block in balancedCalls(code, "SkillResult(")) {
                if (!block.contains("success = false")) continue
                val payload = Regex("spokenFeedback\\s*=\\s*\"([^\"]*)\"").find(block)
                if (payload != null && payload.groupValues[1].isNotBlank()) offenders += relative
            }
        }
        val counts = offenders.groupingBy { it }.eachCount()

        assertEquals(
            "el trinquete de fallos con oración armada cambió: $counts. La regla es que un fallo " +
                "devuelve su hecho (`spokenFeedback = \"\"` con `error` y `detail` en `data`) y la " +
                "oración la compone el modelo. El trinquete está en cero: no hay una familia " +
                "tolerada a la que sumar la frase nueva. Conviértala en hecho y deje la razón en " +
                "una clave que `compactData` publique. La oración escrita solo corresponde al " +
                "fallback tipado sin modelo (`DialogTurn.Unavailable`, ADR-0059).",
            TALKING_FAILURE_RATCHET,
            counts,
        )
    }

    // ── 2. comportamiento ──────────────────────────────────────────────

    @Test
    fun `un usuario sin comunidad ve cero actividades, no cuatro`() {
        val storage = InMemoryCommunityStorageAdapter()
        val community = newCommunity(storage)

        community.loadInitialData(USER_ID)

        assertEquals(
            "Sin filas reales el estado de comunidad debe estar vacío: " +
                storage.activities.map { it.id } + " vs " + community.communityActivities.value.map { it.id },
            0,
            community.communityActivities.value.size,
        )
    }

    @Test
    fun `el conteo de la pestaña es exactamente lo que trajo el almacen`() {
        val storage = InMemoryCommunityStorageAdapter()
        storage.activities += listOf(
            activity("act_backend_1"),
            activity("act_backend_2"),
        )
        val community = newCommunity(storage)

        community.loadInitialData(USER_ID)
        val ids = community.communityActivities.value.map { it.id }

        assertEquals(listOf("act_backend_1", "act_backend_2"), ids)
        assertFalse("Una actividad fabricada se coló en el conteo: $ids", ids.any { it in fabricatedIds })
    }

    @Test
    fun `crear por voz o desde la pantalla agrega exactamente una fila real`() {
        val storage = InMemoryCommunityStorageAdapter()
        val community = newCommunity(storage)
        community.loadInitialData(USER_ID)

        val id = community.createActivity(
            title = "Caminata corta",
            description = "Treinta minutos a paso conversado",
            dateLabel = "Sábado 10:00",
            locationName = "Plaza Ñuñoa",
            organizerId = USER_ID,
            spotsMax = 8
        )

        community.loadInitialData(USER_ID)
        assertEquals(1, community.communityActivities.value.size)
        assertEquals(id, community.communityActivities.value.single().id)
    }

    @Test
    fun `crear una actividad no inventa cupos ni cercania`() {
        val storage = InMemoryCommunityStorageAdapter()
        val community = newCommunity(storage)

        community.createActivity(
            title = "Caminata corta",
            description = "Treinta minutos a paso conversado",
            dateLabel = "Sábado 10:00",
            locationName = "Plaza Ñuñoa",
            organizerId = USER_ID,
            spotsMax = 8
        )

        val created = community.communityActivities.value.single()

        // Lo que la persona sí declaró sigue intacto.
        assertEquals(8, created.spotsMax)
        // Nadie sabe aún cuántos van a asistir: no se afirma un número de cupos.
        assertFalse(
            "La actividad recién creada publica un conteo de cupos inventado: '${created.spotsLabel}'",
            created.spotsLabel.contains(Regex("\\d")),
        )
        // No existe ningún cálculo de distancia: no se promete cercanía.
        assertEquals(
            "La actividad recién creada afirma una distancia que nadie calculó: '${created.distanceLabel}'",
            "",
            created.distanceLabel,
        )
    }

    // ── utilidades ─────────────────────────────────────────────────────

    private fun newCommunity(storage: InMemoryCommunityStorageAdapter) = CommunityModule(
        storageAdapter = storage,
        remote = NoopCommunityRemote,
        scope = TestScope(UnconfinedTestDispatcher())
    )

    private fun activity(id: String) = CommunityActivityItem(
        id = id,
        title = "Huerto en la sede",
        description = "Cuidamos el huerto compartido",
        dateLabel = "Miércoles 11:00",
        locationName = "Sede vecinal",
        organizerName = "Junta de vecinos"
    )

    // ── unidad 2 de #46: el fallo viaja tipado ──────────────────────────

    /**
     * Fuentes que componen o consumen un turno de diálogo. `VoicePipelineManager`
     * entra solo por sus devoluciones: también escribe rótulos de estado, y un
     * rótulo no es locución.
     */
    private val dialogSources = listOf(
        "data/model/DialogTurn.kt",
        "network/GroqDialogClient.kt",
        "network/CloudApiClient.kt",
        "pipeline/session/SpeechCognitionSeam.kt",
        "pipeline/session/ConversationRepairPolicy.kt",
        "pipeline/session/VoiceSession.kt",
        "pipeline/VoicePipelineManager.kt",
    )

    @Test
    fun `El dialogo no vuelve a reconocer el fallo por palabras`() {
        val lexical = dialogSources
            .flatMap { source -> codeLines(source).map { source to it } }
            .filter { (_, line) -> line.contains("startsWith(\"Disculp") || line.contains("isAgentError") }
        assertTrue(
            "El camino de diálogo vuelve a deducir el fallo del texto devuelto: $lexical. " +
                "El estado sin salida es `DialogTurn.Unavailable(razón)` y lo decide quien llama " +
                "al modelo, no quien lee la frase (issue #46).",
            lexical.isEmpty(),
        )
    }

    @Test
    fun `El dialogo no vuelve a devolver una frase armada de error`() {
        val armed = dialogSources
            .flatMap { source -> codeLines(source).map { source to it } }
            .filter { (_, line) ->
                line.contains("\"Disculp") && (line.startsWith("return") || line.contains("?: \""))
            }
        assertTrue(
            "Volvió una oración de error devuelta como si fuera respuesta: $armed. El texto estático " +
                "vive en `DialogTurn.Unavailable.fallbackSpeech()` y solo se locuta cuando el modelo " +
                "no redactó (issue #46).",
            armed.isEmpty(),
        )
    }

    @Test
    fun `La costura de cognicion sigue entregando el estado tipado`() {
        val seam = codeLines("pipeline/session/SpeechCognitionSeam.kt")
        val sinTipo = ArrayList<String>()
        for (line in seam) {
            if (!line.contains("suspend fun generateDialogTurn(") && !line.contains("suspend fun generateRepairTurn(")) {
                continue
            }
            val retorno = seam.dropWhile { it !== line }.firstOrNull { it.startsWith("):") }
            if (retorno == null || !retorno.startsWith("): DialogTurn")) sinTipo += "$line → $retorno"
        }
        assertTrue(
            "Alguien devolvió la costura a `String` y el fallo volvería a viajar como frase: $sinTipo. " +
                "`generateDialogTurn` y `generateRepairTurn` entregan `DialogTurn` (issue #46).",
            sinTipo.isEmpty(),
        )
        assertTrue(
            "La interfaz `SpeechCognitionAdapter` ya no está en el fuente: la costura se saltó.",
            seam.any { it.contains("interface SpeechCognitionAdapter") },
        )
    }

    /**
     * Líneas de código del fuente, sin comentarios: un comentario que mencione
     * el patrón no debe activar la guarda, y un literal en el código sí.
     */
    private fun codeLines(relative: String): List<String> =
        readSource(relative).lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") && !it.startsWith("/*") && !it.startsWith("*") }

    /**
     * El fuente sin comentarios. Las guardas de contrato miden lo que se ejecuta, no lo que
     * se explica: el KDoc del router nombra `executeSkill` y `recordAction` para contar lo
     * que cada rama hace.
     */
    private fun codeWithoutComments(relative: String): String =
        readSource(relative)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .replace(Regex("//[^\\n]*"), "")

    /**
     * Las claves que el modelo recibe de una herramienta. Las dos guardas de fallo leen
     * el mismo conjunto que usa el filtro en producción: una copia por guarda —o una
     * regex sobre el fuente— es como se desalinean el contrato y lo que de verdad viaja.
     * Desde #46 5d el filtro tiene dueño (`ToolPayloadFilter`) y se puede ejecutar.
     */
    private fun publishedToolKeys(): Set<String> = ToolPayloadFilter.PUBLISHED_KEYS

    /**
     * Cada `executeSkill(...)` del fuente como `mano:perilla`, en el orden en que aparece.
     *
     * Recorre con profundidad de paréntesis en vez de por líneas: el despacho de la linterna
     * ocupa varias líneas y su `state` trae un `if (…)`, así que una ventana fija o un regex
     * de una línea se come la mitad del argumento y la guarda pasa con el conjunto equivocado.
     */
    /**
     * Cada llamada a [anchor] como texto completo, en orden de aparición.
     *
     * Recorre con profundidad de paréntesis en vez de por líneas o ventanas fijas: hay
     * construcciones que ocupan varias líneas y traen un `if (…)` dentro de un argumento
     * (el despacho de la linterna, los `SkillResult` de los `catch`), y una ventana fija se
     * come la mitad del argumento. Un parser así pasa verde con el conjunto equivocado.
     */
    private fun balancedCalls(code: String, anchor: String): List<String> {
        val out = mutableListOf<String>()
        var from = 0
        while (from < code.length) {
            val start = code.indexOf(anchor, from)
            if (start < 0) break
            val open = code.indexOf('(', start)
            var depth = 0
            var end = open
            while (end < code.length) {
                when (code[end]) {
                    '(' -> depth++
                    ')' -> depth--
                }
                end++
                if (depth == 0) break
            }
            out += code.substring(start, end)
            from = end
        }
        return out
    }

    private fun dispatchedHands(code: String): List<String> {
        return balancedCalls(code, "executeSkill(").map { call ->
            val mano = Regex("\"([a-z_]+)\"")
                .find(call.substringAfter("executeSkill("))?.groupValues?.get(1) ?: "?"
            val perilla = Regex("\"(action|feature)\"\\s+to\\s+\"([a-z_]+)\"")
                .find(call)?.groupValues?.get(2) ?: "-"
            "$mano:$perilla"
        }
    }

    /**
     * Las claves de **primer nivel** del `data = mapOf(...)` de un bloque `SkillResult`.
     *
     * El nivel importa: `ReminderSkill` manda `reminders` como lista de mapas con `id`,
     * `title` y `time`, y el filtro decide sobre el primer nivel, así que ese `id` sí llega
     * al modelo. Un regex plano sobre el bloque lo denunciaría como oculto y empujaría a
     * publicar una clave que ya viaja.
     *
     * Un `data` que no sea un `mapOf` literal (`snapshot()`, una variable) devuelve vacío:
     * no se puede leer del fuente y queda declarado como límite de la guarda.
     */
    private fun topLevelDataKeys(block: String): Set<String> {
        val anchor = block.indexOf("data = mapOf(")
        if (anchor < 0) return emptySet()
        val open = block.indexOf('(', anchor)
        var depth = 0
        var end = open
        while (end < block.length) {
            when (block[end]) {
                '(' -> depth++
                ')' -> depth--
            }
            end++
            if (depth == 0) break
        }
        val region = block.substring(open, end)
        val keys = mutableSetOf<String>()
        for (match in Regex("\"([a-zA-Z_]+)\"\\s+to\\s").findAll(region)) {
            val prefix = region.substring(0, match.range.first)
            if (prefix.count { it == '(' } - prefix.count { it == ')' } == 1) {
                keys += match.groupValues[1]
            }
        }
        return keys
    }

    /**
     * Líneas que escriben [accessor] en la UI fuera de cualquier
     * `if (…accessor…isNotBlank())`.
     *
     * Sin emulador no se puede mirar la tarjeta; lo que sí se puede probar es que no
     * exista un camino de render desprotegido. Se recorre el fuente llevando la
     * profundidad de llaves y anotando dónde abre cada guarda: un `Text(act.dateLabel, …)`
     * o un `"${act.distanceLabel}"` que no caiga dentro de una guarda queda denunciado.
     * Sirve para la forma del fuente, no para el píxel: no comprueba que el resultado se
     * vea bien, solo que no hay una rama que renderice el vacío.
     */
    private fun unguardedRenders(source: String, accessor: String): List<String> {
        val renderDirect = Regex("Text\\(\\s*${Regex.escape(accessor)}\\s*,")
        val renderInTemplate = Regex("\\$\\{${Regex.escape(accessor)}\\}")
        val guards = ArrayDeque<Int>()
        val offenders = mutableListOf<String>()
        var depth = 0
        for ((index, raw) in source.lines().withIndex()) {
            val line = raw.trim()
            if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) continue
            val lineDepth = depth
            while (guards.isNotEmpty() && lineDepth <= guards.first()) guards.removeFirst()
            if (line.contains("$accessor.isNotBlank()")) guards.addLast(lineDepth)
            val renders = renderDirect.containsMatchIn(line) || renderInTemplate.containsMatchIn(line)
            if (renders && guards.isEmpty()) offenders.add("${index + 1}: $line")
            depth += line.count { it == '{' } - line.count { it == '}' }
        }
        check(depth == 0) {
            "La guarda de forma no pudo parear las llaves de ActivitiesScreen: sobraron $depth. " +
                "Sin un conteo confiable de bloques, `unguardedRenders` no demuestra nada."
        }
        return offenders
    }

    /**
     * Localiza el fuente subiendo desde el directorio de trabajo de Gradle hasta
     * encontrar `src/main/java/...` (funciona con `app/` y con `android-app/`).
     */
    /**
     * El registro de interacciones es lo que vuelve visible el fast-path para el
     * modelo (#46 unidad 3a). Estas guardas sostienen tres invariantes baratas de
     * romper y caras de recuperar: que las dos vías dejen la misma señal y el router
     * no alcance la ristra por su cuenta, que el registro no vuelva a decidir con
     * palabras y que su reloj sea monótono.
     */
    @Test
    fun `Las acciones del fast-path entran al registro por el cuello unico`() {
        val registry = codeLines("skills/FifoSkillRegistry.kt")
        assertTrue(
            "`executeSkill` dejó de escribir en el registro y el modelo volvería a no ver la acción " +
                "que él mismo no pidió (issue #46).",
            registry.any { it.contains("interactions.recordAction(name, origin, args)") },
        )
        assertTrue(
            "`tryExecuteVoiceIntent` ya no declara `FAST_PATH`: una ráfaga resuelta por el router " +
                "quedaría indistinguible de una herramienta invocada por el modelo.",
            registry.any { it.contains("InteractionOrigin.FAST_PATH") },
        )
        assertTrue(
            "La costura `recordAction` del router dejó de conectarse al registro del grafo con " +
                "`FAST_PATH`: una ráfaga resuelta por el router sería invisible para el modelo, " +
                "que volvería a no ver la acción que ya ocurrió (issue #46 4d).",
            registry.any {
                it.contains("graph.interactions.recordAction(name, InteractionOrigin.FAST_PATH, args)")
            },
        )
        val router = codeLines("skills/VoiceIntentRouter.kt")
        assertTrue(
            "`VoiceIntentRouter` volvió a alcanzar la ristra por su cuenta. El dueño del registro es " +
                "el grafo (ADR-0051): las ramas sin herramienta piden la anotación por una costura " +
                "inyectada, y así las dos vías dejan la misma señal.",
            router.none {
                it.contains("InteractionLedger") || it.contains("InteractionOrigin") ||
                    it.contains("AppGraph") || it.contains("graph.")
            },
        )
    }

    @Test
    fun `El registro de interacciones no clasifica comportamiento leyendo palabras`() {
        val lexical = codeLines("data/session/InteractionLedger.kt").filter {
            it.contains(".contains(") || it.contains("Regex(") ||
                it.contains(".startsWith(\"") || it.contains(".endsWith(\"")
        }
        assertTrue(
            "El registro empezó a interpretar el texto en vez de listarlo: $lexical. Aquí entran " +
                "hechos con su intervalo; si alguien está repitiendo o pidiendo a medias lo decide " +
                "el modelo con la ristra delante (issue #46).",
            lexical.isEmpty(),
        )
    }

    @Test
    fun `El reloj del registro es monotonico`() {
        val graph = codeLines("data/AppGraph.kt")
        val construction = graph.firstOrNull { it.contains("InteractionLedger(clock =") }
        assertTrue(
            "`AppGraph` dejó de construir el registro con su reloj: $construction. Con un reloj de " +
                "pared, un ajuste de hora o de zona inventa una ráfaga o borra una pausa.",
            construction != null && construction.contains("elapsedRealtime"),
        )
        assertTrue(
            "Alguien cambió el reloj del registro a `currentTimeMillis`.",
            graph.none { it.contains("InteractionLedger") && it.contains("currentTimeMillis") },
        )
    }

    /**
     * Tabla de forma del router mecánico (#46 3b).
     *
     * No prueba frases: prueba que el router vuelve a traducir órdenes con forma y no a
     * clasificar conversación con palabras sueltas. Lo que esta unidad borró es lo que la
     * guarda impide que regrese, y a quién debe pedirle la decisión léxica.
     */
    @Test
    fun `El router no decide que es conversacion leyendo palabras sueltas`() {
        val router = codeLines("skills/VoiceIntentRouter.kt")

        assertTrue(
            "Volvió `isConversationalOrMemoryQuery`: una lista de disparadores decide por " +
                "léxico qué merece el contexto, que es justo lo que había que borrar (issue #46 3b).",
            router.none { it.contains("isConversationalOrMemoryQuery") },
        )
        val substringLexicon = router.filter { it.contains(".contains(\"") }
        assertTrue(
            "El router volvió a buscar palabras dentro de la frase: $substringLexicon. «apagaste» " +
                "contiene «apaga», y una anécdota enciende la linterna; las ramas mecánicas " +
                "comparan palabras completas con `has`/`hasPhrase`.",
            substringLexicon.isEmpty(),
        )
        assertTrue(
            "El router volvió a decidir el descanso o el silencio. Esa decisión no es suya: la pide " +
                "quien invoca a `UtterancePolicy` (ADR-0042) y la cierra el dueño de la escucha, así " +
                "que una rama acá duplica ese dueño y habla antes de que el modelo redacte la " +
                "despedida (issue #46 4d).",
            router.none {
                it.contains("isSleepCommand") || it.contains("isSilenceCommand") ||
                    it.contains("go_to_sleep")
            },
        )
        assertTrue(
            "Ninguna rama mecánica consulta el marcador de pregunta, así que mencionar un " +
                "dispositivo dentro de una pregunta volvió a ejecutarse.",
            router.any { it.contains("UtterancePolicy.isWrittenAsQuestion(") },
        )
    }

    /**
     * Unidad 4a de #46: el facade legacy dejó de componer habla.
     *
     * El saludo leía el reloj, miraba si había conversación y elegía una frase al azar;
     * la despedida estaba escrita literal dos veces. Nada de eso se puede probar
     * ejecutando: el módulo no tiene Robolectric ni Mockito y el facade necesita
     * `Context`. La valla es entonces de forma sobre el fuente —lo que se borró no
     * vuelve sin que algo se ponga rojo— y la única locución literal permitida es el
     * anuncio de timbrado, cuyo texto exacto es el contrato del escudo de eco
     * (`UtterancePolicy.isExplicitCallCommand` descarta justo esa frase).
     */
    @Test
    fun `El facade no estrena frases para locutar`() {
        val facade = codeLines("pipeline/VoicePipelineManager.kt")
        val canned = facade.filter {
            it.contains(Regex("speakResponseChunk\\(\\s*\"")) && !it.contains("Le está llamando")
        }
        assertTrue(
            "El facade volvió a locutar una frase armada: $canned. El saludo y la despedida " +
                "los redacta el modelo, que ya recibe la hora, el período y si la conversación " +
                "sigue abierta; sin modelo habla el fallback tipado de `DialogTurn.Unavailable` (issue #46).",
            canned.isEmpty(),
        )
    }

    @Test
    fun `El facade no vuelve a leer el reloj ni a elegir una frase al azar`() {
        val facade = codeLines("pipeline/VoicePipelineManager.kt")
        val temporal = facade.filter {
            it.contains("Calendar") || it.contains("java.time.") || it.contains(".random()") || it.contains(".shuffled(")
        }
        assertTrue(
            "El facade vuelve a derivar habla del reloj o del azar: $temporal. El momento del día " +
                "entra al prompt como dato (`HORA ACTUAL`), no como una banda de horas que escoge " +
                "una oración (issue #46).",
            temporal.isEmpty(),
        )
    }

    /**
     * La decisión «esto es solo un saludo» estaba duplicada: `UtterancePolicy` tenía su
     * lista y el facade otra de ocho entradas sin ninguna prueba. La guarda pide la
     * autoridad y denuncia la lista, no la frase.
     */
    @Test
    fun `Las palabras del saludo viven en un solo lugar`() {
        val lexical = Regex("\"buenas noches\"|\"buenos dias\"|\"buenos días\"|\"buenas tardes\"|\"saludos\"|\"que tal\"")
        val strays = (dialogSources + "skills/VoiceIntentRouter.kt" + "skills/FifoSkillRegistry.kt")
            .filter { it != "pipeline/session/UtterancePolicy.kt" }
            .flatMap { source -> codeLines(source).map { source to it } }
            .filter { (_, line) -> lexical.containsMatchIn(line) }
        assertTrue(
            "Volvió una segunda lista de saludos fuera de `UtterancePolicy`: $strays. La autoridad " +
                "léxica es una sola (ADR-0042) y el facade le pide la decisión con `isGreetingOnly`.",
            strays.isEmpty(),
        )
        assertTrue(
            "El facade dejó de pedirle el saludo a `UtterancePolicy`: volver a decidirlo acá " +
                "significa dos listas que se desalinean en cuanto alguien agrega una forma.",
            codeLines("pipeline/VoicePipelineManager.kt").any { it.contains("UtterancePolicy.isGreetingOnly(") },
        )
    }

    /**
     * Cómo se le presenta al modelo que la persona solo dijo la invocación es una regla,
     * no una frase de cada camino. Dos copias son la receta para que legacy y `SESSION`
     * saluden distinto por el mismo evento.
     */
    @Test
    fun `La invocación suelta se presenta una sola vez`() {
        val carriers = listOf(
            "pipeline/session/SpeechCognitionSeam.kt",
            "pipeline/session/VoiceSession.kt",
            "pipeline/session/VoiceSessionPipeline.kt",
            "pipeline/VoicePipelineManager.kt",
            "network/GroqDialogClient.kt",
            "network/CloudApiClient.kt",
        )
        val hits = carriers.flatMap { source ->
            codeLines(source).filter { it.contains("acaba de decir") }.map { source to it }
        }
        assertEquals(
            "El prompt de la invocación suelta está escrito en más de un fuente: $hits. Vive en " +
                "`SpeechCognitionSeam.kt` y los dos caminos lo comparten con `dialogPromptFor` (issue #46).",
            listOf("pipeline/session/SpeechCognitionSeam.kt"),
            hits.map { it.first }.distinct(),
        )
        assertEquals(1, hits.size)
        val canned = (
            codeLines("pipeline/session/VoiceSession.kt") +
                codeLines("pipeline/session/VoiceSessionPipeline.kt")
            ).filter { it.contains(Regex("speakResponse\\w*\\(\\s*\"")) }
        assertTrue(
            "La sesión volvió a locutar una frase armada: $canned. Lo que habla lo redacta el " +
                "modelo; el facade y la sesión solo locutan el payload del camino mecánico o el " +
                "fallback tipado (issue #46).",
            canned.isEmpty(),
        )
    }

    /**
     * La despedida se redacta y se recuerda; el router no la intercepta. Si el camino
     * mecánico volviera a contestar «duérmete», el facade locutaría «Fifo descansando.»
     * y el turno quedaría fuera de la ristra que se consolida al dormir.
     */
    @Test
    fun `La despedida del facade la redacta el modelo sin pasar por el router`() {
        val facade = codeLines("pipeline/VoicePipelineManager.kt")
        val blocks = facade.indices.filter { facade[it].contains("if (isSleepCommand(") }
        assertEquals(
            "Se esperaban los dos bloques de descanso del facade (ruta con y sin invocación).",
            2,
            blocks.size,
        )
        for (start in blocks) {
            val window = facade.drop(start).take(6)
            assertTrue(
                "El bloque de descanso dejó de hablar con el modelo: $window",
                window.any { it.startsWith("speakModelComposed(") },
            )
            assertTrue(
                "El descanso volvió a pasar por el camino mecánico, que responde con su frase " +
                    "enlatada: $window",
                window.none { it.contains("tryExecuteVoiceIntent(") },
            )
            val spoken = window.indexOfFirst { it.startsWith("speakModelComposed(") }
            val slept = window.indexOfFirst { it.startsWith("goToSleep(") }
            assertTrue(
                "El facade volvió a dormir antes de hablar y la despedida se corta: $window",
                spoken in 0 until slept,
            )
        }
        val helper = facade.dropWhile { !it.startsWith("private suspend fun speakModelComposed(") }.take(30)
        assertTrue(
            "El turno compuesto dejó de anotarse con la frase de la persona, así que la ristra " +
                "que consolida el sueño no vería el saludo ni la despedida: ${helper.take(30)}",
            helper.any { it.contains("activeSessionTurns.add(userText to reply)") },
        )
    }

    /**
     * La reanudación de una locución interrumpida pedía un `String`, así que el cliente
     * tenía que inventar algo cuando no había clave o la red caía: cinco conectores
     * escritos a mano de los que se escogía uno al azar. Con el turno tipado el fallo
     * viaja como estado y el llamador decide (#46 unidad 4b).
     */
    @Test
    fun `La reanudacion de una locucion interrumpida entrega el turno tipado`() {
        val carriers = listOf(
            "pipeline/session/SpeechCognitionSeam.kt",
            "network/GroqDialogClient.kt",
            "network/CloudApiClient.kt",
        )
        val sinTipo = carriers.flatMap { source ->
            codeLines(source)
                .filter { it.contains("fun generateNaturalResumption(") && !it.contains("): DialogTurn") }
                .map { "$source → $it" }
        }
        assertTrue(
            "Alguien devolvió la reanudación a `String`: $sinTipo. La costura entrega `DialogTurn` " +
                "para que el llamador resuelva el fallo; un `String` obliga a inventar una frase " +
                "cuando no hay modelo (issue #46).",
            sinTipo.isEmpty(),
        )
        assertEquals(
            "Se esperaban las dos declaraciones de la costura (interfaz y adaptadores) en el mismo fuente.",
            3,
            codeLines("pipeline/session/SpeechCognitionSeam.kt")
                .count { it.contains("fun generateNaturalResumption(") },
        )
    }

    @Test
    fun `El cliente de dialogo no vuelve a elegir un conector al azar`() {
        val client = codeLines("network/GroqDialogClient.kt")
        val azar = client.filter { it.contains(".random()") || it.contains(".shuffled(") }
        assertTrue(
            "El cliente volvió a resolver una duda de habla con azar: $azar. Un conector elegido al " +
                "azar no depende de nada que la persona haya dicho, así que no es una respuesta (issue #46).",
            azar.isEmpty(),
        )
        val stems = listOf(
            "Vi que quería decir algo",
            "Pensé que me iba a comentar",
            "Creí que tenía una duda",
            "Sentí que iba a decirme",
            "creí que me quería preguntar",
        )
        val conectores = client.mapIndexedNotNull { index, line ->
            if (stems.any { line.contains(it) }) "${index + 1}: $line" else null
        }
        assertTrue(
            "Volvió una familia de conectores armados a mano: $conectores. Sin modelo se retoma la " +
                "frase interrumpida, no se disfraza el hueco con una de cinco (issue #46).",
            conectores.isEmpty(),
        )
    }

    /**
     * El fallback de la reanudación no es una oración de relleno sino el hecho: la frase
     * que quedó a medias. Vive en un solo helper por camino; dos llamadores resolviendo
     * el turno por su cuenta es como vuelve la frase armada.
     */
    @Test
    fun `Sin modelo la reanudacion retoma la frase que quedo a medias`() {
        val session = codeLines("pipeline/session/VoiceSession.kt")
        val sites = session.filter { it.contains("generateNaturalResumption(") }
        assertEquals(
            "Un llamador volvió a pedir la reanudación cruda a la costura y hablaría el texto sin " +
                "resolver el fallo: $sites. La costura se llama desde un solo helper.",
            1,
            sites.size,
        )
        val helper = session
            .dropWhile { !it.startsWith("private suspend fun resumeInterruptedSpeech(") }
            .take(12)
        assertTrue(
            "La sesión dejó de retomar la frase interrumpida cuando el modelo no está: $helper",
            helper.any { it.contains("is DialogTurn.Unavailable -> interrupted") },
        )
        val facade = codeLines("pipeline/VoicePipelineManager.kt")
        val block = facade
            .dropWhile { !it.startsWith("private fun resumeInterruptedSpeechNaturally(") }
            .take(30)
        assertTrue(
            "El facade dejó de resolver el turno tipado al reanudar: $block",
            block.any { it.contains("is DialogTurn.Unavailable -> sentenceToResume") },
        )
        val literales = block.filter { it.contains(Regex("speakResponseChunk\\(\\s*\"")) }
        assertTrue(
            "El facade volvió a locutar una frase de relleno al reanudar: $literales",
            literales.isEmpty(),
        )
        assertTrue(
            "`VoiceSession` se construye por defecto con `InMemorySpeechCognitionAdapter`, que habla " +
                "frases de fixture. La única construcción de producción (`VoiceSessionPipeline`) tiene " +
                "que inyectar el cliente real; si alguna vez se omite el argumento, la reanudación " +
                "dejaría de venir del modelo sin que nada se ponga rojo.",
            codeLines("pipeline/session/VoiceSessionPipeline.kt").any { it.contains("speechCognition = cloudClient") },
        )
    }

    /**
     * `SpanishCoherenceValidator` era una segunda autoridad léxica: ~300 palabras, 44
     * comandos, 19 patrones y cinco aclaraciones que nunca se locutaban. Medido sobre
     * `b8277b0`: de 30 frases reales descartaba «ponme boleros» (score 0,40) y de 11
     * muestras de ruido retenía «Shutterstock». La regla que queda es estructural y
     * vive en `UtterancePolicy` (#46 unidad 4c).
     */
    @Test
    fun `SpanishCoherenceValidator no vuelve a ser una segunda autoridad lexica`() {
        val root = sourceRoot()
            ?: throw IllegalStateException(
                "No se localizó el fuente de la app; fije -Dfifo.source.root o FIFO_SOURCE_ROOT.",
            )
        val fuentes = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val identificacion = listOf(
            "SpanishCoherenceValidator",
            "SPANISH_CORE_LEXICON",
            "SHORT_VALID_COMMANDS",
            "CLARIFICATION_RESPONSES",
            "followUpAffirmations",
            "ILLEGAL_PATTERNS",
            ".isCoherent",
        )
        val familias = listOf(
            "no le alcancé a entender",
            "no le escuché bien",
            "no alcancé a comprender",
            "no alcancé a captar",
            "se escuchó un poco confuso",
        )
        val restos = fuentes.flatMap { file ->
            val nombre = file.relativeTo(root).path.replace('\\', '/')
            file.readText().lines().mapIndexedNotNull { index, line ->
                val golpe = (identificacion + familias).firstOrNull { line.contains(it) }
                if (golpe != null) "$nombre:${index + 1} → ${line.trim()}" else null
            } + if (nombre == "audio/SpanishCoherenceValidator.kt") listOf("$nombre (el archivo volvió)") else emptyList()
        }
        assertTrue(
            "Volvió una segunda autoridad léxica sobre el habla: $restos. Quién abre un turno " +
                "lo decide UtterancePolicy, y si hace falta aclarar algo lo redacta el modelo " +
                "(issue #46, regla 1).",
            restos.isEmpty(),
        )
    }

    /**
     * La decisión de usabilidad tiene una sola dueña y es estructural: si `isUsableTranscript`
     * vuelve a necesitar una lista de palabras, deja de ser estructural y vuelve a rechazar
     * habla real por vocabulario desconocido.
     */
    @Test
    fun `la regla de usabilidad es estructural y no tiene diccionario`() {
        val policy = codeLines("pipeline/session/UtterancePolicy.kt")
        val inicio = policy.indexOfFirst { it.startsWith("fun isUsableTranscript(") }
        val fin = policy.indexOfFirst { it.startsWith("private const val SPANISH_VOWELS") }
        assertTrue(
            "Se perdió la regla de usabilidad en la política léxica (inicio=$inicio, fin=$fin).",
            inicio >= 0 && fin > inicio,
        )
        val bloque = policy.subList(inicio, fin)
        val literales = bloque
            .flatMap { Regex("\"([^\"]*)\"").findAll(it) }
            .map { it.groupValues[1] }
            .toList()
        assertEquals(
            "La regla de usabilidad volvió a apoyarse en palabras escritas a mano: $literales. Solo " +
                "puede apoyarse en la estructura de la palabra; el sentido lo juzga el modelo.",
            listOf(" "),
            literales,
        )
    }

    /** Los dos caminos consultan la misma regla; un resolver inline en cada llamador es como renace la lista. */
    @Test
    fun `los dos caminos delegan la usabilidad en la politica lexica`() {
        val facade = codeLines("pipeline/VoicePipelineManager.kt")
        assertTrue(
            "El facade dejó de delegar la usabilidad en `UtterancePolicy`: " +
                facade.filter { it.contains("isUsableTranscript") },
            facade.any { it == "private fun isUsableTranscript(text: String): Boolean = UtterancePolicy.isUsableTranscript(text)" },
        )
        assertEquals(
            "Se esperaban los dos sitios del facade (texto y audio) consultando la misma regla.",
            2,
            facade.count { it.contains("if (!isUsableTranscript(") },
        )
        assertTrue(
            "La ventana de follow-up del camino `SESSION` dejó de filtrar transcripciones ilegibles; " +
                "sin \"Fifo\" obligatorio, ese era el único candado contra el murmullo.",
            codeLines("pipeline/session/VoiceSession.kt")
                .any { it.contains("if (!UtterancePolicy.isUsableTranscript(text))") },
        )
    }

    /**
     * Borrar el glosario no borra la promesa. Decidir si un audio tiene sentido —idioma,
     * coherencia, si es una pregunta de verdad— no se hace con listas de palabras: lo
     * juzga el modelo y lo redacta él (#46 unidad 4c).
     */
    @Test
    fun `el sentido de un audio dudoso lo juzga el modelo`() {
        val prompt = codeLines("network/GroqDialogClient.kt")
        val regla = prompt.filter { it.contains("AUDIO DUDOSO") }
        assertTrue(
            "El prompt dejó de encargarle al modelo el juicio sobre un audio dudoso. Sin el " +
                "glosario borrado, la regla estructural solo ve palabras ilegibles; el idioma y " +
                "el sentido los decide el modelo (issue #46).",
            regla.isNotEmpty(),
        )
        val dictado = prompt.filter { Regex("AUDIO DUDOSO.*\"[^\"]{15,}\"").containsMatchIn(it) }
        assertTrue(
            "La regla del audio dudoso volvió a dictar la oración que hay que hablar: $dictado. " +
                "Encarga la acción; la frase la compone el modelo.",
            dictado.isEmpty(),
        )
    }

    /**
     * Las ramas del fast-path que no tienen herramienta —modo continuo, confirmar un
     * destino pendiente, cancelar la ruta— entregan el hecho en `data` y quedan en la
     * ristra; la frase la redacta el modelo con la acción ya ejecutada (#46 4d). Antes
     * cada rama locutaba su propia oración escrita a mano y el router además era dueño
     * del descanso, que cierra quien invoca.
     */
    @Test
    fun `El fast-path entrega hechos y no frases`() {
        val root = sourceRoot()
            ?: throw IllegalStateException(
                "No se localizó el fuente de la app; fije -Dfifo.source.root o FIFO_SOURCE_ROOT.",
            )
        val enlatados = listOf(
            "Modo continuo activado.",
            "Ruta iniciada hacia",
            "detuve las indicaciones",
            "Fifo descansando.",
            "go_to_sleep",
        )
        val restos = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            val nombre = file.relativeTo(root).path.replace('\\', '/')
            file.readText().lines().mapIndexedNotNull { index, line ->
                val trimmed = line.trim()
                val golpe = enlatados.firstOrNull { line.contains(it) }
                val comentario = trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")
                if (golpe == null || comentario) null else "$nombre:${index + 1} → $trimmed"
            }
        }.toList()
        assertTrue(
            "Volvió una frase enlatada del fast-path o el contrato de descanso: $restos. Las ramas " +
                "sin herramienta devuelven el hecho en `data` y lo redacta el modelo; el descanso " +
                "lo cierra quien invoca (issue #46 4d).",
            restos.isEmpty(),
        )

        val router = codeLines("skills/VoiceIntentRouter.kt")
        val frases = router.filter { it.contains("spokenFeedback =") }
        assertTrue(
            "El router volvió a escribir una frase para locutar: $frases. Sus ramas locales " +
                "devuelven `spokenFeedback` vacío y el hecho en `data`.",
            frases.isNotEmpty() && frases.all { it.endsWith("spokenFeedback = \"\",") },
        )
    }

    /**
     * El hecho ya se ejecutó: narrarlo no es repetirlo. Los dos caminos entregan el prompt
     * compartido y le quitan el catálogo de herramientas al turno, porque un modelo que
     * vuelve a tener `open_navigation_directions` delante puede iniciar la ruta dos veces.
     */
    @Test
    fun `El hecho ya ejecutado se narra sin devolverle herramientas al modelo`() {
        val session = codeLines("pipeline/session/VoiceSession.kt")
        assertTrue(
            "La sesión volvió a locutar el resultado mecánico sin mirar si viene vacío: sin esa " +
                "mira el hecho del router se queda sin narrar y la persona no oye respuesta.",
            session.any { it.contains("mechanical.spokenFeedback.isNotBlank()") },
        )
        assertTrue(
            "La sesión volvió a hablar el payload mecánico tal cual, aunque venga vacío.",
            session.none { it.contains("DialogTurn.Spoken(it.spokenFeedback)") },
        )
        assertEquals(
            "Se esperaba que la sesión narre el hecho con el prompt compartido y sin catálogo de " +
                "herramientas.",
            1,
            session.count {
                it.contains("generateDialogTurn(factPromptFor(queryForLlm, mechanical), null, speaker)")
            },
        )

        val facade = codeLines("pipeline/VoicePipelineManager.kt")
        assertEquals(
            "El facade dejó de narrar el hecho del fast-path: volvería a locutar un payload vacío.",
            1,
            facade.count {
                it.contains("speakModelComposed(query, factPromptFor(query, directResult), withTools = false)")
            },
        )
        assertEquals(
            "El turno compuesto volvió a llevar catálogo para todos los casos: el turno del hecho " +
                "ya ejecutado tiene que quedarse sin herramientas.",
            1,
            facade.count { it.contains("cloudClient.chat(prompt, if (withTools) skillRegistry else null)") },
        )
    }

    /**
     * Una sola construcción del prompt del hecho, en la costura: dos copias son la receta
     * para que `SESSION` y el facade narren la misma acción de distinto modo.
     */
    @Test
    fun `La instruccion de narrar un hecho tiene una sola duena`() {
        val seam = codeLines("pipeline/session/SpeechCognitionSeam.kt")
        assertEquals(
            "Se esperaba una sola construcción del prompt del hecho en la costura.",
            1,
            seam.count { it.contains("internal fun factPromptFor(") },
        )
        assertTrue(
            "El prompt del hecho dejó de encargar la acción. Sin «no la vuelvas a ejecutar» el " +
                "modelo puede repetir la acción que ya ocurrió.",
            seam.any { it.contains("no la vuelvas a ejecutar") },
        )

        val root = sourceRoot()
            ?: throw IllegalStateException(
                "No se localizó el fuente de la app; fije -Dfifo.source.root o FIFO_SOURCE_ROOT.",
            )
        val copias = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            val nombre = file.relativeTo(root).path.replace('\\', '/')
            file.readText().lines()
                .filter { line ->
                    line.contains("no la vuelvas a ejecutar") &&
                        !line.trim().startsWith("*") && !line.trim().startsWith("//")
                }
                .map { nombre }
        }.distinct().toList()
        assertEquals(
            "La instrucción de narrar un hecho se copió en más de un fuente: $copias. Vive en la " +
                "costura para que los dos caminos la compartan (issue #46).",
            listOf("pipeline/session/SpeechCognitionSeam.kt"),
            copias,
        )
    }

    /**
     * Las tres ramas que no pasan por una skill tampoco quedan fuera de la ristra. Si el
     * agente no ve que ya confirmó o canceló una ruta, no reconoce el patrón cuando la
     * persona lo pide dos veces y repite la acción (#46 4d, ADR-0051).
     */
    @Test
    fun `Las acciones del router sin herramienta dejan rastro en la ristra`() {
        val router = codeLines("skills/VoiceIntentRouter.kt")
        val anotadas = router.filter { it.contains("recordAction(\"") }
        assertEquals(
            "Se esperaban las tres ramas del router que anotan su acción: modo continuo, " +
                "confirmar un destino y cancelar la ruta. Quedaron: $anotadas",
            3,
            anotadas.size,
        )
        assertTrue(
            "El registro dejó de inyectarse desde el grafo: el router escribe estado global por " +
                "su cuenta o ya no deja rastro.",
            codeLines("skills/FifoSkillRegistry.kt").any {
                it.contains("graph.interactions.recordAction(name, InteractionOrigin.FAST_PATH, args)")
            },
        )
    }

    private fun sourceRoot(): File? {
        val tail = "src/main/java/com/fifo/voicepipeline"
        val override: String? = System.getProperty("fifo.source.root") ?: System.getenv("FIFO_SOURCE_ROOT")
        if (override != null && File(override, tail).isDirectory) return File(override, tail)
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, tail)
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        return null
    }

    private fun readSource(relative: String): String {
        val tail = "src/main/java/com/fifo/voicepipeline/$relative"
        val override: String? = System.getProperty("fifo.source.root") ?: System.getenv("FIFO_SOURCE_ROOT")
        val workingDir: String = System.getProperty("user.dir") ?: "."
        val roots = buildList {
            if (override != null) add(File(override))
            var dir: File? = File(workingDir).absoluteFile
            while (dir != null) {
                add(File(dir, tail))
                dir = dir.parentFile
            }
        }
        val file = roots.firstOrNull { it.isFile }
            ?: throw IllegalStateException(
                "No se encontró $tail desde ${System.getProperty("user.dir")}. " +
                    "Esta prueba de contrato necesita el fuente de la app; fija " +
                    "-Dfifo.source.root o FIFO_SOURCE_ROOT si el módulo se evalúa desde otro directorio.",
            )
        return file.readText()
    }

    private companion object {
        const val USER_ID = "usr_carmen"

        /** Los dos embudos por los que toda habilidad llega al modelo (#46 5a). */
        val FAILURE_FUNNELS = listOf("skills/FifoSkillRegistry.kt", "network/GroqDialogClient.kt")

        /** Las claves con las que un fallo se vuelve narrable para el modelo. */
        val FAILURE_FACT_KEYS = setOf("skill", "error", "detail")

        /**
         * El trinquete llegó a cero (#46 5c).
         *
         * 5a fijó el camino mecánico y los dos embudos (19 fallos con oración en 5 archivos);
         * 5b convirtió la familia de crisis de `ProfileDatabaseSkill` (12 → 0, quedaron 7 en 4
         * habilidades); 5c convirtió esas cuatro —`ContactsSkill`, `NavigationDirectionsSkill`,
         * `ReminderSkill`, `WebSearchSkill`— y el barrido de todo `src/main` da 0 en 0 archivos.
         *
         * Queda vacío a propósito: ya no hay una familia tolerada. Cualquier oración armada en
         * un fallo es un fallo sin arreglar, no una entrada nueva de esta tabla. Lo que sigue
         * abierto es otra cosa y se mide aparte: las claves que `compactData` no publica.
         */
        val TALKING_FAILURE_RATCHET = emptyMap<String, Int>()

        /**
         * Las habilidades cuyas ramas de fallo tienen que ser narrables, contadas por bloque.
         *
         * Las cuatro primeras las convirtió 5c. `SendSmsSkill` entra en 5d: ya devolvía
         * `spokenFeedback` vacío, pero su razón viajaba en `outcome` y sus cinco claves no
         * estaban en el filtro, así que el modelo recibía `data = {}`. Tiene dos bloques de
         * fallo: el veredicto del módem y el helper `refused`.
         */
        val CONVERTED_SKILLS = listOf(
            "skills/ContactsSkill.kt",
            "skills/NavigationDirectionsSkill.kt",
            "skills/ReminderSkill.kt",
            "skills/WebSearchSkill.kt",
            "skills/SendSmsSkill.kt",
        )

        val CONVERTED_FAILURE_BLOCKS = mapOf(
            "skills/ContactsSkill.kt" to 2,
            "skills/NavigationDirectionsSkill.kt" to 1,
            "skills/ReminderSkill.kt" to 3,
            "skills/WebSearchSkill.kt" to 2,
            "skills/SendSmsSkill.kt" to 2,
        )

        /**
         * Las claves de un éxito que el filtro no publica, con su razón medida (#46 5f).
         *
         * No es una familia tolerada: cada entrada dice por qué el modelo no puede usar ese
         * dato. Una clave nueva que el filtro descarta es un hueco, no una entrada más de
         * esta tabla. `id` no aparece: viaja anidado dentro de `reminders` y sí llega.
         */
        val SUCCESS_KEY_EXCLUSIONS = mapOf(
            "keep_listening" to "bandera de control: la leen VoiceSession y VoicePipelineManager",
            "icon" to "presentación de la UI, no un hecho",
            "rssi" to "dBm crudo: nada en el árbol publica qué significa, el modelo lo inventaría",
            "hour" to "la misma hora que ya viaja en time_formatted y date",
            "minute" to "la misma hora que ya viaja en time_formatted y date",
            "period" to "la misma hora que ya viaja en time_formatted y date",
            "destination_lat" to "ningún esquema del catálogo acepta una coordenada",
            "destination_lon" to "ningún esquema del catálogo acepta una coordenada",
        )
    }
}
