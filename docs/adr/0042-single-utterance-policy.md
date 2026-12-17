# ADR-0042: Una sola política léxica para invocación, silencio, eco y llamada

**Status:** Accepted — enmendado 2026-12-16 (unidad 4c: la usabilidad del turno entra en la política y SpanishCoherenceValidator se borra)

**Date:** 2026-10-26

**Author:** Architecture Review — Interpretación de la locución

---

## Context

Fifo tenía **dos implementaciones de la misma política de lenguaje**, una por
camino:

- `TurnOrchestrator` (camino `SESSION`, el de release) decidía invocación,
  extracción de la consulta, silencio, sueño, eco, pregunta y control de llamada.
- `VoicePipelineManager` (camino `LEGACY`, el de debug y el fallback sin STT de
  nube) tenía copias propias de las mismas reglas, con listas y regex distintas.

Las copias habían derivado:

| Regla | `TurnOrchestrator` | `VoicePipelineManager` |
| :--- | :--- | :--- |
| Wake word | Excluye aliases riesgosos (`tito`, `kiko`, `vivo`, `pico`, `hijo`, `tipo`, `dijo`) | Los aceptaba: una conversación ajena podía despertar a Fifo |
| Silencio | Acepta `espera`, `alto`, `un momento`, `para un momento` | No los aceptaba |
| Silencio | No incluía `corta ya`, `cortala`, `fifo calma`, `no te estoy hablando` | Sí los incluía |
| `apágate` | Orden de sueño | Orden de silencio momentáneo |
| Eco | Colapsa espacios al normalizar | No colapsaba espacios |
| Control de llamada | Exige `Fifo` siempre | Durante el timbrado aceptaba `contesta` o `cuelga` a secas |

La última fila no es solo duplicación: **contradice un invariante documentado**
en `AGENTS.md` ("contestar/colgar por voz exige la palabra clave completa"). El
camino de release cumplía la regla; el de debug no. Eso hace que el modo debug
no sea representativo de la release y que un arreglo en una copia no llegue a la
otra.

Además, las reglas son la parte más delicada del producto (falsos despertares,
cortar una locución por una preposición, contestar una llamada por eco) y vivían
enterradas en dos clases de 500–2.000 líneas, sin una tabla de verdad única.

---

## Decision

Extraer **`UtterancePolicy`** (`pipeline/session/UtterancePolicy.kt`) como la
única autoridad léxica de Fifo, pura y sin Android:

```kotlin
object UtterancePolicy {
    fun normalize(text: String): String
    fun isWakeWord(text: String): Boolean
    fun extractQuery(text: String): String
    fun isGreetingOnly(text: String): Boolean
    fun isSilenceCommand(text: String, whileSpeaking: Boolean = false): Boolean
    fun isSleepCommand(text: String): Boolean
    fun isEcho(spokenSentence: String, text: String, isSpeakingNow: Boolean, awaitingAnswer: Boolean): Boolean
    fun isAskingQuestion(text: String): Boolean
    fun classifyCallAction(text: String, isRinging: Boolean): CallAction?
}
```

`CallAction` (`ANSWER`, `HANGUP`, `CALLER_STATUS`) se mueve junto a la política,
en el mismo paquete, para que el contrato y su clasificador no se separen.

### Reglas de la unificación

1. **El estado conversacional entra como parámetro.** `isEcho` recibe la frase
   hablada y si Fifo espera respuesta. Así la política sigue siendo pura y el
   orquestador y el facade solo aportan su estado (`lastSpokenSentence`,
   `expectFollowUp`, `isWaitingForBargeInResolution`).
2. **Se adopta la versión estricta de la invocación.** Los aliases riesgosos
   dejan de despertar a Fifo en ambos caminos. Es preferible que el usuario
   repita "Fifo" a que Fifo responda a una conversación ajena.
3. **Las listas de silencio se unen.** Se suman a la base del orquestador las
   frases inequívocas que solo tenía el legacy (`corta ya`, `cortala`,
   `no te estoy hablando`, `fifo calma`). La exención de instrucciones reales
   ("busca el botón de silencio", "quiero que me guíes") se conserva.
4. **`apágate` es dormir, no callarse un momento.** Sale de las frases de
   silencio. El camino de release ya lo trataba así; el legacy ahora también
   habla la despedida y apaga la escucha continua.
5. **El control de llamada exige `Fifo` en ambos caminos.** `contesta`,
   `cuelga` o `¿quién llama?` aislados no son órdenes. El escudo de eco sigue
   evaluándose antes en `VoiceSession` y en el facade.
