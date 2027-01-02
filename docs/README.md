# 📚 Documentación de Fifo

Índice de la arquitectura y las decisiones vigentes. Si un documento contradice el
código o un ADR, la fuente de verdad es el ADR y las invariantes de
[`AGENTS.md`](../AGENTS.md).

---

## 🧭 Lectura recomendada

1. [`PRODUCT.md`](../PRODUCT.md) — propósito, usuarios, accesibilidad y principios de producto.
2. [`GLOSSARY.md`](../GLOSSARY.md) — vocabulario de dominio (VoiceSession, CaptureArbiter, TelephonyPort, ConversationJournal…).
3. [`AGENTS.md`](../AGENTS.md) — invariantes que todo cambio debe respetar.
4. [`android-app/app/src/main/java/com/fifo/voicepipeline/pipeline/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/pipeline/README.md) — selección `LEGACY`/`SESSION`, captura, barge-in y memoria.
5. [`FIFO_DATABASE_MAP.md`](../FIFO_DATABASE_MAP.md) — esquema de datos, skills y flujos de mutación.

---

## 🏛️ ADR (Architecture Decision Records)

| ADR | Decisión | Estado |
| :--- | :--- | :--- |
| [ADR-0001](adr/0001-deep-voice-session-architecture.md) | Arquitectura profunda de `VoiceSession` con costuras de audio y cognición. | Aceptado; evolucionado por ADR-0005/0008/0010. |
| [ADR-0002](adr/0002-data-repository-modularization.md) | Modularización de `FifoDataRepository` en identidad, comunidad y memoria episódica. | Aceptado. |
| [ADR-0003](adr/0003-knowledge-graph-and-intent-router.md) | Knowledge graph, GraphRAG e intent router. | Aceptado. |
| [ADR-0004](adr/0004-dynamic-contextual-skills-telephony-navigation.md) | Skills contextuales, telefonía y navegación. | Aceptado. |
| [ADR-0005](adr/0005-collapse-voice-pipeline-manager-into-voice-session.md) | Colapsar `VoicePipelineManager` en `VoiceSession`. | Aceptado; audio/telefonía reemplazados por ADR-0008. |
| [ADR-0006](adr/0006-collapse-cloud-api-client-into-speech-cognition-seam.md) | `CloudApiClient` detrás de `SpeechCognitionSeam`. | Aceptado. |
| [ADR-0007](adr/0007-geointentseam-decouple-geo-conversational-cluster.md) | `GeoIntentSeam`: desacoplar el clúster geo-conversacional. | Aceptado; shim retirado por ADR-0038. |
| [ADR-0008](adr/0008-capture-arbiter-telephony-port.md) | `CaptureArbiter` como dueño único de captura y `TelephonyPort` fuera de la sesión. | Aceptado. |
| [ADR-0009](adr/0009-caller-context-provider.md) | `CallerContextProvider`: anuncio local inmediato y enriquecimiento backend en paralelo. | Aceptado. |
| [ADR-0010](adr/0010-voice-session-pipeline-flag.md) | `VoiceSessionPipeline`, flag de una release y barge-in por contenido. | Aceptado. |
| [ADR-0011](adr/0011-durable-memory-journal.md) | Diario durable, cola de consolidación y reparación conversacional. | Aceptado. |
| [ADR-0012](adr/0012-network-adapters-stt-tts.md) | Adaptadores de red para STT/TTS y fachada `CloudApiClient`. | Aceptado. |
| [ADR-0013](adr/0013-groq-dialog-client.md) | Motor de diálogo Groq separado de la fachada. | Aceptado. |
| [ADR-0014](adr/0014-session-memory-extractor.md) | Extractor de memoria de sesión y modelos en `data/memory`. | Aceptado. |
| [ADR-0015](adr/0015-conversation-journal-owns-sql.md) | El diario durable es dueño de su esquema y CRUD SQLite. | Aceptado. |
| [ADR-0016](adr/0016-community-activity-dao.md) | DAO de actividades comunitarias fuera del helper central. | Aceptado. |
| [ADR-0017](adr/0017-user-profile-dao.md) | DAO de identidad local (`users` + `user_profiles`) fuera del helper. | Aceptado. |
| [ADR-0018](adr/0018-username-recommender-policy.md) | Recomendación de usernames como política pura y testeable. | Aceptado. |
| [ADR-0019](adr/0019-taste-dao.md) | DAO de gustos e historias de gustos fuera del helper. | Aceptado. |
| [ADR-0020](adr/0020-reminder-dao.md) | DAO de recordatorios y eventos fuera del helper. | Aceptado. |
| [ADR-0021](adr/0021-memory-dao.md) | DAO de recuerdos fuera del helper. | Aceptado. |
| [ADR-0022](adr/0022-social-post-dao.md) | DAO de publicaciones sociales fuera del helper. | Aceptado. |
| [ADR-0023](adr/0023-device-location-dao.md) | DAO de ubicación del dispositivo fuera del helper. | Aceptado. |
| [ADR-0024](adr/0024-past-conversation-dao.md) | DAO de conversaciones pasadas fuera del helper. | Aceptado. |
| [ADR-0025](adr/0025-conversation-fragment-dao.md) | DAO de fragmentos de conversación fuera del helper. | Aceptado. |
| [ADR-0026](adr/0026-daily-routine-dao.md) | DAO de rutinas diarias fuera del helper. | Aceptado. |
| [ADR-0027](adr/0027-relational-contact-dao.md) | DAO de contactos relacionales fuera del helper. | Aceptado; fusión ampliada por ADR-0031. |
| [ADR-0028](adr/0028-sync-bundle-writer.md) | Escritor transaccional de bundles remotos fuera del helper. | Aceptado. |
| [ADR-0029](adr/0029-fifo-backend-adapters.md) | Adaptadores por dominio para el backend propio. | Aceptado. |
| [ADR-0030](adr/0030-call-state-coordinator.md) | Estado de llamada extraído de `FifoDataRepository`. | Aceptado. |
| [ADR-0031](adr/0031-relational-graph-multi-source.md) | Grafo relacional multi-fuente y procedencia de personas (SQLite v8). | Aceptado; ampliado por ADR-0032. |
| [ADR-0032](adr/0032-phone-hint-confirmation.md) | Teléfonos mencionados como indicios locales pendientes de confirmación (SQLite v9). | Aceptado. |
| [ADR-0033](adr/0033-single-source-sqlite-schema.md) | `FifoSchema` como fuente única del DDL SQLite; el helper solo compone y ejecuta. | Aceptado. |
| [ADR-0034](adr/0034-contact-matcher-policy.md) | `ContactMatcher`: resolución de personas por nombre, rol, apodo y tokens como política pura. | Aceptado. |
| [ADR-0035](adr/0035-episodic-context-search-policy.md) | `EpisodicContextSearch`: recuperación local de memoria episódica como política pura. | Aceptado. |
| [ADR-0036](adr/0036-activity-suggestion-policy.md) | `ActivitySuggestionPolicy`: borrador de actividad comunitaria como política pura. | Aceptado. |
| [ADR-0037](adr/0037-device-location-policy.md) | `DeviceLocationPolicy`: transiciones del estado del robot como política pura. | Aceptado. |
| [ADR-0038](adr/0038-navigation-manager-injection.md) | Retiro del singleton de `FifoNavigationManager`; inyección por constructor en todos los consumidores. | Aceptado. |
| [ADR-0039](adr/0039-dynamic-location-and-navigation-answers.md) | Ubicación y orientación se responden con el LLM y contexto espacial; el fast-path deja de usar plantillas. | Aceptado. |
| [ADR-0040](adr/0040-dynamic-autonomous-navigation-guidance.md) | La guía autónoma se redacta con el LLM a partir de avisos estructurados; memoria conversacional de la ruta (encargos, pausas, correcciones). | Aceptado. |
| [ADR-0041](adr/0041-durable-navigation-session-and-notice-coalescing.md) | La ruta activa y su sesión sobreviven al cierre de la app; los avisos coalescen al más reciente y esperan sin plazo al turno en curso. | Aceptado. |
| [ADR-0042](adr/0042-single-utterance-policy.md) | `UtterancePolicy` es la única autoridad léxica: invocación, silencio, sueño, eco, pregunta y control de llamada se comparten entre `SESSION` y legacy. | Aceptado. |
| [ADR-0043](adr/0043-two-stage-wake-word-invocation.md) | La invocación se resuelve con un candidato acústico (`WakeWordDetector`) que solo despierta, y la confirmación léxica de `UtterancePolicy`; la acústica nunca autoriza llamadas. | Aceptado. |
| [ADR-0044](adr/0044-synthetic-wake-word-harness.md) | La invocación se mide con un corpus sintético determinista y un arnés en JVM: FRR por SNR, negativos difíciles, falsos aceptos/hora y latencia. El detector de referencia por plantilla espectral vive solo en pruebas y documenta el techo del enfoque. | Aceptado. |
| [ADR-0045](adr/0045-field-simulation-for-invocation.md) | El arnés añade un corpus de campo simulado (RIR por método de imagen, efecto Lombard y VTLP) sin dependencias. Con plantillas de la misma sala el FRR cae de 87,5 % a 12,5 %: el límite es el canal, no las features. | Aceptado. |
| [ADR-0046](adr/0046-synthetic-corpus-does-not-train.md) | El corpus sintético mide pero no entrena: regresión logística, red 257→24→1 y plantillas aumentadas fallan la barra de ≤1 FA/h. `NoopWakeWordDetector` sigue por defecto; el siguiente paso es openWakeWord con embeddings y muchas voces. | Aceptado; resultado negativo, no se envía. |
| [ADR-0047](adr/0047-export-corpus-and-mel-cnn.md) | El corpus se exporta a WAV + manifiesto y se entrena un log-mel + CNN con 100 locutores. La representación baja el FRR de campo de 100 % a 33 %, pero sigue sin cumplir ≤1 FA/h; no se envía. | Aceptado; resultado negativo, herramientas solo de desarrollo. |
| [ADR-0048](adr/0048-speaker-identity.md) | La identidad de locutor personaliza y atribuye turnos, nunca autentica. Costura `SpeakerIdentityProvider` con `Noop` por defecto, política pura, almacén cifrado con Keystore y consentimiento, calibración con locutores disjuntos y extracción/arnés sintético. Tres modelos reales quedaron en 42-50 % EER global y un control con LibriSpeech en 0,0 %: el corpus sintético no ordena motores ni certifica campo. El campo simulado con 40 voces reales sí prefiltra: CAM++ zh_en advanced 1,2 % EER crudo (AS-Norm no siempre ayuda) y `white-5` aún en 10,7 % FRR, pero no autoriza a cambiar `Noop`. El corpus de campo tiene layout, plan disjunto y validación propios. El español se mide con TEDx (habla espontánea, 40 locutores, 1.020 clips): CAM++ zh_en advanced baja a 2,4 % EER crudo y 5,7 % FRR a FAR 1 %, así que el idioma cuesta ~1 punto y no cambia el candidato; VoxForge se descarta con 94,9 % FRR al calibrar. El canal por clip (`TelephonyChannel`) apenas cuesta (2,5 % EER), pero los códecs reales sí: 3,0 % (Opus), 4,2 % (AMR-WB) y 6,2 % (AMR-NB), con FRR al 1 % de FAR de 6,5 %, 12,8 % y 22,9 %. Es una estimación dura, no una cota: el canal original compartido y la falta de pérdida de paquetes hacen que siga sin certificar campo, y el protocolo de campo debe grabar por el camino real de captura. La UI de consentimiento/estado/borrado existe y comparte el almacén cifrado; el enrolamiento sigue deshabilitado sin extractor. El spoofing queda como costura `SpoofingDetector` + `Noop`: AASIST se midió con TTS en español y rechaza el 74 % de la voz real limpia (desajuste de dominio), así que un riesgo alto solo degrada a `UNCERTAIN`. | Aceptado; `Noop` por defecto hasta validar con un corpus real de campo. |
| [ADR-0049](adr/0049-single-owner-user-state.md) | Un solo dueño del estado del usuario: `FifoApplication` construye `AppGraph` una vez, los módulos exponen su propio estado y `FifoDataRepository` queda como accessor deprecado (borrado en ADR-0054). Modelos puros en `data/model`, ventana única de contexto con cinco disparadores de recuperación (prompt, no locución), búsqueda profunda backend-first con respaldo local sin `runBlocking`, y escucha continua propiedad de `TurnOrchestrator`. WAL en SQLite; el borrado remoto sigue siendo un hueco conocido. | Aceptado; migración strangler cerrada con ADR-0054. |
| [ADR-0050](adr/0050-screen-state-holders-and-module-publication.md) | State holders de pantalla como proyecciones de solo lectura (`ui/state/FifoStateHolders.kt`), publicación en el módulo por `MemoryRemotePort`/`CommunityRemotePort`, y telefonía/escucha continua en el grafo (`graph.telephony`, `graph.listening`). La UI queda en cero llamadas al accessor. | Aceptado; migración strangler cerrada con ADR-0054. |
| [ADR-0051](adr/0051-injected-skills-and-extended-ports.md) | `FifoSkillRegistry` recibe `AppGraph` y construye cada skill con los módulos que usa; `MemoryRemotePort`/`CommunityRemotePort` cubren gustos, historias, recordatorios, rutinas y publicaciones sociales; `CallRemotePort` lleva la identificación y el registro de llamadas; `VoiceIntentRouter` recibe `graph.listening`. Skills en cero llamadas al accessor; restaban 91 en pipeline, telefonía y memoria. | Aceptado; migración cerrada con ADR-0054. |
| [ADR-0052](adr/0052-consolidation-prompt-audio-location-modules.md) | El consolidador de memoria recibe identidad, memoria, grafo relacional y sesión; las inserciones del backend viven en el módulo y no se republican; `postConversation` completa `MemoryRemotePort`; el prompt recibe identidad/memoria, el audio consulta `CallStateCoordinator`, la ubicación recibe el perfil y `VoiceSessionPipeline` recibe `AppGraph`. | Aceptado; pasos 8–9 cerrados con ADR-0053 y ADR-0054. |
| [ADR-0053](adr/0053-telephony-off-the-accessor.md) | La telefonía entera recibe `CallStateCoordinator` y el perfil: `FifoCallManager`, `AndroidTelephonyPort` y `FifoPhoneCallReceiver` dejan de leer o escribir el accessor. El receptor toma el estado de `AppGraph.telephony`; `resolveContactName()` recibe `UserProfileData`. Las 42 llamadas restantes se migraron en ADR-0054. | Aceptado; telefonía en cero. |
| [ADR-0054](adr/0054-remove-the-accessor.md) | El pipeline migra escucha continua, llamada, perfil, dispositivo y consolidación a los módulos del grafo y se borra `FifoDataRepository`. De 42 llamadas a 0 y cero archivos Kotlin con la API ejecutable; el comportamiento legacy y la publicación en el módulo se conservan. | Aceptado; migración strangler cerrada. |
| [ADR-0057](adr/0057-proactive-daily-ideation-worker.md) | Ideación proactive diaria (issue #23): WorkManager como primer programador del proyecto (`CoroutineWorker` + `WorkerFactory` en el grafo), cadencia de un día en `fifo_prefs`, entrega por las costuras del dispatcher de navegación sin segunda regla de wake ni segundo TTS, y silencio como contrato de fallo. | Aceptado (issue #23). |
| [ADR-0059](adr/0059-fact-path-model-narration.md) | El fast-path entrega hechos, no frases (#46 4d): las ramas del router sin herramienta —modo continuo, confirmar un destino pendiente, cancelar la ruta— devuelven `spokenFeedback` vacío con el hecho en `data`, lo anotan en la ristra por una costura `recordAction` conectada al grafo con `FAST_PATH`, y los dos caminos lo narran con `factPromptFor` **sin catálogo de herramientas** porque narrar no es repetir. La rama del descanso se borra (inalcanzable, medido): el descanso y el silencio no son del router. El payload de una skill sí se locuta tal cual. | Aceptado (#46 4d). |
| [ADR-0060](adr/0060-real-sms-one-hand-consent-no-fallback.md) | El SMS real (#46): `SmsSenderPort` + `AndroidSmsSender` como único dueño de `SmsManager`, consentimiento hablado `required` antes que el destino, y **sin último recurso** —`SendSmsSkill` no recibe `UserIdentityModule`, así que el contacto de emergencia del perfil no es alcanzable desde ella. El payload no es la respuesta: `spokenFeedback` vacío también en el fallo. El techo del presupuesto de herramientas sube de 7.300 a 7.900 con la medición documentada (7.836 medidos; publicar la herramienta costó 621 caracteres). | Aceptado (#46). |
| [ADR-0061](adr/0061-crisis-policy-published-emergency-contact-asked.md) | La regla de privacidad se publica, no se locuta (#46 5b): las tres guardas de `ProfileDatabaseSkill` salen a `ProfileSafeguardPolicy` con el mismo criterio, los 12 fallos con frase armada pasan por un solo helper `fact` (13 códigos en 20 sitios con `spokenFeedback` vacío), y el catálogo publica la regla y qué hacer cuando se activa (+889 caracteres medidos, techo 8.800 con 75 de margen). El contacto de emergencia se pide en voz alta (`emergency_contact=true`) y **el último recurso de marcar desaparece** —enmienda a ADR-0060: sin destino no se marca a nadie. Trinquete de fallos con oración: 19 en 5 archivos (main) a 7 en 4. | Aceptado (#46 5b). |
| [ADR-0062](adr/0062-failure-facts-publishable-keys.md) | El fallo es un hecho publicable y el dato que falta se pide (#46 5c): las cuatro habilidades que quedaban —`ContactsSkill`, `NavigationDirectionsSkill`, `ReminderSkill`, `WebSearchSkill`— convierten sus 7 fallos con oración en `spokenFeedback` vacío con la razón en `error`, y el trinquete de `NoFabricatedContentContractTest` llega a **cero** sobre todo `src/main`. Toda clave del payload de un fallo tiene que estar en el filtro de `compactData` (`found` y `has_permission` se borraron porque el modelo nunca las vio); el título y la hora que faltan ya no se inventan («Recordatorio», «en un momento») sino que se piden. `WebSearchSkill` pierde su `Context` muerto y se vuelve ejecutable en JVM. | Aceptado (#46 5c). |
| [ADR-0063](adr/0063-sms-fact-reaches-the-model.md) | El hecho del SMS llega al modelo y el filtro tiene dueño (#46 5d): las cinco claves del SMS estaban **todas** fuera del allowlist, así que el modelo recibía `data = {}` lo mismo si el mensaje salió que si faltó consentimiento. La razón pasa de `outcome` a `error` (la clave canónica desde 5a), el veredicto del módem es una rama de fallo contable, y `destination_name`/`destination_number` se publican —misma clase de dato que `phone` en telefonía—; `sent` duplicaba `success` y `message_characters` no tenía consumidor. El filtro sale del embudo a `network/ToolPayloadFilter.kt` con una aserción de cableado, así que el contrato **ejecuta** el filtro real en vez de parsearlo. Enmienda a ADR-0060 §5: el payload no es la respuesta, y tiene que llegar. Claves publicadas 67 → 69, descartadas 49 → 44; **0 bloques de fallo literal con claves ocultas** en `src/main` (los cuatro de `success` calculado no entraban en ese conteo: enmienda en ADR-0064). | Aceptado (#46 5d). |
| [ADR-0064](adr/0064-one-authority-model-payload.md) | Una sola autoridad de lo que el modelo ve (#46 5e): un resultado de herramienta se serializa en **tres** sitios —primera ronda, segunda ronda encadenada y `factPromptFor`— y solo el primero pasaba por el dueño del filtro; la costura tenía además su propia lista de exclusión. Los tres llaman `ToolPayloadFilter.compact()` y el criterio de publicación queda escrito en su KDoc: una clave entra si el modelo la necesita para **componer la respuesta** o para **ejercer un parámetro que el catálogo ya publica**; una bandera que solo lee el pipeline (`keep_listening`) no es un hecho. Entran 7 claves (69 → 76, descartadas 44 → 37): los tres hechos del router sin herramienta, `last_address`/`last_seen_time` del localizador y `reminder_id`/`reminders` —sin ellas la rama por id de `manage_reminders` era inalcanzable desde el modelo—. La guarda nombra los tres caminos y prohíbe el `data` crudo; ninguna frase cambió. Enmienda a ADR-0063: su cero contaba fallos **literales**, no los cuatro sitios de `success` calculado. | Aceptado (#46 5e); el sobre lo arma `toolPayload` desde ADR-0065. |
| [ADR-0065](adr/0065-facts-not-the-phrase.md) | Los hechos llegan y la frase es respaldo (#46 5f): la premisa de que las 36 plantillas de éxito se locutaban tal cual era **falsa** en el camino de herramientas —`lastSpokenFallback` solo suena si el modelo no devolvió texto—, así que borrarlas habría dejado sin respuesta offline a una acción que sí se ejecutó. El defecto era doble: el sobre llamaba `spoken_feedback` a una oración lista y **ningún prompt la mencionaba**, y `SkillResult.additionalData` —declarado como contexto para el LLM— **no tenía ningún lector en todo `src`**, así que los titulares completos, el extracto de Wikipedia y los snippets web morían en la skill. El sobre lo arma `ToolPayloadFilter.toolPayload` (`fallback_phrase`) y la mezcla `data + additionalData` vive solo en `facts()`; la regla 10 del prompt encarga redactar con los hechos y no repetir la frase. Entran 29 claves con productor medido (76 → 105, descartadas 37 → 9), salen `has_permission` y `flashlight` por duplicar `success`/`state`, y borrar un recordatorio manda también el `title`. **Ninguna frase cambió.** | Aceptado (#46 5f). |
| [ADR-0066](adr/0066-what-happened-not-what-was-asked.md) | Lo que pasó, no lo que se pidió (#46 5g): `screen_opened` publicaba el parámetro `open_screen_map` como si fuera el resultado del intent. Los tres sitios de `NavigationDirectionsSkill` con `success` calculado lo escribían `true` a mano y locutaban «Te abrí la ruta en la pantalla» / «Ruta abierta hacia X» con el mapa sin abrir, **sin emitir `error`**, así que la regla 10 del prompt no tenía razón que narrar; `MapsSkill` publicaba `openScreen` y `launchMapIntent` se tragaba la excepción. El hecho lo arma un solo dueño, `mapLaunchFacts()`: éxito con nombre de app, o `screen_opened = false` con `error = map_app_unavailable` y `detail` y la frase de respaldo vacía. El segundo slot del puerto **es una oración cuando falla**, no un nombre de app, así que `app_used` solo viaja en el éxito. Cierra el hueco que ADR-0064/0065 dejaron declarado: el barrido de fallos literales no ve un `success` calculado y el trinquete de oraciones no ve una frase en una variable; los cuatro sitios calculados del árbol quedan con prueba de comportamiento y el fallo inyectado. | Aceptado (#46 5g). |
| [ADR-0067](adr/0067-the-heading-is-a-number.md) | El rumbo es un número, no una oración (#46 5h): `RelativeTurnInfo.differenceDegrees` se calculaba en cada guía y **no lo leía nadie en el árbol**. Los cuatro caminos que hablan de orientación —`open_navigation_directions`, `manage_navigation_session`, el system prompt de la ruta activa y el aviso autónomo— mandaban `instruction`, una oración armada, y el prompt de la ruta activa hasta ofrecía una plantilla de ejemplo con la indicación adentro: con la oración delante y ningún número, lo más barato para el modelo era repetirla. El hecho lo arma un solo dueño, `orientationFacts()`: `cardinal_direction`, `turn_degrees` (grados horarios desde donde apunta el teléfono hasta el destino; 0 = de frente, 90 = a su derecha, 180 = a sus espaldas, 270 = a su izquierda) y `facing_target`. Los seis sitios con rumbo de la guía y el `snapshot()` de la sesión lo suman (el séptimo retorno es `missing_destination`, sin destino no hay rumbo); `SpokenRouteGuidance`, `NearbyPlaceMatch`, `NavigationGuidanceReport` y `NavigationNotice` llevan el giro desde el productor, y los dos prompts mandan el número. `NavigationGuidanceReport` perdió `relativeInstruction` al quedarse sin lector: la oración sobrevive solo para `NavigationNotice.fallbackSpeech()`. Cuatro claves del filtro se borraron por no tener productor (`cardinalDirection`, `turn`, `heading`, `relative_instruction`) y entraron las dos del giro: 105 → **103**. Cierra el hueco que ADR-0066 dejó declarado, medido más ancho: no era solo la herramienta. | Aceptado (#46 5h). |

---

## 🗂️ Guías por subsistema

### Android

| Documento | Contenido |
| :--- | :--- |
| [`android-app/README.md`](../android-app/README.md) | Build, arquitectura de voz, memoria durable y pruebas. |
| [`.../voicepipeline/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/README.md) | Mapa del paquete Kotlin. |
| [`.../pipeline/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/pipeline/README.md) | Núcleo de voz: selección, captura, VAD, barge-in, telefonía y memoria. |
| [`.../audio/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/audio/README.md) | Primitivas de audio y reglas de captura/TTS. |
| [`.../telephony/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/telephony/README.md) | `TelephonyPort` y contexto de llamante. |
| [`.../data/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/data/README.md) | Repositorio, módulos y memoria durable. |
| [`.../ui/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/ui/README.md) | Pantallas, componentes y state holders de solo lectura. |
| [`.../ui/state/`](../android-app/app/src/main/java/com/fifo/voicepipeline/ui/state/FifoStateHolders.kt) | Proyecciones por pantalla y comandos que delegan al módulo dueño. |
| [`.../data/memory/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/data/memory/README.md) | Diario, consolidación y cola pendiente. |
| [`.../data/local/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/data/local/README.md) | SQLite v9, `FifoSchema`, `conversation_journal`, `contact_appearances` e indicios telefónicos. |
| [`.../network/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/network/README.md) | BLE, Groq, backend y extracción de memoria. |
| [`.../service/README.md`](../android-app/app/src/main/java/com/fifo/voicepipeline/service/README.md) | Servicio en primer plano y accesibilidad. |

