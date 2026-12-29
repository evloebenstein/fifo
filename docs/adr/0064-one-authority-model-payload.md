# ADR-0064: Una sola autoridad de lo que el modelo ve

**Status:** Accepted

**Date:** 2026-12-20

**Author:** #46 — el filtro tenía tres caminos y dos criterios (unidad 5e)

---

## Context

5d le dio dueño al filtro de claves (`ToolPayloadFilter`) y una aserción de cableado:
el embudo tiene que llamar al dueño. Lo que no midió es que **un resultado de
herramienta se serializa para el modelo en tres sitios**, y solo uno pasaba por el
dueño:

| Camino | Sitio | Qué mandaba |
| :--- | :--- | :--- |
| Primera ronda de herramientas | `network/GroqDialogClient.kt:370` | `ToolPayloadFilter.compact(result.data)` |
| Segunda ronda (herramienta encadenada) | `network/GroqDialogClient.kt:458` | `res.data` **crudo** |
| Narración del hecho que resolvió el fast-path | `pipeline/session/SpeechCognitionSeam.kt:53` | `result.data` crudo menos su **propia** lista `CONTROL_FACT_KEYS = setOf("keep_listening")` |

El mismo payload llegaba distinto según por dónde entraba la persona: una herramienta
que el modelo encadenaba veía todo, y la misma herramienta en primera ronda veía el
allowlist. Y la narración del hecho tenía una segunda lista de exclusión escrita a
mano, que es exactamente el defecto que 5d cerró en el embudo, un archivo más allá.

La guarda de 5d no lo veía porque buscaba `compact(result.data)`: la segunda ronda
usa `res`, así que era invisible para la aserción.

Medido sobre `91aa709` (el merge de 5d): **69 claves publicadas, 84 claves usadas en
payloads literales, 44 descartadas**.

### Unificar no es gratis

La narración del hecho mandaba todo. Al pasarla por el filtro, las claves que solo
viajaban por ahí **desaparecen**: el modelo recibe el encargo de informar sin el
hecho. Tres grupos, auditados por consumidor antes de tocar el allowlist:

- **Hechos del router sin herramienta** (`continuous_listening`, `navigation_started`,
  `navigation_cancelled`): **cero lectores en `src/main`** fuera del router que los
  produce. Existen para narrarse; sin publicarlos el encargo queda vacío.
- **El localizador** (`last_address`, `last_seen_time`): la rama sin coordenadas de
  `FindFifoDeviceSkill` devuelve `success` calculado y `spokenFeedback` vacío, así que
  cae en la narración del hecho. Sin esas dos claves el modelo no puede decir ni
  cuándo ni dónde se vio al robot.
- **El id del recordatorio** (`reminder_id`, `reminders`): `manage_reminders` publica
  `reminder_id` como parámetro (`skills/ReminderSkill.kt:38`) y lo lee antes que el
  título (`:62`, ramas `:69` y `:92`), pero el listado —el único sitio donde un id
  aparece (`:181`)— estaba entero fuera del filtro. El modelo **no podía obtener un id
  nunca**: la rama por id era inalcanzable desde él y solo sobrevivía el rescate por
  substring del título. Misma clase que `has_explicit_consent` en 3c: un parámetro
  publicado que nadie puede ejercer.

## Decision

### 1. Los tres caminos llaman al mismo dueño

`GroqDialogClient` filtra también la segunda ronda (`ToolPayloadFilter.compact(res.data)`)
y `factPromptFor` filtra con `ToolPayloadFilter.compact(result.data)`. Se **borró**
`CONTROL_FACT_KEYS` de la costura: no queda una segunda lista de exclusión en el árbol.

### 2. El criterio de publicación queda escrito donde se lee

En el KDoc de `ToolPayloadFilter`, no en un documento aparte:

> Se publica una clave si el modelo la necesita para **componer la respuesta** o para
> **ejercer un parámetro que el catálogo ya publica**. No se publica una bandera de
> control que solo lee el pipeline.

`keep_listening` la consumen `VoiceSession` (`pipeline/session/VoiceSession.kt:526`) y
`VoicePipelineManager` (`pipeline/VoicePipelineManager.kt:1782`) para abrir la ventana
de seguimiento. No es un hecho que valga la pena narrar, y sigue fuera.

### 3. Siete claves entran, ninguna sale

`continuous_listening`, `navigation_started`, `navigation_cancelled`, `last_address`,
`last_seen_time`, `reminder_id`, `reminders`. **69 → 76 publicadas; 44 → 37
descartadas**, las 84 usadas sin cambio.

Lo que **no** entró, con la razón medida:

- `destination_lat` / `destination_lon` (`MapsSkill`): ningún esquema del catálogo
  acepta una coordenada como parámetro, y la frase de la herramienta ya lleva el
  destino. Sin consumidor.
- `room`, `rssi`, `count`, `temperature_celsius`, `condition`, `wind_kmh`,
  `apparent_celsius`, `name`, `role`, `formatted_phone`, `sources`, `source`: son de
  **éxitos que locutan su propia frase**. Entran cuando la frase se vaya (5f), no
  antes: publicarlos ahora no cambia lo que la persona oye.
- `latitude` / `longitude` ya estaban publicadas para el contexto de ubicación; no se
  tocaron.

### 4. La guarda cubre los tres sitios y prohíbe el payload crudo

`NoFabricatedContentContractTest` exige las tres llamadas por nombre de camino, y
además prohíbe `"data" to res.data` / `"data" to result.data` en el embudo y
`result.data.entries` en la costura: una serialización nueva que mande `data` crudo se
pone roja aunque las tres llamadas viejas sigan ahí.

## Verification

Todo medido en este árbol, no estimado.

