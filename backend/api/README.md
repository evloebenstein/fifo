# 🚀 REST API Service (`backend/api/`)

Microservicio REST escrito en **Python 3.12** con **FastAPI** y `mysql-connector-python`. Actúa como puente entre la aplicación Android de Fifo, los modelos de lenguaje de **Groq** (Qwen/Llama, con Gemini opcional para consolidación) y la base de datos relacional MySQL 8.4 LTS.

---

## 🗺️ Mapa de Archivos del Directorio

| Archivo | Rol y Responsabilidad |
| :--- | :--- |
| [`main.py`](main.py) | **Archivo principal del microservicio.** Define la aplicación FastAPI, la conexión a MySQL, endpoints de perfiles de usuario, autenticación Google, recuerdos (`memories`), historias de gustos (`taste_stories`), recordatorios, contactos telefónicos enriquecidos, matching de red social Fifo Amigos, y consolidación automática de sesiones conversacionales. |
| [`Dockerfile`](Dockerfile) | Imagen Docker ligera basada en `python:3.12-slim`. Instala `requirements.txt` y expone el puerto `8090` corriendo con `uvicorn main:app --host 0.0.0.0 --port 8090`. |
| [`requirements.txt`](requirements.txt) | Dependencias de Python mínimas y rápidas: `fastapi`, `uvicorn[standard]`, `mysql-connector-python`, `pydantic`. |

---

## 📡 Endpoints Clave en `main.py`

### 1. Salud, Perfiles y Autenticación
- `GET /health`: Verificación de estado de la API.
- `POST /auth/google`: Registro / inicio de sesión federado verificando el `id_token` de Google (OpenID / OAuth2 token).
- `POST /auth/login`: Inicio de sesión de un usuario existente; exige `X-Fifo-Device-Token`.
- `GET /users`: Listado paginado (`limit`/`offset`) y minimizado de perfiles; exige `X-Fifo-Device-Token`.
- `POST /users`: Crea un nuevo usuario en la base de datos MySQL con su biografía y gustos iniciales.
- `GET /users/{user_id}/sync`: Bundle completo de sincronización (perfil, biografía, gustos, historias, recuerdos, recordatorios, conversaciones, dispositivo, contactos, rutinas y actividades).
- `PATCH /users/{user_id}/demographics`: Actualiza datos demográficos del perfil.
- `PUT /users/{user_id}/bio`: Actualiza la biografía del perfil.
- `PUT /users/{user_id}/interest-tags`: Actualiza las etiquetas de interés del usuario.

### 2. Memoria, Gustos, Recordatorios y Conversaciones
- `POST /users/{user_id}/memories`: Inserta un nuevo recuerdo del usuario.
- `POST /users/{user_id}/tastes`: Gestiona los gustos activos del usuario.
- `POST /users/{user_id}/taste-stories`: Registra una historia narrativa de un gusto.
- `POST /users/{user_id}/social-posts`: Publica una entrada social del usuario.
- `POST /users/{user_id}/reminders`: Crea un recordatorio.
- `PATCH /reminders/{reminder_id}`: Actualiza un recordatorio.
- `PATCH /reminders/{reminder_id}/complete`: Marca un recordatorio como completado.
- `DELETE /reminders/{reminder_id}`: Borra un recordatorio.
- `POST /users/{user_id}/conversations`: Guarda una conversación en las capas de memoria.
- `PATCH /users/{user_id}/device-location`: Actualiza la ubicación y estado del dispositivo.

### 3. Grafo Relacional, Rutinas y Contexto
- `POST /users/{user_id}/recall-context`: Recuperación profunda de contexto episódico sobre el grafo de conocimiento.
- `POST /users/{user_id}/telephony/identify-contact`: Identifica un contacto entrante y lo incorpora al grafo.
- `POST /users/{user_id}/telephony/log-call-event`: Registra un evento de llamada.
- `POST /users/{user_id}/navigation/contextual-intent`: Devuelve contexto de navegación (salud, comida, rutas).
- `GET /users/{user_id}/contacts-relational`: Lista los contactos relacionales del usuario.
- `POST /users/{user_id}/contacts-relational`: Crea un contacto relacional.
- `POST /users/{user_id}/contacts-relational/sync`: Sincroniza en lote los contactos relacionales.
- `PATCH /users/{user_id}/contacts-relational/{contact_id}`: Actualiza un contacto relacional.
- `GET /users/{user_id}/contacts-relational/{contact_id}/conversations`: Conversaciones vinculadas a un contacto.
- `GET /users/{user_id}/routines`: Lista las rutinas diarias del usuario.
- `POST /users/{user_id}/routines`: Crea una rutina diaria.
- `PATCH /users/{user_id}/routines/{routine_id}`: Actualiza una rutina diaria.
- `GET /users/{user_id}/routines/anomalies`: Lista las anomalías de rutinas del usuario.

### 4. Red Social "Fifo Amigos" y Comunidad
- `GET /users/{user_id}/fifo-friends/recommendations`: Recomienda amistades afines por intereses y gustos compartidos.
- `GET /activities`: Lista las actividades comunitarias con estado de inscripción.
- `POST /activities`: Crea una actividad comunitaria.
- `POST /activities/{activity_id}/join`: Inscribe a un usuario en una actividad.
- `DELETE /activities/{activity_id}/join`: Retira a un usuario de una actividad.
- `DELETE /activities/{activity_id}`: Borra una actividad.

### 5. Consolidación de Sesión Conversacional
- `POST /users/{user_id}/conversations/analyze-and-consolidate`: Recibe los turnos de diálogo emitidos en la app móvil y extrae automáticamente recuerdos, historias de gustos, nuevos contactos y recordatorios en un solo paso atómico.

### 6. Administración (solo `FIFO_ENV=development`)
- `GET /admin/stats`: Métricas del sistema; exige `X-Admin-Token` si `FIFO_ADMIN_TOKEN` está configurado.
- `POST /dev/seed-mock-data`: Siembra datos iniciales de prueba; mismo guard que `/admin/stats`.

---

## 🧭 Reglas de Programación en `backend/api/`
1. **Conexiones:** Usar siempre la función `get_db_connection()` con `autocommit=True` y cerrarla en bloques `try...finally`.
2. **Sanitización de Respuestas:** Todos los textos generados por IA o guardados en la BD deben retornar con UTF-8 limpio para que el TTS del móvil no pronuncie caracteres extraños.
3. **CORS:** Nunca `allow_origins=["*"]` con credenciales. Usar la allowlist `CORS_ALLOW_ORIGINS` (separada por comas); vacía significa sin CORS. El cliente Android nativo no necesita CORS.
