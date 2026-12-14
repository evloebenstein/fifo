package com.fifo.voicepipeline.ui.theme

import androidx.compose.ui.graphics.Color

// ── Paleta de marca de Fifo + tokens del sistema de diseño Material 3 (issue #18) ──
object FifoColors {
    // Modo Oscuro (Pantallas de Bienvenida e Inicio de Sesión)
    val DarkBackground = Color(0xFF141A2D)
    val DarkSurface = Color(0xFF1E263D)
    val DarkInputBg = Color(0xFF1B2238)
    val DarkInputBorder = Color(0xFF2C3754)
    val DarkButtonPrimary = Color(0xFFC7E4F9) // Botón celeste claro
    val DarkButtonText = Color(0xFF10172A)
    val DarkButtonSecondary = Color(0xFF1B233A)
    val DarkBadgeBg = Color(0xFF1F2942)
    val DarkBadgeText = Color(0xFF94A3B8)

    // Modo Claro (Pantallas de Conocerte, Principal, Amigos, Actividades, Perfil)
    val LightBackground = Color(0xFFF6F8FB)
    val LightSurface = Color(0xFFFFFFFF)
    val LightCardBorder = Color(0xFFE8EEF5)
    val LightTextPrimary = Color(0xFF151D30)
    val LightTextSecondary = Color(0xFF64748B)
    val LightTextMuted = Color(0xFF94A3B8)

    // Acentos y Tarjetas Fifo
    val HeroBlueCard = Color(0xFFDCEBFA)       // Tarjeta "¿Qué tienes en mente?"
    val HeroBlueBorder = Color(0xFFC7E0F8)
    val NavyPrimary = Color(0xFF141A2D)        // Botón "Hablar con Fifo" y botones oscuros
    val NavyPrimaryHover = Color(0xFF222B45)
    val BlueSoftPill = Color(0xFFE3F0FC)       // Pills y tags activos
    val BlueSoftText = Color(0xFF1E40AF)
    val BlueAccent = Color(0xFF38BDF8)         // Rostro de Fifo y brillo
    val BlueAccentDark = Color(0xFF0284C7)

    // Estados del Pipeline de Voz
    val StatusIdle = Color(0xFF64748B)
    val StatusListening = Color(0xFF10B981)    // Verde esmeralda vivo
    val StatusProcessing = Color(0xFFF59E0B)   // Ámbar
    val StatusSpeaking = Color(0xFF3B82F6)     // Azul
    val StatusError = Color(0xFFEF4444)        // Rojo

    // ── Tokens del sistema de diseño Material 3 (issue #18) ──────────────
    // Tonos derivados de la paleta existente (azul sky, slate, navy, rojo y
    // verde de estado) para cubrir todos los roles de ColorScheme con
    // contraste WCAG AA (≥4.5:1 para texto). No sustituyen a los tokens de
    // arriba: las pantallas actuales los siguen referenciando.

    // Azul de marca en los tonos que faltaban para el rol primary
    val BluePrimary = Color(0xFF0369A1)        // primary claro: BlueAccentDark oscurecido (5.9:1 con blanco)
    val BlueContainerDark = Color(0xFF0C4A6E)  // primaryContainer oscuro: tono profundo del azul de marca

    // Rampa neutra slate (completa los #94A3B8 / #64748B existentes)
    val SlateStrong = Color(0xFF475569)        // slate-600: texto secundario reforzado en claro (7.6:1 con blanco)
    val SlateSurface = Color(0xFFF1F5F9)       // slate-100: surfaceContainer claro
    val SlateBorder = Color(0xFFE2E8F0)        // slate-200: surfaceDim / surfaceContainerHighest claro
    val SlateSoftDark = Color(0xFFCBD5E1)      // slate-300: onSurfaceVariant oscuro (7.9:1 sobre surfaceVariant)
    val DarkSurfaceBright = Color(0xFF35415F)  // surfaceBright oscuro: navy un paso sobre DarkInputBorder

    // Error semántico: StatusError (#EF4444) no llega a 4.5:1 como texto; estos tonos sí
    val ErrorStrong = Color(0xFFB91C1C)        // error claro (6.5:1 con blanco)
    val ErrorContainerLight = Color(0xFFFEE2E2) // errorContainer claro
    val ErrorInk = Color(0xFF7F1D1D)           // onErrorContainer claro / errorContainer oscuro
    val ErrorSoft = Color(0xFFF87171)          // error oscuro (5.8:1 con ErrorDeep)
    val ErrorDeep = Color(0xFF450A0A)          // onError oscuro

    // Éxito / escuchando semántico: StatusListening (#10B981) sirve para iconos, no para texto
    val SuccessStrong = Color(0xFF047857)      // éxito como texto claro (5.5:1 con blanco)
    val SuccessContainerLight = Color(0xFFD1FAE5) // successContainer claro
    val SuccessInk = Color(0xFF064E3B)         // onSuccess oscuro
    val SuccessContainerDark = Color(0xFF065F46)  // successContainer oscuro
    val SuccessSoft = Color(0xFF34D399)        // éxito como texto oscuro (7.8:1 sobre DarkSurface)

    // Compatibilidad
    val Background = DarkBackground
    val Surface = DarkSurface
    val SurfaceLight = DarkInputBg
    val SurfaceHighlight = DarkInputBorder
    val Primary = NavyPrimary
    val Accent = BlueAccent
    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = DarkBadgeText
    val Success = StatusListening
    val Warning = StatusProcessing
    val Error = StatusError
    val Listening = StatusListening
    val Processing = StatusProcessing
    val Speaking = StatusSpeaking
    val Disconnected = StatusIdle
}
