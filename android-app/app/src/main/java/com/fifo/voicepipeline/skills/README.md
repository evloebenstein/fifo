# 🛠️ Voice Skills Catalog (`com.fifo.voicepipeline.skills`)

Catálogo de habilidades ejecutables por el LLM (Groq) y por intenciones locales de voz. Ver **ADR-0003** (`docs/adr/0003-knowledge-graph-and-intent-router.md`) para el diseño del enrutador y el catálogo.

---

## Módulos

| Archivo | Rol |
| :--- | :--- |
| [`FifoSkill.kt`](FifoSkill.kt) | Interfaz base: `execute(args): SkillResult`. Toda skill implementa esta interfaz. |
| [`FifoSkillRegistry.kt`](FifoSkillRegistry.kt) | **Fachada de delegación** sobre `GroqToolCatalog` y `VoiceIntentRouter`. Recibe `AppGraph` y construye las 14 skills activas con los módulos que usa cada una (ADR-0051). |
| [`VoiceIntentRouter.kt`](VoiceIntentRouter.kt) | Enrutador local sub-milisegundo para comandos de hardware sin ambigüedad (linterna, volumen, hora, batería, contestar/colgar llamada, cancelar ruta). Devuelve `null` para todo lo conversacional e informativo, incluida la ubicación y la orientación. No depende de `Context`. |
| [`GroqToolCatalog.kt`](GroqToolCatalog.kt) | Catálogo OpenAI/Groq 100% dinámico. Genera los schemas JSON para el LLM sin acoplarse a un proveedor heredado. |
| [`CalendarSkill.kt`](CalendarSkill.kt) | Día actual, fechas y recordatorios de calendario. |
| [`ContactsSkill.kt`](ContactsSkill.kt) | Búsqueda, adición y notas en la agenda de contactos del teléfono. |
| [`ContextRecallSkill.kt`](ContextRecallSkill.kt) | Memoria profunda bajo demanda (`recall_past_context`). Devuelve payload (`context_status`, `synthesized_context`, `excerpts`, `found_entities`, `conversations_searched`) y `spokenFeedback` vacío; `no_evidence` es un hecho, no una frase (ADR-0049). |
| [`CurrentLocationSkill.kt`](CurrentLocationSkill.kt) | Dirección actual por GPS con geocodificación inversa. |
| [`FindFifoDeviceSkill.kt`](FindFifoDeviceSkill.kt) | Hace pitar el ESP32 físico para localizarlo. |
| [`MapsSkill.kt`](MapsSkill.kt) | Busca lugares cercanos (farmacias, supermercados, parques) por Overpass API. |
| [`NavigationDirectionsSkill.kt`](NavigationDirectionsSkill.kt) | Guía de navegación peatonal hacia un destino con orientación corporal. No usa hardcoded fallbacks. |
| [`NavigationSessionSkill.kt`](NavigationSessionSkill.kt) | Estado conversacional de una ruta activa (`manage_navigation_session`): encargos en el camino, pausas, reanudación y correcciones. Devuelve datos; el LLM redacta (ADR-0040). |
| [`PhoneCallSkill.kt`](PhoneCallSkill.kt) | La única mano que marca: contesta, cuelga, consulta quién llama e inicia una llamada (`manage_phone_call`) con identificación de caller contextual (backend knowledge graph), número dictado por la persona y libreta del teléfono. |
| [`PhoneDeviceControlSkill.kt`](PhoneDeviceControlSkill.kt) | Linterna, volumen, batería, hora — con respuestas empáticas dinámicas. |
| [`ProfileDatabaseSkill.kt`](ProfileDatabaseSkill.kt) | Consulta y mutación del perfil de usuario activo. |
| [`ReminderSkill.kt`](ReminderSkill.kt) | Creación y listado de recordatorios de voz (medicamentos, citas). |
| [`SendSmsSkill.kt`](SendSmsSkill.kt) | La única mano que manda mensajes (`send_sms`): destino por número dictado, grafo relacional o libreta; consentimiento hablado `required` antes que el destino y **sin último recurso** —no recibe `UserIdentityModule`, así que el contacto de emergencia del perfil no es alcanzable. El módem entra por `SmsSenderPort` (ADR-0060). |
| [`WebSearchSkill.kt`](WebSearchSkill.kt) | Búsqueda web en tiempo real para noticias, clima y verificación de locales. |

