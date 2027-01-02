# ADR-0066: Lo que pasó, no lo que se pidió

**Status:** Accepted

**Date:** 2026-12-28

**Author:** #46 — `screen_opened` publicaba el parámetro como si fuera el resultado (unidad 5g)

---

## Context

ADR-0064 y ADR-0065 dejaron el hueco declarado: sus censos leen `success = true` / `success = false`
**literales**, y hay sitios que calculan el éxito. Medido antes de escribir código (`audit5g.py`,
que busca dentro de bloques `SkillResult(...)` balanceados y conserva los saltos de línea al
quitar comentarios): **cuatro sitios calculados en todo `src/main`**.

| Sitio | Qué calcula | Estado antes de 5g |
| :--- | :--- | :--- |
| `FindFifoDeviceSkill:87` | `hasCoordinates` | honesto: no anuncia pantalla |
| `NavigationDirectionsSkill:138` | `navSuccess` del puerto | `screen_opened = true` escrito a mano |
| `NavigationDirectionsSkill:205` | `navSuccess` del puerto | idem |
| `NavigationDirectionsSkill:298` | `success` del puerto | idem |

Los tres de navegación componían además una frase de éxito incondicional —«Te abrí la ruta en la
pantalla» (`:136`), «Ruta abierta hacia X»— y **no emitían `error`**. La regla 10 del system prompt
(ADR-0065) encarga «si `success` es false, di con calma qué no se pudo hacer según `error` y
`detail`»: con `data` sin ninguna de las dos claves, el modelo recibía un fallo sin razón que
narrar y un `screen_opened = true` que lo contradecía.

El payload era peor que incompleto: era contradictorio. El segundo slot de
`LocationAdapter.startExternalNavigation` **no es un nombre de app cuando falla**, es la oración
«Error al abrir la aplicación de mapas» (`location/FifoLocationHelper.kt:378`; en el éxito devuelve
`"Google Maps"` `:366` o `"el Mapa"` `:375`). Ese par se desestructuraba como `(success, appUsed)` y
`appUsed` se publicaba tal cual, así que el modelo podía recibir a la vez `success = false`,
`screen_opened = true` y `app_used = "Error al abrir la aplicación de mapas"`.

El censo encontró un hermano fuera de navegación: **`MapsSkill` publicaba el parámetro**.
`"screen_opened" to openScreen` es `open_screen_map`, lo que la persona pidió, no lo que pasó; y
`launchMapIntent` devolvía `Unit` con un `catch` que solo logueaba, de modo que la frase «Búsqueda
de X abierta en el mapa» se locutaba igual si el intent había reventado.

Ninguna de las dos guardas existentes veía esta clase: el barrido de fallos cuenta bloques
`success = false` literales, y el trinquete de oraciones cuenta frases literales en ramas de fallo
—aquí la frase vive en un `val spoken` calculado antes del resultado y el éxito viene del puerto—.

## Decision

### 1. El hecho tiene un solo dueño

`skills/MapLaunchFacts.kt` (35 líneas) es el único lugar que escribe el vocabulario del resultado:

```kotlin
internal fun mapLaunchFacts(opened: Boolean, destination: String, appUsed: String? = null)
```

- No abrió: `screen_opened = false`, `error = "map_app_unavailable"`, `detail` con el destino.
- Abrió: `screen_opened = true`, y `app_used` **solo si se conoce**.

Los cuatro sitios lo suman a su `data` (`NavigationDirectionsSkill:145`, `:214`, `:307`;
`MapsSkill:179`). **No se publicó ninguna clave nueva**: `error`, `detail`, `screen_opened` y
`app_used` ya estaban en `PUBLISHED_KEYS`, que sigue en **105** (medido sobre el árbol y sobre
`0a61cea`). El defecto no era el filtro sino el valor que se le entregaba.

### 2. La frase de respaldo se calla cuando la acción no ocurrió

Los tres sitios de navegación pasan a `spokenFeedback = if (success) … else ""` y `MapsSkill`
computa la frase **después** del lanzamiento, con `else if (screenOpened)`. Sin red o sin cuota el
respaldo offline de una acción que falló es el silencio, no una afirmación falsa: la regla 10 del
prompt ya le da al modelo el `error` y el `detail` para redactar.

### 3. `launchMapIntent` devuelve lo que pasó

`MapsSkill.kt:183` pasa a `Boolean`: `return try { … }` con `true` tras `launcher(mapIntent)`,
`false` si no hay launcher (`:206`) y `false` en el `catch`. El lanzamiento se movió arriba
(`:122`) para que la frase y el hecho dependan del mismo resultado.

