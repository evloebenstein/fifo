# Theme & Design Tokens (`com.fifo.voicepipeline.ui.theme`)

Sistema de diseño Material 3 de Fifo (issue #18, épica de rediseño UI).
Pensado para **adultos mayores**: texto de cuerpo ≥18sp, objetivos táctiles
≥48dp con separación ≥8dp, alto contraste (WCAG AA ≥4.5:1) y un solo acento
de marca (azul) + neutros + semánticos. Modo OPERATE: patrones Material 3
familiares, sin controles custom fuera de spec.

## Archivos

| Archivo | Responsabilidad |
| :--- | :--- |
| `Colors.kt` | Paleta de marca `FifoColors` + tokens derivados del sistema de diseño (issue #18). Los tokens legacy siguen vigentes: las pantallas actuales los referencian. |
| `Theme.kt` | `FifoTheme` (raíz de tema), `FifoLightColorScheme` / `FifoDarkColorScheme` (los 36 roles de `ColorScheme` mapeados desde `FifoColors`), semánticos de éxito (`FifoSemanticColors` vía `FifoTheme.semantic`). |
| `Type.kt` | `FifoTypography`: escala completa display→label en `sp`, fuente del sistema (Roboto), cuerpo ≥18sp. |
| `Shape.kt` | `FifoShapes` + `FifoRadii`: escalera única de radios 8/12/16/24/28dp. |
| `Spacing.kt` | `FifoSpacing`: whitespace 4/8/16/24/32/48dp, `minTouchTarget` 48dp, `touchTargetGap` 8dp. |

## Aplicación del tema

`MainActivity.setContent` envuelve `MainScreen` en `FifoTheme { … }` una sola
vez. `FifoTheme` elige claro/oscuro con `isSystemInDarkTheme()` (sin color
dinámico: la marca es estable) y publica `MaterialTheme.colorScheme`,
`typography` y `shapes` para toda la app, incluidos overlays y diálogos.

```kotlin
// En cualquier composable bajo FifoTheme:
Text("Hola", style = MaterialTheme.typography.bodyLarge)
Surface(color = MaterialTheme.colorScheme.surface) { … }
Button(onClick = …) { Text("Hablar con Fifo") } // labelLarge 18sp
// Semántico de éxito con contraste AA según el tema:
Icon(Icons.Default.Check, tint = FifoTheme.semantic.success)
```

Las pantallas existentes conservan sus colores hardcodeados hasta que los
issues de rediseño las migren a estos tokens; eso es esperado, no un bug.

## Mapeo de roles de color (paleta real → Material 3)

| Rol | Claro | Oscuro |
| :--- | :--- | :--- |
| primary | `BluePrimary` #0369A1 (BlueAccentDark oscurecido a AA) | `DarkButtonPrimary` #C7E4F9 |
| onPrimary | blanco | `DarkButtonText` #10172A |
| primaryContainer | `HeroBlueCard` #DCEBFA | `BlueContainerDark` #0C4A6E |
| onPrimaryContainer | `NavyPrimary` #141A2D | `DarkButtonPrimary` #C7E4F9 |
| secondary | `LightTextSecondary` #64748B | `DarkBadgeText` #94A3B8 |
| secondaryContainer | `BlueSoftPill` #E3F0FC | `DarkButtonSecondary` #1B233A |
| onSecondaryContainer | `BlueSoftText` #1E40AF | `SlateSoftDark` #CBD5E1 |
| tertiary (neutro, sin acento nuevo) | `SlateStrong` #475569 | `SlateSoftDark` #CBD5E1 |
| background | `LightBackground` #F6F8FB | `DarkBackground` #141A2D |
| surface | `LightSurface` #FFFFFF | `DarkSurface` #1E263D |
| onSurface / onBackground | `LightTextPrimary` #151D30 | `TextPrimary` #F1F5F9 |
| surfaceVariant | `LightCardBorder` #E8EEF5 | `DarkInputBorder` #2C3754 |
| onSurfaceVariant | `SlateStrong` #475569 | `SlateSoftDark` #CBD5E1 |
| error | `ErrorStrong` #B91C1C | `ErrorSoft` #F87171 |
| errorContainer / onErrorContainer | #FEE2E2 / `ErrorInk` #7F1D1D | `ErrorInk` / #FEE2E2 |
| outline | `LightTextSecondary` #64748B | `DarkBadgeText` #94A3B8 |
| surfaceContainer (escalera tonal) | #FFFFFF → #F6F8FB → `SlateSurface` #F1F5F9 → #E8EEF5 → `SlateBorder` #E2E8F0 | #10172A → #1B2238 → #1E263D → #1F2942 → #2C3754 |

Semánticos de estado del pipeline (`StatusIdle/Listening/Processing/
Speaking/Error`) siguen en `FifoColors` para iconos/estados. Para **texto**
de éxito usar `FifoTheme.semantic.success` (`SuccessStrong` #047857 en
claro, `SuccessSoft` #34D399 en oscuro): el verde vivo #10B981 no alcanza
4.5:1 como texto sobre blanco.

## Escala tipográfica (`FifoTypography`, todo en `sp`)

| Rol | Tamaño / interlineado | Uso |
| :--- | :--- | :--- |
| displayLarge / Medium / Small | 40/48 · 34/42 · 28/36 | momentos expresivos puntuales |
| headlineLarge / Medium / Small | 28/36 · 24/32 · 22/30 (SemiBold) | encabezados de pantalla |
| titleLarge / Medium / Small | 22/28 · 20/26 · 18/24 (Medium) | títulos de tarjeta/sección |
| **bodyLarge / Medium / Small** | **22/30 · 20/28 · 18/26** | cuerpo de texto (mínimo 18sp) |
| labelLarge / Medium / Small | 18/24 · 16/22 · 14/20 (Medium) | botones (18sp), chips, microcopy no esencial |

Fuente del sistema (`FontFamily.Default`): sigue la escala de fuente de
Android sin dependencias nuevas. `labelSmall` nunca se usa para instrucciones
ni cuerpo de texto.

## Reglas

1. **Un solo acento:** el azul de marca; tertiary es neutro slate, no un
   segundo color compitiendo. Verde/ámbar/rojo solo como semánticos de estado.
2. **Contraste AA (garantía precisa, calculada y fijada por tests):** en claro
   y oscuro, `FifoColorSchemeTest` verifica que:
   - Cada rol `on*` contra su fondo/container emparejado cumple ≥4.5:1
     (onPrimary/primary, onSurface/surface, onPrimaryContainer/primaryContainer,
     onSecondaryContainer/secondaryContainer, onErrorContainer/errorContainer,
     onSuccessContainer/successContainer, etc.).
   - `onSurface` y `onSurfaceVariant` cumplen ≥4.5:1 contra TODA la escalera de
     superficies —surface, surfaceVariant, surfaceBright, surfaceDim y
     surfaceContainerLowest/Low/Container/High/Highest—: los pares de texto sobre
     tarjeta que usan las pantallas. Mínimo real: onSurface 13.6:1 claro / 9.2:1
     oscuro; onSurfaceVariant 6.1:1 claro / 6.8:1 oscuro.
   - `outline` ≥3:1 (no-texto). `outlineVariant` es un borde decorativo de bajo
     énfasis según Material: intencionadamente <3:1 (1.17:1 claro / 1.27:1
     oscuro), exento de la barra de `outline`.
   - Semánticos `success`/`error`: AA como TEXTO sobre surface/background y vía
     `onSuccessContainer`/`onErrorContainer` sobre sus containers; para
     iconos/no-texto ≥3:1. **No se garantiza** `success`/`error` como cuerpo de
     texto sobre `surfaceDim`/`surfaceBright`/`surfaceContainerHighest` (p. ej.
     error oscuro sobre surfaceBright = 3.66:1; success claro sobre surfaceDim =
     4.45:1). Ahí usa `onSurface` o el par on-container dedicado; cada pantalla
     revisa sus pares renderizados reales.
3. **Planitud:** elevación tonal con roles `surfaceContainer*`, sin gradientes
   decorativos, glass ni sombras duras; sin tarjetas anidadas.
4. **Táctil:** objetivos ≥48dp (`FifoSpacing.minTouchTarget`) y huecos ≥8dp.
5. **Nada de px fijos ni fuentes custom:** tamaños en `sp`, radios en la
   escalera `FifoRadii`, espaciados en `FifoSpacing`.
6. Los tokens legacy de `FifoColors` no se borran hasta que la migración de
   pantallas llegue a cero referencias.

## Pruebas de verdad (JVM, `app/src/test/…/ui/theme/`)

- `FifoTypeScaleTest`: cuerpo ≥18sp, escalera estricta, todo en `sp` con
  fuente del sistema, lineHeight ≥ fontSize, botones ≥18sp.
- `FifoColorSchemeTest`: los 36 roles definidos en ambos esquemas, roles de
  marca desde la paleta real, sin defaults de Material, y contraste WCAG
  calculado con la fórmula de luminancia relativa (validada contra negro/
  blanco = 21:1 y #767676 = 4.54:1): ≥4.5:1 en cada par on-role/container y de
  `onSurface`/`onSurfaceVariant` contra toda la escalera de superficies, y
  ≥3:1 para `outline`. No afirma AA para acentos semánticos sobre toda la
  escalera tonal (ver regla 2).
- `FifoShapeSpacingTest`: escaleras de radios/espaciado y mínimos táctiles.

## Barras de sistema

`res/values/themes.xml` usa el navy de marca #141A2D (antes un negro
#0D0D0D fuera de paleta) para statusBar/navigationBar/windowBackground.
Edge-to-edge con insets se aplicará en los issues de rediseño de pantallas
(hoy welcome/login son oscuros y la app principal clara).
