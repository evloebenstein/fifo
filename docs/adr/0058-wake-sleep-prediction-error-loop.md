# ADR-0058: Bucle vigilia–sueño: sorpresa como error de predicción, consolidación offline y ranking epistémico

**Status:** Accepted

**Date:** 2026-12-13

**Author:** Sesión Qoder — dirección pedida por el mantenedor

---

## Context

El mantenedor pidió que el dual-IA enriquezca de verdad, genere correlaciones y
"piense por detrás" de forma proactiva, y trajo una lista de papers de arquitecturas
cognitivas (dLLM, LCM, CALM, BLT, JEPA, Titans, HRM, Coconut, active inference) como
referencia de implementación.

Los papers se verificaron en origen (`arxiv.org/abs/...`) el 2026-12-13. Todos existen,
pero dos enlaces del material recibido no apuntaban al paper nombrado:
`2610.33391` es *How To Build A Modern Diffusion Language Model* (Kuleshov et al., 2026-10-24),
una encuesta, no LLaDA; `2509.11252` es *Exploring the Potential of Diffusion LLMs in Code
Generation* (Li et al., TOSEM), no Dream 7B. Los demás confirman: `2412.08821` (LCM),
`2510.27688` (CALM), `2412.09871` (BLT), `2512.10942` (**VL-JEPA**, Chen + LeCun — no
I-JEPA), `2501.00663` (Titans), `2506.21734` (HRM), `2412.06769` (Coconut),
`2604.23278` (active inference, Wilson + Friston) y `2606.03979` (*Language Models Need
Sleep*, Behrouz et al.), este último del mismo equipo de Titans, tal como afirmaba el
material.

La auditoría del código encontró que **la pieza de datos que esos papers presuponen ya
existe en Fifo, pero está implementada como simulacro**:

- `backend/api/main.py:2250-2270` decide si una rutina tuvo una anomalía buscando
  literales de queja en el texto de la conversación (`"no pude"`, `"no alcancé"`,
  `"se me olvidó"`, `"me dolió"`, `"dolor"`, `"mareada"`, `"cansado"`, `"malestar"`,
  `"no salí"`) y, si la conversación simplemente **mencionó** la rutina, suma
  `confidence_score + 0.03`. No hay predicción de la rutina ni comparación con lo
  ocurrido: es un detector de sentimiento con nombre de modelo del mundo.
- Consecuencia medible: la confianza premia lo hablado, no lo cumplido. Una rutina
  de la que el usuario se queja cada semana puede quedar en 1.0 mientras una que sí
  cumple pero no menciona se degrada por `decayScore` sin evidencia en contra.
- `user_daily_routines` (`backend/init/01_schema.sql:343-361`) **sí** tiene materia
  prima para predecir: `time_anchor`, `typical_time_str`, `frequency_rule`
  (`daily`/`weekdays`/`weekly`/`after_meals`), `confidence_score`, `last_observed_at`.
- Lo que falta es el registro de ocurrencias: solo existe un `last_observed_at`
  singleton. Con un timestamp no hay error de predicción posible.
- `routine_anomalies` (`01_schema.sql:366-375`) tiene `severity` e
  `is_acknowledged` pero no guarda **qué se esperaba**, así que una anomalía no es
  refutable: no se puede distinguir "no ocurrió" de "no lo supe registrar".
- Cero programadores en el camino de consolidación: `analyze-and-consolidate`
  (`main.py:2001`) solo corre cuando el teléfono sube una conversación. No hay
  proceso offline que reorganice la memoria, así que la "consolidación" es, hoy,
  un post-procesamiento de turno.

## Decision

Se adoptan **tres principios de agente** de esa literatura, no sus arquitecturas de
modelo. La distinción es el punto del ADR: los papers elegidos definen cómo se
entrena y representa un Transformer; Fifo no entrena nada y llama modelos
autoregresivos hospedados (`main.py:576`, `network/CloudApiClient.kt:52`) sin runtime
de inferencia en el dispositivo. Implementar dLLM, LCM/SONAR, CALM, BLT, JEPA, HRM o
Coconut exigiría pesos propios que no existen ni hay forma de producir aquí, y
simularlos en la capa de aplicación crearía exactamente el defecto que la issue #24
cataloga: una interfaz que promete una capacidad que el código no tiene.

