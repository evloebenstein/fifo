package com.fifo.voicepipeline.skills

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.util.Log
import com.fifo.voicepipeline.data.device.DeviceState
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Skill que dota a Fifo de capacidades tipo 'Alexa' controlando el hardware del teléfono:
 * - Linterna: "Fifo prende la linterna", "apaga la linterna"
 * - Volumen: "Fifo sube el volumen", "baja el volumen", "volumen al máximo"
 * - Batería: "Fifo cuánta batería le queda al celular"
 * - Hora y fecha: "Fifo qué hora es", "qué día es hoy"
 */
class PhoneDeviceControlSkill(
    private val context: Context,
    private val device: DeviceState
) : FifoSkill {

    companion object {
        private const val TAG = "PhoneDeviceControlSkill"
    }

    override val name: String = "control_device_hardware"

    override val description: String =
        "Controla funciones del celular tipo asistente Alexa: encender o apagar la linterna ('flashlight'), ajustar el volumen del teléfono ('volume'), consultar el nivel de batería ('battery'), o consultar la hora y fecha actual ('time')."

    override val parameterSchemaJson: String = """
    {
        "type": "object",
        "properties": {
            "feature": {
                "type": "string",
                "enum": ["flashlight", "volume", "battery", "time"],
                "description": "Función a controlar: 'flashlight' (linterna), 'volume' (volumen), 'battery' (batería), 'time' (hora y fecha)"
            },
            "state": {
                "type": "string",
                "description": "Para linterna: 'on' o 'off'. Para volumen: 'up', 'down', 'max', 'min'."
            }
        },
        "required": ["feature"]
    }
    """.trimIndent()

    override suspend fun execute(args: Map<String, Any?>): SkillResult {
        val feature = args["feature"]?.toString()?.lowercase()?.trim() ?: "time"
        val state = args["state"]?.toString()?.lowercase()?.trim() ?: ""

        Log.i(TAG, "Ejecutando control_device_hardware: feature=$feature, state=$state")

        return when (feature) {
            "flashlight" -> handleFlashlight(state)
            "volume" -> handleVolume(state)
            "battery" -> handleBattery()
            "time" -> handleTimeAndDate()
            else -> SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf("feature" to feature, "error" to "feature_unrecognized")
            )
        }
    }

    private fun handleFlashlight(state: String): SkillResult {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf("feature" to "flashlight", "error" to "no_camera_service")
            )

        val turnOn = state == "on" || state == "encender" || state == "prender" || state == "activar"

        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: "0"

            cameraManager.setTorchMode(cameraId, turnOn)
            device.updateHardware(isFlashlightOn = turnOn)

            val spoken = if (turnOn) "Linterna encendida." else "Linterna apagada."
            SkillResult(
                success = true,
                spokenFeedback = spoken,
                data = mapOf("feature" to "flashlight", "state" to if (turnOn) "on" else "off", "flashlight" to turnOn)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error controlando linterna: ${e.message}")
            SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf(
                    "feature" to "flashlight",
                    "state" to if (turnOn) "on" else "off",
                    "error" to "torch_failed",
                    "detail" to e.javaClass.simpleName,
                )
            )
        }
    }

    private fun handleVolume(state: String): SkillResult {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf("feature" to "volume", "error" to "no_audio_service")
            )

        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

        return when {
            state.contains("max") || state.contains("alto") || state.contains("máximo") -> {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVolume, AudioManager.FLAG_SHOW_UI)
                device.updateHardware(volumePercent = 100)
                SkillResult(
                    success = true,
                    spokenFeedback = "Volumen al máximo.",
                    data = mapOf("feature" to "volume", "state" to "max", "volumePercent" to 100)
                )
            }
            state.contains("min") || state.contains("silencio") || state.contains("bajo") -> {
                val low = (maxVolume * 0.25).toInt().coerceAtLeast(1)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, low, AudioManager.FLAG_SHOW_UI)
                device.updateHardware(volumePercent = 25)
                SkillResult(
                    success = true,
                    spokenFeedback = "Volumen al mínimo.",
                    data = mapOf("feature" to "volume", "state" to "min", "volumePercent" to 25)
                )
            }
            state.contains("down") || state.contains("baja") || state.contains("despacio") -> {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                val newVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val pct = ((newVol.toFloat() / maxVolume) * 100).toInt()
                device.updateHardware(volumePercent = pct)
                SkillResult(
                    success = true,
                    spokenFeedback = "Volumen bajado.",
                    data = mapOf("feature" to "volume", "state" to "down", "volumePercent" to pct)
                )
            }
            else -> {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                val newVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val pct = ((newVol.toFloat() / maxVolume) * 100).toInt()
                device.updateHardware(volumePercent = pct)
                SkillResult(
                    success = true,
                    spokenFeedback = "Volumen subido.",
                    data = mapOf("feature" to "volume", "state" to "up", "volumePercent" to pct)
                )
            }
        }
    }

    private fun handleBattery(): SkillResult {
        return try {
            val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus = context.registerReceiver(null, batteryFilter)

            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1

            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL

            if (level < 0 || scale <= 0) {
                // Sin extras legibles no hay porcentaje. Antes caía a `85` y lo escribía en
                // DeviceState, así que una medición inventada quedaba como estado del aparato.
                return SkillResult(
                    success = false,
                    spokenFeedback = "",
                    data = mapOf("feature" to "battery", "error" to "battery_level_unavailable")
                )
            }

            val pct = ((level.toFloat() / scale.toFloat()) * 100).toInt()
            device.updateHardware(batteryPercent = pct, isCharging = isCharging)

            val chargeTag = if (isCharging) " (cargando)" else ""
            val spoken = "Batería: $pct%$chargeTag."

            SkillResult(
                success = true,
                spokenFeedback = spoken,
                data = mapOf("feature" to "battery", "battery_level" to pct, "is_charging" to isCharging)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error obteniendo batería: ${e.message}")
            // Sin lectura no hay número: antes devolvía `success = true` con
            // `battery_level = 85`, una cifra inventada que la persona escucha como medida.
            SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf(
                    "feature" to "battery",
                    "error" to "battery_read_failed",
                    "detail" to e.javaClass.simpleName,
                )
            )
        }
    }

    private fun handleTimeAndDate(): SkillResult {
        val calendar = Calendar.getInstance()
        val hour24 = calendar.get(Calendar.HOUR_OF_DAY)
        val hour12 = calendar.get(Calendar.HOUR).let { if (it == 0) 12 else it }
        val minute = calendar.get(Calendar.MINUTE)
        val minuteStr = if (minute < 10) "0$minute" else "$minute"

        val period = when (hour24) {
            in 0..5 -> "madrugada"
            in 6..11 -> "mañana"
            in 12..19 -> "tarde"
            else -> "noche"
        }

        val dateFormat = SimpleDateFormat("EEEE d 'de' MMMM", Locale("es", "ES"))
        val dateStr = dateFormat.format(calendar.time)

        val spoken = "Son las $hour12:$minuteStr de la $period."
        return SkillResult(
            success = true,
            spokenFeedback = spoken,
            data = mapOf("hour" to hour24, "minute" to minute, "period" to period, "date" to dateStr, "time_formatted" to "$hour12:$minuteStr $period")
        )
    }
}
