# ADR-0060: El SMS real — una mano, consentimiento hablado y sin último recurso

**Status:** Accepted — enmienda: ADR-0061 eliminó el último recurso de *marcar*

**Date:** 2026-12-16

**Author:** #46 — la unidad de SMS real

---

## Context

`FIFO_DATABASE_MAP.md` documentó `send_checkin_sms(contact_name, message)` como si
existiera. Ningún archivo lo implementó: ninguna skill mandaba SMS. La guarda
`Fifo no promete un SMS que no puede mandar` de `GroqToolCatalogParityTest`
cerraba el círculo por el otro lado — ni el catálogo ni el prompt podían ofrecer
SMS— y su propio mensaje decía que había que reemplazarla cuando apareciera un
`SmsManager` real.

La promesa no se borra. Fifo no es un chatbot: es un agente que funciona con las
herramientas del teléfono, y mandar un mensaje de texto es de esas herramientas.
Esta unidad la implementa.

Tres restricciones venían medidas de antemano:

1. **El presupuesto del bloque de herramientas.** `GroqToolCatalogBudgetTest`
   medía 7.215 caracteres con 13 herramientas contra un techo de 7.300: 85
   caracteres de margen. Una sonda con la entrada candidata medida sobre el JSON
   real dio **7.858** (14 herramientas, 55 parámetros); la entrada definitiva,
   con la prosa curada ya escrita, dio **7.836**. El delta de publicar una
   herramienta de cuatro parámetros es **621 caracteres**.
2. **El pedido completo.** El `SYSTEM_PROMPT` estático ocupa **3.892** caracteres
   medidos sobre su literal. Sin contexto dinámico ni historial, un pedido son
   11.728 caracteres.
3. **El último recurso de `PhoneCallSkill`.** Marcar cae en
   `profile.emergencyContactPhone` cuando nadie tiene número
   (`PhoneCallSkill.kt:299`). Un SMS no puede hacer eso: el texto le llegaría a
   otra persona de verdad.

---

## Decision

### 1. El módem tiene un solo dueño, detrás de una costura

`data/sms/SmsSenderPort.kt` declara el puerto y `AndroidSmsSender` el adaptador
de producción, con el patrón de `AndroidContactSource`: `Context` +
`permissionChecker` inyectable. Un mensaje largo se parte con
`divideMessage`/`sendMultipartTextMessage` en vez de fallar dentro del módem.
`SmsSendOutcome` (`SENT`, `PERMISSION_DENIED`, `INVALID_ARGUMENT`, `NO_MODEM`,
`FAILED`) es un hecho, no una frase.

`SENT` significa que el módem aceptó el mensaje, **no** que se entregó: no hay
acuse de recibo y no se pide (`sendTextMessage` con `PendingIntent` nulo).

### 2. El consentimiento es algo que la persona dijo

`has_explicit_consent` es `required` en el schema, se publica en el catálogo con
la pista «true solo si la persona pidió enviar este mensaje en voz alta; nunca
presuponerlo» y la skill lo comprueba antes que cualquier otra cosa. Sin él no se
intenta nada y **el módem no se toca**. Es la misma puerta que
`ProfileDatabaseSkill` usa para publicar un tema sensible, y la guarda
`el consentimento de publicar esta al alcance del modelo` ya cubre el perfil; la
nueva `la mano del SMS esta publicada y exige consentimiento` cubre el SMS.

### 3. No hay último recurso: la skill no recibe perfil

`SendSmsSkill` se construye con `RelationalGraphModule`, `ContactSourcePort` y
`SmsSenderPort`. **No recibe `UserIdentityModule`**, así que
`profile.emergencyContactPhone` no es alcanzable desde ella: no hay de dónde
caer. La guarda `el SMS no tiene ultimo recurso` fija esa costura sobre el
código sin comentarios (un KDoc que nombre el contacto de emergencia para
explicar por qué no se usa no convierte a ese archivo en dueño de la mano), y
`SendSmsSkillTest` mide el comportamiento.

### 4. La resolución de personas es la compartida

