# ADR-0067: El rumbo es un número, no una oración

**Status:** Accepted

**Date:** 2026-12-30

**Author:** #46 — la orientación no tenía productor de hechos en ningún camino (unidad 5h)

---

## Context

ADR-0066 dejó el hueco declarado en sus Limits: `turnInfo.instruction` y `cardinal` se calculan en
`NavigationDirectionsSkill` y solo entran en la frase. Medido antes de escribir código, el hueco era
**más ancho que esa declaración**.

`git grep -n differenceDegrees 92aa346 -- android-app/app/src` devuelve **dos líneas en todo el
árbol**: la construcción (`location/FifoOrientationHelper.kt:158`) y la declaración (`:166`).
**Cero lectores**, ni en producción ni en pruebas. El número que dice cuánto tiene que girar la
persona se calculaba en cada guía y se tiraba.

Lo que sí viajaba era la oración. Cuatro caminos hablan de orientación y los cuatro mandaban
`instruction`:

| Camino | Qué mandaba en `92aa346` |
| :--- | :--- |
| `open_navigation_directions` | la frase con `turnInfo.instruction` (`:136`, `:148`) o `closest.relativeDirection` (`:241`); **ninguna clave de rumbo en `data`** en ninguno de los siete sitios de retorno |
| `manage_navigation_session` | `"relative_instruction" to report?.relativeInstruction` (`:191`) más `cardinal_direction` (`:192`) |
| system prompt de la ruta activa | `report.relativeInstruction` interpolado (`location/FifoNavigationManager.kt:364`) **y una plantilla de ejemplo con la indicación adentro** (`:366`) |
| aviso autónomo | `notice.relativeInstruction` (`network/GroqDialogClient.kt:156`) |

La plantilla del prompt es el peor de los cuatro: no es un dato que el modelo pueda ignorar, es una
respuesta de ejemplo que se le pide imitar —«ej: "Para ir al X, gire a su derecha y camina unas N
cuadras por Y"»—. Con la oración delante y ningún número, repetir el respaldo era lo más barato: el
mismo defecto que ADR-0065 midió con `spoken_feedback`, un nivel más arriba y con más fuerza, porque
un ejemplo en el system prompt pesa más que una clave en un payload.

El filtro tenía además cuatro claves de rumbo **sin productor**. Medido sobre `92aa346`:

| Clave publicada | Productor real |
| :--- | :--- |
| `cardinalDirection` (`network/ToolPayloadFilter.kt:39`) | ninguno: la grafía que sí se emite es `cardinal_direction` (`NavigationSessionSkill:192`) y `cardinal` anidado en `nearby_places` (`MapsSkill:155`) |
| `heading` (`:40`) | ninguno: `heading` es una variable local del prompt (`FifoNavigationManager:329`), nunca una clave de payload |
| `turn` (`:57`) | ninguno en todo `src/main` |
| `relative_instruction` | uno solo: la oración de la sesión de ruta (`NavigationSessionSkill:191`) |

Una clave que nadie produce no es información: es la invitación a que un productor futuro elija la
grafía equivocada y crea que el modelo la ve.

## Decision

### 1. El hecho tiene un solo dueño

`skills/OrientationFacts.kt` (22 líneas) es el único lugar que escribe el vocabulario de orientación:

```kotlin
internal fun orientationFacts(
    cardinalDirection: String,
    turnDegrees: Int,
    isFacingTarget: Boolean
): Map<String, Any?>
```

- `cardinal_direction`: hacia dónde queda el destino.
- `turn_degrees`: giro **en sentido horario desde donde apunta el teléfono hasta el destino**.
  0 = de frente, 90 = a su derecha, 180 = a sus espaldas, 270 = a su izquierda.
- `facing_target`: si ya apunta hacia allá.

Los seis sitios de `NavigationDirectionsSkill` que tienen rumbo lo suman a su `data` y el
`snapshot()` de `NavigationSessionSkill` también. La convención va escrita en el `description` de
las dos herramientas, porque un número sin convención es otro hueco que el modelo rellena solo.

### 2. El número nace en el productor, no en la skill

