# ADR-0059: El fast-path entrega hechos y el modelo narra lo que ya hizo

**Status:** Accepted

**Date:** 2026-12-16

**Author:** #46 unidad 4d — fin de las frases enlatadas del router

---

## Context

Regla 1 de #46: **Fifo no habla de manera estática.** ADR-0039 borró las
plantillas de ubicación y orientación y dejó el resto como conversación del
modelo, pero `VoiceIntentRouter` quedó con cuatro oraciones escritas a mano que
se locutaban tal cual, sin pasar por el modelo:

| Rama | Frase | ¿Alcanzable en producción? |
| :--- | :--- | :--- |
| 2. Modo continuo | `"Modo continuo activado."` | sí, en `SESSION` y en el facade |
| 3. Descanso / silencio | `"Fifo descansando."` | **no** (medido abajo) |
| 6. Confirmar destino pendiente | `"Ruta iniciada hacia $targetName."` | sí |
| 7. Cancelar ruta | `"Entendido, detuve las indicaciones hacia $destName."` | sí |

Tres huecos distintos, no uno:

1. **La rama del descanso era inalcanzable.** Los cuatro sitios que invocan el
   router excluyen el descanso y el silencio antes: `VoiceSession` corta con
   `if (isSleepCommand) null`, el facade corta el silencio y el descanso antes
   de `consultGroqAndRespond`. Los dos sitios de control de llamada no pueden
   llegar porque se activan con `isCallActionCommand`, que es
   `UtterancePolicy.classifyCallAction(text, isRinging) != null` — la misma
   clasificación y el mismo estado de timbrado que el router inyectado, así que
   solo alcanzan la rama 1. Esa rama además era el **único** productor de
   `go_to_sleep` y su único consumidor era el facade: un contrato muerto que
   duplicaba al dueño de la escucha (`TurnOrchestrator.goToSleep` en `SESSION`,
   `listening.request(false)` en el facade).