En orden: el número que la persona dictó —normalizado por
`PhoneCallSkill.normalizeDialedNumber`, la misma regla y el mismo dueño, sin
reimplementar el criterio de qué texto es un número—, luego
`RelationalGraphModule.findContactByRoleOrName`, luego la libreta por
`ContactSourcePort`. El primer candidato con número usable gana. Si ninguno lo
tiene, no se manda nada.

### 5. El payload no es la respuesta

`spokenFeedback` queda vacío en **todos** los caminos, incluido el fallo. `data`
lleva `sent`, `outcome`, `destination_name`, `destination_number` y
`message_characters`; el rechazo lleva `outcome` en `consent_missing`,
`message_missing` o `destination_unresolved`. Quien redacta es el modelo
(regla 1 de #46, ADR-0059).

**Enmienda (ADR-0063, #46 5d): ese payload no llegaba.** Las cinco claves estaban
fuera del allowlist de `compactData`, así que el modelo recibía `data = {}` lo
mismo si el mensaje salió que si faltó consentimiento: sabía el bool —`success`
viaja fuera del filtro— y no la razón ni a quién. Y la razón viajaba en `outcome`,
no en `error`, que es la clave canónica del fallo desde 5a. Ahora el fallo lleva
`error` (`consent_missing`, `message_missing`, `destination_unresolved`,
`permission_denied`, `invalid_argument`, `no_modem`, `failed`), el éxito lleva
`status`, y `destination_name` / `destination_number` están publicadas. `sent`
duplicaba `success` y `message_characters` no tenía consumidor: se borraron. La
regla de esta sección sigue en pie —el payload no es la respuesta— y gana una
condición: **tiene que llegar**.

### 6. El permiso entra en el lote del arranque

`SEND_SMS` se declara en el manifest y se pide en
`MainActivity.checkAndRequestBlePermissions`, junto a los otros permisos
peligrosos. La alternativa —pedirlo en el primer uso— no tiene Activity desde el
pipeline de voz, y un diálogo a mitad de una conversación es peor que uno al
arrancar. El coste se acepta y se anota abajo: una persona que niegue el permiso
recibe `PERMISSION_DENIED` como hecho y el modelo lo cuenta, en vez de que Fifo
prometa un envío que no sale.

### 7. El techo del presupuesto sube con la medición, no para que pase

`GroqToolCatalogBudgetTest` pasa de 7.300 a **7.900** y su KDoc guarda los
números medidos (5.674 / 7.215 / 7.836 / 11.538) y la composición del pedido
(3.892 de `SYSTEM_PROMPT` estático + 7.836 de herramientas = 11.728 caracteres).
El margen sobre lo medido es de 64 caracteres, deliberadamente corto: la
siguiente herramienta tiene que re-medir.

La alternativa a subir el techo era recortar prosa curada de las demás
herramientas —por ejemplo la guía de conducta de `control_device_hardware`— y
cambiar cómo se comporta el modelo para ahorrar 621 caracteres. No se hace.

---

## Consequences

### Lo que mejora

- La capacidad prometida existe: hay una mano que manda SMS y el modelo la ve.
- El mapa de base de datos deja de fingir que `send_checkin_sms` existió y describe
  la herramienta real.
- El módem tiene un dueño y una costura: las pruebas ejercitan `execute` completo
  sin Android, cosa que `PhoneCallDialTargetTest` no puede hacer.
- La puerta del consentimiento es alcanzable por el modelo y está guardada.

### Lo que cuesta

- **+621 caracteres** en el bloque de herramientas (7.215 → 7.836) y un permiso
  más en el diálogo de arranque.
- El pedido estático sube a ~3.086 tokens **estimado** a 3,8 caracteres por
  token: el módulo de pruebas no tiene tokenizador, así que esa cifra no está
  medida. Contra el límite de 7.000 ITPM deja margen para ~2 pedidos por minuto,
  y un turno con herramienta consume dos o tres.
- `SEND_SMS` es un permiso sensible para una persona mayor que puede no usarlo
  nunca.

### Lo que **no** cambia

- `PhoneCallSkill` conserva su último recurso para marcar: abrir el marcador no
  envía nada por su cuenta.
  **Enmienda (ADR-0061): ya no.** Marcar sin destino no llama a nadie; el
  contacto de emergencia del perfil solo se marca con `emergency_contact=true`
  pedido en voz alta.
- Ningún SMS se registra en el backend: no existe `SmsRemotePort` y no se
  inventa uno en esta unidad.
- El camino `LEGACY` y el router no cambian: `send_sms` no es una acción
  mecánica, así que el fast-path no la ve.

---

## Verification

| Prueba | Qué fija |
| :--- | :--- |
| `SendSmsSkillTest` (12) | consentimiento ausente ⇒ no se toca el módem; el número dictado manda sobre el grafo; resolución por grafo y por libreta; un número ilegible cae a la búsqueda por nombre; nadie con número ⇒ `destination_unresolved` y cero envíos; mensaje vacío; fallo del módem y permiso faltante viajan como payload con `spokenFeedback` vacío |
| `la mano del SMS esta publicada y exige consentimiento` | `send_sms` publicado, `has_explicit_consent` en `props` y en `required`, pista con «voz alta» |
| `una sola mano manda un SMS` | `SmsManager` en el código (sin comentarios) de **un solo** archivo: `data/sms/AndroidSmsSender.kt` |
| `el SMS no tiene ultimo recurso` | `SendSmsSkill.kt` sin `emergencyContact` ni `UserIdentityModule` en su código |
| `GroqToolCatalogBudgetTest` | 7.836 caracteres, 55 parámetros, 14 herramientas contra el techo 7.900 |
| `toda skill registrada se publica` / `toda herramienta publicada existe como skill` | la mano registrada es la publicada, sin lista de excepciones (#62) |

Sondas de mutación: cada una sobre respaldo binario con restore verificado por
sha256. Las anclas son independientes del salto de línea porque el árbol es CRLF
(`autocrlf`) pero los archivos que creó esta unidad son LF; una ancla fija con
`\r\n` no casa en ellos.

| Sonda | Qué rompe | Qué se puso rojo (medido) |
| :--- | :--- | :--- |
| M1 | la skill vuelve a recibir `UserIdentityModule` como último parámetro | 1 de 27: `el SMS no tiene ultimo recurso` |
| M2 | una segunda pieza de código menciona `SmsManager` | 1 de 27: `una sola mano manda un SMS` |
| M3 | el catálogo publica `send_sms` bajo otro nombre, así que `getCompactToolsJson` la descarta y la mano deja de publicarse | 3 de 27: `la mano del SMS esta publicada y exige consentimiento`, `toda skill registrada se publica`, `toda pista del catalogo nombra un parametro real` |

Dos trampas que costaron una corrida cada una y que quedan documentadas porque
repiten: una sonda que no compila no es evidencia (M1 metió el parámetro en medio
del constructor, rompió la construcción posicional de `SendSmsSkillTest` con 4
errores de tipo y pareció matar una guarda que nunca corrió), y los XML de la
corrida anterior sobreviven a un fallo de compilación, así que el arnés borra
`app/build/test-results/testDebugUnitTest/*.xml` antes de cada sonda.

---

## Invariants

- **Un solo dueño de `SmsManager`:** `AndroidSmsSender`, detrás de `SmsSenderPort`.
  La skill decide si manda; el adaptador decide cómo.
- **Sin consentimiento hablado no se manda:** la puerta es `required` y se
  comprueba antes que el destino.
- **El SMS no tiene último recurso:** sin destino con número no se envía a nadie.
  Marcar sí puede caer al contacto de emergencia; mandar un texto no.
  **Enmienda (ADR-0061): marcar tampoco.**
- **El payload no es la respuesta:** `spokenFeedback` vacío en todos los caminos,
  también en el fallo.
- **La resolución de personas es la compartida:** un número dictado se normaliza
  con la regla de `PhoneCallSkill`, no con una copia.