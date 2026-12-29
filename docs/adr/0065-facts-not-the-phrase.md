# ADR-0065: Los hechos llegan y la frase es respaldo

**Status:** Accepted

**Date:** 2026-12-28

**Author:** #46 — el modelo recibía una oración lista y ningún hecho (unidad 5f)

---

## Context

La premisa con la que entró esta unidad era falsa y medirlo cambió el trabajo. Se suponía
que las 36 plantillas de éxito se locutaban tal cual. **En el camino de herramientas ya
eran solo fallback**:

| Sitio | Qué hace |
| :--- | :--- |
| `network/GroqDialogClient.kt:368` | guarda `lastSpokenFallback = result.spokenFeedback` |
| `network/GroqDialogClient.kt:447` | lo mismo para la herramienta encadenada |
| `network/GroqDialogClient.kt:506` | lo locuta **solo** si el follow-up del modelo no devolvió texto |

Toda locución literal de `spokenFeedback` está en el camino mecánico
(`pipeline/session/VoiceSession.kt:505`, `pipeline/VoicePipelineManager.kt:1413`, `:1675`,
`:1786`) o en el adaptador en memoria de pruebas
(`pipeline/session/SpeechCognitionSeam.kt:228`). Borrar las plantillas no habría quitado
una frase estática del camino conversacional: habría dejado **sin respuesta offline** a
una acción que sí se ejecutó.

El defecto real era otro, y doble:

1. **El sobre le entregaba al modelo una oración lista y la llamaba respuesta.**
   `"spoken_feedback" to result.spokenFeedback` (`:373` y `:458` en `1c8e72d`) y
   **ningún prompt del árbol mencionaba ese campo**: `git grep spoken_feedback 1c8e72d --
   android-app/app/src/main` devuelve exactamente esos dos sitios. Con los hechos además
   fuera del filtro, lo más barato para el modelo era repetir la frase.
2. **`SkillResult.additionalData` era una promesa muerta.** Declarado en
   `skills/FifoSkill.kt:17` como «datos adicionales de contexto para que el LLM use en su
   respuesta», en `1c8e72d` aparece en la declaración y en cuatro escritores de
   `WebSearchSkill` —`weather_summary`, `news_summary`, `article_extract`, `web_snippets`—
   y en **ningún lector de todo `src`**, main y test. Los titulares completos, el extracto
   de Wikipedia y los snippets web morían en la habilidad: el modelo solo veía el primer
   titular, el que la frase enlatada alcanzaba a nombrar.

Medido sobre `1c8e72d`: 76 claves publicadas, 84 claves literales usadas, 37 descartadas.

## Decision

### 1. El sobre tiene dueño y la mezcla también

`ToolPayloadFilter.toolPayload(result)` arma `{success, fallback_phrase, data}` y
`ToolPayloadFilter.facts(result)` es `compact(result.data + result.additionalData)`. Las
dos rondas de `GroqDialogClient` llaman al sobre; `factPromptFor` toma los hechos con
`facts()`. La suma **no se escribe en ningún otro archivo**: dos mezclas a mano son el
defecto que 5e cerró con el filtro, un nivel más arriba.

### 2. La frase se nombra como lo que es y el prompt lo encarga

`spoken_feedback` → `fallback_phrase`, y la regla 10 de `SYSTEM_PROMPT`:

> RESULTADO DE UNA HERRAMIENTA: redacta tú con los hechos de 'data' (números, nombres,
> títulos, extractos, fuentes). 'fallback_phrase' es la oración de respaldo que solo se
> locuta si tú no respondes: NO es tu respuesta, no la repitas ni la parafrasees. Si
> 'success' es false, di con calma qué no se pudo hacer según 'error' y 'detail'; nunca
> anuncies un éxito que no ocurrió.

Renombrar sin instrucción no cambia nada: la guarda pide las dos mitades.

### 3. Las plantillas se quedan

No se borró ni se vació **ninguna frase**. Sin red o sin cuota el modelo no redacta y
`lastSpokenFallback` es la única respuesta posible; una acción que sí se ejecutó no puede
sonar como un fallo. El camino mecánico conserva su locución directa por la decisión
explícita de latencia.

### 4. Entran 29 claves, salen dos duplicados y un dato que faltaba

