# ADR-0062: El fallo es un hecho publicable y el dato que falta se pide

**Status:** Accepted

**Date:** 2026-12-19

**Author:** #46 — los enlatados que quedaban (unidad 5c)

---

## Context

Después de 5b el trinquete medía **7 fallos con oración en 4 archivos** sobre
`f86ee25`: `ContactsSkill` (2), `NavigationDirectionsSkill` (1), `ReminderSkill` (2)
y `WebSearchSkill` (2). Ninguna de las cuatro es mecánica: el conjunto cerrado del
fast-path tiene ocho despachos (`manage_phone_call` answer/hangup/status,
`find_fifo_device`, `control_device_hardware` battery/flashlight/time/volume) y
ninguno nombra a estas habilidades. Las cuatro pasan siempre por el modelo.

Eso cambia el defecto respecto de 5a. Acá la oración no se locuta tal cual: viaja
como `spoken_feedback` en el resultado de herramienta y además queda en
`lastSpokenFallback`, que se locuta **solo si el modelo no redactó nada después de
las herramientas**. O sea, la frase fija era el respaldo de un turno que el modelo
podría haber compuesto con el contexto de la conversación.

Y el payload era peor que la frase:

- `ReminderSkill` devolvía los dos fallos **sin `data`**: un `success = false`
  pelado. El modelo ve el bool vacío y rellena el hueco solo.
- `ContactsSkill` y `WebSearchSkill` ponían `found = false`, y `ContactsSkill`
  también `has_permission = false`. **Ninguna de las dos claves está en el filtro
  de `compactData`**, así que el modelo nunca las vio: de un fallo de permiso no
  recibía nada, y de una búsqueda fallida solo el `query`.
- `ReminderSkill.set` inventaba las palabras de la persona: `title.ifBlank {
  "Recordatorio" }` y `timeStr ?: "en un momento"`. No era solo habla: eso se
  **guardaba en la memoria** y se locutaba como confirmación de una cita que nadie
  dijo.
- Tres logs escribían lo que la persona pidió en logcat: el término buscado en la
  libreta, el tema de la búsqueda web y el destino de la ruta.

## Decision

### 1. Los siete sitios devuelven su hecho

`success = false`, `spokenFeedback = ""` y la razón en `error`, con las claves que
identifican qué se buscó. Ocho códigos en nueve sitios (ocho bloques `SkillResult`:
`complete` y `delete` comparten el helper `notFound`):

| Habilidad | Código | Payload |
| :--- | :--- | :--- |
| `ContactsSkill` | `contact_not_found` | `action`, `query`, `error` |
| `ContactsSkill` | `contacts_permission_denied` | `action`, `error` |
| `NavigationDirectionsSkill` | `missing_destination` | `needs_destination`, `error` |
| `ReminderSkill` | `reminder_not_found` | `action`, `error`, `title` si se dijo |
| `ReminderSkill` | `missing_reminder_title` | `action`, `error` |
| `ReminderSkill` | `missing_reminder_time` | `action`, `error`, `title` |
| `WebSearchSkill` | `missing_search_query` | `error` |
| `WebSearchSkill` | `no_search_results` | `query`, `error` |

`contact_not_found` es el mismo código que ya publica `PhoneCallSkill` desde 5b: el
mismo hecho —no hay a quién llamar— no necesita dos nombres.

`missing_destination` no es un error de ejecución sino una pregunta que falta: la
ruta no arrancó, y quién pregunta es el modelo. `needs_destination` se conserva
porque ya estaba publicado y `GeoIntentSeamTest` lo lee.

### 2. Un fallo solo lleva claves que el filtro publica

`found` y `has_permission` se **borraron** del payload de fallo. No llegaban al
modelo, y el hecho ya viaja en `success` + `error`: dejarlas era ruido que parecía
información. La guarda nueva lee la lista real de `compactData` y exige que toda
clave de un fallo de estas cuatro habilidades esté ahí.

Esto no cierra el hueco del filtro: sigue habiendo claves de payload que nunca
llegan al modelo (por ejemplo `outcome`, con el que `SendSmsSkill` publica que falta
consentimiento). La guarda cubre cuatro archivos, no todos; el hueco medido en #65
sigue abierto y es otra unidad.

