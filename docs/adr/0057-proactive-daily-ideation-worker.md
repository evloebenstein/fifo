# ADR-0057: Ideación proactive diaria con WorkManager y entrega por los dueños existentes

**Status:** Accepted

**Date:** 2026-12-13

**Author:** Issue #23 — Fifo piensa en segundo plano

---

## Context

Fifo solo habla cuando lo despiertan o cuando un hecho del pipeline (telefonía,
navegación) lo exige. Para un adulto mayor que usa el asistente como compañía,
eso deja todo el peso conversacional en la persona. El issue #23 pide que Fifo
"piense en segundo plano": una pasada diaria que genere una idea útil con el
contexto enriquecido del grafo y la ofrezca por voz al despertar o al empezar
una ruta, sin fabricar nunca una frase enlatada.

El proyecto no tenía ningún programador de tareas: no existe WorkManager, ni
`AlarmManager`, ni un servicio propio de reloj. Además, la política de respuestas
dinámicas (AGENTS.md) exige que toda locución se componga con contexto real y
que el silencio sea la respuesta honesta cuando ese contexto falta. Dos
restricciones de arquitectura colisionan con el feature y hay que resolverlas
explícitamente:

1. **No hay segundo dueño de la salida de voz ni de la cola de avisos.**
   `NavigationNoticeDispatcher` es el dueño del camino autónomo de navegación y
   `speakNavigation`/`VoiceSession.speakResponse` la única salida de TTS.
2. **No hay segunda regla de wake.** `TurnOrchestrator` y `UtterancePolicy` son
   las únicas autoridades de invocación; un feature nuevo no puede añadir su
   propio criterio de "despertó".

## Decision

**WorkManager como canal de programación, la única dependencia nueva.**
`androidx.work:work-runtime-ktx:2.9.1` (última serie compilada antes de Kotlin
2.0; el proyecto fija Kotlin 1.9.22). Un `CoroutineWorker` único
(`fifo-proactive-ideation`) con `PeriodicWorkRequest` de 24 h y flex window de
12 h, `NetworkType.CONNECTED`, backoff exponencial y
`ExistingPeriodicWorkPolicy.KEEP`. Sobrevive Doze y reinicios desde el disco de
WorkManager sin servicios propios. La configuración entra por
`Configuration.Provider` en `FifoApplication` con una `WorkerFactory` que
resuelve `AppGraph` perezosamente (`{ AppGraph.requireInstance() }`), porque
WorkManager puede inicializarse en un orden de arranque distinto al del grafo.

**La cadencia real vive en `fifo_prefs`, no en el temporizador.** La promesa del
owner es "exactamente una pasada de ideación por día" y, con ella, **un solo Groq
call diario**: el usuario es sensible a costo y cualquier camino de LLM sin techo
es un defecto. Un `dayKey` local (`yyyy-MM-dd`) persistido por
`ProactiveIdeationRunner` garantiza la cadencia independientemente de cuántas
veces despierte WorkManager, y un contador de intentos por día con **techo 1**
recorta la cuota del modelo: el intento se escribe en disco *antes* de tocar el
puerto, así que ni un fallo, ni un reinicio, ni un `Result.retry()` del programador
pueden producir una segunda consulta el mismo día. Sin red la pasada no consume
nada (`OFFLINE` reintenta porque no se llamó a ningún modelo). Es la misma
disciplina que ADR-0041 aplicó a la sesión de ruta: el estado dura en disco, el
programador solo propone momentos.

**El worker genera y persiste; nunca habla.** La entrega pertenece a
`ProactiveIdeaDispatcher`, que copia la disciplina del dispatcher de navegación:
coalescencia del momento pendiente, espera del turno libre **sin plazo** sobre
`awaitIdleForAutonomousSpeech`, y locución por el mismo selector de motor
`::speakNavigation`. No se abre un segundo canal de audio ni se compite con un
turno en curso.

No se hizo pasar la idea por el propio `NavigationNoticeDispatcher` porque su
regla de relevancia está atada a un destino: `isNavigationNoticeRelevant` descarta
todo aviso que no sea `ARRIVED` cuando no hay ruta activa, que es justo el caso del
despertar en casa. Forzarla habría exigido inventar un destino o aflojar esa
regla, y la segunda es una invariante de navegación. Lo que se reutiliza es el
dueño real de la salida: la misma costura de espera y el mismo selector de TTS, de
modo que `speakNavigation` sigue siendo el único punto del proyecto que locuta
por iniciativa propia. Un `NavigationNotice` además afirmaría ser un hecho del
motor de navegación, que no lo es.