6. **Cada camino conserva su API pública.** `TurnOrchestrator.isWakeWord()`,
   `isSilenceCommand()`, etc. y el `isSilenceCommand()` del facade delegan; no
   se obliga a los llamadores a conocer la política.

### Lo que la política no hace

No redacta respuestas, no locuta, no conoce TTS ni el pipeline. Solo clasifica.
La respuesta hablada sigue siendo responsabilidad del LLM (ADR-0039 y ADR-0040).

---

## Consequences

**Positive:**

- Una sola tabla de verdad para wake word, silencio, sueño, eco, pregunta y
  llamada: el modo debug se comporta como la release.
- `TurnOrchestrator` pasa de ~530 a ~350 líneas y `VoicePipelineManager` pierde
  ~200 líneas de lógica duplicada; ambos quedan como orquestadores, no como
  diccionarios.
- `UtterancePolicyTest` (15 tests) fija las reglas en JVM. `TurnOrchestratorTest`
  y `VoiceSessionTest` siguen cubriendo la integración.
- La regla de llamada de `AGENTS.md` se cumple también en el camino legacy.

**Negative / Trade-offs:**

- El wake word es más estricto que antes en debug: una transcripción que suena
  como "tito" ya no despierta a Fifo. Se acepta a cambio de eliminar falsos
  despertares.
- El legacy cambia en detalles observables (frases de silencio adicionales,
  `apágate` como sueño, `contesta` sin `Fifo` inválido). Es el camino de debug y
  la dirección del cambio es la del camino de release.
- La política es léxica y específica del español: las listas siguen siendo
  mantenimiento manual, pero ahora en un solo archivo.

---

## Files Changed

| File | Change |
| :--- | :--- |
| `pipeline/session/UtterancePolicy.kt` | **New** — política léxica pura y `CallAction`. |
| `pipeline/session/TurnOrchestrator.kt` | **Updated** — delega las reglas y conserva solo el estado conversacional; `CallAction` sale del archivo. |
| `pipeline/VoicePipelineManager.kt` | **Updated** — el legacy delega invocación, consulta, silencio, sueño, eco, pregunta y llamada. |
| `test/.../session/UtterancePolicyTest.kt` | **New** — tabla de verdad de las ocho reglas. |

---

## Verification

- JVM: `testDebugUnitTest`, `testReleaseUnitTest`, `compileReleaseKotlin` en
  verde.
- `UtterancePolicyTest` (15 tests):
  - invocación con variantes fonéticas y rechazo de aliases riesgosos;
  - extracción de la consulta en cualquier posición y saludo puro;
  - silencio explícito, preposición `para`, instrucciones reales y palabras
    cortas solo durante la locución;
  - sueño, incluido `apágate`;
  - eco durante la locución, repetición completa fuera de ella y excepción de
    follow-up;
  - preguntas sin signo de interrogación;
  - control de llamada estricto: `Fifo contesta`, `Fifo cuelga` y estado del
    llamante; `contesta` aislado inválido.
- `TurnOrchestratorTest` (39 tests) y `VoiceSessionTest` (17 tests) siguen en
  verde sin cambios: la delegación no altera el comportamiento del camino
  `SESSION`.
- Emulador (debug, camino `LEGACY`): "Fifo qué hora es" se transcribió, extrajo
  la consulta y respondió por el fast-path de hora; "Fifo cállate" se clasificó
  como silencio y cortó la locución.


---

## Enmienda (2026-12-16) — la usabilidad del turno entra en la política y `SpanishCoherenceValidator` se borra (#46 unidad 4c)

**Contexto.** Esta ADR unificó `TurnOrchestrator` y `VoicePipelineManager`, pero dejó
fuera un tercer diccionario: `audio/SpanishCoherenceValidator`, que el facade consultaba
justo antes de hablar con el modelo, en los dos caminos de entrada (`processUserText` y
`processUserAudio`). Decidía con:

- 434 palabras en `SPANISH_CORE_LEXICON` (424 distintas tras el `setOf`: artículos, verbos,
  comercios y marcas de Chile);
- 49 entradas en `SHORT_VALID_COMMANDS` y 35 en `followUpAffirmations`;
- 19 regex en `ILLEGAL_PATTERNS`, 17 sufijos (`endsWith` encadenados) y un umbral `score < 0,45`;
- 5 frases en `CLARIFICATION_RESPONSES`, de las que elegía una con `.random()`.