`SpokenRouteGuidance`, `NearbyPlaceMatch`, `NavigationGuidanceReport` y `NavigationNotice` pasan a
llevar `turnDegrees` (y `isFacingTarget` donde no estaba). **Nueve sitios de construcción** lo llenan
con `turnInfo.differenceDegrees`: tres en `FifoLocationHelper` y seis en `FifoNavigationManager` (el
informe más los cinco avisos). Una skill no vuelve a calcular el giro: lo lee del modelo que ya lo
trae.

### 3. Los dos prompts mandan el número

- **Ruta activa** (`buildSystemPromptContext`): la línea de indicación relativa pasa a
  `GIRO RELATIVO: N° …` con la convención completa y `Ya apunta hacia allá: sí/no`. La REGLA DE ORO
  pierde la plantilla de ejemplo y encarga redactar «con el giro relativo, el rumbo y la distancia
  restante de arriba, redactado con tus palabras según lo que la persona acaba de decir». Conserva
  sus dos invariantes: responder siempre y «NUNCA digas que no te acuerdas ni inventes otra
  dirección».
- **Aviso autónomo** (`narrateNavigationNotice`): `Giro relativo: N° …` con la misma convención, en
  vez de la oración. El encargo de redactar en una o dos oraciones no cambia.

### 4. La oración queda solo para el respaldo

`NavigationGuidanceReport.relativeInstruction` **se borró**: al salir del prompt se quedó sin lector
en todo el árbol, y un campo que nadie lee es la misma clase de defecto que una clave que nadie
produce. `NavigationNotice.relativeInstruction` sigue porque lo lee `fallbackSpeech()` (rama
`OFF_COURSE`), y `SpokenRouteGuidance.relativeDirection` / `NearbyPlaceMatch.relativeDirection`
siguen porque alimentan la frase de respaldo de la guía verbal. El respaldo offline no se toca:
sin red o sin cuota la persona sigue recibiendo una indicación.

### 5. El filtro pierde cuatro claves muertas y gana dos

**105 → 103**, medido sobre el árbol y sobre `92aa346`. Entran `turn_degrees` y `facing_target`;
salen `cardinalDirection`, `heading`, `turn` y `relative_instruction`. `cardinal_direction` ya estaba
publicada: no se agregó, se le dio productor en los seis sitios con rumbo que no lo tenían.

## Verification

Todo medido en este árbol, no estimado. Ninguna prueba lee documentos (`AGENTS.md`, `docs/adr`,
`README.md`, `"docs/` sobre `src/test`: **0** coincidencias), así que las cifras valen para los
fuentes Kotlin del commit.

| Qué | Resultado |
| :--- | :--- |
| Suite completa (`:app:testDebugUnitTest --rerun`, árbol restaurado tras las sondas) | **825** pruebas (820 en `92aa346` + 5 nuevas), 0 rojos, 0 errores, 6 omitidos, 84 XML, 0 líneas `e:`, BUILD SUCCESSFUL en 48 s |
| Suite objetivo (6 clases) | **117** pruebas, 0 rojos, 0 errores, 0 omitidos, 6 XML, 0 líneas `e:` (`GeoIntentSeamTest` 25, contrato 51, `VoiceIntentRouterTest` 18, `NavigationNoticeDispatcherTest` 10, `DialogFailureTypingTest` 8, `NavigationNoticeQueueTest` 5) |
| `differenceDegrees` en `92aa346` (`git grep -n … -- android-app/app/src`) | **2 líneas en todo el árbol**: la construcción (`location/FifoOrientationHelper.kt:158`) y la declaración (`:166`). Cero lectores |
| Claves publicadas | 105 → **103**, únicas en ambos; entran `facing_target` y `turn_degrees`; salen `cardinalDirection`, `heading`, `relative_instruction` y `turn`; 0 duplicados |
| Cableado del productor | **9 sitios**: 3 en `FifoLocationHelper` (`:453`, `:609`, `:770`) y 6 en `FifoNavigationManager` (informe `:305`; avisos `:462`, `:504`, `:533`, `:559`, `:577`). Los nueve leen `turnInfo.differenceDegrees` y `turnInfo.isFacingTarget` |
| Retornos de la guía | **7**: seis con rumbo y `missing_destination` (`:170`), que no lleva |
| Barrido de frases de giro literales en `src/main` | **0** fuera de `FifoOrientationHelper`, `NavigationNotice`, `ToolPayloadFilter` y `OrientationFacts` |
| Campos sin lector | `.spokenGuidance` y `.bearing`: **0** lectores en `src/main` y `src/test` |
| EOL de los 20 archivos tocados | **0** archivos mixtos |
| Sondas N1..N10 | las **diez** se ponen rojas, `errores=0` y `e:=0` en las diez; los diez archivos restaurados byte a byte (sha256); sin respaldos dentro del worktree |

