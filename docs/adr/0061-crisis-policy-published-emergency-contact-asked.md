# ADR-0061: La regla de privacidad se publica, el contacto de emergencia se pide

**Status:** Accepted

**Date:** 2026-12-18

**Author:** #46 — la familia de crisis (unidad 5b)

---

## Context

`ProfileDatabaseSkill` tenía tres guardas de privacidad —abuso, contenido sexual y
salud sensible— escritas como regex privadas en su `companion object`, y cada una
terminaba en una oración armada dentro del `SkillResult`. Doce fallos, doce frases:
«Por respeto y cuidado de su privacidad, ese tema no se puede registrar…»,
«Solo registro pasatiempos e intereses positivos…», «No recibí el texto para
publicar.» Cumplían la regla número 1 de #46 al revés: Fifo hablaba estático justo
en el momento más delicado de la conversación.

Dos de esas frases eran una promesa que la app no podía cumplir:

> «Comprendo lo difícil de esto y estoy aquí para apoyarle. ¿Me autoriza a
> contactar a su familiar o a un canal confidencial de ayuda?»

Nada pasaba después de ese «sí». `PhoneCallSkill` sí tenía acceso al contacto de
emergencia del perfil, pero lo usaba como **último recurso**: cuando nadie más
tenía número, marcaba a ese contacto sin que la persona lo hubiera pedido
(`PhoneCallSkill.kt:299` en la base, documentado como comportamiento esperado en
ADR-0060 §«Lo que **no** cambia»). Es decir: la frase pedía permiso para algo que
solo ocurría cuando el permiso faltaba.

El catálogo no publicaba ninguna de las tres reglas. Consecuencia medida: la
skill devolvía `error = abuse_safeguard` al modelo y el modelo no tenía forma de
saber qué era, así que lo rellenaba solo. La regla existía en el código y no
existía para quien habla.

Además, alrededor de las guardas había invenciones que #46 viene quitando:

- `memory_description` caía a «Guardado en tus conversaciones y recuerdos de
  Fifo.» cuando la persona no daba detalle: una frase escrita por la app contada
  como si fuera la palabra de la persona.
- El emoji del recuerdo se **infería léxicamente** de «jiu», «entren», «deport»
  o «ejercicio» (`🥋`), y la skill lo publicaba como si la persona lo hubiera
  elegido.
- Los títulos caían a «Recuerdo» y «Gusto especial», el subtítulo a «Fragmento de
  preferencia personal» y las etiquetas a `listOf("Interés")`.
- `remove_taste` sobre un gusto inexistente devolvía `success = true`, y una
  acción no reconocida devolvía `success = true` con «He registrado los cambios
  en su perfil.»: dos éxitos falsos.
- `Log.w(TAG, "... $taste")` y `Log.i(... $content)` escribían las palabras de la
  persona —a veces el motivo de una crisis— en logcat.

---

## Decision

### 1. Las guardas se quedan, las frases se van

Las tres regex no cambian de criterio: salen del `companion object` y viven en un
objeto con dueño, `ProfileSafeguardPolicy` (`internal object`, en el mismo
archivo), con su enum `Rule` (`ABUSE`, `SEXUAL_CONTENT`, `SENSITIVE_HEALTH`) y un
único punto de entrada `ruleIn(vararg texts: String?)` que devuelve la regla o
`null`. La precedencia es abuso > sexual > sensible, y se prueba.

Cada rechazo pasa por un solo helper privado:

```kotlin
private fun fact(error: String, detail: String, action: String) = SkillResult(
    success = false,
    spokenFeedback = "",
    data = mapOf("skill" to name, "action" to action, "error" to error, "detail" to detail)
)
```

`spokenFeedback` vacío en todos los caminos: el hecho viaja como payload y quien
redacta es el modelo (ADR-0059). Los códigos medidos son **13 distintos en 20
sitios**: `missing_action`, `missing_taste_name`, `abuse_safeguard`,
`sexual_content_prohibited`, `sensitive_health_not_allowed`, `taste_not_found`,
`missing_post_content`, `consent_required`, `missing_memory_title`,
`missing_memory_description`, `missing_taste_title`, `missing_taste_story_detail`
y `action_unrecognized`.