### 4. Lo pedido no es lo ocurrido, y la ausencia pedida no es un fallo

Las ramas de guía 100 % verbal (`openScreen = false`) **conservan un `screen_opened = false`
literal** y no pasan por el dueño: no falló nada, la persona pidió que no se abriera pantalla.
Enrutarlas por `mapLaunchFacts` emitiría `map_app_unavailable` en un éxito. Queda declarado para
que nadie lo «arregle» después.

### 5. `MapsSkill` no cambia su semántica de éxito

`success = true` se mantiene cuando la búsqueda corrió aunque no se abriera el mapa o no hubiera
resultados. Convertirlo en fallo habría sumado **dos claves `error`** al mismo mapa (la del
resultado vacío y la del mapa) y habría cambiado el significado de una búsqueda que sí se ejecutó.
La diferencia con `WebSearchSkill` (`no_search_results`) queda declarada en Limits.

## Verification

Todo medido en este árbol, no estimado.

| Qué | Resultado |
| :--- | :--- |
| Suite completa (`:app:testDebugUnitTest --rerun`, árbol restaurado tras las sondas) | **820** pruebas (813 en `0a61cea` + 7 nuevas), 0 rojos, 0 errores, 84 XML, 0 líneas `e:` |
| Suite objetivo (2 clases) | **71** pruebas, 0 rojos, 0 errores, 2 XML (`GeoIntentSeamTest` 21, contrato 50) |
| Censo de éxitos calculados (`audit5g.py`) | 4 sitios; **0** `screen_opened` mentiroso; 4 llamadas al dueño (3 + 1); **0** vocabulario inline fuera del dueño |
| Claves publicadas | 105 → **105**: 0 nuevas, 0 quitadas |
| EOL de los 5 archivos tocados | 0 líneas sueltas, 0 archivos mixtos |
| Sondas M1..M9 | las nueve se ponen rojas, `errores_compilacion=0` en las nueve; los nueve archivos restaurados byte a byte (sha256); sin respaldos residuales |

Las siete pruebas nuevas:

- `GeoIntentSeamTest` (6): el destino nombrado no anuncia una ruta abierta cuando el mapa no abrió
  (`:305`); lo mismo al confirmar un destino pendiente (`:342`) y al buscar un local (`:361`); el
  éxito sí publica la app y la pantalla (`:380`); `MapsSkill` publica lo que pasó con la pantalla y
  no lo que se pidió (`:400`, launcher que lanza `IllegalStateException`); `MapsSkill` no anuncia
  una búsqueda abierta cuando no hay resultados ni mapa (`:420`).
- `NoFabricatedContentContractTest` (1): `la pantalla abierta es un hecho y no el parametro que la
  pidio` (`:645`) —prohíbe `"screen_opened" to true` en navegación y `"screen_opened" to openScreen`
  en mapas, exige exactamente 3 llamadas al dueño en navegación y 1 en mapas, exige que el dueño
  declare `error = map_app_unavailable` y prohíbe ese vocabulario inline en las dos skills—.

El fallo se inyecta por las costuras que ya existían: `InMemoryLocationAdapter.externalNavigationResult`
para el puerto y un `intentLauncher` que lanza para `MapsSkill`. Las pruebas leen el sobre real con
`ToolPayloadFilter.toolPayload(result)["data"]`, no el `data` crudo de la skill.

### Sondas

| Sonda | Mutación | Qué se puso rojo |
| :--- | :--- | :--- |
| M1 | el destino nombrado vuelve a anunciar la ruta abierta sin condición | «la frase de respaldo anunciaba una ruta abierta que no existe» (21, 1 rojo) |
| M2 | el dueño dice `screen_opened = true` cuando no abrió | los cuatro fallos inyectados + el de `MapsSkill` (21, **5 rojos**) |
| M3 | la oración del puerto vuelve a viajar como `app_used` | «el puerto devuelve una oración cuando falla, no un nombre de app» + los dos sitios restantes (21, 3 rojos) |
| M4 | `MapsSkill` vuelve a publicar `openScreen` | las dos de `MapsSkill` + la guarda estática (71, 3 rojos) |
| M5 | la frase vuelve a decir «abierta en el mapa» sin condición | «la frase decía 'abierta en el mapa' con el mapa sin abrir» (21, 1 rojo) |
| M6 | el `catch` del intent vuelve a devolver `true` | las dos de `MapsSkill` (21, 2 rojos) |
| M7 | la confirmación del destino pendiente vuelve a locutar `spoken` | «no anuncia la pantalla al confirmar un destino pendiente» (21, 1 rojo) |
| M8 | una skill escribe su propio vocabulario en vez de llamar al dueño | el fallo sin `detail`, el éxito sin `app_used` y «los tres sitios que abren el mapa tienen que pedirle el hecho al dueño: expected 3 but was 2» (71, 3 rojos) |
| M9 | el fallo se queda sin `error` ni `detail` | los cuatro fallos inyectados (`expected map_app_unavailable but was null`) + «el dueño del hecho no declara la razón del fallo» (71, **5 rojos**) |