**76 → 105 publicadas, 37 → 9 descartadas, 0 quitadas.** Por familia: clima y web
(`temperature_celsius`, `apparent_celsius`, `condition`, `wind_kmh`, `articles_count`,
`results_count`, `sources`, `source`), el contenido prometido al LLM (`news_summary`,
`article_extract`, `web_snippets`), contactos (`name`, `role`, `formatted_phone`,
`closeness`, `memory`, `relational_contacts`, `count`, `sample`), agenda/perfil/mapa
(`date`, `time`, `subtitle`, `tags`, `current_address`), recordatorios (`completed`,
`deleted`, `routine_linked`) y dos hechos sueltos: `room` (dónde está el robot) y
`ringing` —**el único dato de la rama «no hay ninguna llamada sonando»**
(`skills/PhoneCallSkill.kt:289`), que sin publicarse dejaba al modelo un `success = true`
con `data` vacío—.

Cada una de las 29 tiene productor medido en `src/main`; ninguna se publicó «por si acaso».

Lo que salió, con la razón:

- `has_permission` (`ContactsSkill`): duplicaba `success`, y estaba fuera del filtro, así
  que nunca llegó a nadie. Misma clase que `sent` en 5d.
- `flashlight` (`PhoneDeviceControlSkill:97`): duplicaba `state` en el mismo mapa.
- `weather_summary` (`WebSearchSkill:177`): era la frase entera copiada a `additionalData`.
  Con la frase ya viajando como `fallback_phrase`, publicarla habría sido darle al modelo
  la oración dos veces.

Y lo que faltaba: borrar un recordatorio mandaba solo `reminder_id` y `deleted`. El modelo
sabía que borró algo pero no podía decir **qué**; ahora manda también `title`.

### 5. Las exclusiones quedan declaradas, no toleradas

Nueve claves siguen fuera del filtro y ocho de ellas están en `SUCCESS_KEY_EXCLUSIONS`
con su razón: `keep_listening` (bandera que lee el pipeline), `icon` (presentación de la
UI), `rssi` (un dBm crudo: nada en el árbol publica qué significa, el modelo lo
inventaría), `hour`/`minute`/`period` (la misma hora que ya viaja en `time_formatted` y
`date`), `destination_lat`/`destination_lon` (ningún esquema del catálogo acepta una
coordenada). La novena, `id`, **sí llega**: viaja anidada dentro de `reminders` y el filtro
decide sobre el primer nivel.

## Verification

Todo medido en este árbol, no estimado.

| Qué | Resultado |
| :--- | :--- |
| Suite completa (`:app:testDebugUnitTest --rerun`) | **813** pruebas (805 en `1c8e72d` + 8 nuevas), 0 rojos, 0 errores, 84 XML, 0 líneas `e:` |
| Suite objetivo (5 clases) | 95 pruebas, 0 rojos, 0 errores, 5 XML |
| Claves publicadas vs. `1c8e72d` | 76 → 105; las 29 nuevas tienen productor; 0 quitadas |
| Hueco del filtro (`gap5d.py`) | 82 claves literales usadas (−2: los duplicados borrados), 9 descartadas, 0 en fallos literales |
| Censo de éxitos (`audit5f.py`) | 52 sitios `success = true` literales en 15 archivos; 40 con `data` literal, 12 no literales; **0 huecos no declarados**; las 8 exclusiones ejercidas |
| Promesas al LLM | 3 `additionalData` en `src/main`, las 3 publicadas (antes: 0 lectores) |
| Sondas M1..M9 | las nueve se ponen rojas; los nueve archivos restaurados byte a byte (sha256) |

Las ocho pruebas nuevas:

- `ToolPayloadFilterTest` (4): el sobre mezcla `data` y `additionalData`; filtra lo que el
  modelo no puede usar; la frase viaja como `fallback_phrase` y no como `spoken_feedback`;
  la narración del hecho ve el mismo contexto adicional.
- `el prompt le dice al modelo que la frase de la habilidad es respaldo` (contrato).
- `toda clave que una habilidad promete al LLM esta publicada` (contrato).
- `todo exito publica sus hechos o declara la exclusion` (contrato, barrido de `src/main`).
- `el veredicto de completar y borrar llega al modelo con su titulo` (`ReminderSkillTest`).

### Sondas