Los 6 omitidos son los experimentos con puerta de entorno (`FIFO_WAKEWORD_EXPERIMENT`,
`FIFO_SPEAKER_EXPERIMENT`, `FIFO_REAL_SPEECH_POOL` y los directorios de exportación). No se
saltó ni se debilitó ninguna prueba para llegar a verde.

Las cinco pruebas nuevas:

- `GeoIntentSeamTest` (4): el giro al confirmar un destino pendiente, el del local encontrado, el
  de la ruta hablada y el de la sesión de ruta. Las cuatro leen el sobre real con
  `ToolPayloadFilter.toolPayload(result)["data"]` y afirman además que la oración de respaldo
  **no** es un valor del mapa.
- `NoFabricatedContentContractTest` (1): `el rumbo viaja como numero y la oracion queda de
  respaldo` —cuenta las llamadas al dueño (6 + 1) y los retornos (7), veta la oración en los dos
  prompts y el campo muerto del informe, veta las cuatro claves sin productor, exige las dos
  nuevas y cuenta los nueve sitios del productor—.

Las tres pruebas de 5g que ya inyectaban el fallo del mapa se extendieron con aserciones de
orientación, y las fixtures de `NavigationNotice`, `NearbyPlaceMatch` y `SpokenRouteGuidance` en
cinco clases llevan ahora el giro.

### Sondas

| Sonda | Mutación | Qué se puso rojo |
| :--- | :--- | :--- |
| N1 | el dueño deja de publicar `turn_degrees` | las cuatro del giro, las tres de 5g extendidas y la guarda (76, **8 rojos**) |
| N2 | el dueño elige la grafía muerta `"turn"` | los mismos ocho (76, 8 rojos) |
| N3 | la ruta hablada deja de sumar el rumbo | «publica el giro de la ruta hablada» + la guarda (76, 2 rojos) |
| N4 | la sesión de ruta deja de sumar el rumbo | «publica el giro y no la oración de respaldo» + la guarda (76, 2 rojos) |
| N5 | el prompt de la ruta activa vuelve a la oración armada | la guarda (76, 1 rojo) |
| N6 | el aviso autónomo vuelve a mandar `notice.relativeInstruction` | la guarda (76, 1 rojo) |
| N7 | el productor de la ruta hablada fija el giro en 0 | la guarda (76, 1 rojo); **sobrevivió a la primera pasada** |
| N8 | el productor del informe desafina el giro un grado | «publica el giro y no la oración de respaldo» (76, 1 rojo) |
| N9 | el filtro descarta `turn_degrees` y `facing_target` | los mismos ocho que N1 (76, 8 rojos) |
| N10 | la guía pierde el retorno `missing_destination` | «asks for destination when none given» + la guarda + el barrido de fallos (76, 3 rojos) |

N7 es la sonda que enseñó algo. En el JVM `currentAzimuthDegrees` vale 0 y
`Location.distanceBetween` no hace nada, así que el giro calculado **ya es 0**: fijarlo a mano en
0 era indistinguible del cálculo real. La prueba de comportamiento de la ruta hablada inyecta 48°
más abajo, donde ya no hay hardware, y nunca pasa por ese productor. Por eso el cableado de los
nueve sitios se cuenta en la guarda estática: sin esa cuenta, un productor que dejara de leer el
giro calculado seguiría verde. N5 y N6 son la misma clase de hueco —prompts que el JVM no
ejecuta— y por eso la guarda los lee como texto.

## Limits

- **No hay llamada al modelo.** Las pruebas llegan hasta el mapa que se serializa y hasta el texto
  del prompt. Que el modelo componga mejor «gira a la derecha y avanza 300 metros al norte» con el
  número es comportamiento del LLM: esta unidad le quita la oración lista y le da el hecho, no le
  garantiza la frase.