M8 es la sonda del criterio, no del cableado: prueba que el dueño único también muerde y que una
skill no puede inventarse el vocabulario aunque acierte el valor. M2 y M9 son las del contenido:
sin ellas, un `screen_opened` correcto pero sin razón que narrar seguiría verde.

## Limits

- **No hay llamada al modelo.** Las pruebas llegan hasta el mapa que se serializa. Que el modelo
  redacte mejor el fallo con `error` y `detail` es comportamiento del LLM; esta unidad le quita la
  contradicción y le da la razón, no le garantiza la frase.
- **`MapsSkill` mantiene `success = true` con cero resultados**, a diferencia de `WebSearchSkill`
  (`no_search_results`). Es una decisión declarada, no un descuido: la búsqueda corrió. Lo que sí
  cambió es que ya no afirma que la pantalla abrió.
- **La orientación sigue sin productor de hechos en navegación.** `turnInfo.instruction` (`:127`) y
  `cardinal` (`:128`) se calculan y **solo entran en la frase** (`:136`, `:148`); ninguna de las dos
  viaja en el `data` de `NavigationDirectionsSkill`. El modelo no puede componer «gira a la derecha
  y avanza 300 metros al norte» desde los hechos: hoy solo puede repetir la frase de respaldo. Es un
  hueco de productor, no de filtro, y queda abierto para una unidad posterior. Medido al lado: la
  clave `cardinalDirection` está publicada y **ningún archivo de `src/main` la emite** (`"cardinalDirection" to`
  da 0 coincidencias), mientras `MapsSkill:155` sí manda el rumbo como `cardinal` **anidado** en
  `nearby_places`, donde el filtro no decide (igual que `id` en `reminders`).
  *Enmienda (ADR-0067, #46 5h): cerrado, y el hueco era más ancho que esta declaración.
  `differenceDegrees` no tenía **ningún lector en todo el árbol**, y los cuatro caminos que
  hablan de orientación —la herramienta, la sesión de ruta, el system prompt de la ruta activa
  y el aviso autónomo— mandaban la oración `instruction`; el prompt de la ruta activa hasta
  ofrecía una plantilla de ejemplo con la indicación adentro. Ahora el número lo arma
  `orientationFacts()`, los productores llevan el giro y la oración queda solo para
  `NavigationNotice.fallbackSpeech()`. La clave `cardinalDirection` se borró del filtro por no
  tener productor: la grafía que sí viaja es `cardinal_direction`.*
- **Cuatro ramas conservan `screen_opened = false` literal** (navegación `:157`, `:258`, `:322`;
  mapas `:162`). Son las ramas de guía verbal y de solo-distancia con `success = true`: es la
  ausencia pedida, no un fallo. La guarda estática solo prohíbe `true` y `openScreen`.
- **La guarda estática lee tres archivos.** Una cuarta skill que abra un mapa y escriba su propio
  `screen_opened` con otro nombre de variable no se pone roja solo por la guarda; el barrido del
  censo cubre `src/main`, pero también lee nombres concretos (`true`, `openScreen`).
- **`app_used` es lo que dice el puerto, no un paquete verificado.** En el éxito puede ser
  `"Google Maps"` o `"el Mapa"` (visor geo genérico). No se comprobó qué app quedó en primer plano.
- **No hay prueba instrumentada.** El fallo se inyecta por costura; no se reprodujo un
  `ActivityNotFoundException` real en un dispositivo sin app de mapas.

## Invariants

- `screen_opened` es el resultado del intent, nunca el parámetro que lo pidió.
- El vocabulario del resultado de abrir un mapa lo arma `mapLaunchFacts()`; una skill no escribe
  `map_app_unavailable` por su cuenta.
- `app_used` solo viaja en el éxito: el segundo slot del puerto es una oración cuando falla.
- Un `success` calculado se prueba con el fallo inyectado. El barrido de fallos literales y el
  trinquete de oraciones no ven esta clase, así que la ausencia de prueba es el defecto.
- Una acción que no ocurrió deja la frase de respaldo vacía: el respaldo offline de un fallo es el
  silencio, no una afirmación falsa.