| Sonda | Mutación | Qué se puso rojo |
| :--- | :--- | :--- |
| M1 | la primera ronda vuelve al sobre inline con `spoken_feedback` | 3 rojos: cableado, la guarda del prompt («volvió `spoken_feedback`») y la del filtro (49 pruebas) |
| M2 | la segunda ronda arma su propio sobre | «un camino dejó de usar el dueño del filtro: [segunda ronda (encadenada)]» (49, 1 rojo) |
| M3 | la costura vuelve a `compact(result.data)` | cableado + «la narración del hecho no ve `additionalData`» (53, 2 rojos) |
| M4 | `facts()` descarta `additionalData` | 3 de las 4 pruebas del sobre (4, 3 rojos) |
| M5 | la frase vuelve a llamarse `spoken_feedback` | el sobre + el veredicto de `ReminderSkillTest` (15, 2 rojos) |
| M6 | se despublican las tres claves de contenido | las tres del sobre + «una habilidad promete contexto al LLM que el filtro descarta» (53, 4 rojos) |
| M7 | el prompt deja de encargar no repetir la frase | «nombra el respaldo pero no encarga no repetirlo» (49, 1 rojo) |
| M8 | se despublica `ringing` | «un éxito manda hechos que el filtro descarta: [PhoneCallSkill#4, #5]» (49, 1 rojo) |
| M9 | se **publica** `icon` | «`icon` se publicó: es presentación de la UI» (49, 1 rojo) |

M9 es la sonda del criterio, no del cableado: prueba que la exclusión también muerde y que
un hueco no se arregla publicando todo.

## Limits

- **No hay llamada al modelo.** Las pruebas llegan hasta el mapa que se serializa y hasta
  el texto del prompt. Que el modelo obedezca la regla 10 y redacte mejor con los hechos
  es comportamiento del LLM, no de este árbol: la instrucción reduce el incentivo a
  repetir, no lo prohíbe.
- **El censo de éxitos lee `success = true` literal.** Los cuatro sitios que calculan el
  éxito (`FindFifoDeviceSkill:87`, `NavigationDirectionsSkill:138`, `:207`, `:302`) no
  entran. Los tres de navegación locutan una frase de éxito cuando fallan y no emiten
  `error`: defecto de la clase 5a, sigue abierto y va en 5g. *Enmienda (ADR-0066, #46 5g):
  cerrado. Los tres emiten `error = map_app_unavailable` con `detail`, `screen_opened`
  pasa a ser el resultado del intent y la frase de respaldo queda vacía en el fallo. El
  cuarto sitio calculado, `FindFifoDeviceSkill:87`, ya era honesto.*
- **Doce sitios de éxito no tienen `data` literal.** Seis de `NavigationSessionSkill`
  componen con `snapshot()`, cuyas ocho claves están publicadas (auditado a mano);
  `ContextRecallSkill:109` pasa una variable; cuatro de `ProfileDatabaseSkill` y el
  `check_permission` de `ContactsSkill` no mandan `data` en absoluto. En esos cuatro el
  modelo conserva sus propios argumentos de la invocación, así que esta unidad no les
  inventó payload.
- **La guarda de mezcla lee dos archivos.** Un cuarto camino en un archivo nuevo que sume
  `data + additionalData` por su cuenta no se pone rojo solo. Lo que queda fijo es que los
  tres conocidos no pueden divergir.
- **El censo de claves literales cuenta también el sobre del transporte.** `role` y `name`
  aparecen como claves de los mensajes de la API, no solo como payload de habilidades;
  «82 usadas» es una cota superior, no un conteo de hechos.
- **Ninguna frase cambió.** Ni las 36 plantillas ni las del camino mecánico: lo que cambió
  es lo que el modelo ve y lo que se le encarga hacer con eso.

## Invariants

- El sobre que recibe el modelo lo arma `ToolPayloadFilter.toolPayload`, y la mezcla de
  `data` con `additionalData` vive solo en `ToolPayloadFilter.facts`.
- La frase de una habilidad viaja como `fallback_phrase` y el prompt encarga no repetirla.
  Se conserva como respaldo offline; el camino mecánico la locuta directa por latencia.
- Una clave que una habilidad promete al LLM en `additionalData` tiene que estar publicada.
  Prometer contexto que nadie entrega es peor que no prometerlo.
- Un éxito es narrable: o sus claves de primer nivel están publicadas, o la exclusión está
  declarada con su razón. Publicar todo no es la salida (`icon`, `keep_listening`).