El número sube de 12 a 20 porque los caminos que antes **fabricaban un éxito**
(`taste_not_found`, `action_unrecognized`) y los que no validaban la entrada
título/detalle ahora devuelven un hecho en vez de guardar un recuerdo vacío con
un título inventado. Ninguna regla nueva: `add_memory` y `add_taste_story` siguen
comprobando solo abuso y contenido sexual, igual que antes — la salud sensible no
se volvió obligatoria donde no lo era.

`textOf(vararg values: Any?)` es el único dueño de «el primer valor no vacío», y
lo usan las pistas del catálogo en vez de duplicar `?.toString()?.trim()`.

### 2. La política se publica en el catálogo

`update_profile_and_tastes` publica las tres reglas y qué hacer cuando se activan:
narrar el hecho, ofrecer apoyo y, **solo con un sí explícito de la persona**,
marcar su contacto de emergencia con `manage_phone_call(emergency_contact=true)`.
También se publica la pista `memory_icon` («El emoji que resume el recuerdo; la
skill no lo adivina»), porque la inferencia léxica se borró.

Coste medido sobre el JSON real del catálogo: **889 caracteres** (7.836 → 8.725)
y **un parámetro** (`emergency_contact`). El techo de `GroqToolCatalogBudgetTest`
sube de 7.900 a **8.800**, con **75 caracteres** de margen sobre lo medido. La
alternativa era recortar prosa curada de las demás herramientas para ahorrar
caracteres, o dejar a Fifo sin la regla pública: las dos peores.

El pedido completo, medido: `SYSTEM_PROMPT` estático 3.892 + 8.725 de bloque =
**12.617 caracteres**, ~**3.320 tokens estimado** a 3,8 caracteres por token (el
módulo de pruebas no tiene tokenizador; esa cifra no está medida) contra el
límite de 7.000 ITPM que ya obliga a recortar el historial a los últimos 2 turnos.

### 3. El contacto de emergencia se pide, no se suple

`manage_phone_call` gana `emergency_contact` (booleano) en su schema y la pista
«true solo si la persona lo pidió en voz alta; nunca presuponerlo», igual que la
puerta de consentimiento del SMS y del perfil.

La resolución se extrae a una función pura con dueño, `PhoneCallSkill.resolveDialTarget`,
y su orden es:

1. el número que la persona dictó —manda sobre todo—;
2. el contacto de emergencia del perfil, **solo** con `emergency_contact=true` y
   solo si el perfil tiene número;
3. el servicio nacional que la persona pidió por su nombre (`samu`/`131`/
   `ambulancia` → 131, `bombero` → 132, `carabinero` → 133);
4. el grafo relacional;
5. la libreta de contactos.

El grafo y la libreta solo se consultan cuando no hay número dictado, no hay
permiso expreso y no es un servicio nacional: marcar no cuesta una búsqueda
innecesaria en la libreta.

### 4. El último recurso desaparece (enmienda a ADR-0060)

ADR-0060 dejó por escrito que «marcar sí puede caer al contacto de emergencia».
Eso se elimina: si nadie tiene número y la persona no pidió al contacto del
perfil, **no se marca a nadie**. La skill devuelve el hecho `contact_not_found`
(con `detail` nombrando lo que la persona pidió y dejando constancia de que no se
marcó a nadie) y `dialer_unavailable` cuando abrir el marcador lanza —antes se
registraba el fallo y aún así se locutaba «Ya tiene la llamada lista en pantalla».

ADR-0060 queda enmendado en su sección «Lo que **no** cambia» y en su último
invariante; el resto de ese ADR (una mano, consentimiento hablado, sin último
recurso para el SMS) sigue vigente. `SendSmsSkill` **no recibe
`UserIdentityModule`**, así que el contacto de emergencia sigue inalcanzable por
SMS: esa asimetría es deliberada y se anota en «Límites», no se enmienda en
silencio.

### 5. Se van las invenciones

- `memory_description` ya no tiene valor por defecto: sin detalle, `missing_memory_description`.
- El emoji solo viene de `args["memory_icon"]`; el fallback es `🌸`, un icono neutro
  que la skill no presenta como elección de la persona.
- Sin título de recuerdo: `missing_memory_title`. Sin nombre de gusto:
  `missing_taste_name`. Sin texto para publicar: `missing_post_content`.
- Sin subtítulo ni etiquetas inventadas: `emptyList()` y vacío.

### 6. La palabra de la persona sale de los logs