### Backend, datos y firmware

| Documento | Contenido |
| :--- | :--- |
| [`backend/README.md`](../backend/README.md) | Docker Compose, MySQL y API. |
| [`backend/api/README.md`](../backend/api/README.md) | Endpoints FastAPI y consolidación. |
| [`database/README.md`](../database/README.md) | Esquema y módulo de base de datos. |
| [`esp32-firmware/README.md`](../esp32-firmware/README.md) | Hardware, pinout y compilación del ESP32-S3. |

---

## 🔒 Reglas transversales

- **Un solo pipeline:** `VoicePipelineModeSelector` decide `LEGACY` o `SESSION`; nunca ambos.
- **Un solo dueño de captura:** `CaptureArbiter`.
- **Un solo dueño de VAD/pre-roll:** `SpeechSegmenter`.
- **Telefonía fuera de `VoiceSession`:** `TelephonyPort` + `CallerContextCoordinator`.
- **Memoria antes de hablar:** `conversation_journal` se escribe antes de `speakResponse`.
- **La UI proyecta, no posee:** las pantallas leen state holders de `AppGraph` y delegan comandos; no crean `StateFlow` de dominio ni leen estado global (ADR-0050, ADR-0054).
- **La publicación es del módulo:** guardar local y publicar ocurre en el módulo dueño por su `*RemotePort`; la pantalla no habla con el backend (ADR-0050).
- **Las skills reciben módulos:** el registro les inyecta solo lo que usan y la red entra por `*RemotePort`; ninguna skill usa estado global (ADR-0051, ADR-0054).
- **Barge-in por contenido:** el RMS no corta locuciones; el eco se ignora antes de cualquier acción.
- **Comandos de llamada completos:** *“Fifo contesta”* / *“Fifo cuelga”*.
- **Grafo relacional multi-fuente:** libreta, FifoAmigos y menciones se fusionan en `RelationalGraphCoordinator`; la procedencia vive solo en `contact_appearances` y se muestra como “Visto en…” en la tarjeta de contacto. Los teléfonos mencionados viven en `contact_phone_hints` como indicios locales y solo pasan a `phoneNumber` cuando el usuario los confirma (ADR-0032).
