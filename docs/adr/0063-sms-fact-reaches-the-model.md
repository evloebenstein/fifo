# ADR-0063: El hecho del SMS llega al modelo y el filtro tiene dueño

**Status:** Accepted

**Date:** 2026-12-19

**Author:** #46 — el hueco del filtro en los fallos (unidad 5d)

---

## Context

5c dejó el trinquete en cero y declaró el hueco que quedaba: claves de payload que
`compactData` descarta. Medido sobre `e9925be`: **67 claves publicadas, 87 usadas
en payloads literales, 49 descartadas**. De esas 49, en **fallos** había un solo
sitio: `SendSmsSkill`.

El caso es peor de lo que suena. Las cinco claves del SMS —`sent`, `outcome`,
`destination_name`, `destination_number`, `message_characters`— estaban **todas**
fuera del allowlist, así que el modelo recibía `data = {}` en todos los caminos:
mensaje enviado, consentimiento faltante, destino sin resolver, módem rechazado,
permiso negado. Sabía el bool —`success` viaja en `toolPayload`, fuera del filtro—
y no sabía la razón ni a quién. Con un fallo delante, el modelo tiene que inventar
el motivo; con un éxito, no puede decir a quién le mandó el mensaje.

La auditoría de consumidores cerró la duda: **cero lectores en `src/main` fuera de
la propia skill**. La ristra registra `args`, no `data`
(`FifoSkillRegistry.executeSkill` → `InteractionLedger.recordAction`), y la única
prueba que leía esas claves era `SendSmsSkillTest`. El payload existía solo para el
modelo, y el modelo nunca lo vio.

Dos defectos más, del mismo lado:

- La razón viajaba en `outcome`, **no en `error`**, que es la clave canónica del
  fallo desde 5a. El SMS era el único fallo de `src/main` que no cumplía el
  invariante «la razón va en `error`», y la guarda de 5c no podía cubrirlo.
- El filtro era una `listOf` inline dentro de una función privada de
  `GroqDialogClient`. El contrato de qué claves sobreviven solo se podía **leer del
  fuente**: dos guardas lo parseaban con una regex. No se podía ejecutar.

## Decision

### 1. El filtro tiene un dueño y se puede ejecutar

