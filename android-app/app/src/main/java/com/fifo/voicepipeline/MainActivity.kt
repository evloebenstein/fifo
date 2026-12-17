package com.fifo.voicepipeline

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.fifo.voicepipeline.network.BleConnectionState
import com.fifo.voicepipeline.pipeline.MicSource
import com.fifo.voicepipeline.pipeline.VoicePipelineManager
import com.fifo.voicepipeline.ui.MainScreen
import com.fifo.voicepipeline.ui.theme.FifoTheme

import com.fifo.voicepipeline.service.FifoVoiceService

/**
 * Activity principal de FIFO Voice Pipeline (100% BLE).
 *
 * Características:
 * - Ejecución continua 24/7 en segundo plano mediante Foreground Service y WakeLock.
 * - Modo reposo (DURMIENDO): Fifo descansa y solo se despierta al oír la palabra clave "FIFO".
 * - Conexión directa y automática por Bluetooth Low Energy (BLE) con ESP32-S3-N16R8.
 * - Streaming de audio analógico UCC en tiempo real vía notificaciones BLE.
 * - Pantalla OLED SH1106 1.3" I2C sincronizada en tiempo real con rostro animado.
 * - Salida de voz y respuestas de Fifo por el parlante del celular.
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val DEFAULT_GROQ_KEY = ""
    }

    private lateinit var pipeline: VoicePipelineManager

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            pipeline.talkFromPhone()
            Toast.makeText(this, "Escuchando por el celular...", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "Se requiere permiso de audio para hablar desde el celular",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions[Manifest.permission.READ_CONTACTS] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            lifecycleScope.launch(Dispatchers.IO) {
                com.fifo.voicepipeline.data.AppGraph.requireInstance().contactsSync.sync()
            }
        }

        val allGranted = permissions.values.all { it }
        if (allGranted) {
            Toast.makeText(this, "Buscando robot FIFO por Bluetooth...", Toast.LENGTH_SHORT).show()
            pipeline.connectBle()
        } else {
            Toast.makeText(
                this,
                "Se requieren permisos para conectar con FIFO y ver sus contactos",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // El grafo de datos lo construye FifoApplication; la actividad solo lo usa.

        // ── Inicializar Sensor de Orientación / Brújula para Navegación en Tiempo Real ──
        com.fifo.voicepipeline.location.FifoOrientationHelper.init(applicationContext)
        // Note: FifoNavigationManager singleton is initialised inside FifoSkillRegistry (ADR-0007).

        // ── Iniciar Foreground Service solo si el setup ya fue completado y los permisos otorgados ──
        val prefs = getSharedPreferences("fifo_prefs", MODE_PRIVATE)
        val hasCompletedSetup = prefs.getBoolean("has_completed_setup", false)
        if (hasCompletedSetup) {
            val hasBt = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (hasBt || hasMic) {
                try {
                    FifoVoiceService.start(applicationContext)
                } catch (e: Exception) {
                    Log.e(TAG, "No se pudo iniciar FifoVoiceService: ${e.message}")
                }
            }
        }

        // ── Solicitar ejecución sin restricciones de batería para escucha continua ──
        checkBatteryOptimizations()

        // ── Obtener API keys desde SharedPreferences o BuildConfig ────
        val savedGroqKey = prefs.getString("groq_api_key", "") ?: ""
        val groqKey = savedGroqKey.ifEmpty {
            BuildConfig.GROQ_API_KEY.ifEmpty { DEFAULT_GROQ_KEY }
        }

        val savedSttKey = prefs.getString("stt_api_key", "") ?: ""
        val openAiKey = savedSttKey.ifEmpty { BuildConfig.OPENAI_API_KEY }

        // ── Inicializar pipeline ────────────────────
        pipeline = VoicePipelineManager(
            context = applicationContext,
            initialGroqApiKey = groqKey,
            initialOpenAiApiKey = openAiKey
        )

        // ── UI ──────────────────────────────────────
        setContent {
            val state by pipeline.state.collectAsState()
            val isAwake by pipeline.isAwake.collectAsState()
            val micSource by pipeline.micSource.collectAsState()
            val status by pipeline.statusMessage.collectAsState()
            val transcription by pipeline.transcription.collectAsState()
            val aiResponse by pipeline.aiResponse.collectAsState()
            val rmsLevel by pipeline.rmsLevel.collectAsState()

            val bleState by pipeline.bleConnectionState.collectAsState()
            val isBleConnected = bleState is BleConnectionState.Connected
            val isBleConnecting = bleState is BleConnectionState.Connecting || bleState is BleConnectionState.Scanning
            val isMicMuted by pipeline.isMicMuted.collectAsState()

            var currentGroqKey by remember { mutableStateOf(groqKey) }

            val testConnectionFn: suspend (String) -> Pair<Boolean, String> = { keyToTest ->
                pipeline.testConnection(keyToTest)
            }

            // Tema Material 3 de Fifo (issue #18): única raíz de tema para
            // todos los flujos, tabs y overlays que viven dentro de MainScreen.
            FifoTheme {
                MainScreen(
                    state = state,
                    micSource = micSource,
                    statusMessage = status,
                    transcription = transcription,
                    aiResponse = aiResponse,
                    rmsLevel = rmsLevel,
                    isBleConnected = isBleConnected,
                    isBleConnecting = isBleConnecting,
                    isAwake = isAwake,
                    isMicMuted = isMicMuted,
                    onToggleMicMute = { pipeline.toggleMicMute() },
                    onWakeUp = { pipeline.wakeUpManually() },
                    onSleep = { pipeline.goToSleep() },
                    currentGroqKey = currentGroqKey,
                    onSaveGroqKey = { newKey: String ->
                        val trimmed = newKey.trim()
                        prefs.edit().putString("groq_api_key", trimmed).apply()
                        pipeline.setGroqApiKey(trimmed)
                        currentGroqKey = trimmed
                        Toast.makeText(this, "Cerebro Groq guardado y activado", Toast.LENGTH_SHORT).show()
                    },
                    onTestGroqKey = testConnectionFn,
                    onConnectBle = {
                        checkAndRequestBlePermissions()
                    },
                    onTalkFromPhone = {
                        talkFromPhone()
                    },
                    onClearConversation = { pipeline.clearConversation() }
                )
            }
        }

        // Solicitar permisos de Bluetooth y conectar al iniciar la app
        checkAndRequestBlePermissions()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: android.content.Intent?) {
        val testQuery = intent?.getStringExtra("query")
        if (!testQuery.isNullOrBlank()) {
            Log.i(TAG, "Ejecutando consulta recibida por Intent: $testQuery")
            pipeline.wakeUpManually()
            pipeline.processTextQuery(testQuery)
        }
    }

    private fun checkAndRequestBlePermissions() {
        val permissions = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }

        // Permiso GPS para "¿Dónde estamos?", navegación Maps/Waze y rastreo de última ubicación de Fifo
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        // Permisos de telefonía y contactos para gestión de llamadas tipo Alexa por voz
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.READ_CONTACTS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.ANSWER_PHONE_CALLS)
            }
        }
        // Mensajería para `send_sms`: sin el permiso el envío devuelve PERMISSION_DENIED y el
        // modelo lo cuenta, en vez de prometer un SMS que no sale.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.SEND_SMS)
        }

        // Permiso de micrófono para reconocimiento de voz y llamadas manos libres
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissions.isEmpty()) {
            pipeline.connectBle()
        } else {
            blePermissionLauncher.launch(permissions.toTypedArray())
        }
    }

    private fun talkFromPhone() {
        val permission = Manifest.permission.RECORD_AUDIO
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            pipeline.talkFromPhone()
        } else {
            recordAudioPermissionLauncher.launch(permission)
        }
    }

    private fun checkBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val pm = getSystemService(POWER_SERVICE) as? android.os.PowerManager
                if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                    val intent = android.content.Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                    ).apply {
                        data = android.net.Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo solicitar ejecución sin restricciones de batería: ${e.message}")
            }
        }
    }

    override fun onStart() {
        super.onStart()
        pipeline.start()
    }

    override fun onStop() {
        super.onStop()
        // NO detener el pipeline: Fifo se mantiene ejecutándose en segundo plano (24/7)
        // gracias a FifoVoiceService con WakeLock parcial y BLE activo para escuchar "FIFO".
    }

    override fun onDestroy() {
        super.onDestroy()
        com.fifo.voicepipeline.location.FifoOrientationHelper.stop()
        if (isFinishing) {
            pipeline.stop()
            FifoVoiceService.stop(applicationContext)
        }
    }
}