2. **Las otras tres ramas no dejaban rastro.** Pasan de largo de `executeSkill`,
   así que nunca llegaban a `graph.interactions.recordAction`: el agente no veía
   que ya había confirmado o cancelado una ruta, y `repeatRun()` no distinguía
   «sí, guíame» dos veces (ADR-0051, #46 3a).
3. **El payload vacío se locutaba como respuesta.** `VoiceSession` hacía
   `DialogTurn.Spoken(it.spokenFeedback)` sin mirar si venía vacío y el facade
   locutaba `directResult.spokenFeedback` tal cual: una rama de hecho sin frase
   habría terminado en silencio con el turno anotado como si algo se hubiera
   dicho.

La pregunta de esta pasada:

> ¿Puede el router ejecutar la acción, entregar el hecho y dejar que el modelo
> redacte la frase, sin perder el rastro que el agente necesita ver y sin
> riesgo de que la narración vuelva a ejecutar la acción?

---

## Decision

### 1. El router ejecuta, devuelve el hecho y no habla

Las tres ramas vivas devuelven `spokenFeedback = ""` con el hecho en `data`:

| Rama | `data` |
| :--- | :--- |
| Modo continuo | `continuous_listening=on` |
| Confirmar destino pendiente | `navigation_started=<destino>`, `keep_listening=true` |
| Cancelar ruta | `navigation_cancelled=<destino>` |

`spokenFeedback` ya es payload, no respuesta (`FifoSkill`): vacío significa
«esto no lo digo yo, redáctalo el modelo con el hecho delante».

### 2. El descanso se borra, no se mueve

No cambia comportamiento: quien invocaba ya excluía el descanso y el silencio.
Lo que cambia es que el router deja de ser dueño de un estado que pertenece a
`TurnOrchestrator` y a la política léxica, y desaparece el contrato `go_to_sleep`
que nadie producía ni consumía.

### 3. El rastro se pide, no se escribe

El router no alcanza el `InteractionLedger`: recibe una costura
`recordAction: (String, Map<String, Any?>) -> Unit` que `FifoSkillRegistry`
conecta al grafo con `InteractionOrigin.FAST_PATH` (ADR-0051). Sin costura
(pruebas JVM) el router no escribe estado global. Así las ramas sin herramienta
dejan la **misma señal** que las que pasan por `executeSkill`: mismo registro,
mismo origen, mismo formato de etiqueta.

Esto reemplaza la forma de la guarda de 3a, que prohibía la palabra
`recordAction` en el router. La guarda ahora exige lo que importaba: el router
no menciona `InteractionLedger`, `InteractionOrigin`, `AppGraph` ni `graph.`, y
la costura sigue conectada al registro del grafo con `FAST_PATH`.

### 4. Una sola construcción del prompt del hecho

`SpeechCognitionSeam.factPromptFor(query, result)` es la dueña: entrega la frase
de la persona, encarga la acción («la app ya ejecutó esta acción en el teléfono:
no la vuelvas a ejecutar ni pidas confirmación») y lista el hecho como `k=v`.
Las banderas de control (`CONTROL_FACT_KEYS`) no se muestran: `keep_listening`
no es un hecho que valga la pena narrar.

### 5. Narrar no es repetir

El turno de la narración va **sin catálogo de herramientas**: `generateDialogTurn(prompt, null, speaker)`
en `SESSION` y `speakModelComposed(query, factPromptFor(…), withTools = false)`
en el facade. Si el turno volviera a tener `open_navigation_directions` delante,
«sí, guíame» podría iniciar la ruta dos veces.

### 6. El payload de una skill sí se locuta

Linterna, volumen, batería, hora, localizador y telefonía siguen hablando su
frase sin esperar a la red: son el camino mecánico de #46 3e y su frase es el
dato que el TTS lee. Revisarlos por familia es el resto de la unidad 4.

---

## Consequences

### Lo que mejora

- **Cero frases enlatadas en el fast-path.** Las cuatro oraciones escritas a mano
  desaparecieron; lo que se dice de una acción mecánica lo redacta el modelo con
  el hecho, la hora y el contexto de la conversación delante.
- **El agente ve lo que hizo.** `repeatRun()` y el prompt distinguen «sí, guíame»
  una vez de «sí, guíame» dos veces, y el modo continuo deja rastro.
- **Un solo dueño de la narración.** `factPromptFor` se construye una vez, en la
  costura, y los dos caminos (`SESSION` y legacy) la comparten: no pueden narrar
  la misma acción de distinto modo.
- **El router vuelve a ser puro-JVM.** Ninguna dependencia nueva de Android, del
  grafo o del registro: la costura llega inyectada y las pruebas JVM no escriben
  estado global.

### Lo que cuesta

- **Una llamada a la red por acción mecánica.** Confirmar una ruta o pedir modo
  continuo ahora espera al modelo en vez de locutar al instante. A cambio, la
  frase llega con contexto; el fallback tipado de `DialogTurn.Unavailable`
  cubre la red caída y los tokens agotados (los dos casos donde Fifo habla
  estático por diseño).
- **El turno del hecho no tiene herramientas.** Es deliberado y se sostiene con
  una guarda: si alguien necesita que el modelo encadene una acción después de
  narrar, tiene que devolver el catálogo a propósito.
- **La guarda de 3a cambió de forma.** Ya no prohíbe la palabra `recordAction`
  en el router; prohíbe que alcance la ristra y exige la conexión con `FAST_PATH`.

### Lo que **no** cambia

- **Los `spokenFeedback` de las skills.** Teléfono, hardware, localizador,
  contactos y agenda conservan sus frases: son la familia residual de la unidad 4.
- **El camino `LEGACY`** más allá de `consultGroqAndRespond`.
- **El flag.** `VOICE_SESSION_ENABLED` sigue decidiendo `LEGACY` o `SESSION`.
- **La autoridad léxica.** `UtterancePolicy` sigue decidiendo invocación,
  descanso, silencio, eco y telefonía; el router no volvió a tener listas.

---

## Verification

| Prueba | Qué fija |
| :--- | :--- |
| `El fast-path entrega hechos y no frases` | barrido de todo `src/main`: ni una de las cuatro frases, ni `go_to_sleep`; en el router toda asignación `spokenFeedback =` es vacía |
| `El hecho ya ejecutado se narra sin devolverle herramientas al modelo` | la sesión mira si el payload viene vacío, narra con el prompt compartido y `null`; el facade llama con `withTools = false` |
| `La instruccion de narrar un hecho tiene una sola duena` | `factPromptFor` se declara una vez, encarga la acción y la instrucción no se copia en otro fuente |
| `Las acciones del router sin herramienta dejan rastro en la ristra` | las tres ramas anotan y el registro se inyecta desde el grafo |
| `El router no decide que es conversacion leyendo palabras sueltas` | el descanso y el silencio no son del router: ni lista propia ni llamada a la política |
| `Las acciones del fast-path entran al registro por el cuello unico` | el router no alcanza la ristra y la costura llega conectada con `FAST_PATH` |
| `VoiceIntentRouterTest` | confirmar y cancelar devuelven hecho vacío con su `data` y su anotación; el modo continuo pide la escucha y anota; descanso, silencio y «duérmete» se delegan y no apagan la escucha; las ramas que ejecutan una skill no anotan dos veces |
| `VoiceSessionFastPathTest` | el hecho sin payload llega al modelo con `k=v`, con la encarga y sin `keep_listening`; la ventana de seguimiento se abre; el turno se anota con la frase de la persona |

Suite completa: **79 clases, 750 pruebas, 0 fallos, 6 omitidas**, y el comando de CI
(`compileDebugKotlin testDebugUnitTest assembleDebug`) en BUILD SUCCESSFUL.

Ocho sondas de mutación, cada una sobre respaldo binario con restore verificado por
sha256 (los fuentes son CRLF y el modo texto los convierte):

| Sonda | Qué rompe | Pruebas que se pusieron rojas |
| :--- | :--- | :--- |
| P1 | el router locuta «Modo continuo activado.» | guarda de hechos, `testContinuousListeningReturnsTheFactAndLeavesItsTrace` |
| P2 | el router vuelve a ser dueño del descanso | guarda de hechos, guarda 3b, `testSleepAndSilenceAreNotOwnedByTheRouter`, `testFarewellsAndExplicitSleepAreAllDelegated` |
| P3 | la sesión locuta el payload sin mirar si viene vacío | guarda de narración sin herramientas, `testFactWithoutPayloadIsNarratedByTheModelAndOpensTheWindow` |
| P4 | el turno del hecho recupera el catálogo | guarda de narración sin herramientas |
| P5 | la instrucción de narrar se copia en el facade | guarda de una sola dueña |
| P6 | el modo continuo deja de anotar | guarda de rastro, `testContinuousListeningReturnsTheFactAndLeavesItsTrace` |
| P7 | el registro deja de inyectarse desde el grafo | guarda de cuello único, guarda de rastro |
| P8 | el prompt del hecho deja de encargar la acción | guarda de una sola dueña, `testFactWithoutPayloadIsNarratedByTheModelAndOpensTheWindow` |

**8/8 mueren por aserción** y el árbol vuelve byte a byte.

---

## Invariants

1. **El fast-path entrega hechos, no frases.** Ninguna rama del router escribe una
   oración para locutar; el hecho viaja en `data` y lo redacta el modelo.
2. **El descanso no es del router.** Lo pide quien invoca a `UtterancePolicy` y lo
   cierra el dueño de la escucha.
3. **Narrar no es repetir.** El turno del hecho ya ejecutado no lleva catálogo de
   herramientas.
4. **El rastro es del grafo.** El router pide la anotación por una costura
   inyectada; nunca alcanza `InteractionLedger`.
5. **Una sola construcción del prompt del hecho**, en `SpeechCognitionSeam`.
6. **El payload de una skill se locuta tal cual.** El hecho sin payload lo narra
   el modelo; ninguna de las dos cosas se omite.

---

## Amendment (#46 unidad 5a) — el fallo también es un hecho

**Status del punto 6:** acotado. Seguir locutando el payload de una skill vale
para el **éxito**; aplicado a un fallo, la frase la escribió la skill y el modelo
nunca ve el motivo.

### Qué cambia

1. **`success = false` devuelve `spokenFeedback = ""` con la razón en `data`.**
   Las manos mecánicas (`control_device_hardware`, `manage_phone_call`,
   `find_fifo_device`) y los dos embudos (`FifoSkillRegistry`, el `catch`
   duplicado de `GroqDialogClient`) dejan de armar la oración del fallo. Nueve
   frases fuera; quedan diecinueve en skills que sí pasan por el modelo, donde el
   payload ya es hint y no locución.
2. **`factPromptFor` tiene dos encargos, un solo dueño.** El punto 4 describía una
   frase: «la app ya ejecutó esta acción… informa que ya quedó hecho». Con un
   fallo delante, esa encarga habría hecho a Fifo afirmar lo contrario de lo que
   pasó —el punto 5 (narrar no es repetir) se conserva, lo que cambia es el verbo.
   Ahora `result.success` selecciona entre «ya quedó hecho» y «no pudo
   completarla: no la vuelvas a ejecutar ni digas que quedó hecha, no inventes un
   motivo que no esté ahí».
3. **El allowlist de `compactData` es parte del contrato.** Publicar `error` y
   `detail` sin añadirlos a las claves que `GroqDialogClient` deja pasar produce un
   `success = false` mudo: el modelo ve el booleano, no ve el motivo, y lo inventa.
   La guarda `la razon del fallo no la descarta el filtro de herramientas` ata las
   dos mitades para que no puedan separarse.
4. **Un valor inventado no es un fallback.** La batería cuya lectura lanzaba
   excepción devolvía `success = true` con «Batería disponible.» y
   `battery_level = 85` en `data` —una cifra que el modelo puede locutar como
   medida—, y sin extras legibles el `85` se escribía además en `DeviceState` con
   `updateHardware`; la búsqueda del localizador sin coordenadas devolvía
   `success = true` con una frase que lo explicaba. Ahora son
   `battery_read_failed`, `battery_level_unavailable`, `device_offline` y
   `no_last_location`, y el camino de `FindFifoDeviceSkill` reporta el fallo como
   fallo.

### Lo que no cambia

El éxito de una acción mecánica sigue locutando su payload sin esperar a la red
(#46 3e); lo que se quitó del medio es la frase del fallo. Las skills
conversacionales conservan sus `spokenFeedback` hasta su propia familia.

### Verificación de la enmienda

Dos guardas nuevas en `NoFabricatedContentContractTest` y dos pruebas nuevas en
`VoiceSessionFastPathTest` (43 y 12 respectivamente). Tres sondas de mutación, con
respaldo binario y restore verificado por sha256; cada una mató **exactamente una**
aserción nombrada sobre 72 pruebas compiladas y corridas (cero errores de
compilación):

| Sonda | Qué rompe | Prueba roja |
| :--- | :--- | :--- |
| E1 | un fallo del camino mecánico vuelve a traer oración armada | `un fallo del camino mecánico no trae oración` |
| E2 | el filtro de `compactData` descarta `error` | `la razon del fallo no la descarta el filtro de herramientas` |
| E3 | `factPromptFor` aplica el encargo de éxito a un fallo | `testFailedMechanicalActionIsNarratedAsAFailure` |

**Residual declarado:** `PhoneDeviceControlSkill` es código de Android y el módulo
no tiene Robolectric, así que `battery_read_failed`, `torch_failed` y las ramas sin
`CameraManager`/`AudioManager` no tienen prueba de comportamiento; las cubre la
guarda estructural que barre el fuente. Lo que sí tiene prueba de comportamiento es
el prompt del fallo y su caída al turno tipado, porque esas corren sobre la costura.

Suite completa sobre este árbol: **80 clases, 770 pruebas, 0 fallos, 6 omitidas**, y
el comando de CI (`compileDebugKotlin testDebugUnitTest assembleDebug`) en BUILD
SUCCESSFUL con cero líneas `e:`. Esta unidad aporta cuatro pruebas (+2 guardas,
+2 de comportamiento).