`network/ToolPayloadFilter.kt` (`internal object`) es el dueño de
`PUBLISHED_KEYS` y de `compact(data)`. `GroqDialogClient` llama
`ToolPayloadFilter.compact(result.data)`; la lista no se copió, se movió, con sus
comentarios de origen (#46 5a, contrato #22).

Con eso la guarda deja de parsear: `publishedToolKeys()` devuelve el conjunto real
que usa producción. Y gana una aserción de **cableado** —el embudo tiene que llamar
al dueño—, porque una segunda lista inline se desalinearía del contrato sin que
nada se pusiera rojo (el mismo defecto que 3e/4b cerraron con `fastPath` y
`speechCognition`).

### 2. El SMS habla el vocabulario canónico

| Camino | Antes | Ahora |
| :--- | :--- | :--- |
| Rechazo (consentimiento, mensaje, destino) | `outcome` = razón | `error` = razón |
| Veredicto del módem ≠ SENT | `outcome` = veredicto | `error` = veredicto |
| Envío aceptado | `outcome` = `sent` | `status` = `sent` |

Los códigos de rechazo no cambian (`consent_missing`, `message_missing`,
`destination_unresolved`); los del módem son los del enum `SmsSendOutcome` en
minúscula (`permission_denied`, `invalid_argument`, `no_modem`, `failed`). Es el
criterio de 5c: el mismo hecho no necesita dos nombres.

### 3. Dos claves publicadas, dos borradas

- **`destination_name` y `destination_number` entran al allowlist.** Son la misma
  clase de dato que `phone` en telefonía, que ya se publica: a quién le salió el
  mensaje. Sin el nombre el modelo no puede decir «le mandé a Carmen» ni «no
  encontré a Carmen».
- **`sent` se borra:** duplica `success`, que ya viaja fuera del filtro.
- **`message_characters` se borra:** no tiene consumidor y no sirve para narrar.

Ninguna de las dos tenía lector en `src/main`. La aserción de
`SendSmsSkillTest` sobre `destination_number` se mantiene: la clave sigue en el
payload y ahora sí llega.

### 4. El nombre viaja solo si se supo

`refused` mandaba `destination_name` en `null` cuando no se supo a quién se
buscaba. Ahora la clave **no viaja**. Un `destination_name: null` es un hueco con
forma de dato, y el modelo lo rellena.

### 5. El fallo del módem es una rama visible

`SkillResult(success = sent, …)` con un payload condicional escondía el fallo de
la guarda de fuente: no hay `success = false` que contar. Ahora el veredicto
distinto de `SENT` devuelve su propio `SkillResult(success = false, …)`. El fallo
es una rama contable, no un valor que a veces es falso.

### 6. La guarda cubre un quinto archivo

`CONVERTED_SKILLS` / `CONVERTED_FAILURE_BLOCKS` suman `skills/SendSmsSkill.kt` con
**2** bloques de fallo (el veredicto del módem y el helper `refused`). El contrato
«todo fallo lleva un hecho que el filtro publica» deja de ser de cuatro archivos.

## Consequences

### Lo que mejora

- El modelo sabe por qué no salió un SMS y a quién no encontró, en vez de
  componer el motivo con el bool vacío.
- El éxito se puede confirmar con nombre y número: «le mandé a Carmen» es una
  afirmación con respaldo, no una plantilla.
- El contrato del filtro se **ejecuta**: la prueba corre el filtro real sobre el
  payload real de la skill, no una regex sobre el fuente.
- **El lado de los fallos del hueco queda cerrado en todo `src/main`**: 26 bloques
  de fallo, 24 con `data` literal y todas sus claves publicadas, 2 con `data`
  condicional cubiertos por la guarda, **0 con claves ocultas**.

  **Enmienda (5e, ADR-0064):** ese cero cuenta **fallos con `success = false`
  literal**. Cuatro sitios calculan el éxito y el censo no los clasificaba como
  fallo: `FindFifoDeviceSkill:87` (`hasCoordinates`) y `NavigationDirectionsSkill:138`,
  `:207`, `:302`. El primero sí llega a la narración del hecho y sus dos claves
  (`last_address`, `last_seen_time`) quedaron publicadas en 5e; los tres de navegación
  locutan una frase de éxito cuando fallan y no emiten `error`, defecto de la clase 5a
  que queda para 5f. La afirmación correcta es «0 bloques de fallo **literal** con
  claves ocultas».

### Lo que cuesta

- Dos claves más en el allowlist, y con ellas el número de destino del SMS sale
  hacia el modelo. Es la misma exposición que `phone` en telefonía, y el texto del
  mensaje ya la tenía: lo compone el modelo.
- El payload del SMS pierde `sent` y `message_characters`. Quien lea el código
  viejo no los encuentra; el hecho está en `success` y en `error`/`status`.
- Un archivo más en la red (`ToolPayloadFilter.kt`) y un import más en el embudo.

## Verification

| Medición | Valor |
| :--- | :--- |
| Claves publicadas, `e9925be` → esta rama | **67 → 69** |
| Claves literales usadas en payloads | **87 → 84** |
| Claves que el filtro descarta | **49 → 44** |
| Bloques de fallo **literal** en `src/main` con claves ocultas | **0** (26 bloques: 24 literales, 2 condicionales en la guarda). Los 4 sitios de `success` calculado no entran en este conteo: ver la enmienda de 5e |
| Bloque de herramientas (`GroqToolCatalog.kt`) | sin cambio: `git diff` vacío y `GroqToolCatalogBudgetTest` verde |
| Suite objetivo (6 clases) | 92 pruebas, 0 rojos, 0 errores de compilación, 6 XML |
| Suite completa (`:app:testDebugUnitTest --rerun`) | **801** pruebas (798 en `3a90863` + 3 nuevas), 0 rojos, 0 errores de compilación, 83 XML |
| `SendSmsSkillTest` | 12 → **15** pruebas |
| Línea base SMS + contrato | 60 pruebas, 0 rojos |

Pruebas nuevas o reforzadas:

- `SendSmsSkillTest` (3 nuevas): `el fallo del módem sobrevive al filtro que ve el
  modelo` recorre los cuatro veredictos de fallo y corre `ToolPayloadFilter.compact`
  sobre el payload real; `el éxito del SMS también llega al modelo` exige `status`,
  nombre y número visibles; `sin consentimiento el modelo sabe qué faltó, no que se
  mandó` exige `error = consent_missing` y que la clave del nombre **no exista**.
  Las cinco aserciones sobre `data["outcome"]` pasan a `data["error"]`: mismo hecho,
  nombre canónico.
- `NoFabricatedContentContractTest`: `publishedToolKeys()` lee el conjunto real;
  `la razon del fallo no la descarta el filtro de herramientas` gana la aserción de
  cableado; la guarda de claves publicables cubre `SendSmsSkill` con 2 bloques.

### Sondas de mutación

Cada una con respaldo binario, ancla única verificada y restore comprobado por
sha256. Las cinco con **cero errores de compilación** y el árbol restaurado byte a
byte.

| Sonda | Mutación | Rojos medidos |
| :--- | :--- | :--- |
| N1 | el filtro vuelve a descartar `destination_name` / `destination_number` | las dos pruebas de filtro real (`expected:<Carmen Pérez> but was:<null>`) + la guarda de claves publicables (60 pruebas, 3 rojos) |
| N2 | la razón del rechazo vuelve a `outcome` | tres pruebas de comportamiento (`expected:<consent_missing> but was:<null>`) + la guarda → «claves que el filtro descarta ([outcome])» (60 pruebas, 4 rojos) |
| N3 | el embudo deja de llamar al dueño (`compactData = result.data`) | la aserción de cableado → «el embudo dejó de usar el dueño del filtro» (45 pruebas, 1 rojo) |
| N4 | se borra la rama de fallo del módem | tres pruebas de comportamiento + la guarda → «cambió el número de ramas de fallo por archivo» (60 pruebas, 4 rojos) |
| N5 | el nombre viaja aunque no se supo a quién | `sin consentimiento el modelo sabe qué faltó, no que se mandó` → «la clave no viaja, no viaja en null» (15 pruebas, 1 rojo) |

## Límites

- **Las 44 claves que siguen fuera son de éxitos.** Clima (`temperature_celsius`,
  `condition`, `wind_kmh`), contactos (`name`, `role`, `formatted_phone`),
  recordatorios (`reminders`, `reminder_id`, `count`), ruta (`keep_listening`,
  `navigation_started`). El modelo recibe la frase enlatada y ningún dato para
  recomponerla: es otra unidad, con criterio publicado. **5e (ADR-0064) publicó
  `reminders`, `reminder_id`, `navigation_started`, `navigation_cancelled`,
  `continuous_listening`, `last_address` y `last_seen_time`** porque la narración del
  hecho pasó por el mismo filtro; `keep_listening` sigue fuera por criterio. Quedan 37.
- **La medida lee claves literales.** 14 sitios tienen `data` no literal
  (`ContextRecallSkill` usa una variable `payload`, `NavigationSessionSkill`
  `snapshot() + mapOf(…)`, y los dos fallos condicionales). Los dos fallos están en
  la guarda; los éxitos no literales no se miden.
- **No hay llamada al modelo.** La prueba llega hasta el filtro real, no hasta la
  locución: que el modelo redacte bien con el hecho es comportamiento del LLM, no
  de este árbol.
- **Los códigos del módem no llevan prosa en el catálogo.** A diferencia de
  `abuse_safeguard` (5b), nombran fallos concretos y el modelo los interpreta con
  el nombre de la herramienta delante. No se agregó prosa y el presupuesto del
  catálogo no se tocó.
- **`GroqDialogClient` sigue registrando los argumentos de la herramienta** en
  logcat, incluido el texto del SMS. Declarado en ADR-0062, sin tocar.
- **El SMS sigue sin registrarse en el backend** (no existe `SmsRemotePort`), el
  residual de ADR-0060.

## Invariants

- Todo fallo de `src/main` devuelve `spokenFeedback = ""` con la razón en `error`,
  y **toda clave de su payload está publicada**. Una clave que el filtro descarta
  no es información: es un hueco que el modelo rellena solo.
- El filtro de claves tiene un solo dueño (`ToolPayloadFilter`), el embudo lo
  llama, y el contrato lee el mismo conjunto que producción.
- Un dato que no se supo no viaja en `null`: la clave no se emite.
- El mismo hecho no tiene dos nombres: la razón del fallo es `error` en todas las
  habilidades, no `outcome` en una.