- **El aviso autónomo no tiene prueba de comportamiento del número.** El prompt se arma dentro de
  `narrateNavigationNotice`, que exige clave y red, y el manager emite por `Handler.post`, que en el
  JVM no corre. La guarda estática cubre el cableado y la sonda N6 se pone roja, pero ningún test
  ejecuta ese prompt con un aviso real.
- **En el JVM no hay brújula ni `Location.distanceBetween`.** El rumbo calculado es 0 y
  `facing_target` es `true`: las pruebas del destino pendiente y de la sesión de ruta afirman esa
  convención, no un giro medido. Los valores distintos (12, 48, 90) vienen de fixtures inyectadas en
  `InMemoryLocationAdapter`, no del hardware.
- **El séptimo retorno de la guía no lleva rumbo y está bien que no lo lleve**
  (`NavigationDirectionsSkill:170`): es `needs_destination` / `missing_destination`. Sin destino no
  hay destino al que apuntar, así que no hay giro ni rumbo que publicar. La guarda cuenta seis
  llamadas al dueño, no siete.
- **La rama de destino pendiente del prompt sigue sin orientación** (`FifoNavigationManager`, bloque
  `DESTINO CONSULTADO RECIENTEMENTE`): tiene lugar y distancia, ni rumbo ni giro. No es el defecto de
  esta unidad —no mandaba ninguna oración— y queda declarado para que nadie lo crea cubierto.
- **`MapsSkill` no cambió.** Sigue mandando el rumbo como `cardinal` **anidado** en `nearby_places`,
  donde el filtro no decide (igual que `id` en `reminders`), y mantiene `success = true` con cero
  resultados (ADR-0066).
- **Dos campos siguen sin lector en todo `src`:** `SpokenRouteGuidance.spokenGuidance` y
  `NearbyPlaceMatch.bearing` (medido: `grep -rn "\.spokenGuidance\|\.bearing"` da 0). No se borraron
  porque no son el defecto de esta unidad; quedan declarados.
- **El sitio de la ruta hablada sigue sin publicar `driving_minutes`**: solo los dos sitios de
  búsqueda de local lo emiten. `snapshot()` sigue emitiendo `null` en distancia, cuadras y minutos
  cuando no hay informe, y en ese caso tampoco emite orientación.
- **La guarda estática lee siete archivos y cuenta nombres concretos.** Un octavo camino que hable
  de orientación con otra variable no se pone rojo solo por la guarda, y un retorno escrito
  `SkillResult (` con espacio o con nombre calificado evade el conteo de retornos. El barrido de
  frases de giro literales cubre `src/main`, pero las frases que produce `FifoOrientationHelper`
  son el respaldo legítimo y no entran en él.
- **No hay prueba instrumentada ni medición de campo.** No se midió si una persona mayor entiende
  mejor la indicación compuesta desde el número.
- **Violación de arquitectura medida al lado, no tocada:** `NavigationDirectionsSkill:238` y `:284`
  llaman `com.fifo.voicepipeline.network.FifoBackendClient.fetchNavigationContextualIntent(...)`
  directamente, contra AGENTS.md («la red entra por un puerto»; «no llames a `FifoBackendClient`
  desde dentro de un módulo de dominio ni de una skill»). Es otra clase de defecto —costura, no
  vocabulario— y queda para su propia unidad.

## Invariants

- El rumbo que ve el modelo es un número con su convención (`turn_degrees`), más
  `cardinal_direction` y `facing_target`. La oración armada no viaja en `data` ni se interpola en un
  prompt, y no se ofrece como plantilla de ejemplo.
- `orientationFacts()` es el único dueño del vocabulario de orientación: una skill no escribe
  `"turn_degrees" to` por su cuenta ni elige otra grafía.
- El productor llena `turnDegrees` en el constructor del modelo de dominio; la skill lo lee, no lo
  recalcula.
- Una clave publicada tiene que tener productor. Sin productor se borra, no se deja «por si acaso».
- El respaldo offline conserva la oración: `NavigationNotice.fallbackSpeech()` y la frase de la guía
  verbal siguen existiendo para cuando no hay modelo.
- Un camino nuevo que hable de orientación manda el número y se prueba con el payload real filtrado,
  no con el `data` crudo de la skill.