### 1. Sorpresa = error de predicción (estilo Titans), determinista

La sorpresa deja de ser un léxico. Se define como discrepancia entre lo esperado y lo
observado, y es **calculable sin LLM**:

- Un nuevo paso de consolidación deriva, para cada rutina activa, su **ventana
  esperada** a partir de `typical_time_str` (si existe) o `time_anchor` +
  `frequency_rule`. `weekly` y `weekdays` generan días objetivo; `after_meals` se
  ancla a la franja de la comida correspondiente.
- Cada ocurrencia confirmada de la rutina se registra como hecho en un historial de
  observaciones (`routine_observations`), con su marca de tiempo. El historial es la
  pieza que faltaba; `last_observed_at` pasa a ser una proyección del último renglón,
  no la fuente de verdad.
- Al cerrar la ventana esperada sin observación, se emite un **hecho** de omisión con
  su magnitud (ventana, cuánto desbordó, racha de omisiones). Si la rutina se
  observó fuera de ventana, se emite un hecho de desplazamiento. Si se observó
  dentro, un hecho de cumplimiento.
- `confidence_score` pasa a actualizarse con la tasa de cumplimiento sobre el
  historial, simétricamente: sube con evidencia de cumplimiento y **baja con
  omisiones**, en lugar de subir por mencionar.
- `routine_anomalies` guarda la expectativa que se rompió, no solo la prosa: sin
  `expected` no hay anomalía refutable ni prueba posible.
- La detección de **mención** en el texto sigue existiendo, pero como evidencia de
  confirmación o de impedimento declarado por el usuario, no como veredicto de
  cumplimiento. Mencionar no es hacer.

### 2. Consolidación offline (estilo sleep), con salida en el grafo

Un pase programado reorganiza la memoria **sin hablar y sin usuario delante**:

- En Android el disparo es el mismo `WorkManager` diario de la issue #23 (ADR-0057 no
  añade un segundo programador ni una segunda ventana de coste); en el backend se
  re-corren los nodos y aristas de la issue #22 para descubrir correlaciones nuevas,
  fusionar entidades residuales y degradar relaciones cuyo soporte envejeció.
- La salida del pase es **estructura**, no texto: aristas, fusiones, decaimientos y
  hechos de sorpresa. La redacción sigue siendo del modelo frontal, según la regla de
  `AGENTS.md` de que la recuperación es prompt, no locución.
- El camino de regreso al prompt frontal es el que abrió #21: lo que decide el ciclo
  lento entra al system prompt del ciclo rápido por `ConversationContext`, sin un
  segundo almacén de contexto. Con eso el bucle queda cerrado y la arquitectura dual
  deja de ser dos clientes de API sin relación y pasa a ser un ciclo con retroalimentación.

### 3. Ranking epistémico para lo proactivo (estilo active inference)

Cuando #23 decida qué locutar, no elige al azar ni por novedad: puntúa candidatos por
**reducción de incertidumbre esperada** sobre el estado del usuario. Gana el candidato
que más informa, no el que más récent. El inventario de incertidumbre ya existe —
`confidence_score`, omisiones sin resolver, aristas débiles, recordatorios sin
confirmar—, así que el ranking es aritmética sobre datos ya cargados. Regla dura: si
la incertidumbre total no supera el umbral, **se guarda silencio**. La ausencia de algo
que decir es un resultado válido del ciclo, no un fallo que tapar con una frase.

### 4. Coste

Cero llamadas LLM nuevas. La sorpresa es aritmética determinista; la consolidación
reutiliza la llamada diaria ya presupuestada en #23; el ranking no consulta el modelo.
El coste de la infraestructura es almacenamiento local/servido (un renglón por
observación) y cómputo batch, no tokens. Esto es deliberado: el mantenedor es sensible
al costo de Groq y #22 y #23 ya consumen el presupuesto nuevo.

### 5. Franja de producto

