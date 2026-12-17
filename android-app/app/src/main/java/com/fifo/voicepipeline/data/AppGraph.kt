package com.fifo.voicepipeline.data

import android.content.Context
import android.os.SystemClock
import com.fifo.voicepipeline.data.context.BackendDeepContextPort
import com.fifo.voicepipeline.data.context.ConversationContext
import com.fifo.voicepipeline.data.contacts.AndroidContactSource
import com.fifo.voicepipeline.data.contacts.DeviceContactsSync
import com.fifo.voicepipeline.data.device.DeviceState
import com.fifo.voicepipeline.data.local.FifoDatabaseHelper
import com.fifo.voicepipeline.data.modules.CommunityModule
import com.fifo.voicepipeline.data.modules.EpisodicMemoryModule
import com.fifo.voicepipeline.data.modules.RelationalGraphModule
import com.fifo.voicepipeline.data.modules.SqliteCommunityStorageAdapter
import com.fifo.voicepipeline.data.modules.SqliteMemoryStorageAdapter
import com.fifo.voicepipeline.data.modules.SqliteUserStorageAdapter
import com.fifo.voicepipeline.data.modules.UserIdentityModule
import com.fifo.voicepipeline.data.modules.BackendCommunityRemote
import com.fifo.voicepipeline.data.modules.BackendMemoryRemote
import com.fifo.voicepipeline.data.session.ContinuousListeningState
import com.fifo.voicepipeline.data.session.InteractionLedger
import com.fifo.voicepipeline.data.session.UserSession
import com.fifo.voicepipeline.data.sms.AndroidSmsSender
import com.fifo.voicepipeline.location.FifoLocationHelper
import com.fifo.voicepipeline.telephony.CallStateCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Composition root de los datos de usuario (ADR-0049).
 *
 * Se construye **una vez** en [com.fifo.voicepipeline.FifoApplication] y lo
 * comparten la actividad y el servicio. Cada consumidor toma el módulo que usa;
 * no existe un `UserContext` con cuarenta métodos.
 *
 * Propiedad de cada pieza:
 * - [identity] → perfil y autenticación local.
 * - [memory] → memoria episódica, gustos, recordatorios y rutinas.
 * - [community] → actividades y muro social.
 * - [relationalGraph] → contactos, apariciones e indicios de teléfono.
 * - [session] → quién está activo, login y sincronización.
 * - [device] → robot, hardware y conexión con backend.
 * - [conversationContext] → ventana de prompt y búsqueda profunda.
 * - [telephony] → estado visible de la llamada (la acción vive en `FifoCallManager`).
 * - [listening] → proyección de la escucha continua; el dueño es `TurnOrchestrator`.
 * - [contactSource] → lectura de la libreta del teléfono; la sincronía y el SMS comparten la misma.
 * - [smsSender] → envío de SMS por `SmsManager`; la decisión de mandar es de `SendSmsSkill`.
 *
 * Es la única puerta al estado del usuario: el accessor histórico se borró al
 * cerrar la migración strangler (ADR-0054).
 */
class AppGraph internal constructor(
    context: Context,
    val database: FifoDatabaseHelper = FifoDatabaseHelper.getInstance(context.applicationContext)
) {
    private val appContext = context.applicationContext
    internal val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    val identity = UserIdentityModule(SqliteUserStorageAdapter { database })
    val community = CommunityModule(
        storageAdapter = SqliteCommunityStorageAdapter { database },
        remote = BackendCommunityRemote,
        scope = scope
    )
    val memory = EpisodicMemoryModule(
        storageAdapter = SqliteMemoryStorageAdapter { database },
        remote = BackendMemoryRemote,
        scope = scope
    )

    /**
     * Estado de la llamada visible. La telefonía (contestar/colgar) la ejecuta
     * `FifoCallManager`; este contenedor solo publica lo que la UI observa.
     */
    val telephony = CallStateCoordinator()

    /**
     * Proyección de la escucha continua. El dueño es `TurnOrchestrator`; aquí
     * solo vive el último valor publicado para la UI (ADR-0049).
     */
    val listening = ContinuousListeningState()

    val relationalGraph = RelationalGraphModule(
        memory = memory,
        database = { database },
        scope = scope,
        userId = { identity.userProfile.value.id }
    )

    val contactSource = AndroidContactSource(appContext)

    val contactsSync = DeviceContactsSync(
        source = contactSource,
        graph = relationalGraph
    )

    /** El módem de mensajes del teléfono. La decisión de mandar es de la skill, no de esta pieza. */
    val smsSender = AndroidSmsSender(appContext)

    val device = DeviceState(
        database = { database },
        scope = scope,
        userId = { identity.userProfile.value.id }
    )

    val session = UserSession(
        context = appContext,
        identity = identity,
        memory = memory,
        community = community,
        database = database,
        device = device,
        contactsSync = contactsSync,
        scope = scope
    )

    /**
     * Contexto de navegación opcional. Lo instala `VoicePipelineManager` cuando
     * construye su `FifoSkillRegistry`; el grafo no posee el motor de rutas.
     */
    @Volatile
    var navigationContextProvider: (() -> String)? = null

    /**
     * Ristra de interacciones recientes con reloj monótono (#46 unidad 3a).
     *
     * La escriben las dos vías —`FifoSkillRegistry.executeSkill` para el
     * fast-path y para el `tool call` del modelo, `VoiceSession` para los turnos
     * sin herramienta— y la lee solo `ConversationContext`. Es estado del proceso,
     * no memoria episódica: no se publica ni se consolida.
     */
    val interactions = InteractionLedger(clock = SystemClock::elapsedRealtime)

    val conversationContext = ConversationContext(
        identity = identity,
        memory = memory,
        deepContext = BackendDeepContextPort(),
        location = { FifoLocationHelper.getCurrentLocation(appContext, identity.userProfile.value) },
        navigation = { navigationContextProvider?.invoke().orEmpty() },
        interactions = interactions
    )

    companion object {
        @Volatile
        private var instance: AppGraph? = null

        /**
         * Instala el grafo si aún no existe y restaura la sesión una sola vez.
         * Es idempotente: actividad, servicio y receivers comparten la instancia.
         */
        fun install(context: Context): AppGraph =
            instance ?: synchronized(this) {
                instance ?: AppGraph(context).also { graph ->
                    instance = graph
                    graph.session.restore()
                }
            }

        fun requireInstance(): AppGraph =
            instance ?: error("AppGraph no instalado: llama a FifoApplication")

        fun instanceOrNull(): AppGraph? = instance

        /** Solo para pruebas que necesiten aislar el grafo. */
        internal fun resetForTests() {
            instance = null
        }
    }
}