### 3. El dato que falta se pide, no se inventa

Sin asunto o sin hora, `set` no guarda nada: devuelve `missing_reminder_title` o
`missing_reminder_time` y el modelo pregunta. Cuesta un turno más y es deliberado:
un recordatorio «Recordatorio» «en un momento» es una cita falsa en la memoria de
una persona mayor, y después se locuta como si ella la hubiera pedido.

`category ?: "hobby"` **se queda**: es una clasificación, no habla, y el mismo
criterio dejó `icon_category ?: "nature"` como residual declarado en ADR-0061.

### 4. `WebSearchSkill` pierde su `Context` muerto

El constructor recibía `Context` y no lo usaba nunca. Sin él la habilidad se
construye en JVM con `InMemoryLocationAdapter` y la rama de fallo se puede ejecutar
de verdad (ADR-0007 ya hizo esto con la navegación). El registro pasa a
`WebSearchSkill(locationAdapter)`.

### 5. Las palabras de la persona salen de logcat

En los tres archivos que esta unidad toca: el término de búsqueda de la libreta, el
tema de la búsqueda web y el destino de la ruta dejan de escribirse. El de la
libreta además deja de escribir `e.message` y escribe el nombre de la excepción,
que es lo que sirve para diagnosticar sin filtrar el contenido.

### 6. El trinquete llega a cero

`TALKING_FAILURE_RATCHET` pasa a `emptyMap()`. Ya no hay una familia tolerada: la
tabla vacía significa que cualquier oración armada en un fallo de `src/main` es un
fallo sin arreglar, no una entrada nueva. El barrido sigue siendo del árbol
completo, no solo de `skills/`.

## Consequences

### Lo que mejora

- Un contacto que no está, un permiso que falta, un recordatorio inexistente o una
  búsqueda sin resultados se cuentan con el contexto de la conversación, no con la
  misma frase de siempre.
- El modelo recibe la razón del fallo en vez de un bool vacío: no tiene que
  inventar el motivo.
- No se guardan citas que la persona no dijo.
- La guarda de claves publicables ata el contrato de la habilidad al filtro real:
  si alguien quita `error` del filtro, se rompe sola.

### Lo que cuesta

- Cuando falta el asunto o la hora hay un turno de pregunta antes de guardar.
- `ContactsSkill` sigue sin poder ejecutarse en JVM (necesita `Context` y
  `DeviceContactsSync`): su contrato es de forma sobre el fuente, no de
  comportamiento.
- El borrado de `found`/`has_permission` no cambia lo que el modelo veía, pero sí
  lo que ve un lector del código: el hecho ahora está en un solo lugar.

## Verification

| Medición | Valor |
| :--- | :--- |
| Fallos con oración en `src/main`, `f86ee25` | **7** en 4 archivos |
| Fallos con oración en `src/main`, esta rama | **0** en 0 archivos |
| Bloques `SkillResult(success = false)` en las cuatro habilidades | **8** (2 / 1 / 3 / 2) |
| Claves de esos payloads que el filtro descarta | **0** |
| Bloque de herramientas (`SONDA 3d`) | 8.725 caracteres, 56 parámetros, 14 herramientas — sin cambio |
| Suite objetivo de la unidad | 89 pruebas, 0 rojos, 0 errores de compilación, 6 XML |
| Suite completa (`:app:testDebugUnitTest --rerun`) | 798 pruebas, 0 rojos, 0 errores de compilación, 83 XML |

Pruebas nuevas o reforzadas:

- `ReminderSkillTest` (9): ejecuta `execute` completo sobre módulos reales en
  memoria —el montaje de `SendSmsSkillTest`—. Fija los dos fallos sin oración, los
  dos datos que faltan, que el recordatorio guarda las palabras de la persona, y
  que el orden de resolución (id → título pendiente → título → primer pendiente)
  no cambió al convertir el fallo en hecho.