Este bucle es un mecanismo estadístico de adaptación. Ningún texto de la app debe
describirlo como conciencia, comprensión o intencionalidad del usuario. La issue #24 ya
listó el jargón de marca y los controles decorativos en `ProfileScreen`; si este ADR
se implementa, la UI describe el comportamiento observable ("Fifo nota si dejas de
caminar") y no el andamiaje.

## Alternativas consideradas

- **Implementar las arquitecturas (dLLM, JEPA, HRM, Coconut) vía pesos propios o
  ONNX en el dispositivo.** Descartada: no hay pipeline de entrenamiento, el objetivo
  del producto no lo pide y el repo ya documentó su límite con evidencia —
  ADR-0046/0047 midieron que un corpus sintético **mide pero no entrena** (la mejor
  logística dejó 73,1 % FRR y 834 FA/h) y ninguna de esas mediciones autorizó a enviar
  un modelo. Repetir el patrón aquí sería pagar ilusión.
- **Scorer de sorpresa por LLM.** Descartada por decisión explícita del mantenedor el
  2026-12-13: máximo costo, cero interpretabilidad y difícil de testear sin corpus
  real. Se conserva la puerta abierta: el ranking epistémico puede consumir un score
  de modelo más adelante sin cambiar el contrato de datos.
- **Predicción + relevancia emocional.** Descartada por ahora: la valencia necesita
  modelo o léxico, y el léxico es justo el defecto que se elimina.
- **Una sola issue XL con los tres ejes.** Descartada: `SAFO` exige dividir antes de
  empezar, y los tres ejes tocan árboles distintos con dos agentes activos hoy.

## Consecuencias

- Se requiere un historial de observaciones; sin él no hay error de predicción, así
  que la tabla y su escritura son prerrequisito de todo lo demás y no pueden
  posponerse a un "follow-up".
- El comportamiento de `confidence_score` cambia de dirección en casos reales: rutinas
  muy nombradas y poco cumplidas bajarán. Eso puede suprimir avisos que hoy se emiten.
  Es el efecto deseado, pero debe anunciarse en el changelog de la pantalla.
- Una anomalía deja de ser un hecho de texto y pasa a ser una refutación de una
  expectativa, así que los prompts que hoy consumen `anomaly_description` deberán
  recibir la expectativa y la observación por separado.
- La primera semana tras el despliegue no hay historial: la sorpresa debe degradarse a
  "sin evidencia" en lugar de emitir omisiones falsas por arranque en frío.

## Pruebas de verdad

- `RoutinePredictionTest`: ventana esperada correcta por `frequency_rule` y por
  `typical_time_str`; omisión, desplazamiento y cumplimiento emiten hechos distintos;
  arranque en frío no emite omisiones.
- `RoutineConfidenceTest`: mencionar una rutina **no** sube la confianza; cumplirla sí;
  omitirla la baja; una racha de cumplimiento recupera una degradación previa.
- `KeywordDetectorRemovalTest`: los literales de queja de `main.py:2255` ya no deciden
  una anomalía — una conversación con "me dolió" y rutina cumplida no genera anomalía,
  y una omisión sin ninguna palabra de queja sí la genera. Esta prueba va roja si se
  reintroduce el léxico.
- `AnomalyExpectationTest`: toda anomalía persiste su expectativa y su observación;
  sin expectativa no se inserta.
- `EpistemicRankTest`: con incertidumbre alta gana el candidato informativo; con
  incertidumbre baja el resultado es **silencio**, no una frase genérica.
- `ConsolidationNoSpeechTest`: el pase offline nunca produce locución ni toca la
  captura; escrito como prueba de contrato, porque su riesgo no es la calidad sino el
  ruido a las 3 a.m.
- Cada garantía con mutation proof: borrar el guard correspondiente debe dejar una
  prueba roja. Una garantía sin prueba que muerda es un deseo, no un control.

## Huecos conocidos que este ADR no cierra

- El cumplimiento se observa **declarado en conversación**, no sensorizado. Fifo no
  sabe si la pastilla se tomó; sabe que el usuario lo dijo. El error de predicción
  hereda ese sesgo y no debe presentarse como medición objetiva.
- Las ventanas de `after_meals` dependen de que exista la comida registrada; si no,
  la expectativa se construye sobre el ancla fija y la omisión es menos fiable.
- La consolidación offline del backend depende del esquema de aristas de #22; si #22
  cambia el contrato, este ADR se revisa.
- El borrado remoto sigue sin existir (documentado en ADR-0049); un historial de
  observaciones amplía la superficie de ese hueco.
