# 🐳 Backend Architecture & Directory Map (`backend/`)

Infraestructura de backend contenerizada para el asistente robótico **FIFO**, con persistencia relacional en **MySQL 8.4 LTS**, panel visual **Adminer** y microservicio REST en **FastAPI**.

Provee sincronización de perfiles en tiempo real, autenticación y aprovisionamiento con Google, red comunitaria **Fifo Amigos**, grafos relacionales de contactos y síntesis profunda de biografías por IA.

---

## 🗺️ Mapa de Archivos del Directorio

| Archivo / Carpeta | Tipo | Rol Principal |
| :--- | :--- | :--- |
| [`docker-compose.yml`](docker-compose.yml) | Docker Compose | Orquestación multicontenedor: `fifo-mysql` (3306), `fifo-adminer` (8080) y `fifo-api` (8090). Red aislada `fifo-net` y volumen `fifo_mysql_data`. |
| `.env` | Configuración local | Variables de entorno activas para credenciales MySQL, claves Groq/Gemini y puertos. Está ignorado por git; se crea copiando `.env.example`. *(No subir a repositorios públicos)*. |
| [`.env.example`](.env.example) | Plantilla | Ejemplo de configuración con variables requeridas para desplegar en local o en VPS/Cloud. |
| [`api/`](api/README.md) | Subdirectorio | Código fuente del microservicio Python FastAPI (`main.py`), dependencias y Dockerfile. |
| [`init/`](init/README.md) | Subdirectorio | Scripts SQL ejecutados automáticamente al arrancar el contenedor MySQL: DDL del esquema relacional y datos de prueba. |

---

## 🏗️ Servicios en Ejecución

```
+-------------------------------------------------------------+
|                      Host (Máquina / VPS)                   |
|                                                             |
|   Puerto 8090                Puerto 8080       Puerto 3306  |
|        │                          │                 │       |
|        ▼                          ▼                 ▼       |
|  +-------------+            +-----------+     +-----------+ |
|  |  fifo-api   |            |fifo-adminer|     | fifo-mysql| |
|  |  (FastAPI)  |◄──────────►| (Adminer) |◄───►| (MySQL 8) | |
|  +-------------+            +-----------+     +-----------+ |
|        ▲                                            ▲       |
|        │                   Red Docker: fifo-net     │       |
|        └────────────────────────────────────────────┘       |
|                                                             |
|   Volumen persistente: fifo_mysql_data                      |
+-------------------------------------------------------------+
```

---

## 🔑 Aprovisionamiento y Autenticación

La autenticación falla cerrada: la identidad de Google se deriva del `id_token` verificado y la API de usuario exige el secreto del dispositivo de confianza.

- `POST /auth/google`: recibe `id_token` y lo verifica contra Google (`sub`, `email`, `email_verified`). Ignora `google_id` y `email` del cuerpo; no fusiona cuentas por email (responde `409` si el correo ya existe).
- `POST /auth/login`: exige la cabecera `X-Fifo-Device-Token` (secreto `FIFO_DEVICE_TOKEN`). Ya no existe login anónimo por nombre.
- **Aprovisionamiento automático:** si el usuario no existe, el backend crea el registro en `users`, la biografía inicial, gustos sugeridos y su dispositivo.
- `GET /users`: listado paginado (`limit`/`offset`) y minimizado (sin email ni contactos de emergencia), protegido por el mismo secreto de dispositivo.
- `GET /users/{user_id}/sync`: retorna el bundle completo de sincronización (perfil y biografía, gustos e historias, recuerdos, recordatorios, conversaciones, dispositivo, contactos, rutinas y actividades).
- `GET /users/{user_id}/fifo-friends/recommendations`: recomienda amistades afines por intereses compartidos.

Variables relevantes: `FIFO_ENV` (`production` por defecto; `development` habilita `/admin` y `/dev`), `FIFO_DEVICE_TOKEN`, `FIFO_ADMIN_TOKEN`, `FIFO_DEV_INSECURE_AUTH` (solo local), `GOOGLE_CLIENT_ID` y `CORS_ALLOW_ORIGINS` (allowlist separada por comas).

---

## 🚀 Guía de Comandos Rápidos

```bash
# 1. Levantar backend completo en segundo plano (reconstruyendo imagen API)
docker compose up -d --build

# 2. Ver logs en tiempo real de la API
docker compose logs -f fifo-api

# 3. Ver logs de MySQL
docker compose logs -f fifo-mysql

# 4. Detener contenedores manteniendo datos intactos
docker compose down

# 5. Reinicio total borrando datos (¡CUIDADO: elimina base de datos!)
docker compose down -v && docker compose up -d --build
```

---

## 🧭 Reglas de Arquitectura en `backend/`

1. **Idempotencia en migraciones:** La API en `api/main.py` ejecuta `ensure_schema_migrations()` al arrancar para añadir columnas faltantes sin alterar datos existentes.
2. **Charset y Collation:** Siempre usar `utf8mb4` y `utf8mb4_es_0900_ai_ci` para soporte completo de tildes en español y emojis.
3. **Persistencia y Sincronización:** Las mutaciones ejecutadas por voz desde el teléfono (recordatorios, gustos, memorias) se reflejan de forma atómica en las tablas relacionales (`users`, `memories`, `taste_stories`, `reminders_and_events` y `user_contacts_relational`).