Se borraron los `Log.w`/`Log.i` que escribían el gusto y el contenido del post.
El diagnóstico que sí queda es el del catálogo: nombres de herramienta sin skill
registrada y pistas que no nombran un parámetro real.

### 7. El trinquete mide los dos lados

`NoFabricatedContentContractTest` gana
`el trinquete de fallos con oracion no crece`: recorre todo `src/main`, quita
comentarios, busca llamadas `SkillResult(` balanceadas con `success = false` y un
literal de `spokenFeedback` no vacío, agrupa por archivo y compara contra
`TALKING_FAILURE_RATCHET`. Medido con el mismo script sobre las dos ramas:

| Rama | Fallos con oración | Archivos |
| :--- | :--- | :--- |
| `origin/main` (`210cb96`) | **19** | 5 |
| esta rama | **7** | 4 |

`ProfileDatabaseSkill` pasa de 12 a 0. Los 7 que quedan son
`ContactsSkill` (2), `NavigationDirectionsSkill` (1), `ReminderSkill` (2) y
`WebSearchSkill` (2): son la familia de éxitos/fallos mecánicos pendientes y el
trinquete los lista por nombre para que no crezcan en silencio. La guarda no se
relaja hacia abajo: bajar un número también es una mutación y hay que justificarla.

**Enmienda (ADR-0062, #46 5c):** esos 7 fallos ya se convirtieron en hecho y el
trinquete quedó vacío (0 en 0 archivos). La tabla de arriba es la medición de esta
unidad, no el estado actual. Y la descripción era imprecisa: las cuatro habilidades
no son mecánicas —ninguna la despacha el fast-path—, pasan por el modelo, donde el
payload es pista y respaldo de fallback.

---

## Consequences

### Lo que mejora

- En una crisis Fifo no suelta una frase escrita: cuenta el hecho y el modelo
  redacta, con el motivo en `detail`.
- La promesa «¿le contacto a su familiar?» es ejecutable: existe
  `emergency_contact=true` y la mano que marca.
- Marcar deja de llamar a un tercero que nadie pidió.
- El modelo conoce la regla de privacidad, así que puede explicarla y ofrecer la
  ruta de apoyo en vez de improvisar.
- El motivo de una crisis ya no se escribe en logcat.
- Los éxitos falsos (`taste_not_found`, `action_unrecognized`) son hechos.

### Lo que cuesta

- **+889 caracteres** en el bloque de herramientas (7.836 → 8.725) y 75 de margen
  sobre el techo: la siguiente herramienta tiene que re-medir.
- El pedido estático sube a ~3.320 tokens **estimado**; el margen real contra
  7.000 ITPM sigue sin medirse porque el módulo de pruebas no tokeniza.
- `resolveDialTarget` es una función más que mantener, aunque sea pura y testeable
  sin Android.

### Lo que **no** cambia

- Los tres criterios de las regex: mismas palabras, misma precedencia.
- `add_memory` y `add_taste_story` no exigen consentimiento para salud sensible:
  antes no lo hacían y ahora tampoco.
- Las oraciones de **éxito** (`Perfil actualizado.`, «Recuerdo guardado: …»,
  «En este momento no tiene ninguna llamada sonando.»): son la familia mecánica
  pendiente; esta unidad no las toca.
- El fast-path y el router: `manage_phone_call` sigue siendo mecánica para
  answer/hangup/status; `call` con `emergency_contact` llega al modelo.

---

## Verification

| Prueba | Qué fija |
| :--- | :--- |
| `ProfileSafeguardPolicyTest` (8) | las tres reglas detectan con y sin tildes; «me tocan», «me golpean», «violación», «maltrato y acoso» caen en abuso; precedencia abuso > sexual > sensible; falsos positivos («me toca la lotería», «acostumbrado», «tocar la guitarra», «empanadas de pino») ⇒ `null`; entradas vacías y nulas; búsqueda multi-texto; `textOf` |
| `PhoneCallDialTargetTest` (9) | el contacto del perfil **no** es último recurso; con permiso expreso sí es el destino; sin número de emergencia no se marca a nadie; lo dictado manda sobre el permiso; los servicios nacionales se reconocen por lo que dijo la persona; el grafo se prefiere a la libreta y lo no resuelto no es destino |
| `las reglas de salvaguarda y el contacto de emergencia llegan al modelo` | la descripción publicada de `update_profile_and_tastes` nombra abuso, sexual y salud; `props("manage_phone_call")` incluye `emergency_contact`; su pista dice «voz alta» |
| `el trinquete de fallos con oracion no crece` | mapa exacto por archivo de los 7 fallos que quedan; cualquier archivo nuevo o cualquier subida revienta |
| `GroqToolCatalogBudgetTest` (2) | 8.725 caracteres, 56 parámetros, 14 herramientas contra el techo 8.800; ninguna descripción de propiedad viaja desde el schema |
| suite completa | **786 pruebas, 0 rojos** (`:app:testDebugUnitTest --rerun`, 81 XML) |

Sondas de mutación, cada una sobre respaldo binario (`.bak5b`) con restore
verificado por sha256, XML borrados antes de cada corrida y `^e:` contado para no
confundir «no compila» con «guarda roja»:

| Sonda | Qué rompe | Qué se puso rojo (medido) |
| :--- | :--- | :--- |
| M1 | `fact` vuelve a hablar (`spokenFeedback = "No se pudo registrar."`) | 1 rojo: `el trinquete de fallos con oracion no crece`, y el mapa gana `skills/ProfileDatabaseSkill.kt=1` |
| M2 | `resolveDialTarget` recupera el último recurso (`fromPhonebook ?: perfil`) | 1 rojo: `el contacto de emergencia del perfil no es un ultimo recurso`, `expected null, but was:<DialTarget(name=Luis Pérez, phone=+56911110000)>` |
| M3 | la política deja de publicarse («un tema de abuso o» → «un tema de conflicto o») | 1 rojo: `las reglas de salvaguarda y el contacto de emergencia llegan al modelo`, «La regla de abuso desapareció del catálogo» |

Las tres produjeron cero errores de compilación y el árbol quedó byte a byte como
estaba, sin respaldos sueltos.

---

## Límites (lo que esto **no** prueba)

- **`ProfileDatabaseSkill.execute` no se prueba de punta a punta.** Necesita
  `UserSession`, que necesita `Context`, `FifoDatabaseHelper` y
  `DeviceContactsSync`; el módulo de pruebas no tiene Robolectric ni Mockito
  (`unitTests.isReturnDefaultValues = true`). Lo que se prueba es la política
  extraída (`ruleIn`, `textOf`) y el contrato del payload por fuente.
- **El trinquete lee fuente, no comportamiento.** Detecta un literal de
  `spokenFeedback` en un `SkillResult(success = false)`; una frase construida en
  una variable o en un `when` no lo ve.
- **Los servicios nacionales siguen siendo léxicos.** `samu`/`131`/`ambulancia` es
  una lista de palabras, no un catálogo de emergencias; si la persona dice «creo
  que me está atacando el corazón» sin nombrar un servicio, no se marca el 131.
- **Residuales declarados, no arreglados aquí:** `post_category` cae a
  `"Bienestar"`, `icon_category` a `"nature"`, y
  `network/BackendMemoryAdapter.kt:87` mantiene `optString("title", "Gusto
  especial")` — es un default de deserialización del backend, no la skill, y se
  arregla con la familia de mecánicos.
- **`SendSmsSkill` no alcanza el contacto de emergencia** (ADR-0060 §3): marcar
  puede llegar ahí con permiso hablado, mandar un texto nunca. La guarda
  `el SMS no tiene ultimo recurso` lo fija sobre el código.
- **El coste en tokens no está medido**, solo estimado a 3,8 caracteres por token.

---

## Invariants

- **Las reglas de privacidad se publican, no se locutan:** el catálogo cuenta las
  tres reglas y qué hacer cuando se activan; la skill devuelve `error` + `detail`
  y no una frase.
- **Un solo dueño de la política:** `ProfileSafeguardPolicy.ruleIn`. No se
  reimplementa un regex de abuso en una skill ni en el catálogo.
- **Un solo dueño de cada rechazo:** el helper `fact`. Doce frases podían
  divergir; un helper no.
- **El contacto de emergencia se pide en voz alta:** `emergency_contact=true` y
  nada más. No es último recurso, ni para marcar ni por ningún otro camino.
- **Sin destino no se marca a nadie:** `contact_not_found` es un hecho y el
  `detail` deja constancia de que no se marcó.
- **La palabra de la persona no va a los logs.**
- **Ninguna cifra se publica sin medirla**, y lo estimado se declara estimado.