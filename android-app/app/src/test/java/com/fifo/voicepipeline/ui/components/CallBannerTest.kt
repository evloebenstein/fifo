package com.fifo.voicepipeline.ui.components

import com.fifo.voicepipeline.data.model.IncomingCallInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Prueba de verdad del mapeo de fase del banner de llamada (issue #19).
 *
 * `CallBanner` es la única fuente del banner compartido por Home y la hoja de
 * voz; esta costura pura decide qué se pinta. Fija: sin llamada → NONE,
 * timbrando → RINGING, en curso → ACTIVE (incluido el valor por defecto).
 */
class CallBannerTest {

    @Test
    fun nullCallMapsToNone() {
        assertEquals(CallBannerPhase.NONE, callBannerPhase(null))
    }

    @Test
    fun ringingCallMapsToRinging() {
        val call = IncomingCallInfo(callerName = "Ana", isRinging = true)
        assertEquals(CallBannerPhase.RINGING, callBannerPhase(call))
    }

    @Test
    fun activeCallMapsToActive() {
        val call = IncomingCallInfo(callerName = "Ana", isRinging = false)
        assertEquals(CallBannerPhase.ACTIVE, callBannerPhase(call))
    }

    @Test
    fun defaultCallIsTreatedAsActive() {
        // IncomingCallInfo() trae isRinging = false: una llamada presente sin
        // timbrar es una llamada en curso, no "sin llamada".
        assertEquals(CallBannerPhase.ACTIVE, callBannerPhase(IncomingCallInfo()))
    }
}