| Qué | Resultado |
| :--- | :--- |
| Suite completa (`:app:testDebugUnitTest --rerun`) | **805** pruebas (801 en `91aa709` + 4 nuevas), 0 rojos, 0 errores, 83 XML, 0 líneas `e:` |
| Suite objetivo (5 clases) | 102 pruebas, 0 rojos, 0 errores, 5 XML |
| Claves publicadas vs. `91aa709` | 69 → 76; las 7 nuevas son exactamente las del criterio; 0 quitadas |
| Hueco del filtro (`gap5d.py`) | 84 claves literales usadas, 37 descartadas, **0 en fallos literales** |
| Sondas M1..M6 | las seis se ponen rojas; los seis archivos restaurados byte a byte (sha256) |

Las cuatro pruebas nuevas:

- `los tres caminos que hablan con el modelo usan el mismo filtro` (contrato).
- `el id del listado llega al modelo y sirve para completar` (`ReminderSkillTest`):
  recorre listar → obtener el id del payload **filtrado** → completar por id.
- `testRouterFactsSurviveTheFilterTheModelSees` (`VoiceIntentRouterTest`): las tres
  ramas sin herramienta pasan por el filtro real y sus hechos sobreviven.
- `testLocatorFactsReachTheModelThroughTheSameFilter` (`VoiceSessionFastPathTest`):
  el fallo del localizador llega con dirección y hora, y el encargo dice «no pudo
  completarla».

### Sondas

| Sonda | Mutación | Qué se puso rojo |
| :--- | :--- | :--- |
| M1 | la segunda ronda vuelve a `res.data` | la guarda → «un camino dejó de usar el dueño del filtro: [GroqDialogClient: segunda ronda (encadenada)]» (46 pruebas, 1 rojo) |
| M2 | la costura vuelve a `result.data.entries` | la guarda + `testFactWithoutPayloadIsNarratedByTheModelAndOpensTheWindow` → «la bandera de la ventana no es un hecho que valga la pena narrar» (59 pruebas, 2 rojos) |
| M3 | se despublican los tres hechos del router | `testRouterFactsSurviveTheFilterTheModelSees` (`{}` en vez de `on`) + la prueba de la ventana (31 pruebas, 2 rojos) |
| M4 | se despublican `last_address` / `last_seen_time` | `testLocatorFactsReachTheModelThroughTheSameFilter` → «la dirección no llegó al modelo» (13 pruebas, 1 rojo) |
| M5 | se despublican `reminder_id` / `reminders` | `el id del listado llega al modelo y sirve para completar` → «el listado no llegó al modelo» (10 pruebas, 1 rojo) |
| M6 | se **publica** `keep_listening` | `testFactWithoutPayloadIsNarratedByTheModelAndOpensTheWindow` → la bandera se narró (13 pruebas, 1 rojo) |

M6 es la sonda del criterio, no del cableado: prueba que la exclusión de las banderas
de control también muerde, y que no se puede arreglar un hueco publicando todo.

## Limits

- **El censo lee `success = false` literal.** Cuatro sitios calculan el éxito:
  `FindFifoDeviceSkill:87` (`hasCoordinates`) y `NavigationDirectionsSkill:138`, `:207`
  (`navSuccess`), `:302` (`success`). La afirmación de ADR-0063 «0 bloques de fallo con
  claves ocultas» contaba **solo fallos literales**; queda corregida ahí.
- **Los tres sitios de navegación hablan de éxito cuando fallan** y no emiten `error`:
  defecto de la clase 5a, no de esta unidad. Van en 5f con el resto de las frases.
  *Enmienda (ADR-0066, #46 5g): no fue 5f sino 5g. 5f cambió lo que el modelo ve; la frase
  condicional y el `error` del fallo del mapa los cerró 5g, junto con el hermano medido
  `MapsSkill`, que publicaba el parámetro `open_screen_map` como resultado.*
- **Las 37 claves que siguen fuera son de éxitos.** Fuera del fast-path quedan **40
  sitios de éxito** (18 con frase literal, 18 con frase calculada, 4 vacíos) y **21 con
  claves ocultas**: las 36 plantillas siguen locutándose tal cual. Esta unidad no tocó
  **ninguna frase**. *Enmienda (ADR-0065, #46 5f): «siguen locutándose tal cual» es falso
  en el camino de herramientas. `GroqDialogClient` guarda la frase en `lastSpokenFallback`
  y solo la locuta si el follow-up del modelo no devolvió texto; toda locución literal es
  del camino mecánico. El defecto era que el sobre la llamaba `spoken_feedback` sin que
  ningún prompt la mencionara, con los hechos fuera del filtro.*
- **La guarda lee dos archivos.** La prohibición de `data` crudo cubre el embudo y la
  costura; un cuarto camino en un archivo nuevo no se pone rojo solo. Lo que sí queda
  fijo es que los tres conocidos no pueden volver a divergir.
- **No hay llamada al modelo.** Las pruebas llegan hasta el filtro real y hasta el
  prompt que recibe la costura; que el modelo redacte bien con el hecho es
  comportamiento del LLM, no de este árbol.
- **La familia mecánica conserva su frase** por decisión explícita de latencia. Lo que
  cambió es lo que el modelo ve cuando la frase está vacía.

## Invariants

- Todo camino que serializa un resultado de herramienta para el modelo pasa por
  `ToolPayloadFilter`. No existe una segunda lista de exclusión.
- Una clave se publica porque el modelo la necesita para componer o para encadenar;
  una bandera que solo lee el pipeline no es un hecho y no se narra.
- Un parámetro que el catálogo publica tiene que ser obtenible de algún payload
  publicado. Si no, la rama que lo lee es inalcanzable desde el modelo.