Nada de eso llegaba a hablar: los dos llamadores leían `isCoherent` y descartaban en
silencio, así que las cinco aclaraciones eran texto muerto. `followUpAffirmations` también
lo era —los dos llamadores invocan `validate(query)`, con `isFollowUp = false` por defecto—
y el objeto no tenía un solo test.

**Medición sobre el filtro (`b8277b0`, la clase todavía en el árbol).** 30 frases reales de
adulto mayor, 12 respuestas cortas y 11 muestras de ruido o alucinación de Whisper:

| Corpus | descartadas |
| :--- | :--- |
| 30 frases reales | 1 — «ponme boleros» (score 0,40) |
| 12 respuestas cortas | 0 |
| 11 muestras de ruido | 10 — pero retenía «Shutterstock» |

La primera fila es la que decide. El filtro tiraba una petición real porque «ponme» y
«boleros» no estaban en la lista, y aceptaba «Shutterstock» porque una palabra con vocales
pasaba. Un glosario no protege a la persona del ruido: la expone a que Fifo la ignore sin
decir nada.

**Decisión.**

1. La regla que decide si un audio merece turno pasa a `UtterancePolicy` como
   `isUsableTranscript()` y es **estructural, no léxica**: una palabra es pronunciable si
   trae una vocal y no tiene cuatro consonantes seguidas; un número cuenta por sí solo
   («5» es una respuesta). Basta una palabra así en la frase. Ningún diccionario puede
   volver a rechazar habla real por vocabulario desconocido.
2. `resolveWake()` consume esa misma función. Tenía un predicado propio (2+ letras
   cualesquiera), así que la cascada acústica y el gate del facade decidían distinto sobre
   el mismo audio: `Kyrkyn` con candidato acústico era `ACOUSTIC_ONLY` en un camino y
   basura descartable en el otro.
3. El camino `SESSION` recibe la regla en la ventana de follow-up, barge-in y reparación,
   donde el turno se acepta sin «Fifo». Era el hueco que el glosario tapaba solo en debug.
4. Se borra `SpanishCoherenceValidator` con sus cinco aclaraciones y su azar, y `README.md`
   de `audio/` pierde la fila. Lo que una regla estructural no puede juzgar —otro idioma,
   sentido, si es una pregunta de verdad— pasa al `SYSTEM_PROMPT` como regla 9
   («AUDIO DUDOSO»), que encarga la acción y deja que el modelo redacte la repregunta. El
   fallback hablado sigue siendo `DialogTurn.Unavailable` (ADR-0040), nunca una frase del
   filtro.

**Consecuencias.**

- Falsos rechazos del corpus: **1/30 → 0/30** (las dos columnas medidas sobre el mismo corpus de 53 muestras). La tabla de verdad queda en
  `UtterancePolicyTest`; `VoiceSessionTest` cubre la ventana de seguimiento y
  `NoFabricatedContentContractTest` veta que la autoridad y sus frases vuelvan.
- Ruido descartado: **10/11 → 6/11**. Se pierden los casos que ninguna regla sin
  diccionario puede ver: pseudopalabras bien formadas («hvantres», «plif ptof») y prosa
  inglesa («the rain in spain falls mainly», «Subtitles by Freedom Sound»). Distinguirlos
  exige conocer el vocabulario, que es justo la autoridad que este ADR niega; ahora los
  juzga el modelo y solo llegan a él cuando la persona optó por hablar (botón, ventana de
  seguimiento o escucha continua).
- El legacy y `SESSION` comparten la regla; desaparece un segundo `normalize()` y su
  `.random()`.
- El costo es asimétrico y se acepta: equivocarse hacia el silencio ignora a alguien que
  habló; equivocarse hacia el modelo gasta un turno y se corrige solo. #46 elige el segundo
  error.

**Verificación de la enmienda.** Suite dirigida: **161 pruebas / 0 fallos / 0 errores / 0 omitidas**
(152 en `b8277b0` + 9 nuevas) con `errores_kotlin=0` y 9 ficheros de resultado frescos. Siete
sondas de mutación —locutar una aclaración, apoyar la regla en una lista de palabras, abandonar
el filtro en `SESSION`, devolver a la cascada acústica su propio predicado, que el facade decida
con su lista, que uno de los dos sitios deje de preguntar a la política, y que la regla del audio
dudoso dicte la oración— murieron las siete por aserción, todas compilando limpio y con el árbol
restaurado byte a byte (sha256 idéntico).