- `WebSearchSkillTest` (2): la rama sin tema, que devuelve antes de tocar la red.
- `GeoIntentSeamTest`: `NavigationDirectionsSkill asks for destination when none
  given` ahora exige `spokenFeedback` vacío, `error = missing_destination` y que no
  arranque ninguna ruta.
- `NoFabricatedContentContractTest` (45): el trinquete en cero y la guarda nueva
  `todo fallo de las habilidades convertidas lleva un hecho que el filtro publica`,
  que comparte `publishedToolKeys()` con la guarda de 5a para que el contrato y el
  filtro lean la misma lista.

### Sondas de mutación

Cada una con respaldo binario, ancla única verificada y restore comprobado por
sha256. Las cinco con **cero errores de compilación** y el árbol restaurado byte a
byte; la primera versión de M1 no compiló (argumento duplicado) y se repitió
corregida: una sonda que no compila no es evidencia.

| Sonda | Mutación | Rojos medidos |
| :--- | :--- | :--- |
| M1 | un fallo de `ContactsSkill` vuelve a traer oración | `el trinquete de fallos con oracion no crece` → `{skills/ContactsSkill.kt=1}` (45 pruebas, 1 rojo) |
| M2 | `missing_destination` pierde su `error` | `todo fallo … lleva un hecho que el filtro publica` → «fallo sin `error` ([needs_destination])» y `NavigationDirectionsSkill asks for destination when none given` → `expected:<missing_destination> but was:<null>` (60 pruebas, 2 rojos) |
| M3 | vuelve `found = false` al payload | la guarda nueva → «claves que el filtro descarta ([found])» (45 pruebas, 1 rojo) |
| M4 | se borra la rama `missing_reminder_time` | la guarda nueva → «cambió el número de ramas de fallo por archivo» y `la hora que falta no se inventa` (54 pruebas, 2 rojos) |
| M5 | vuelve `?: "en un momento"` | `la hora que falta no se inventa` (9 pruebas, 1 rojo) |

## Límites

- **El trinquete lee fuente, no comportamiento.** Una oración construida en una
  variable no la ve; para eso están las pruebas de comportamiento y la guarda de
  claves.
- **Las ramas de red de `WebSearchSkill` no se ejecutan.** Clima, noticias,
  Wikipedia y DuckDuckGo salen por OkHttp contra servicios reales y no hay
  transporte inyectable. Su contrato es de forma.
- **`ContactsSkill.execute` no se ejercita de punta a punta.** Sin Robolectric ni
  Mockito no hay `Context` ni `ContentResolver`; se prueba el contrato por fuente.
- **El hueco del filtro sigue abierto.** La guarda cubre cuatro archivos. `outcome`
  del SMS es un ejemplo medido de clave que el modelo no recibe.
- **Los éxitos no se tocan.** Las oraciones de éxito de estas cuatro habilidades
  siguen ahí; esta unidad es sobre los fallos y los datos inventados.
- **`GroqDialogClient` sigue registrando los argumentos de la herramienta** en
  logcat. Esta unidad sacó las palabras de la persona de los tres archivos que
  tocó, no de todo el pipeline.
- **Los residuos de 5b siguen declarados:** `post_category` cae a `"Bienestar"`,
  `icon_category` a `"nature"`, `BackendMemoryAdapter` mantiene
  `optString("title", "Gusto especial")`, y `SendSmsSkill` no alcanza el contacto
  de emergencia.

## Invariants

- Un fallo de `src/main` devuelve `spokenFeedback = ""` con la razón en `error`
  (y `detail` si hay excepción). La oración escrita solo existe en
  `DialogTurn.Unavailable.fallbackSpeech()`, cuando el modelo no está.
- Toda clave del payload de un fallo de las cuatro habilidades convertidas está en
  el filtro de `compactData`. Una clave que el filtro descarta no es información:
  es un hueco que el modelo rellena solo.
- Un dato que la persona no dijo no se guarda con un valor por defecto que parezca
  dicho. Se devuelve el hecho de que falta y el modelo pregunta.
- El trinquete está en cero y no se amplía: una oración nueva en un fallo se
  convierte en hecho, no se lista.
- Convertir un fallo en hecho no cambia a quién resuelve la habilidad: el orden de
  resolución se prueba aparte.