---

## Reglas

1. **Sin respuestas hardcodeadas:** Toda skill devuelve datos estructurados en `SkillResult.data`; el LLM genera el texto hablado final con contexto y calidez. Ver ADR-0004.
2. **VoiceIntentRouter primero:** Comandos de hardware se resuelven en microsegundos localmente. El LLM solo ve lo conversacional.
3. **`spokenFeedback` como hint:** El campo `spokenFeedback` de `SkillResult` es solo un fallback de emergencia; el texto final siempre lo genera el LLM con los datos de `SkillResult.data`.
4. **Consultas informativas nunca se responden en el router:** ubicación (“¿dónde estoy?”), orientación activa (“¿dónde voy?”, “¿cuánto falta?”, “me desvié”) y cualquier pregunta de memoria o recomendación retornan `null`. El router solo ejecuta acciones mecánicas (contestar/colgar, hardware, cancelar ruta). Ver ADR-0039. Las manos que puede despachar son un **conjunto cerrado** —`manage_phone_call` (`answer`/`hangup`/`status`), `find_fifo_device` y `control_device_hardware` (linterna, volumen, batería, hora)— y `NoFabricatedContentContractTest` enumera los ocho `executeSkill(...)` del fuente: el fast-path corre sin el modelo, así que despachar una mano fuera de ahí la ejecuta sin consentimiento, sin redacción y sin que el agente reconozca la intención (#46 3e).
5. **Resolución compartida de personas:** llamadas, mensajería, agenda y recordatorios resuelven nombres, roles y apodos con `RelationalGraphModule.findContactByRoleOrName()`, respaldado por `ContactMatcher`. No reimplementes normalización de acentos ni comparación de tokens en una skill (ADR-0034).
6. **La memoria profunda devuelve datos, no frases:** `ContextRecallSkill` recibe `ConversationContext.searchDeep()` por costura, no llama a la red ni a SQLite, y deja que el LLM redacte. La decisión de buscar vive en la política de recuperación del prompt, no en la skill (ADR-0049).
7. **Módulos por constructor, cero accessor:** cada skill recibe `UserIdentityModule`, `EpisodicMemoryModule`, `CommunityModule`, `RelationalGraphModule`, `DeviceState`, `UserSession` o `CallStateCoordinator` según lo que use; el registro reparte desde `AppGraph`. Ninguna skill llama a `FifoDataRepository` (ADR-0051).
8. **La red entra por un puerto:** la publicación va por `MemoryRemotePort`/`CommunityRemotePort` y las llamadas por `CallRemotePort`. Una skill no llama a `FifoBackendClient` (ADR-0051).
9. **El hardware del teléfono entra por una costura, y el SMS no tiene último recurso:** el módem de mensajes es `SmsSenderPort` con `AndroidSmsSender` detrás —único dueño de `SmsManager`— y la libreta es `ContactSourcePort`. `SendSmsSkill` no recibe `UserIdentityModule`: si ningún candidato tiene número, no se manda a nadie, porque un SMS le llega a una persona de verdad. Marcar sí puede caer al contacto de emergencia del perfil; mandar un texto, no (ADR-0060).
10. **Un fallo devuelve su hecho, no su explicación:** cuando una skill no pudo, devuelve `success = false` con `spokenFeedback = ""` y la razón en `data` (`error`, y `detail` si hay excepción). La oración que describe el fallo le corresponde al modelo, que ve el hecho junto con la conversación; la regla 1 no se rompe por ser un error. Dos consecuencias que hay que mantener juntas: `factPromptFor` cambia la encarga según `result.success` —con éxito «informa que quedó hecho», con fallo «no pudo completarla, no inventes un motivo»— y `GroqDialogClient.compactData` publica `skill`, `error` y `detail`, porque un `success = false` sin claves narrables deja al modelo el hueco vacío y lo rellena solo. Ninguna rama de fallo inventa un valor: la batería que no se pudo leer no devuelve `85`, devuelve `battery_read_failed`. `NoFabricatedContentContractTest` barre las manos mecánicas y los dos embudos, y `VoiceSessionFastPathTest` fija el prompt del fallo y su caída al turno tipado sin modelo (#46 5a).