**Los momentos de entrega se observan, no se definen.** El despertar se detecta
por el flanco ascendente del `StateFlow _isAwake` del facade (el legacy lo
escribe directo y la sesión nueva lo espeja: ambos caminos llegan por la misma
regla, sin tocar `TurnOrchestrator` ni `UtterancePolicy`). El inicio de ruta
entra por `FifoNavigationManager.onRouteStarted`, un hecho más del motor que se
despacha por la misma costura `noticeDispatch`; la restauración de la foto
persistida no lo dispara.

**El silencio es el contrato de fallo.** Si falta consentimiento, la idea
caducó (TTL de 6 h, espíritu de ADR-0041), el candidato afirmaba algo que ya es
falso (recordatorio completado, ruta terminada), el modelo respondió basura o la
pausa consciente de la ruta está activa, no se dice nada. `claimForSpeech`
reclama la idea en la misma transacción que marca "hablada hoy": un cierre del
proceso a mitad de la frase no reproduce la idea mañana.

**Anti-eco por construcción.** `ProactiveIdeationPolicy.sanitize` descarta
cualquier candidato que `UtterancePolicy.isWakeWord` clasificaría como
invocación, así que la idea hablada no puede re-despertar a Fifo; la locución
viaja además por `VoiceSession.speakResponse`, que ya registra el último
turno hablado para el escudo de eco existente.

**Consentimiento explícito, opt-in y apagado por defecto.**
`ProactiveIdeationSettings` espeja `VoiceIdentitySettings` (misma
`fifo_prefs`, clave propia) y `ProfileScreen` añade el interruptor "Compañía
espontánea" junto al de reconocimiento de voz.

## Consequences

- Existe por fin un programador en el proyecto; cualquier trabajo futuro de
  fondo debe reutilizar este canal y su factory en lugar de improvisar
  alarmas o servicios.
- El facade `VoicePipelineManager` gana un collector de wake y una línea de
  wiring por momento: es la misma excepción ya aceptada para los avisos de
  navegación (el facade delega, no duplica; no hay VAD ni TTS nuevos).
- La idea puede caducar entre la pasada y el momento de hablar (nadie despierta
  a Fifo hoy): el usuario recibe silencio en lugar de la idea del día. Es
  preferible a decir algo viejo con certeza.
- El presupuesto diario es una pasada real aunque WorkManager proponga varias;
  el día se cierra en `fifo_prefs` y el techo de intentos (1) se persiste **antes**
  de tocar el puerto, así que el máximo de consultas a Groq por día es uno en
  código, no una cortesía del programador: `Result.retry()` solo se devuelve ante
  `OFFLINE`, que es el único resultado que no llamó al modelo. Desinstalar la app
  borra el hábito: no hay sincronización de este estado con el backend (decisión
  deliberada: es un artefacto local de cuota y honestidad, no un dato del usuario).
- Las garantías completas (techo de input de 150 palabras, techo de 3
  candidatos, rechazo de wake-words, frescura por `kind`/`ref`, atomicidad del
  reclamo) se prueban en JVM con dobles: `ProactiveIdeationPolicyTest`,
  `ProactiveIdeationRunnerTest`, `ProactiveIdeaDispatcherTest`,
  `ProactiveIdeaStoreTest` y `ProactiveIdeationWorkerTest`.
- Cada puerta se verificó con pruebas de mutación: apagar el consentimiento del
  runner, el de `offer()` o el de `deliver()`, aflojar el techo diario a tres,
  devolver `retry()` ante `FAILED`, ignorar la caducidad, la pausa consciente, la
  frescura del hecho o el reclamo atómico deja roja una prueba distinta cada vez.
  Dos mutaciones quedaron verdes y son equivalentes, no huecos: quitar la marca de
  "día ya hablado" en `offer()` sigue produciendo silencio porque `claimForSpeech`
  cerró el día, y quitar la bandera de drenaje en curso no duplica la locución
  porque `pending` es un único espacio donde la oferta más reciente gana.
