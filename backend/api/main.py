import datetime
import hmac
import json
import logging
import os
import time
import unicodedata
import uuid
import re
import urllib.parse
import urllib.request
import urllib.error
from typing import List, Optional, Any, Dict, Tuple
from fastapi import FastAPI, HTTPException, Query, Depends, Header
from fastapi.responses import HTMLResponse
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field
import mysql.connector
from mysql.connector import Error as MySQLError

logger = logging.getLogger("fifo.api")

app = FastAPI(
    title="Fifo Voice Pipeline - Lightweight REST API",
    description="Microservicio REST para conectar la aplicación Android Fifo, los Skills de voz (Claude / Gemini / Groq) y el contenedor MySQL 8.4.",
    version="1.1.0"
)

DB_HOST = os.getenv("DB_HOST", "fifo-mysql")
DB_PORT = int(os.getenv("DB_PORT", "3306"))
DB_NAME = os.getenv("DB_NAME", "fifo_db")
DB_USER = os.getenv("DB_USER", "fifo_app")
DB_PASSWORD = os.getenv("DB_PASSWORD", "fifo_app_secret_2026")

GROQ_API_KEY = os.getenv("GROQ_API_KEY", "")
GEMINI_API_KEY = os.getenv("GEMINI_API_KEY", "")

# ── Entorno y autenticación (ADR-0003, ADR-0029) ────────────────────────
# "production" es el valor por defecto: las superficies de desarrollo
# (admin, seed) quedan ocultas y la autenticación falla cerrada.
ENVIRONMENT = os.getenv("FIFO_ENV", "production").strip().lower()
IS_PRODUCTION = ENVIRONMENT != "development"

# Secreto compartido que identifica al dispositivo de confianza (el teléfono
# del usuario). Sin él, la API de usuario no se puede usar en producción.
DEVICE_TOKEN = os.getenv("FIFO_DEVICE_TOKEN", "").strip()
# Escape hatch explícito y solo para desarrollo local: nunca en producción.
DEV_INSECURE_AUTH = os.getenv("FIFO_DEV_INSECURE_AUTH", "0").strip() == "1"

# Token del portal administrativo (solo se sirve en desarrollo).
ADMIN_TOKEN = os.getenv("FIFO_ADMIN_TOKEN", "").strip()

# Client ID de OAuth para validar la audiencia del id_token de Google.
GOOGLE_CLIENT_ID = os.getenv("GOOGLE_CLIENT_ID", "").strip()

CURRENT_YEAR = datetime.date.today().year


def _parse_cors_origins(raw: str) -> List[str]:
    """Allowlist explícita de orígenes CORS. El literal '*' se descarta: un
    comodín nunca se combina con allow_credentials=True. Vacía = sin CORS."""
    return [
        origin.strip()
        for origin in raw.split(",")
        if origin.strip() and origin.strip() != "*"
    ]


# Allowlist explícita de orígenes CORS. Vacía = sin CORS (mismo origen).
# Nunca se combina "*" con allow_credentials=True.
CORS_ALLOW_ORIGINS = _parse_cors_origins(os.getenv("CORS_ALLOW_ORIGINS", ""))
if CORS_ALLOW_ORIGINS:
    app.add_middleware(
        CORSMiddleware,
        allow_origins=CORS_ALLOW_ORIGINS,
        allow_credentials=True,
        allow_methods=["GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"],
        allow_headers=["Authorization", "Content-Type", "X-Fifo-Device-Token", "X-Admin-Token"],
    )


def _secure_equals(left: Optional[str], right: str) -> bool:
    """Comparación en tiempo constante tolerante a unicode (headers latin-1)."""
    return hmac.compare_digest((left or "").encode("utf-8"), right.encode("utf-8"))


def require_device_token(x_fifo_device_token: Optional[str] = Header(default=None)) -> None:
    """Exige el secreto del dispositivo de confianza para la API de usuario.

    En producción sin `FIFO_DEVICE_TOKEN` la comprobación falla cerrada (503).
    Solo en desarrollo, con `FIFO_DEV_INSECURE_AUTH=1`, se permite el paso
    para no romper las pruebas locales.
    """
    if DEVICE_TOKEN:
        if not _secure_equals(x_fifo_device_token, DEVICE_TOKEN):
            raise HTTPException(
                status_code=401,
                detail="Dispositivo no autorizado",
                headers={"WWW-Authenticate": "DeviceToken"},
            )
        return
    if not IS_PRODUCTION and DEV_INSECURE_AUTH:
        return
    raise HTTPException(status_code=503, detail="Autenticación de dispositivo no configurada")


def require_admin_portal(x_admin_token: Optional[str] = Header(default=None)) -> None:
    """Portal administrativo solo en desarrollo y con token si está configurado."""
    if IS_PRODUCTION:
        # Fuera de desarrollo la ruta ni siquiera existe para el cliente.
        raise HTTPException(status_code=404, detail="Not Found")
    if ADMIN_TOKEN and not _secure_equals(x_admin_token, ADMIN_TOKEN):
        raise HTTPException(status_code=401, detail="Token de administración inválido")


class _RejectRedirects(urllib.request.HTTPRedirectHandler):
    """Rechaza redirecciones para no reenviar el id_token a otro host."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_TOKENINFO_OPENER = urllib.request.build_opener(_RejectRedirects())
_MAX_TOKENINFO_BYTES = 64 * 1024


def verify_google_id_token(id_token: str) -> Dict[str, Any]:
    """Verifica un id_token de Google contra el endpoint público de tokeninfo.

    Deriva la identidad (`sub`, `email`) del token, nunca del cuerpo. Rechaza
    redirecciones, limita el tamaño de la respuesta y falla cerrado ante
    cualquier anomalía.
    """
    token = (id_token or "").strip()
    if not token:
        raise HTTPException(status_code=400, detail="Falta el id_token de Google")

    url = "https://oauth2.googleapis.com/tokeninfo?id_token=" + urllib.parse.quote(token, safe="")
    req = urllib.request.Request(url, headers={"User-Agent": "FifoBackend/1.2"})
    try:
        with _TOKENINFO_OPENER.open(req, timeout=6) as resp:
            raw = resp.read(_MAX_TOKENINFO_BYTES + 1)
    except urllib.error.HTTPError:
        raise HTTPException(status_code=401, detail="Token de Google inválido")
    except Exception:
        raise HTTPException(status_code=503, detail="No se pudo verificar el token de Google")

    if len(raw) > _MAX_TOKENINFO_BYTES:
        raise HTTPException(status_code=401, detail="Token de Google inválido")
    try:
        info = json.loads(raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError, RecursionError):
        raise HTTPException(status_code=401, detail="Token de Google inválido")
    if not isinstance(info, dict):
        raise HTTPException(status_code=401, detail="Token de Google inválido")

    if info.get("iss") not in ("accounts.google.com", "https://accounts.google.com"):
        raise HTTPException(status_code=401, detail="Emisor del token no válido")
    if GOOGLE_CLIENT_ID:
        if info.get("aud") != GOOGLE_CLIENT_ID:
            raise HTTPException(status_code=401, detail="Audiencia del token no válida")
    elif IS_PRODUCTION:
        # Sin audiencia configurada no se puede confiar el token en producción:
        # falla cerrada (503). En desarrollo se omite la comprobación (opt-in).
        raise HTTPException(status_code=503, detail="Validación de audiencia no configurada")

    subject = info.get("sub")
    if not isinstance(subject, str) or not subject.strip():
        raise HTTPException(status_code=401, detail="Token de Google inválido")
    try:
        expires_at = int(info.get("exp", 0))
    except (TypeError, ValueError, OverflowError):
        raise HTTPException(status_code=401, detail="Token de Google inválido")
    if expires_at <= int(time.time()):
        raise HTTPException(status_code=401, detail="Token de Google expirado")

    raw_verified = info.get("email_verified")
    email_verified = raw_verified is True or str(raw_verified).lower() == "true"

    return {
        "google_id": subject.strip(),
        "email": (info.get("email") or "").strip().lower(),
        "email_verified": email_verified,
        "name": (info.get("name") or "").strip(),
        "picture": (info.get("picture") or "").strip(),
    }


def get_db_connection():
    return mysql.connector.connect(
        host=DB_HOST,
        port=DB_PORT,
        database=DB_NAME,
        user=DB_USER,
        password=DB_PASSWORD,
        charset="utf8mb4",
        collation="utf8mb4_es_0900_ai_ci",
        use_unicode=True,
        autocommit=True
    )


def _merge_metadata_json(base_raw, extra_raw):
    """Union two knowledge-node ``metadata_json`` payloads without losing data.

    Issue #20 hardening: the dedup migration must preserve the enrichment data
    of EVERY duplicate, not just the survivor's. Dicts merge recursively; a
    conflicting scalar keeps the survivor (base) value, but an empty/None base
    value is filled from the dupe; lists are unioned. Returns a JSON string, or
    None when both sides are empty (so a NULL column stays NULL).
    """
    def _parse(raw):
        if isinstance(raw, dict):
            return raw
        if not raw:
            return {}
        try:
            val = json.loads(raw)
        except (TypeError, ValueError):
            return {}
        return val if isinstance(val, dict) else {}

    def _merge(base, extra):
        out = dict(base)
        for key, val in extra.items():
            cur = out.get(key)
            if cur is None or cur == "" or cur == {} or cur == []:
                out[key] = val
            elif isinstance(cur, dict) and isinstance(val, dict):
                out[key] = _merge(cur, val)
            elif isinstance(cur, list) and isinstance(val, list):
                out[key] = cur + [v for v in val if v not in cur]
            # else: scalar conflict -> survivor (base) value wins
        return out

    merged = _merge(_parse(base_raw), _parse(extra_raw))
    if not merged:
        return None
    return json.dumps(merged, ensure_ascii=False)


def _migrate_knowledge_nodes_unique(conn, cursor):
    """Issue #20: enforce one knowledge node per (user_id, name, entity_type).

    Idempotent and data-safe:
      * Skip entirely if the UNIQUE key already exists.
      * Merge existing duplicates inside a transaction: repoint every
        knowledge_node_mentions.node_id to the survivor (earliest created),
        sum mention_count into the survivor, UNION every duplicate's
        metadata_json into the survivor (no enrichment field is dropped), then
        delete the duplicates. Pointers are repointed and metadata merged BEFORE
        deletion so no mention is orphaned and no enrichment is lost, and the
        transaction makes each merge atomic (a crash rolls back cleanly and the
        next startup retries from a consistent state).
      * Only after the merge commits, ADD the UNIQUE key, then drop the old
        plain index. MySQL has no IF NOT EXISTS for indexes, so existence is
        checked via information_schema.STATISTICS.

    Grouping by (user_id, name, entity_type) keeps distinct entities distinct:
    "Carmen" the person and "Carmen" the place never collapse into one node.
    """
    cursor.execute("""
        SELECT COUNT(*) FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = %s AND TABLE_NAME = 'knowledge_nodes'
          AND INDEX_NAME = 'uq_knodes_user_name'
    """, (DB_NAME,))
    if cursor.fetchone()[0] > 0:
        return  # already unique; nothing to do

    # Merge duplicates per (user_id, name, entity_type) atomically BEFORE the key.
    conn.start_transaction()
    try:
        cursor.execute("""
            SELECT user_id, name, entity_type FROM knowledge_nodes
            GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1
        """)
        groups = cursor.fetchall()
        for group in groups:
            g_user, g_name, g_type = group[0], group[1], group[2]
            cursor.execute("""
                SELECT id, mention_count, metadata_json FROM knowledge_nodes
                WHERE user_id = %s AND name = %s AND entity_type = %s
                ORDER BY created_at ASC, id ASC
            """, (g_user, g_name, g_type))
            rows = cursor.fetchall()
            if len(rows) < 2:
                continue
            survivor_id = rows[0][0]
            total_mentions = sum(int(r[1] or 0) for r in rows)
            dup_ids = [r[0] for r in rows[1:]]
            # Union every duplicate's enrichment metadata into the survivor so
            # the dedup never discards metadata_json (issue #20 hardening).
            merged_meta = rows[0][2]
            for r in rows[1:]:
                merged_meta = _merge_metadata_json(merged_meta, r[2])
            placeholders = ", ".join(["%s"] * len(dup_ids))
            # Repoint mention pointers to the survivor BEFORE deleting dupes.
            cursor.execute(
                f"UPDATE knowledge_node_mentions SET node_id = %s WHERE node_id IN ({placeholders})",
                [survivor_id] + dup_ids,
            )
            cursor.execute(
                "UPDATE knowledge_nodes SET mention_count = %s, metadata_json = %s WHERE id = %s",
                (total_mentions, merged_meta, survivor_id),
            )
            cursor.execute(
                f"DELETE FROM knowledge_nodes WHERE id IN ({placeholders})",
                dup_ids,
            )
        conn.commit()
    except Exception:
        conn.rollback()
        raise

    # Merge committed: the UNIQUE key now applies cleanly.
    cursor.execute(
        "ALTER TABLE knowledge_nodes ADD UNIQUE KEY uq_knodes_user_name (user_id, name, entity_type)"
    )
    # Drop the redundant plain index if present (the UNIQUE key covers it).
    cursor.execute("""
        SELECT COUNT(*) FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = %s AND TABLE_NAME = 'knowledge_nodes'
          AND INDEX_NAME = 'idx_knodes_user_name'
    """, (DB_NAME,))
    if cursor.fetchone()[0] > 0:
        cursor.execute("ALTER TABLE knowledge_nodes DROP INDEX idx_knodes_user_name")
    print("[SchemaMigration] knowledge_nodes: duplicados fusionados (metadata preservada) y clave UNIQUE (user_id, name, entity_type) aplicada.")


# -----------------------------------------------------------------------------
# Issue #22: aristas del Grafo de Conocimiento y resolución de entidades
#
# Vocabulario de `relation_type` (única autoridad: _KNOWLEDGE_EDGE_RELATIONS).
# Toda arista pertenece a UN solo user_id; src y dst son nodos de ese usuario.
#
# | relation_type        | src -> dst                 | simétrica | evidencia (sin LLM nuevo)                                                        | peso                       |
# |----------------------|----------------------------|-----------|----------------------------------------------------------------------------------|----------------------------|
# | co_mentioned         | cualquier tipo -> mismo    | sí        | dos nodos comparten conversation_id en knowledge_node_mentions                    | +1 por conversación        |
# | has_role             | person -> concept          | no        | contacts_insights[].relationship_role de la consolidación                        | +1 (fija por relación)     |
# | family_of            | person -> person           | no        | rol familiar (hijo, nieta, esposa...) y otra persona nombrada en el mismo turno  | +1                         |
# | located_at           | person -> place            | no        | nodo place nombrado dentro del mismo turno que la persona                        | +1                         |
# | related_to_medical   | person -> medical          | no        | nodo medical nombrado dentro del mismo turno que la persona                      | +1                         |
# | interested_in        | concept(gusto) -> contexto | no        | nodo de gusto (taste/interest tag) y otro nodo en el mismo turno (gusto↔contexto) | +1                         |
#
# Las relaciones simétricas se almacenan con los ids de extremo ordenados
# (src_node_id < dst_node_id) para que el UNIQUE colapse (A,B) y (B,A).
# -----------------------------------------------------------------------------

# Peso máximo de una arista: topa el crecimiento acumulado de peso por re-co-mención.
KNOWLEDGE_EDGE_MAX_WEIGHT = 8.0
# Incremento de peso por cada conversación que re-co-menciona el par.
KNOWLEDGE_EDGE_CO_MENTION_STEP = 1.0
# Fan-out acotado: un nodo hub con cien menciones no puede generar aristas ilimitadas.
KNOWLEDGE_CO_MENTION_MAX_NODES_PER_CONVERSATION = 6
KNOWLEDGE_CO_MENTION_MAX_EDGES_PER_CONVERSATION = 10
KNOWLEDGE_TYPED_EDGES_MAX = 24
# Expansión de recuperación: exactamente un salto.
KNOWLEDGE_GRAPH_MAX_EDGES_SCANNED = 24
KNOWLEDGE_GRAPH_MAX_NEIGHBOR_NODES = 6
KNOWLEDGE_GRAPH_MAX_MENTIONS_PER_NEIGHBOR = 3
KNOWLEDGE_GRAPH_MAX_TOTAL_NEIGHBOR_MENTIONS = 12
# Presupuesto duro de la síntesis (entrada y salida).
# Los topes de ENTRADA son INDEPENDIENTES entre si: cada uno debe poder ser el
# primero en cortar, o el cap es decorativo. Con 8 registros x (240 + " […]") el
# maximo alcanzable era 1952 caracteres, por debajo del viejo tope de 2200: el cap
# de caracteres NUNCA cortaba (comprobado por mutacion). 1600 si corta antes que el
# de registros cuando los extractos llegan largos, y ademas estrecha el coste.
# Coherente con el tope de palabras: 380 palabras ≈ 4-5 caracteres c/u.
SYNTHESIS_MAX_EVIDENCE_RECORDS = 8
SYNTHESIS_MAX_EVIDENCE_CHARS = 1600
SYNTHESIS_MAX_EVIDENCE_WORDS = 380
SYNTHESIS_MAX_EXCERPT_CHARS = 240
SYNTHESIS_OUT_ANSWER_CHARS = 700
SYNTHESIS_OUT_ITEM_CHARS = 240
SYNTHESIS_OUT_LIST_ITEMS = 6

# Vocabulario de aristas del grafo (issue #22). UNA sola tabla define qué relaciones
# existen, entre qué tipos de entidad van y si son simétricas. Ningún llamador
# inventa tipos nuevos: `upsert_knowledge_edge` rechaza lo que no esté aquí.
#
#   relación             va de                     a                      simétrica  fuente de evidencia
#   co_mentioned:        cualquier nodo            cualquier nodo         sí         dos nodos en la misma conversación
#   has_role:            person                    concept                no         relationship_role de la consolidación
#   family_of:           person                    person                 no         parentesco declarado + mismo turno
#   located_at:          person                    place                  no         persona y lugar en el mismo turno
#   related_to_medical:  person                    medical                no         persona y tema médico en el mismo turno
#   interested_in:       concept/object            place/medical/routine/ no         gusto de la usuaria y contexto en el turno
#                        (un gusto)                concept/object
#
# Peso: monótono y topado a KNOWLEDGE_EDGE_MAX_WEIGHT; se escribe SIEMPRE con
# src_node_id < dst_node_id cuando la relación es simétrica, para que el UNIQUE
# (user_id, src_node_id, dst_node_id, relation_type) colapse de verdad (ver
# _migrate_knowledge_edges_unique). Las aristas nunca cruzan user_id.
_KNOWLEDGE_EDGE_RELATIONS: Dict[str, Dict[str, Any]] = {
    "co_mentioned": {"src": None, "dst": None, "symmetric": True},
    "has_role": {"src": ("person",), "dst": ("concept",), "symmetric": False},
    "family_of": {"src": ("person",), "dst": ("person",), "symmetric": False},
    "located_at": {"src": ("person",), "dst": ("place",), "symmetric": False},
    "related_to_medical": {"src": ("person",), "dst": ("medical",), "symmetric": False},
    "interested_in": {
        "src": ("concept", "object"),
        "dst": ("place", "medical", "routine", "concept", "object"),
        "symmetric": False,
    },
}

_SYMMETRIC_RELATION_TYPES = frozenset(
    name for name, rule in _KNOWLEDGE_EDGE_RELATIONS.items() if rule["symmetric"]
)

# DDL única para la tabla de aristas: la usan `ensure_schema_migrations` y el
# guard duro, así no pueden divergir entre sí. Debe coincidir con la sección
# 2.11.4 de backend/init/01_schema.sql.
_KNOWLEDGE_EDGES_DDL = """
            CREATE TABLE IF NOT EXISTS knowledge_edges (
                id VARCHAR(64) NOT NULL PRIMARY KEY,
                user_id VARCHAR(64) NOT NULL,
                src_node_id VARCHAR(64) NOT NULL,
                dst_node_id VARCHAR(64) NOT NULL,
                relation_type VARCHAR(60) NOT NULL,
                weight FLOAT NOT NULL DEFAULT 1.0,
                evidence_conversation_id VARCHAR(64) NULL DEFAULT NULL,
                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY uq_kedges_user_pair_rel (user_id, src_node_id, dst_node_id, relation_type),
                INDEX idx_kedges_user_src_weight (user_id, src_node_id, weight),
                INDEX idx_kedges_user_dst_weight (user_id, dst_node_id, weight),
                INDEX idx_kedges_evidence (user_id, evidence_conversation_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_es_0900_ai_ci;
        """


# Títulos y tratamientos que NO forman parte de la identidad de la entidad:
# "doña Carmen" y "Carmen" son la misma persona. Se normaliza en Python porque la
# collation de MySQL (utf8mb4_es_0900_ai_ci) solo iguala mayúsculas y acentos.
# Se listan SIN acentos porque _entity_canonical_key quita las marcas diacríticas
# antes de comparar (mismo criterio que la collation de MySQL).
_ENTITY_NAME_TITLE_TOKENS = frozenset({
    "dona", "don", "senor", "senora", "senorita", "sr", "sra", "srta",
    "na", "nano", "nana", "doctor", "doctora", "doc", "dotor",
    "licenciado", "licenciada", "lic", "profesor", "profesora", "prof", "profe",
    "ingeniero", "ingeniera", "ing",
})
# Ruido de transcripción al inicio/final: posesivos y artículos sueltos.
_ENTITY_NAME_NOISE_TOKENS = frozenset({
    "mi", "mis", "tu", "tus", "su", "sus", "el", "la", "los", "las", "un", "una",
    "este", "esta", "ese", "esa", "aquel", "aquella", "unos", "unas",
})
# Palabras de parentesco que convierten una coincidencia de turno en `family_of`.
_FAMILY_ROLE_TOKENS = frozenset({
    "hijo", "hija", "madre", "padre", "abuelo", "abuela", "nieto", "nieta",
    "esposo", "esposa", "marido", "mujer", "hermano", "hermana", "primo", "prima",
    "tio", "tia", "suegro", "suegra", "yerno", "nuera", "cunado", "cunada",
    "sobrino", "sobrina", "bisabuelo", "bisabuela", "padrino", "madrina",
})


def _col(row: Any, key: str, index: int = 0):
    """Lee una columna de fila dict (cursor dictionary=True) o tuple (cursor plano)."""
    if row is None:
        return None
    if isinstance(row, dict):
        return row.get(key)
    try:
        return row[index]
    except (IndexError, TypeError):
        return None


def _scalar(row: Any):
    """Primera columna de una fila de conteo, tolerante a cursor plano y dict."""
    return _col(row, "COUNT(*)", 0)


def _index_exists(cursor, table_name: str, index_name: str) -> bool:
    cursor.execute("""
        SELECT COUNT(*) FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s AND INDEX_NAME = %s
    """, (DB_NAME, table_name, index_name))
    row = cursor.fetchone()
    if row is None:
        return False
    return (_scalar(row) or 0) > 0


def _column_exists(cursor, table_name: str, column_name: str) -> bool:
    cursor.execute("""
        SELECT COUNT(*) FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s AND COLUMN_NAME = %s
    """, (DB_NAME, table_name, column_name))
    row = cursor.fetchone()
    if row is None:
        return False
    return (_scalar(row) or 0) > 0


def _migrate_knowledge_edges_unique(conn, cursor):
    """Issue #22: garantiza la tabla knowledge_edges y su UNIQUE de aristas.

    Mismo contrato que el guard de issue #20, aplicadas las mismas lecciones:
      * Crea la tabla si falta (no depende de que el bloque defensivo haya
        terminado: si el startup previo murió a mitad, el guard se auto-cura).
      * Idempotente: sale temprano si el UNIQUE ya existe.
      * Dedup ANTES de ADD UNIQUE KEY, para que la migración no pueda fallar
        contra filas duplicadas vivas.
      * Backfill de dirección: las aristas simétricas (co_mentioned) se guardan
        ordenando los ids de extremo, así (A,B) y (B,A) son literalmente la
        misma fila y el UNIQUE las colapsa.
      * Todo el dedup corre en una transacción: si algo falla se hace rollback
        y se reintenta desde un estado consistente.
    """
    cursor.execute(_KNOWLEDGE_EDGES_DDL)

    if _index_exists(cursor, "knowledge_edges", "uq_kedges_user_pair_rel"):
        return

    conn.start_transaction()
    try:
        # Backfill: normaliza el sentido de las aristas simétricas.
        for relation in sorted(_SYMMETRIC_RELATION_TYPES):
            cursor.execute("""
                SELECT id, user_id, src_node_id, dst_node_id
                FROM knowledge_edges
                WHERE relation_type = %s AND src_node_id > dst_node_id
            """, (relation,))
            for row in cursor.fetchall():
                edge_id = _col(row, "id", 0)
                edge_user = _col(row, "user_id", 1)
                edge_src = _col(row, "src_node_id", 2)
                edge_dst = _col(row, "dst_node_id", 3)
                cursor.execute(
                    "UPDATE knowledge_edges SET src_node_id = %s, dst_node_id = %s "
                    "WHERE id = %s AND user_id = %s",
                    (edge_dst, edge_src, edge_id, edge_user),
                )

        # Dedup: colapsa repeticiones de (user_id, src, dst, relation_type).
        cursor.execute("""
            SELECT user_id, src_node_id, dst_node_id, relation_type FROM knowledge_edges
            GROUP BY user_id, src_node_id, dst_node_id, relation_type HAVING COUNT(*) > 1
        """)
        groups = cursor.fetchall()
        for group in groups:
            g_user = _col(group, "user_id", 0)
            g_src = _col(group, "src_node_id", 1)
            g_dst = _col(group, "dst_node_id", 2)
            g_rel = _col(group, "relation_type", 3)
            cursor.execute("""
                SELECT id, weight, evidence_conversation_id FROM knowledge_edges
                WHERE user_id = %s AND src_node_id = %s AND dst_node_id = %s AND relation_type = %s
                ORDER BY created_at ASC, id ASC
            """, (g_user, g_src, g_dst, g_rel))
            rows = cursor.fetchall()
            if len(rows) < 2:
                continue
            keep_id = _col(rows[0], "id", 0)
            # El peso sobrevive acumulado (topado): deduplicar no borra evidencia
            # de recurrencia, solo la fila redundante.
            total_weight = 0.0
            evidence = None
            for r in rows:
                try:
                    total_weight += float(_col(r, "weight", 1) or 1.0)
                except (TypeError, ValueError):
                    total_weight += 1.0
                if evidence is None:
                    evidence = _col(r, "evidence_conversation_id", 2)
            drop_ids = [_col(r, "id", 0) for r in rows[1:]]
            placeholders = ", ".join(["%s"] * len(drop_ids))
            cursor.execute(
                "UPDATE knowledge_edges SET weight = %s, evidence_conversation_id = %s WHERE id = %s",
                (min(total_weight, KNOWLEDGE_EDGE_MAX_WEIGHT), evidence, keep_id),
            )
            cursor.execute(
                f"DELETE FROM knowledge_edges WHERE id IN ({placeholders})", drop_ids
            )
        conn.commit()
    except Exception:
        conn.rollback()
        raise

    cursor.execute(
        "ALTER TABLE knowledge_edges ADD UNIQUE KEY uq_kedges_user_pair_rel "
        "(user_id, src_node_id, dst_node_id, relation_type)"
    )
    print("[SchemaMigration] knowledge_edges: aristas normalizadas, duplicadas y clave UNIQUE (user_id, src_node_id, dst_node_id, relation_type) aplicada.")


def _entity_canonical_key(name: str) -> str:
    """Clave canónica de una entidad, alineada con la collation de MySQL.

    `utf8mb4_es_0900_ai_ci` ya compara ignorando mayúsculas y acentos, así que la
    normalización de Python NO pelea contra ella: replica ese comportamiento
    (casefold + quitar marcas diacríticas) y añade lo que la collation no hace:
      * quitar títulos y tratamientos ("doña", "señor", "sra.", "doctor"),
      * quitar ruido inicial (posesivos y artículos: "mi", "la", "el"),
      * quitar puntuación y espacios sobrantes (ruido de transcripción).
    NO decide identidades: "carmen gonzalez" y "carmen" comparten token inicial
    pero siguen siendo claves distintas; esa parte la resuelve _find_canonical_node.
    """
    if not name:
        return ""
    text = unicodedata.normalize("NFKD", str(name))
    text = "".join(ch for ch in text if not unicodedata.combining(ch))
    text = text.casefold()
    text = re.sub(r"[^\w\s]", " ", text, flags=re.UNICODE)
    tokens = [t for t in text.split() if t]

    while tokens and tokens[0] in _ENTITY_NAME_TITLE_TOKENS | _ENTITY_NAME_NOISE_TOKENS:
        tokens = tokens[1:]
    while tokens and tokens[-1] in _ENTITY_NAME_NOISE_TOKENS:
        tokens = tokens[:-1]
    return " ".join(tokens)


def _canonical_primary_token(key: str) -> str:
    """Primer token de una clave canónica (forma corta "carmen")."""
    parts = (key or "").split()
    return parts[0] if parts else ""


def _node_identity(row: Any) -> Dict[str, Any]:
    """Normaliza una fila de knowledge_nodes (dict o tuple) a un dict interno."""
    return {
        "id": _col(row, "id", 0),
        "name": _col(row, "name", 1),
        "entity_type": _col(row, "entity_type", 2),
        "canonical_key": _col(row, "canonical_key", 3),
        "metadata_json": _col(row, "metadata_json", 4),
        "mention_count": _col(row, "mention_count", 5) or 0,
        "created_at": _col(row, "created_at", 6),
    }


def _pick_survivor(nodes: List[Dict[str, Any]]) -> Dict[str, Any]:
    """Sobreviviente determinista de un grupo de nodos del mismo usuario.

    Orden: nombre más completo (más tokens) > más menciones > más antiguo > id.
    La preferencia por el nombre más completo mantiene "Carmen González" en vez
    de "Carmen"; los empates se resuelven sin depender del orden del motor.
    """
    def sort_key(node):
        tokens = len((node.get("canonical_key") or "").split())
        created = str(node.get("created_at") or "")
        return (-tokens, -int(node.get("mention_count") or 0), created, str(node.get("id") or ""))

    return sorted(nodes, key=sort_key)[0]


def _cluster_fragmented_nodes(rows: List[Dict[str, Any]]) -> List[List[str]]:
    """Agrupa nodos del MISMO usuario y entity_type que son la misma entidad.

    Reglas (conservadoras: ante ambigüedad no se fusiona):
      1. Igualdad de canonical_key -> mismo grupo (títulos/acentos/ruido ya
         normalizados por _entity_canonical_key).
      2. Forma corta: un nodo cuyo canonical_key es un solo token ("carmen") se
         fusiona con el nodo "carmen gonzalez" SOLO si hay exactamente una
         candidata; con dos ("Carmen González" y "Carmen Riquelme") la forma
         corta es ambigua y se deja sola. La misma reserva aplica en sentido
         inverso: una forma larga no absorbe al nodo corto si otra forma larga
         reclama ese mismo token (fusionar borraría a una persona).
      3. Nunca se agrupan entity_type distintos ni user_id distintos: es la
         condición que issue #20 ya garantizó para (user_id, name, entity_type).
    Devuelve listas de ids con longitud >= 2, ordenadas determinísticamente.
    """
    groups: Dict[Any, List[Dict[str, Any]]] = {}
    for row in rows:
        node = row if isinstance(row, dict) and "id" in row else _node_identity(row)
        if not node.get("id"):
            continue
        key = node.get("canonical_key") or _entity_canonical_key(node.get("name") or "")
        node["canonical_key"] = key
        groups.setdefault((node.get("user_id"), node.get("entity_type"), key), []).append(node)

    merged: Dict[str, str] = {}  # node_id -> cluster root id

    def root_of(node_id: str) -> str:
        seen = node_id
        while merged.get(seen, seen) != seen:
            seen = merged[seen]
        return seen

    def union(a_id: str, b_id: str):
        ra, rb = root_of(a_id), root_of(b_id)
        if ra != rb:
            # El root más informativo gana como raíz del clúster (determinista).
            first, second = sorted([ra, rb])
            merged[first] = second

    keys_by_owner: Dict[Any, Dict[str, List[str]]] = {}
    for (user_id, entity_type, key), nodes in groups.items():
        if not key:
            continue
        for node in nodes:
            merged.setdefault(node["id"], node["id"])
        keys_by_owner.setdefault((user_id, entity_type), {}).setdefault(key, [])
        keys_by_owner[(user_id, entity_type)][key].extend(n["id"] for n in nodes)

    for (user_id, entity_type), by_key in keys_by_owner.items():
        # Cuántas formas largas compiten por cada token corto: si son dos ("Carmen
        # González" y "Carmen Riquelme"), el nodo "Carmen" es AMBIGUO y fusionarlo
        # borraría a una persona. Es preferible dejar un nodo duplicado.
        competing_long_forms: Dict[str, int] = {}
        for key in by_key:
            if " " in key:
                head = _canonical_primary_token(key)
                if head:
                    competing_long_forms[head] = competing_long_forms.get(head, 0) + 1

        for key, ids in by_key.items():
            # Regla 1: idéntica clave canónica == idéntica entidad. "Carmen" y
            # "Doña Carmen" comparten clave y DEBEN agruparse siempre.
            for other_id in ids[1:]:
                union(ids[0], other_id)

            token = _canonical_primary_token(key)
            if not token:
                continue
            if " " in key:
                # forma larga -> absorbe al nodo del token corto SOLO si es la única
                # forma larga que lo reclama.
                if token in by_key and competing_long_forms.get(token, 0) == 1:
                    for a_id in ids:
                        for b_id in by_key[token]:
                            union(a_id, b_id)
            else:
                # forma corta -> solo si hay UNA única forma larga posible
                long_keys = [k for k in by_key if k != key and _canonical_primary_token(k) == key]
                if len(long_keys) == 1:
                    for a_id in ids:
                        for b_id in by_key[long_keys[0]]:
                            union(a_id, b_id)

    clusters: Dict[str, List[str]] = {}
    for node_id in merged:
        clusters.setdefault(root_of(node_id), []).append(node_id)
    return sorted(
        (sorted(ids) for ids in clusters.values() if len(ids) > 1),
        key=lambda ids: ids[0],
    )


def merge_knowledge_nodes(cursor, user_id: str, survivor_id: str, loser_id: str) -> bool:
    """Fusiona un nodo duplicado/alias en su nodo canónico, sin perder evidencia.

    Garantías duras (issue #22):
      * ambos nodos deben existir y pertenecer a `user_id`: un merge entre
        usuarios distintos es imposible, no "falla hacia adelante".
      * `entity_type` distinto NUNCA se fusiona (persona vs lugar siguen siendo
        entidades distintas, como fijó issue #20).
      * los punteros `knowledge_node_mentions` se REAPUNTAN al sobreviviente.
      * las aristas `knowledge_edges` se reapuntan; si el sobreviviente ya tenía
        esa misma relación, el peso se acumula topado y la fila redundante se
        borra (jamás se duplica), manteniendo el UNIQUE intacto.
      * `metadata_json` se UNE con `_merge_metadata_json` (no se descarta) y el
        nombre del nodo fusionado queda registrado como alias del sobreviviente.
    No hace commit: lo llama la migración (transaccional) o un handler.
    """
    if not survivor_id or not loser_id or survivor_id == loser_id:
        return False

    cursor.execute("""
        SELECT id, name, entity_type, canonical_key, metadata_json, mention_count, created_at
        FROM knowledge_nodes
        WHERE user_id = %s AND id IN (%s, %s)
    """, (user_id, survivor_id, loser_id))
    loaded = {}
    for row in cursor.fetchall():
        node = _node_identity(row)
        node["user_id"] = user_id
        loaded[node["id"]] = node

    survivor = loaded.get(survivor_id)
    loser = loaded.get(loser_id)
    if not survivor or not loser:
        return False
    if (survivor.get("entity_type") or "") != (loser.get("entity_type") or ""):
        return False

    # 1. Reapuntar punteros de mención al sobreviviente (solo del mismo usuario).
    cursor.execute(
        "UPDATE knowledge_node_mentions SET node_id = %s WHERE user_id = %s AND node_id = %s",
        (survivor_id, user_id, loser_id),
    )

    # 2. Reapuntar aristas; colapsar contra la arista equivalente si ya existe.
    cursor.execute("""
        SELECT id, src_node_id, dst_node_id, relation_type, weight, evidence_conversation_id
        FROM knowledge_edges
        WHERE user_id = %s AND (src_node_id = %s OR dst_node_id = %s)
        ORDER BY id ASC
    """, (user_id, loser_id, loser_id))
    for edge in cursor.fetchall():
        edge_id = _col(edge, "id", 0)
        relation = _col(edge, "relation_type", 3)
        try:
            edge_weight = float(_col(edge, "weight", 4) or 1.0)
        except (TypeError, ValueError):
            edge_weight = 1.0
        evidence = _col(edge, "evidence_conversation_id", 5)
        new_src = survivor_id if _col(edge, "src_node_id", 1) == loser_id else _col(edge, "src_node_id", 1)
        new_dst = survivor_id if _col(edge, "dst_node_id", 2) == loser_id else _col(edge, "dst_node_id", 2)

        if relation in _SYMMETRIC_RELATION_TYPES and new_src and new_dst and new_src > new_dst:
            new_src, new_dst = new_dst, new_src

        if new_src == new_dst:
            # Bucle propio tras el merge: no representa ninguna relación.
            cursor.execute("DELETE FROM knowledge_edges WHERE id = %s AND user_id = %s", (edge_id, user_id))
            continue

        cursor.execute("""
            INSERT INTO knowledge_edges (id, user_id, src_node_id, dst_node_id, relation_type, weight, evidence_conversation_id)
            VALUES (%s, %s, %s, %s, %s, %s, %s)
            ON DUPLICATE KEY UPDATE
                weight = LEAST(weight + VALUES(weight), %s),
                evidence_conversation_id = COALESCE(evidence_conversation_id, VALUES(evidence_conversation_id))
        """, (
            f"kedge_{uuid.uuid4().hex[:12]}", user_id, new_src, new_dst, relation,
            min(edge_weight, KNOWLEDGE_EDGE_MAX_WEIGHT), evidence, KNOWLEDGE_EDGE_MAX_WEIGHT,
        ))
        cursor.execute("DELETE FROM knowledge_edges WHERE id = %s AND user_id = %s", (edge_id, user_id))

    # 3. Unión de metadata (nunca se descarta evidencia) + alias del nombre fusionado.
    merged_meta = _merge_metadata_json(survivor.get("metadata_json"), loser.get("metadata_json"))
    loser_name = (loser.get("name") or "").strip()
    survivor_name = (survivor.get("name") or "").strip()
    if loser_name and loser_name != survivor_name:
        survivor_aliases = parse_json_col(survivor.get("metadata_json"), {}) or {}
        known = survivor_aliases.get("aliases") if isinstance(survivor_aliases, dict) else None
        if not isinstance(known, list) or loser_name not in known:
            merged_meta = _merge_metadata_json(
                merged_meta, json.dumps({"aliases": [loser_name]}, ensure_ascii=False)
            )

    total_mentions = int(survivor.get("mention_count") or 0) + int(loser.get("mention_count") or 0)
    survivor_key = survivor.get("canonical_key") or _entity_canonical_key(survivor_name)
    cursor.execute(
        "UPDATE knowledge_nodes SET mention_count = %s, metadata_json = %s, canonical_key = %s WHERE id = %s AND user_id = %s",
        (total_mentions, merged_meta, survivor_key, survivor_id, user_id),
    )
    cursor.execute("DELETE FROM knowledge_nodes WHERE id = %s AND user_id = %s", (loser_id, user_id))
    return True


def _migrate_knowledge_node_canonical_keys(conn, cursor):
    """Issue #22: columna canonical_key, backfill y fusión de entidades fragmentadas.

    Fuera del bloque defensivo y con reintento acotado (lección de #20): si la
    resolución de entidades se traga un error, los nodos siguen fragmentados y
    el grafo se construye sobre ids duplicados.
    """
    if not _column_exists(cursor, "knowledge_nodes", "canonical_key"):
        cursor.execute(
            "ALTER TABLE knowledge_nodes ADD COLUMN canonical_key VARCHAR(160) NULL DEFAULT NULL AFTER entity_type"
        )
        print("[SchemaMigration] knowledge_nodes: columna 'canonical_key' creada (issue #22).")

    if not _index_exists(cursor, "knowledge_nodes", "idx_knodes_user_canon"):
        cursor.execute(
            "ALTER TABLE knowledge_nodes ADD INDEX idx_knodes_user_canon (user_id, entity_type, canonical_key)"
        )

    conn.start_transaction()
    try:
        cursor.execute("""
            SELECT id, user_id, name, entity_type, canonical_key, metadata_json, mention_count, created_at
            FROM knowledge_nodes
            ORDER BY user_id ASC, entity_type ASC, created_at ASC, id ASC
        """)
        nodes = []
        for row in cursor.fetchall():
            node = _node_identity(row)
            node["user_id"] = _col(row, "user_id", 1)
            nodes.append(node)

        # Backfill de la clave canónica (idempotente: recalcula el mismo valor).
        for node in nodes:
            if node.get("canonical_key"):
                continue
            key = _entity_canonical_key(node.get("name") or "")
            if not key:
                continue
            cursor.execute(
                "UPDATE knowledge_nodes SET canonical_key = %s WHERE id = %s AND user_id = %s",
                (key, node["id"], node["user_id"]),
            )
            node["canonical_key"] = key

        # Fusiona los fragmentos de la misma entidad (alias, títulos, forma corta).
        for cluster in _cluster_fragmented_nodes(nodes):
            survivors = [n for n in nodes if n["id"] in cluster]
            if len(survivors) < 2:
                continue
            survivor = _pick_survivor(survivors)
            for node in survivors:
                if node["id"] == survivor["id"]:
                    continue
                merge_knowledge_nodes(cursor, node["user_id"], survivor["id"], node["id"])
        conn.commit()
    except Exception:
        conn.rollback()
        raise


def _run_unique_guard(migrate_fn, label: str, max_attempts: int = 3, retry_delay: float = 1.0):
    """Aplica una migración estructural con reintento acotado y fallo ruidoso.

    Issue #20 hardening (reutilizado en #22): la migración que impone la clave
    UNIQUE no puede quedar dentro de un try/except que trague el fallo; si no se
    aplica, la restricción NO existe. Cada intento fallido se registra a nivel
    ERROR con traceback y, agotado el presupuesto, se lanza: el arranque es fatal
    en vez de silencioso. `migrate_fn` es idempotente y transaccional, así que
    reintentar es seguro.
    """
    last_err = None
    for attempt in range(1, max_attempts + 1):
        conn = None
        try:
            conn = get_db_connection()
            cursor = conn.cursor()
            migrate_fn(conn, cursor)
            cursor.close()
            conn.close()
            return
        except Exception as err:
            last_err = err
            logger.error(
                "[SchemaMigration] %s guard failed (attempt %d/%d): %s",
                label, attempt, max_attempts, err, exc_info=True,
            )
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass
            if attempt < max_attempts:
                time.sleep(retry_delay)
    raise RuntimeError(
        f"{label} could not be applied after {max_attempts} attempts; "
        "refusing to start without the graph constraint."
    ) from last_err


def _ensure_knowledge_edges_unique_guard(max_attempts: int = 3, retry_delay: float = 1.0):
    """Guard duro de knowledge_edges: la tabla y su UNIQUE deben existir."""
    _run_unique_guard(_migrate_knowledge_edges_unique, "knowledge_edges UNIQUE", max_attempts, retry_delay)


def _ensure_knowledge_node_canonical_guard(max_attempts: int = 3, retry_delay: float = 1.0):
    """Guard duro de la resolución de entidades (canonical_key + merges)."""
    _run_unique_guard(_migrate_knowledge_node_canonical_keys, "knowledge_nodes canonical_key", max_attempts, retry_delay)


# -----------------------------------------------------------------------------
# Rutinas: ventana esperada, hechos de sorpresa y confianza por cumplimiento
# (ADR-0058, issue #25 unidad 1)
# -----------------------------------------------------------------------------
# Que cambia frente al bloque 8 de `analyze_and_consolidate_conversation`.
#
# ANTES: si la conversación mencionaba la rutina y contenia un literal de queja
# (la lista de `_ROUTINE_DECLARED_IMPEDIMENT_TERMS`) se insertaba una fila en
# `routine_anomalies` con solo prosa; si no, `confidence_score += 0.03` y
# `last_observed_at = CURRENT_TIMESTAMP`. Nadie predijo nada y nada se comparo con
# lo ocurrido: era un detector de sentimiento con nombre de modelo del mundo, y el
# puntito premiaba HABLAR del habito, no tenerlo. Una rutina jamás cumplida pero
# muy nombrada podia quedar en 1.0.
#
# AHORA: de cada rutina activa se deriva una VENTANA ESPERADA (`typical_time_str`
# si existe; si no, `time_anchor` + `frequency_rule`). Cada ocurrencia declarada
# entra al historial `routine_observations`. Al CERRAR la ventana se emite un
# hecho distinguible:
#   compliance   - hubo evidencia dentro de la ventana
#   shift        - hubo evidencia en el ciclo, pero fuera de la ventana
#   miss         - la ventana cerro sin evidencia y había historial previo
#   no_evidence  - arranque en frío: no se puede afirmar ninguna de las dos
# `confidence_score` pasa a ser la tasa de cumplimiento sobre los hechos mas
# recientes: BAJA por omisión y SUBE por cumplimiento. Mencionar no mueve nada.
#
# Coste: CERO llamadas LLM nuevas y CERO llamadas de red. Es aritmética
# determinista sobre filas que ya viven en MySQL (ADR-0058 seccion 4). Ninguna
# funcion de este bloque produce una frase para locutar: "los sensores emiten
# hechos, no frases" (AGENTS.md). La redaccion sigue siendo del modelo frontal,
# que recibe `routinesAnalyzed`/`anomaliesDetected` como payload estructurado.
#
# HUECOS CONOCIDOS, declarados en voz alta y no disimulados (ADR-0058 "Huecos"):
#   1. El cumplimiento se DECLARA en la conversación, no se sensa. Fifo no sabe si
#      la pastilla se tomo: sabe que el usuario lo dijo. El error de predcripcion
#      hereda ese sesgo y nunca debe presentarse como medición objetiva. Un usuario
#      que deja de hablar de un habito que SI cumple acumula omisiones falsas.
#   2. `after_meals` necesita la comida registrada para anclar la franja. No hay
#      tabla de comidas en este camino, así que la expectativa degrada a la franja
#      fija del ancla (`_ROUTINE_MEAL_BANDS`) y la omisión es menos fiable.
#   3. `observed_at` es el momento del upload, no el del hecho: una conversación
#      subida al día siguiente desplaza su observación 24 h (y puede convertir un
#      cumplimiento en desplazamiento).
#   4. El borrado remoto de conversaciones no existe (ADR-0049) y este historial
#      amplia esa superficie. `routine_observations` cuelga de la rutina con
#      ON DELETE CASCADE para que borrar la rutina borre su historial en MySQL.
#   5. La evaluación corre cuando sube una conversación; no hay programador nuevo
#      (ADR-0057). Si el usuario no habla en días, las ventanas se evalúan todas
#      juntas en el siguiente upload. Los hechos son los mismos; solo llegan tarde.

# Franjas horarias de cada ancla declarada. `night` cruza medianoche a proposito:
# la envoltura es un caso de prueba (test_night_anchor_window_wraps_midnight), no
# un descuido. Son la incertidumbre DECLARADA del dato: si no hay hora tipica,
# Fifo no puede exigir mas precision que la franja.
_ROUTINE_ANCHOR_WINDOWS: Dict[str, Any] = {
    "morning":   ((6, 0), (11, 0)),
    "noon":      ((11, 0), (15, 0)),
    "afternoon": ((15, 0), (19, 0)),
    "evening":   ((19, 0), (22, 0)),
    "night":     ((22, 0), (6, 0)),
}

# Franjas degradadas para `after_meals` (hueco 2 de la lista de arriba): se anclan
# a la franja del ancla correspondiente porque no hay comida registrada en BD.
_ROUTINE_MEAL_BANDS: Dict[str, Any] = {
    "morning":   ((7, 30), (11, 0)),
    "noon":      ((13, 0), (16, 30)),
    "afternoon": ((13, 0), (16, 30)),
    "evening":   ((20, 0), (23, 0)),
    "night":     ((20, 0), (23, 0)),
}

_ROUTINE_DEFAULT_ANCHOR = "morning"
_ROUTINE_DEFAULT_FREQUENCY = "daily"
# Tolerancia alrededor de `typical_time_str`: dentro = cumplimiento, fuera del
# ciclo = nada, en el ciclo pero fuera de la ventana = desplazamiento.
_ROUTINE_WINDOW_TOLERANCE_MINUTES = 60
# Días hacia atras que se evalúan por request. Acotado para que el coste sea
# constante y no dependa de cuanto lleve sin hablarse de la rutina.
_ROUTINE_LOOKBACK_DAYS = 21
# Hechos evaluados mas recientes que entran a la tasa de cumplimiento. Ventana
# finita a proposito: una racha nueva puede recuperar una degradacion vieja.
_ROUTINE_CONFIDENCE_FACTS = 12
# Prior del estimador (4 aciertos, 1 falta): con historial vacío da exactamente el
# DEFAULT 0.8 de `user_daily_routines.confidence_score` y converge a la tasa
# empirica a medida que llegan hechos.
_ROUTINE_PRIOR_SUCCESSES = 4.0
_ROUTINE_PRIOR_FAILURES = 1.0
# Punto que aporta cada hecho a la tasa. `no_evidence` y `pending` NO están: una
# ventana que no se pudo evaluar no vota en ninguna direccion.
_ROUTINE_FACT_POINTS: Dict[str, float] = {
    "compliance": 1.0,
    "shift": 0.5,
    "miss": 0.0,
}
_ROUTINE_ANOMALY_FACT_KINDS = ("miss", "shift")
# Severidad determinista segun la racha de omisiones del mismo ciclo seguido.
_ROUTINE_ANOMALY_SEVERITY = {1: "medium", 2: "medium", 3: "high"}
_ROUTINE_ANOMALY_SHIFT_SEVERITY = "low"

# Literales de queja. SON EVIDENCIA DECLARADA, NO VEREDICTO (ADR-0058 seccion 1:
# "mencionar no es hacer"). Se guardan como bandera en la observación para que el
# modelo frontal sepa que la persona lo dijo; NINGUNA decision de cumplimiento,
# omisión, anomalía o confianza los lee. `KeywordDetectorRemovalTest` falla si se
# reintroducen como veredicto: los literales solo pueden aparecer en esta lista y
# en la funcion que los devuelve como dato.
_ROUTINE_DECLARED_IMPEDIMENT_TERMS = (
    "no pude", "no alcancé", "se me olvidó", "me dolió", "dolor",
    "mareada", "mareado", "cansada", "cansado", "malestar", "no salí",
)

# DDL única de `routine_observations` (issue #25). La consumen
# `ensure_schema_migrations` y debe coincidir con la seccion 2.13.1 de
# backend/init/01_schema.sql. Issue #22 dejo esta misma tabla declarada dos veces
# (:409 y :1022) en Python; aquí hay UN solo literal de CREATE y
# `RoutinePredictionTest` lo comprueba, junto con el contrato de columnas
# contra el archivo de schema.
_ROUTINE_OBSERVATIONS_DDL = """
            CREATE TABLE IF NOT EXISTS routine_observations (
                id VARCHAR(64) NOT NULL PRIMARY KEY,
                user_id VARCHAR(64) NOT NULL,
                routine_id VARCHAR(64) NOT NULL,
                observed_at DATETIME NOT NULL,
                source_conversation_id VARCHAR(64) NULL DEFAULT NULL,
                evidence VARCHAR(32) NOT NULL DEFAULT 'declared_in_conversation',
                fact_kind VARCHAR(20) NULL DEFAULT NULL,
                expected_window_start DATETIME NULL DEFAULT NULL,
                expected_window_end DATETIME NULL DEFAULT NULL,
                overflow_minutes INT NULL DEFAULT NULL,
                declared_impediment TINYINT(1) NOT NULL DEFAULT 0,
                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                UNIQUE KEY uq_routine_obs_conv (routine_id, source_conversation_id),
                INDEX idx_routine_obs_routine_time (routine_id, observed_at),
                INDEX idx_routine_obs_user (user_id),
                CONSTRAINT fk_routine_obs_user FOREIGN KEY (user_id) REFERENCES users(id)
                    ON DELETE CASCADE ON UPDATE CASCADE,
                CONSTRAINT fk_routine_obs_routine FOREIGN KEY (routine_id) REFERENCES user_daily_routines(id)
                    ON DELETE CASCADE ON UPDATE CASCADE
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_es_0900_ai_ci;
        """

# Columnas de expectativa que `routine_anomalies` necesita para que una anomalía
# sea REFUTABLE. Con solo `anomaly_description` (prosa) no se puede distinguir
# "no ocurrio" de "no lo supe registrar": ADR-0058 seccion 1.
_ROUTINE_ANOMALY_COLUMNS: Dict[str, str] = {
    "fact_kind": "VARCHAR(20) NULL DEFAULT NULL",
    "expected_start_at": "DATETIME NULL DEFAULT NULL",
    "expected_end_at": "DATETIME NULL DEFAULT NULL",
    "expected_cycle_start_at": "DATETIME NULL DEFAULT NULL",
    "expected_cycle_end_at": "DATETIME NULL DEFAULT NULL",
    "observed_at": "DATETIME NULL DEFAULT NULL",
    "overflow_minutes": "INT NULL DEFAULT NULL",
    "omission_streak": "INT NULL DEFAULT NULL",
}
_ROUTINE_ANOMALY_UNIQUE_KEY = "uq_anomaly_routine_fact (routine_id, fact_kind, expected_start_at)"


def _routine_now() -> datetime.datetime:
    """Costura de reloj del camino de rutinas: la UNICA lectura de hora.

    Las funciones de predicción no leen el reloj (ADR-0058 pide que la ventana y
    el error de predicción sean puros); reciben la referencia como argumento. El
    único que la obtiene es este seam, facil de congelar en los tests.
    """
    return datetime.datetime.now()


def _routine_norm_text(value: Any) -> str:
    """Normalizacion case/acentos-insensible, alineada con la collation de MySQL.

    `utf8mb4_es_0900_ai_ci` es sensible a MAYUSCULAS Y ACENTOS por igual, o sea
    "presion" == "presión". Python replica ese criterio a proposito (mismo
    fundamento que `_entity_canonical_key`): un test que exija distinguir acentos
    pasaría en pytest y mentiría contra produccion. No se puede usar aquí
    `unicodedata` en modo NFC-comparacion: se quitan las marcas diacriticas.
    """
    if not value:
        return ""
    text = unicodedata.normalize("NFKD", str(value))
    text = "".join(ch for ch in text if not unicodedata.combining(ch))
    text = text.casefold()
    return " ".join(re.sub(r"[^\w\s]", " ", text, flags=re.UNICODE).split())


def _routine_as_naive_datetime(value: Any) -> Optional[datetime.datetime]:
    """Convierte datetime/date/str de MySQL a datetime naive, o None.

    Las columnas son DATETIME/TIMESTAMP y el driver devuelve `datetime`, pero las
    rutas `CAST(... AS CHAR)` y los fixtures de test entregan texto. Se quita el
    `tzinfo` porque las ventanas se calculan en la hora local del servidor, que es
    la misma base que usan las columnas TIMESTAMP.
    """
    if value is None:
        return None
    if isinstance(value, datetime.datetime):
        if value.tzinfo is not None:
            value = value.replace(tzinfo=None)
        return value
    if isinstance(value, datetime.date):
        return datetime.datetime(value.year, value.month, value.day)
    text = str(value).strip()
    if not text:
        return None
    text = text.replace("T", " ")
    if text.endswith("Z"):
        text = text[:-1]
    for fmt in ("%Y-%m-%d %H:%M:%S.%f", "%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
        try:
            return datetime.datetime.strptime(text[:26], fmt)
        except ValueError:
            continue
    return None


def _routine_observed_at_values(observations: Any) -> List[datetime.datetime]:
    """Observaciones (datetime | str | fila) ordenadas ascendente, sin duplicados."""
    moments = []
    for item in observations or []:
        if isinstance(item, dict):
            value = _routine_as_naive_datetime(item.get("observed_at") or item.get("observedAt"))
        elif isinstance(item, (list, tuple)) and item:
            value = _routine_as_naive_datetime(item[0])
        else:
            value = _routine_as_naive_datetime(item)
        if value is not None:
            moments.append(value)
    return sorted(set(moments))


def routine_time_of_day(value: Any) -> Optional[datetime.timedelta]:
    """Desplazamiento desde medianoche de "08:30", "8.30", "0830", "8 pm", "8:30 hrs".

    None si no hay hora interpretable (el dato degrada a la franja del ancla).
    No adivina: "temprano" o "despues de almorzar" devuelven None a proposito.
    """
    if value is None:
        return None
    text = str(value).strip().lower()
    if not text:
        return None
    match = re.search(r"(\d{1,2})\s*(?:[:.h]|\s)?\s*(\d{1,2})?", text)
    if not match:
        return None
    hour = int(match.group(1))
    minutes = int(match.group(2) or 0)
    meridiem = re.search(r"(a\.?\s*m\.?|p\.?\s*m\.?)", text)
    if meridiem:
        tag = meridiem.group(1).replace(".", "").replace(" ", "")
        if tag == "pm" and hour != 12:
            hour += 12
        elif tag == "am" and hour == 12:
            hour = 0
    if hour > 23 or minutes > 59:
        return None
    return datetime.timedelta(hours=hour, minutes=minutes)


def routine_frequency_rule(routine: Dict[str, Any]) -> str:
    """Regla de frecuencia normalizada. Un valor no reconocido se trata como
    `daily` (el DEFAULT del schema) y NO como "nunca": una rutina declarada con una
    regla que Fifo no entiende sigue siendo una rutina declarada."""
    raw = _routine_norm_text((routine or {}).get("frequency_rule"))
    if raw in ("daily", "weekdays", "weekly", "after_meals"):
        return raw
    return _ROUTINE_DEFAULT_FREQUENCY


def routine_anchor(routine: Dict[str, Any]) -> str:
    raw = _routine_norm_text((routine or {}).get("time_anchor"))
    return raw if raw in _ROUTINE_ANCHOR_WINDOWS else _ROUTINE_DEFAULT_ANCHOR


def routine_weekly_weekday(routine: Dict[str, Any], observations: Any,
                           reference_time: datetime.datetime) -> int:
    """Dia de la semana objetivo de una rutina `weekly`.

    Se fija con la PRIMERA observación (es inmutable: una ocurrencia nueva no puede
    reescribir las ventanas históricas y cambiar retroactivamente la tasa de
    cumplimiento). Sin historial se usa `created_at`, luego `last_observed_at` y,
    si tampoco existe, el día de la referencia.
    """
    moments = _routine_observed_at_values(observations)
    if moments:
        return moments[0].weekday()
    for key in ("created_at", "last_observed_at"):
        value = _routine_as_naive_datetime((routine or {}).get(key))
        if value is not None:
            return value.weekday()
    return reference_time.weekday()


def routine_is_expected_on(routine: Dict[str, Any], day: datetime.date, *,
                           frequency_rule: Optional[str] = None,
                           weekly_weekday: Optional[int] = None) -> bool:
    """Si la regla de frecuencia espera la rutina el día `day` (puro: sin reloj)."""
    rule = frequency_rule or routine_frequency_rule(routine)
    if rule == "weekdays":
        return day.weekday() < 5
    if rule == "weekly":
        target = day.weekday() if weekly_weekday is None else weekly_weekday
        return day.weekday() == target
    # daily y after_meals: todos los días.
    return True


def routine_window_for_day(routine: Dict[str, Any], day: datetime.date) -> Optional[Tuple[datetime.datetime, datetime.datetime]]:
    """Ventana esperada de `routine` el día `day`, o None si no aplica.

    `typical_time_str` manda: la ventana es [hora - tolerancia, hora + tolerancia].
    Sin hora tipica se usa la franja del ancla, y para `after_meals` la franja de
    comida degradada. Una franja que termina despues de medianoche (`night`)
    envuelve al día siguiente: el invariante es end > start, siempre.
    """
    if day is None:
        return None
    base = datetime.datetime(day.year, day.month, day.day)
    offset = routine_time_of_day((routine or {}).get("typical_time_str"))
    if offset is not None:
        tolerance = datetime.timedelta(minutes=_ROUTINE_WINDOW_TOLERANCE_MINUTES)
        centre = base + offset
        return (centre - tolerance, centre + tolerance)
    rule = routine_frequency_rule(routine)
    bands = _ROUTINE_MEAL_BANDS if rule == "after_meals" else _ROUTINE_ANCHOR_WINDOWS
    band = bands.get(routine_anchor(routine))
    if band is None:
        return None
    (h1, m1), (h2, m2) = band
    start = base + datetime.timedelta(hours=h1, minutes=m1)
    end = base + datetime.timedelta(hours=h2, minutes=m2)
    if end <= start:
        end += datetime.timedelta(days=1)
    return (start, end)


def routine_cycle_for_window(routine: Dict[str, Any], window: Tuple[datetime.datetime, datetime.datetime], *,
                             frequency_rule: Optional[str] = None) -> Tuple[datetime.datetime, datetime.datetime]:
    """Franja del ciclo en la que la rutina debia ocurrir.

    `weekly` da la semana ISO completa; el resto, el día natural de la ventana.
    El desplazamiento SOLO se afirma si hubo evidencia dentro del ciclo: fuera de
    el ciclo no hay desplazamiento, hay ausencia (y la ausencia no es evidencia).
    """
    rule = frequency_rule or routine_frequency_rule(routine)
    day = datetime.datetime(window[0].year, window[0].month, window[0].day)
    if rule == "weekly":
        monday = day - datetime.timedelta(days=day.weekday())
        return (monday, monday + datetime.timedelta(days=7))
    return (day, day + datetime.timedelta(days=1))


def routine_expectation_exists_for(routine: Dict[str, Any],
                                   window: Tuple[datetime.datetime, datetime.datetime]) -> bool:
    """Si la ventana corresponde a una expectativa que ya estaba declarada.

    Una rutina creada el martes a las 10:00 no tenia expectativa para la ventana del
    martes a las 07:30: ni cumplimiento afirmable, ni omisión, ni desplazamiento.
    La regla vive en `routine_window_fact`, que la aplica antes de cualquier
    veredicto que no sea evidencia positiva.
    """
    created_at = _routine_as_naive_datetime((routine or {}).get("created_at"))
    return created_at is None or window[0] >= created_at


def routine_miss_is_admissible(routine: Dict[str, Any], window: Tuple[datetime.datetime, datetime.datetime], *,
                               first_observed_at: Optional[datetime.datetime]) -> Tuple[bool, str]:
    """Guard de arranque en frío: cuando NO se puede afirmar una omisión.

    Una omisión es la afirmación mas fuerte de este camino y su evidencia es la
    ausencia de evidencia, que es justo lo que el sistema no puede observar. Solo es
    admisible si antes de que cerrara la ventana ya había AL MENOS una observación de
    esa rutina (Fifo suele oirla). Si no, el hecho es `no_evidence` y no vota: ni
    sube, ni baja, ni genera anomalía. La otra cara del arranque en frío (la ventana
    anterior a `created_at`) la cubre `routine_expectation_exists_for`.
    """
    if first_observed_at is None:
        return (False, "cold_start_no_history")
    if first_observed_at >= window[1]:
        return (False, "cold_start_no_history")
    return (True, "")


def _routine_window_shift_minutes(window: Tuple[datetime.datetime, datetime.datetime],
                                  moment: datetime.datetime) -> int:
    """Minutos de desbordamiento de una observación respecto de su ventana."""
    if moment < window[0]:
        return int((window[0] - moment).total_seconds() // 60)
    if moment >= window[1]:
        return int((moment - window[1]).total_seconds() // 60)
    return 0


def routine_window_fact(routine: Dict[str, Any], window: Tuple[datetime.datetime, datetime.datetime],
                        observations: Any, reference_time: datetime.datetime, *,
                        frequency_rule: Optional[str] = None,
                        first_observed_at: Optional[datetime.datetime] = "unset") -> Dict[str, Any]:
    """Hecho de sorpresa de UNA ventana cerrada. Puro: la referencia entra dada.

    Devuelve dict con `kind` en {compliance, shift, miss, no_evidence, pending} y
    la expectativa que lo origino, para que el hecho sea refutable.
    """
    moments = _routine_observed_at_values(observations)
    if first_observed_at == "unset":
        first_observed_at = moments[0] if moments else None
    cycle = routine_cycle_for_window(routine, window, frequency_rule=frequency_rule)
    fact = {
        "routine_id": (routine or {}).get("id"),
        "kind": "pending",
        "window_start": window[0],
        "window_end": window[1],
        "cycle_start": cycle[0],
        "cycle_end": cycle[1],
        "observed_at": None,
        "overflow_minutes": 0,
        "reason": "",
        "expected_time": (routine or {}).get("typical_time_str"),
        "anchor": routine_anchor(routine),
        "frequency_rule": frequency_rule or routine_frequency_rule(routine),
    }

    if window[1] > reference_time:
        # La ventana sigue abierta: todavia no hay nada que comparar. Emitir un
        # hecho aquí sería contar como omisión algo que aun puede ocurrir.
        fact["kind"] = "pending"
        fact["reason"] = "window_still_open"
        return fact

    inside = [m for m in moments if window[0] <= m < window[1]]
    if inside:
        fact["kind"] = "compliance"
        fact["observed_at"] = min(inside)
        return fact

    # Si la ventana abrio antes de que la rutina fuera declarada, no había
    # expectativa que satisfacer NI que romper: no se afirma ni desplazamiento ni
    # omisión. El cumplimiento si se acepta: hay evidencia positiva dentro.
    if not routine_expectation_exists_for(routine, window):
        fact["kind"] = "no_evidence"
        fact["reason"] = "routine_not_declared_yet"
        return fact

    in_cycle = [m for m in moments if cycle[0] <= m < cycle[1]]
    if in_cycle:
        nearest = min(in_cycle, key=lambda m: _routine_window_shift_minutes(window, m))
        fact["kind"] = "shift"
        fact["observed_at"] = nearest
        fact["overflow_minutes"] = _routine_window_shift_minutes(window, nearest)
        return fact

    admissible, why = routine_miss_is_admissible(routine, window, first_observed_at=first_observed_at)
    if not admissible:
        # Arranque en frío: se reporta la ausencia de evidencia, jamás una
        # omisión falsa (requisito duro de issue #25).
        fact["kind"] = "no_evidence"
        fact["reason"] = why
        return fact

    fact["kind"] = "miss"
    fact["overflow_minutes"] = _routine_window_shift_minutes(window, reference_time)
    fact["reason"] = "window_closed_without_evidence"
    return fact


def routine_closed_windows(routine: Dict[str, Any], reference_time: datetime.datetime, *,
                           lookback_days: int = _ROUTINE_LOOKBACK_DAYS,
                           weekly_weekday: Optional[int] = None,
                           frequency_rule: Optional[str] = None) -> List[Tuple[datetime.datetime, datetime.datetime]]:
    """Ventanas esperadas cuyo día cae en la ventana de evaluación, ordenadas."""
    rule = frequency_rule or routine_frequency_rule(routine)
    weekday = (weekly_weekday if weekly_weekday is not None
               else routine_weekly_weekday(routine, [], reference_time))
    windows = []
    for offset in range(max(0, int(lookback_days)) + 1):
        day = reference_time.date() - datetime.timedelta(days=offset)
        if not routine_is_expected_on(routine, day, frequency_rule=rule, weekly_weekday=weekday):
            continue
        window = routine_window_for_day(routine, day)
        if window is not None:
            windows.append(window)
    return sorted(windows, key=lambda w: w[0])


def routine_window_containing(routine: Dict[str, Any], moment: datetime.datetime, *,
                              lookback_days: int = _ROUTINE_LOOKBACK_DAYS,
                              weekly_weekday: Optional[int] = None) -> Optional[Tuple[datetime.datetime, datetime.datetime]]:
    """Ventana esperada que contiene `moment`, o None si la rutina no espera nada.

    Se mira también el día anterior porque `night` envuelve medianoche: una
    observación a las 01:30 de un miercoles pertenece a la ventana del martes.
    """
    rule = routine_frequency_rule(routine)
    weekday = (weekly_weekday if weekly_weekday is not None
               else routine_weekly_weekday(routine, [], moment))
    for offset in range(max(0, int(lookback_days)) + 1):
        day = moment.date() - datetime.timedelta(days=offset)
        if not routine_is_expected_on(routine, day, frequency_rule=rule, weekly_weekday=weekday):
            continue
        window = routine_window_for_day(routine, day)
        if window is not None and window[0] <= moment < window[1]:
            return window
    return None


def evaluate_routine_prediction(routine: Dict[str, Any], observations: Any, *,
                                reference_time: datetime.datetime,
                                lookback_days: int = _ROUTINE_LOOKBACK_DAYS) -> List[Dict[str, Any]]:
    """Hechos de sorpresa de todas las ventanas cerradas de una rutina.

    `observations` son los momentos declarados (datetime, str o fila). La funcion
    no toca la BD ni el reloj: la referencia y el historial entran como argumentos,
    o sea los límites (apertura, cierre, medianoche, borde de día) se pueden probar
    sin falsificar la hora del sistema.
    """
    moments = _routine_observed_at_values(observations)
    first_observed_at = moments[0] if moments else None
    rule = routine_frequency_rule(routine)
    weekday = routine_weekly_weekday(routine, moments, reference_time)
    windows = routine_closed_windows(routine, reference_time, lookback_days=lookback_days,
                                     weekly_weekday=weekday, frequency_rule=rule)
    facts = []
    streak = 0
    for window in windows:
        fact = routine_window_fact(routine, window, moments, reference_time,
                                   frequency_rule=rule, first_observed_at=first_observed_at)
        if fact["kind"] == "pending":
            continue
        if fact["kind"] == "miss":
            streak += 1
        elif fact["kind"] in _ROUTINE_FACT_POINTS:
            streak = 0
        # `no_evidence` no corta la racha ni la alarga: no voto, no memoria.
        fact["omission_streak"] = streak
        fact["weekly_weekday"] = weekday
        facts.append(fact)
    return facts


def routine_confidence_from_facts(facts: Any) -> Optional[float]:
    """Confianza = tasa de cumplimiento sobre los hechos evaluados mas recientes.

    Devuelve None cuando no hay NINGUN hecho evaluable: sin evidencia la respuesta
    es "sin evidencia", no un número. Nunca suma 0.03 por mencionar.
    """
    evaluated = [f for f in (facts or []) if (f or {}).get("kind") in _ROUTINE_FACT_POINTS]
    if not evaluated:
        return None
    window = evaluated[-_ROUTINE_CONFIDENCE_FACTS:]
    points = sum(_ROUTINE_FACT_POINTS.get(f["kind"], 0.0) for f in window)
    denominator = len(window) + _ROUTINE_PRIOR_SUCCESSES + _ROUTINE_PRIOR_FAILURES
    value = (points + _ROUTINE_PRIOR_SUCCESSES) / denominator
    return round(min(1.0, max(0.0, value)), 2)


def _routine_declared_impediments(text: Any) -> List[str]:
    """Terminos de queja presentes en `text`, como DATO del turno del usuario.

    Unica consumidora de `_ROUTINE_DECLARED_IMPEDIMENT_TERMS`. No devuelve
    veredicto: quien llame aquí para decidir cumplimiento, omisión o anomalía esta
    reproduciendo el defecto que issue #25 elimina. Se compara con la misma
    normalización de la collation de MySQL (acentos y mayusculas dan igual), así
    que un termino coincide también dentro de palabras derivadas: es deliberado y es
    lo mismo que haria un LIKE de MySQL con `utf8mb4_es_0900_ai_ci`.
    """
    if not text:
        return []
    haystack = f" {_routine_norm_text(text)} "
    found = []
    for term in _ROUTINE_DECLARED_IMPEDIMENT_TERMS:
        needle = _routine_norm_text(term)
        if needle and needle in haystack:
            found.append(term)
    return found


def routine_mention_keywords(routine: Dict[str, Any]) -> List[str]:
    """Palabras con las que se reconoce que la rutina fue mencionada.

    Misma regla que reemplaza: tokens de la normalizada con longitud > 4. Se conserva
    el umbral para no cambiar que rutinas cuentan como mencionadas; lo que cambia es
    que una mención ya NO decide ninguna confianza. La coincidencia exige borde de
    palabra (leccion de issue #22: con subcadena suelta "hora" punteaba "ahora") y se
    detalla en `routine_was_mentioned`.
    """
    name = _routine_norm_text((routine or {}).get("routine_name"))
    if not name:
        return []
    return [token for token in name.split() if len(token) > 4]


def routine_was_mentioned(routine: Dict[str, Any], normalized_text: str) -> bool:
    """Si el texto normalizado de la conversación nombra la rutina.

    Se exige borde de palabra IZQUIERDO (leccion de issue #22: con subcadena suelta
    "hora" punteaba "ahora"), pero se acepta la continuacion de la palabra para que
    la flexion espaiola no borre la evidencia: "pastillas" cuenta como mencionar la
    rutina "Tomar la pastilla". Un hito de fin de palabra estricto perderia
    menciones legitimas y convertiria un cumplimiento declarado en una omision falsa,
    que es justo el error que issue #25 prohibe. "pronosticador" sigue sin contar
    para "pronostico" porque no comparte el prefijo.
    """
    text = _routine_norm_text(normalized_text)
    if not text:
        return False
    for keyword in routine_mention_keywords(routine):
        if re.search(rf"(?<![\w]){re.escape(keyword)}", text):
            return True
    return False


def _routine_iso(moment: Optional[datetime.datetime]) -> Optional[str]:
    """datetime -> ISO para el payload. Las respuestas de la API no devuelven
    objetos datetime crudos para que el frontal reciba texto estable."""
    return moment.isoformat(sep=" ") if isinstance(moment, datetime.datetime) else None


def load_routine_observations(cursor, user_id: str, routine_id: str,
                              since: Optional[datetime.datetime] = None) -> List[datetime.datetime]:
    """Historial de ocurrencias de una rutina, acotado por dueño.

    La proyeccion `last_observed_at` de `user_daily_routines` deja de ser la fuente
    de verdad: el historial es la fuente (ADR-0058 seccion 1).
    """
    if not routine_id or not user_id:
        return []
    sql = "SELECT observed_at FROM routine_observations WHERE routine_id = %s AND user_id = %s"
    params: List[Any] = [routine_id, user_id]
    if since is not None:
        sql += " AND observed_at >= %s"
        params.append(since)
    sql += " ORDER BY observed_at ASC"
    cursor.execute(sql, tuple(params))
    return _routine_observed_at_values(cursor.fetchall() or [])


def record_routine_observation(cursor, *, user_id: str, routine: Dict[str, Any],
                               observed_at: datetime.datetime,
                               window: Optional[Tuple[datetime.datetime, datetime.datetime]] = None,
                               cycle: Optional[Tuple[datetime.datetime, datetime.datetime]] = None,
                               existing_observations: Any = None,
                               conversation_id: Optional[str] = None,
                               declared_impediment: bool = False,
                               evidence: str = "declared_in_conversation") -> Optional[Dict[str, Any]]:
    """Registra UNA ocurrencia confirmada de la rutina. Devuelve la fila o None.

    Guards (cada uno con su prueba en `RoutinePredictionTest`):
      * sin dueño, sin rutina o sin momento no hay fila: una observación huérfana
        contamina la tasa de otra persona.
      * DEDUPE por ciclo: la misma rutina mencionada cinco veces en un día (o en la
        misma semana si es `weekly`) cuenta UNA vez. Sin este guard, hablar mucho de
        un habito vuelve a inflar la confianza, que es justo el defecto de issue #25.
      * `fact_kind` guarda la expectativa que la observación SATISFISO (compliance),
        ROMPIO por timing (shift) o no encontro (unanchored). El hecho autoritativo
        se emite al cerrar la ventana en `routine_window_fact`; aquí queda el
        veredicto del momento, para que la fila sea refutable por si sola.
    """
    routine_id = (routine or {}).get("id")
    moment = _routine_as_naive_datetime(observed_at)
    if not user_id or not routine_id or moment is None:
        return None

    if cycle is None:
        anchor_day = datetime.datetime(moment.year, moment.month, moment.day)
        cycle = routine_cycle_for_window(routine, (anchor_day, anchor_day))

    if cycle is not None:
        for previous in _routine_observed_at_values(existing_observations):
            if cycle[0] <= previous < cycle[1]:
                return None

    if window is not None:
        fact_kind = "compliance" if window[0] <= moment < window[1] else "shift"
        overflow = _routine_window_shift_minutes(window, moment)
    else:
        fact_kind = "unanchored"
        overflow = 0

    observation_id = f"robs_{uuid.uuid4().hex[:8]}"
    cursor.execute("""
        INSERT INTO routine_observations (
            id, user_id, routine_id, observed_at, source_conversation_id, evidence,
            fact_kind, expected_window_start, expected_window_end, overflow_minutes,
            declared_impediment
        ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
        ON DUPLICATE KEY UPDATE id = id
    """, (
        observation_id, user_id, routine_id, moment, conversation_id, evidence,
        fact_kind,
        window[0] if window else None,
        window[1] if window else None,
        overflow,
        1 if declared_impediment else 0,
    ))
    return {
        "id": observation_id,
        "routineId": routine_id,
        "observedAt": _routine_iso(moment),
        "factKind": fact_kind,
        "overflowMinutes": overflow,
        "declaredImpediment": bool(declared_impediment),
        "evidence": evidence,
    }


def insert_routine_anomaly(cursor, *, user_id: str, routine: Optional[Dict[str, Any]],
                           fact: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """Persiste el hecho de sorpresa como anomalía REFUTABLE. None si no procede.

    Una anomalía es la ruptura de una expectativa, no un adjetivo. Los guards:
      1. `compliance`, `pending` y `no_evidence` NUNCA generan anomalía.
      2. sin `routine_id` no hay dedupe posible ni titular: se rechaza.
      3. sin ventana esperada (inicio y fin) la fila no es refutable: se rechaza.
         Este es el guard de `AnomalyExpectationTest`: prosa sola no es anomalía.
      4. un desplazamiento sin la observación que la causó, o sin su ciclo, tampoco:
         no se podria volver a comprobar el calculo.
    El UNIQUE (routine_id, fact_kind, expected_start_at) + ON DUPLICATE hace el
    camino idempotente: reevaluar la misma ventana cerrada no duplica la fila.
    """
    kind = (fact or {}).get("kind")
    if kind not in _ROUTINE_ANOMALY_FACT_KINDS:
        return None
    routine_id = (routine or {}).get("id") or (fact or {}).get("routine_id")
    if not routine_id or not user_id:
        logger.warning("[Rutinas] hecho de sorpresa sin rutina/usuario: se descarta")
        return None
    expected_start = _routine_as_naive_datetime((fact or {}).get("window_start"))
    expected_end = _routine_as_naive_datetime((fact or {}).get("window_end"))
    if expected_start is None or expected_end is None:
        logger.warning("[Rutinas] anomalía sin ventana esperada: no es refutable, no se inserta")
        return None
    observed_at = _routine_as_naive_datetime((fact or {}).get("observed_at"))
    cycle_start = _routine_as_naive_datetime((fact or {}).get("cycle_start"))
    cycle_end = _routine_as_naive_datetime((fact or {}).get("cycle_end"))
    if kind == "shift" and (observed_at is None or cycle_start is None or cycle_end is None):
        logger.warning("[Rutinas] desplazamiento sin observacion/ciclo: no se inserta")
        return None

    streak = int((fact or {}).get("omission_streak") or 0)
    overflow = int((fact or {}).get("overflow_minutes") or 0)
    severity = (
        _ROUTINE_ANOMALY_SHIFT_SEVERITY if kind == "shift"
        else _ROUTINE_ANOMALY_SEVERITY.get(max(1, min(3, streak)), "high")
    )
    # Digest legible para la pantalla; NO es una locución ni decide nada. El veredicto
    # vive en fact_kind/expected_*/observed_at, que son lo que se puede refutar.
    description = (
        f"{'Ventana esperada sin evidencia' if kind == 'miss' else 'Rutina fuera de la ventana esperada'}: "
        f"{_routine_iso(expected_start)}-{_routine_iso(expected_end)}; "
        f"observada: {_routine_iso(observed_at) or 'sin evidencia'}; "
        f"desborde {overflow} min; racha {streak}."
    )
    anomaly_id = f"anom_{uuid.uuid4().hex[:8]}"
    cursor.execute("""
        INSERT INTO routine_anomalies (
            id, user_id, routine_id, anomaly_description, severity, fact_kind,
            expected_start_at, expected_end_at, expected_cycle_start_at,
            expected_cycle_end_at, observed_at, overflow_minutes, omission_streak
        ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
        ON DUPLICATE KEY UPDATE severity = VALUES(severity), omission_streak = VALUES(omission_streak)
    """, (
        anomaly_id, user_id, routine_id, description, severity, kind,
        expected_start, expected_end, cycle_start, cycle_end, observed_at, overflow, streak,
    ))
    return {
        "id": anomaly_id,
        "routineId": routine_id,
        "routine": (routine or {}).get("routine_name"),
        "kind": kind,
        "severity": severity,
        "description": description,
        "expected": {
            "windowStart": _routine_iso(expected_start),
            "windowEnd": _routine_iso(expected_end),
            "cycleStart": _routine_iso(cycle_start),
            "cycleEnd": _routine_iso(cycle_end),
            "typicalTime": (routine or {}).get("typical_time_str"),
            "anchor": (fact or {}).get("anchor"),
            "frequencyRule": (fact or {}).get("frequency_rule"),
        },
        "observedAt": _routine_iso(observed_at),
        "overflowMinutes": overflow,
        "omissionStreak": streak,
    }


def evaluate_routine_surprise(cursor, user_id: str, *, now: Optional[datetime.datetime] = None,
                              user_text: str = "", conversation_id: Optional[str] = None,
                              lookback_days: int = _ROUTINE_LOOKBACK_DAYS) -> Dict[str, Any]:
    """Bucle completo de sorpresa para las rutinas activas de un usuario.

    Sustituye el bloque 8 de `analyze_and_consolidate_conversation`. Emite HECHOS
    estructurados (`routines`, `anomalies`); el modelo frontal escribe las palabras.
    Cero llamadas LLM y cero llamadas de red: solo SQL sobre filas ya existentes.
    """
    reference = _routine_as_naive_datetime(now) or _routine_now()
    since = reference - datetime.timedelta(days=lookback_days + 7)
    cursor.execute(
        "SELECT * FROM user_daily_routines WHERE user_id = %s AND is_active = 1", (user_id,)
    )
    routines_payload = []
    anomalies_payload = []
    recorded = 0

    for routine in cursor.fetchall() or []:
        observations = load_routine_observations(cursor, user_id, routine.get("id"), since=since)
        mentioned = routine_was_mentioned(routine, user_text)
        impediments = _routine_declared_impediments(user_text) if mentioned else []
        window = routine_window_containing(routine, reference, lookback_days=lookback_days) if mentioned else None
        if mentioned:
            cycle = (
                routine_cycle_for_window(routine, window) if window
                else routine_cycle_for_window(
                    routine,
                    (datetime.datetime(reference.year, reference.month, reference.day),
                     datetime.datetime(reference.year, reference.month, reference.day))
                )
            )
            inserted = record_routine_observation(
                cursor, user_id=user_id, routine=routine, observed_at=reference,
                window=window, cycle=cycle, existing_observations=observations,
                conversation_id=conversation_id, declared_impediment=bool(impediments),
            )
            if inserted:
                recorded += 1
                observations = sorted(observations + [reference])

        facts = evaluate_routine_prediction(
            routine, observations, reference_time=reference, lookback_days=lookback_days
        )
        confidence = routine_confidence_from_facts(facts)
        previous_confidence = routine.get("confidence_score")
        try:
            previous_confidence = float(previous_confidence) if previous_confidence is not None else None
        except (TypeError, ValueError):
            previous_confidence = None
        confidence_changed = False
        if confidence is not None and confidence != previous_confidence:
            cursor.execute(
                "UPDATE user_daily_routines SET confidence_score = %s WHERE id = %s AND user_id = %s",
                (confidence, routine.get("id"), user_id),
            )
            confidence_changed = True

        # `last_observed_at` pasa a ser proyeccion del último renglon del historial,
        # nunca CURRENT_TIMESTAMP del request: hablar hoy no significa haberlo hecho.
        if observations:
            latest = max(observations)
            stored = _routine_as_naive_datetime(routine.get("last_observed_at"))
            if stored is None or latest > stored:
                cursor.execute(
                    "UPDATE user_daily_routines SET last_observed_at = %s WHERE id = %s AND user_id = %s",
                    (latest, routine.get("id"), user_id),
                )

        evaluated = [f for f in facts if f["kind"] in _ROUTINE_FACT_POINTS]
        for fact in facts:
            anomaly = insert_routine_anomaly(cursor, user_id=user_id, routine=routine, fact=fact)
            if anomaly:
                anomalies_payload.append(anomaly)

        routines_payload.append({
            "routineId": routine.get("id"),
            "name": routine.get("routine_name"),
            "mentioned": bool(mentioned),
            "declaredImpediments": impediments,
            "observations": len(observations),
            "firstObservedAt": _routine_iso(min(observations)) if observations else None,
            "expectation": {
                "windowStart": _routine_iso(window[0]) if window else None,
                "windowEnd": _routine_iso(window[1]) if window else None,
                "typicalTime": routine.get("typical_time_str"),
                "anchor": routine_anchor(routine),
                "frequencyRule": routine_frequency_rule(routine),
                "openNow": bool(window),
            },
            "facts": [
                {
                    "kind": f["kind"],
                    "windowStart": _routine_iso(f["window_start"]),
                    "windowEnd": _routine_iso(f["window_end"]),
                    "observedAt": _routine_iso(f["observed_at"]) if f.get("observed_at") else None,
                    "overflowMinutes": f.get("overflow_minutes", 0),
                    "omissionStreak": f.get("omission_streak", 0),
                    "reason": f.get("reason", ""),
                }
                for f in facts
            ],
            "evaluatedFacts": len(evaluated),
            "complianceRate": (
                round(sum(_ROUTINE_FACT_POINTS[f["kind"]] for f in evaluated[-_ROUTINE_CONFIDENCE_FACTS:])
                      / len(evaluated[-_ROUTINE_CONFIDENCE_FACTS:]), 2) if evaluated else None
            ),
            "confidence": confidence if confidence is not None else previous_confidence,
            "confidenceEvidence": "observed" if confidence is not None else "no_evidence",
            "confidenceChanged": confidence_changed,
        })

    return {
        "routines": routines_payload,
        "anomalies": anomalies_payload,
        "observationsRecorded": recorded,
        "referenceTime": _routine_iso(reference),
    }


def ensure_schema_migrations():
    """Garantiza de forma idempotente que las tablas y columnas necesarias existan."""
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        cursor.execute("""
            SELECT COUNT(*) FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = %s AND TABLE_NAME = 'user_contacts_relational' AND COLUMN_NAME = 'linked_conversation_ids'
        """, (DB_NAME,))
        has_col = cursor.fetchone()[0] > 0
        if not has_col:
            cursor.execute("ALTER TABLE user_contacts_relational ADD COLUMN linked_conversation_ids JSON NULL DEFAULT NULL")
            print("[SchemaMigration] Columna 'linked_conversation_ids' creada con éxito.")

        cursor.execute("""
            SELECT COUNT(*) FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = %s AND TABLE_NAME = 'user_profiles' AND COLUMN_NAME = 'interest_tags'
        """, (DB_NAME,))
        has_tags = cursor.fetchone()[0] > 0
        if not has_tags:
            cursor.execute("ALTER TABLE user_profiles ADD COLUMN interest_tags JSON NULL DEFAULT NULL")
            print("[SchemaMigration] Columna 'interest_tags' en user_profiles creada con éxito.")

        cursor.execute("""
            CREATE TABLE IF NOT EXISTS contact_conversation_mentions (
                id VARCHAR(64) NOT NULL PRIMARY KEY,
                user_id VARCHAR(64) NOT NULL,
                contact_id VARCHAR(64) NOT NULL,
                conversation_id VARCHAR(64) NOT NULL,
                snippet_mention TEXT NULL DEFAULT NULL,
                mentioned_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                INDEX idx_contact_conv (contact_id, conversation_id),
                INDEX idx_conv_user (user_id, conversation_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_es_0900_ai_ci;
        """)

        # Migración: tablas de Grafo de Conocimiento (GraphRAG: Nodos de Conocimiento y Punteros a Chunks)
        # DEBE coincidir con 2.11.2 / 2.11.3 / 2.11.4 de backend/init/01_schema.sql
        # (issue #20: el schema declarativo y la migración no pueden divergir).
        cursor.execute("""
            CREATE TABLE IF NOT EXISTS knowledge_nodes (
                id VARCHAR(64) NOT NULL PRIMARY KEY,
                user_id VARCHAR(64) NOT NULL,
                name VARCHAR(160) NOT NULL,
                entity_type VARCHAR(60) NOT NULL DEFAULT 'concept',
                canonical_key VARCHAR(160) NULL DEFAULT NULL,
                metadata_json JSON NULL DEFAULT NULL,
                mention_count INT UNSIGNED NOT NULL DEFAULT 1,
                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                INDEX idx_knodes_user_type (user_id, entity_type),
                INDEX idx_knodes_user_canon (user_id, entity_type, canonical_key),
                UNIQUE KEY uq_knodes_user_name (user_id, name, entity_type)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_es_0900_ai_ci;
        """)

        cursor.execute("""
            CREATE TABLE IF NOT EXISTS knowledge_node_mentions (
                id VARCHAR(64) NOT NULL PRIMARY KEY,
                user_id VARCHAR(64) NOT NULL,
                node_id VARCHAR(64) NOT NULL,
                conversation_id VARCHAR(64) NOT NULL,
                chunk_index INT NOT NULL DEFAULT 0,
                snippet_text TEXT NOT NULL,
                mentioned_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                INDEX idx_kmention_node_conv (node_id, conversation_id),
                INDEX idx_kmention_user (user_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_es_0900_ai_ci;
        """)

        # Issue #22: aristas del grafo. Sin esta tabla el "GraphRAG" no tiene
        # grafo: el recall solo puede seguir punteros del propio nodo semilla.
        # Se ejecuta la MISMA constante que el guard duro (_KNOWLEDGE_EDGES_DDL):
        # dos literales de esta tabla podian divergir, que es justo el defecto de
        # schema-vs-migración que issue #20 corrigio para knowledge_nodes.
        cursor.execute(_KNOWLEDGE_EDGES_DDL)

        # Issue #25 (ADR-0058): historial de ocurrencias de rutina. Con un solo
        # `last_observed_at` no hay error de predicción posible, así que la tabla
        # de observaciones es prerrequisito del camino, no un follow-up. Se ejecuta
        # la MISMA constante de un solo literal (_ROUTINE_OBSERVATIONS_DDL) que
        # documenta backend/init/01_schema.sql: issue #22 dejó KNOWLEDGE_EDGES
        # declarado dos veces y ese duplicado es justo lo que hay que evitar aquí.
        cursor.execute(_ROUTINE_OBSERVATIONS_DDL)

        # Issue #25: `routine_anomalies` debe guardar la expectativa rota para ser
        # refutable. Con solo `anomaly_description` (prosa) no se puede distinguir
        # "no ocurrio" de "no lo supe registrar". Columnas + UNIQUE idempotentes.
        for _anomaly_column, _anomaly_type in _ROUTINE_ANOMALY_COLUMNS.items():
            cursor.execute("""
                SELECT COUNT(*) FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = %s AND TABLE_NAME = 'routine_anomalies' AND COLUMN_NAME = %s
            """, (DB_NAME, _anomaly_column))
            if not cursor.fetchone()[0]:
                cursor.execute(
                    f"ALTER TABLE routine_anomalies ADD COLUMN {_anomaly_column} {_anomaly_type}"
                )
                print(f"[SchemaMigration] Columna '{_anomaly_column}' añadida a routine_anomalies.")
        cursor.execute("""
            SELECT COUNT(*) FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = %s AND TABLE_NAME = 'routine_anomalies' AND INDEX_NAME = 'uq_anomaly_routine_fact'
        """, (DB_NAME,))
        if not cursor.fetchone()[0]:
            try:
                cursor.execute(f"ALTER TABLE routine_anomalies ADD UNIQUE INDEX {_ROUTINE_ANOMALY_UNIQUE_KEY}")
                print("[SchemaMigration] UNIQUE uq_anomaly_routine_fact creado (anomalias idempotentes).")
            except Exception as _guard_err:
                # Unicas filas duplicadas si falla: la reevaluación de una ventana
                # cerrada insertaria anomalias repetidas. Se avisa, no tumba el
                # arranque: la sorpresa degrada a datos duplicados, no a indisponibilidad.
                print(f"[SchemaMigration] Aviso UNIQUE routine_anomalies no aplicado: {_guard_err}")

        # Issue #20: el dedup de knowledge_nodes y su clave UNIQUE son el guard
        # de carrera de upsert_knowledge_node. Se aplican DESPUÉS de este bloque
        # defensivo, con reintento acotado y fallo fatal, para que la app nunca
        # arranque en silencio sin el guard (ver _ensure_knowledge_nodes_unique_guard).
        # Issue #22: el UNIQUE de knowledge_edges y la columna canonical_key de
        # knowledge_nodes corren por el mismo camino (guard duro, fuera del try).

        # Migración: tabla de registro y catalogación de eventos de telefonía
        cursor.execute("""
            CREATE TABLE IF NOT EXISTS call_history_log (
                id VARCHAR(64) NOT NULL PRIMARY KEY,
                user_id VARCHAR(64) NOT NULL,
                action VARCHAR(32) NOT NULL,
                caller_name VARCHAR(160) NOT NULL,
                phone_number VARCHAR(64) NULL,
                duration_seconds INT NOT NULL DEFAULT 0,
                notes TEXT NULL,
                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                INDEX idx_call_user (user_id),
                INDEX idx_call_phone (phone_number),
                INDEX idx_call_created (created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_es_0900_ai_ci;
        """)

        # Migración: columna google_id en tabla users para autenticación con Google
        cursor.execute("""
            SELECT COUNT(*) FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = %s AND TABLE_NAME = 'users' AND COLUMN_NAME = 'google_id'
        """, (DB_NAME,))
        has_google_id = cursor.fetchone()[0] > 0
        if not has_google_id:
            cursor.execute("ALTER TABLE users ADD COLUMN google_id VARCHAR(128) NULL DEFAULT NULL")
            try:
                cursor.execute("ALTER TABLE users ADD UNIQUE INDEX uq_users_google_id (google_id)")
            except Exception:
                pass
            print("[SchemaMigration] Columna 'google_id' añadida a users con éxito.")

        # Permitir email nullable para registro simplificado
        try:
            cursor.execute("ALTER TABLE users MODIFY COLUMN email VARCHAR(180) NULL DEFAULT NULL")
        except Exception:
            pass

        # 14. Tablas para Encuentros y Actividades Comunitarias
        cursor.execute("""
            CREATE TABLE IF NOT EXISTS community_activities (
                id VARCHAR(64) NOT NULL PRIMARY KEY,
                title VARCHAR(255) NOT NULL,
                description TEXT NOT NULL,
                spots_label VARCHAR(64) DEFAULT '10 plazas disponibles',
                spots_max INT DEFAULT 10,
                spots_taken INT DEFAULT 0,
                date_label VARCHAR(128) NOT NULL,
                location_name VARCHAR(255) NOT NULL,
                distance_label VARCHAR(64) DEFAULT 'Cerca de tu sector',
                icon_category VARCHAR(64) DEFAULT 'nature',
                organizer_id VARCHAR(64) NOT NULL,
                organizer_name VARCHAR(255) NOT NULL,
                organizer_type VARCHAR(64) NOT NULL DEFAULT 'user',
                target_tastes JSON NULL DEFAULT NULL,
                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                INDEX idx_comm_org (organizer_id),
                INDEX idx_comm_type (organizer_type)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_es_0900_ai_ci;
        """)

        cursor.execute("""
            CREATE TABLE IF NOT EXISTS activity_participants (
                id VARCHAR(64) NOT NULL PRIMARY KEY,
                activity_id VARCHAR(64) NOT NULL,
                user_id VARCHAR(64) NOT NULL,
                status VARCHAR(32) NOT NULL DEFAULT 'joined',
                joined_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                UNIQUE KEY uq_act_user (activity_id, user_id),
                INDEX idx_part_user (user_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_es_0900_ai_ci;
        """)


        cursor.close()
        conn.close()
    except Exception as e:
        print(f"[SchemaMigration] Aviso en migración defensiva: {e}")

    # Issue #20 hardening: el guard UNIQUE de knowledge_nodes es obligatorio.
    # Se ejecuta fuera del try defensivo para que un fallo NO quede tragado:
    # reintento acotado con log ERROR y, si se agota, raise (startup fatal).
    _ensure_knowledge_nodes_unique_guard()

    # Issue #22: la tabla de aristas y su UNIQUE (y la resolución de entidades)
    # siguen el mismo contrato: guard duro fuera del bloque defensivo. Sin el
    # UNIQUE, el upsert de aristas duplica en vez de subir peso; sin la
    # resolución, el grafo se construye sobre ids fragmentados.
    _ensure_knowledge_edges_unique_guard()
    _ensure_knowledge_node_canonical_guard()


def _ensure_knowledge_nodes_unique_guard(max_attempts: int = 3, retry_delay: float = 1.0):
    """Aplica el dedup UNIQUE de knowledge_nodes con reintento acotado y fallo ruidoso.

    Issue #20 hardening: la clave UNIQUE (user_id, name, entity_type) es el guard
    de carrera de ``upsert_knowledge_node``. Si la migración falla y se traga, la
    app sigue corriendo SIN el guard. Aquí cada fallo se registra a nivel ERROR
    (con traceback), se reintenta un número acotado de veces y, si se agotan, se
    lanza para que el arranque sea fatal en vez de silencioso. ``_migrate_...`` es
    idempotente y transaccional, así que reintentar es seguro.

    Issue #22: la política de reintento es una sola (``_run_unique_guard``); este
    guard y el de ``knowledge_edges`` la comparten.
    """
    _run_unique_guard(
        _migrate_knowledge_nodes_unique, "knowledge_nodes dedup UNIQUE", max_attempts, retry_delay
    )


@app.on_event("startup")
def on_startup():
    ensure_schema_migrations()


def upsert_knowledge_node(cursor, user_id: str, name: str, entity_type: str, metadata_json: str) -> str:
    """Resolve-or-create a knowledge node keyed by (user_id, name, entity_type) (issue #20).

    Returns the canonical node id to use for knowledge_node_mentions pointers.
    If a node already exists for (user_id, name, entity_type) its mention_count is
    incremented and its id REUSED (no duplicate row). Otherwise a fresh node is
    inserted. entity_type is part of the key so distinct entities stay distinct
    ("Carmen" the person vs "Carmen" the place never collapse).
    The INSERT keeps ON DUPLICATE KEY UPDATE as a race guard against the
    uq_knodes_user_name unique key; if a concurrent request won the insert, the
    canonical id is re-resolved so mention pointers never reference a dead id.
    """
    clean_name = (name or "").strip()
    cursor.execute(
        "SELECT id FROM knowledge_nodes WHERE user_id = %s AND name = %s AND entity_type = %s LIMIT 1",
        (user_id, clean_name, entity_type),
    )
    existing = cursor.fetchone()
    if existing:
        node_id = existing["id"] if isinstance(existing, dict) else existing[0]
        cursor.execute(
            "UPDATE knowledge_nodes SET mention_count = mention_count + 1 WHERE id = %s",
            (node_id,),
        )
        return node_id

    node_id = f"knode_{uuid.uuid4().hex[:8]}"
    cursor.execute("""
        INSERT INTO knowledge_nodes (id, user_id, name, entity_type, canonical_key, metadata_json, mention_count)
        VALUES (%s, %s, %s, %s, %s, %s, 1)
        ON DUPLICATE KEY UPDATE mention_count = mention_count + 1
    """, (node_id, user_id, clean_name, entity_type, _entity_canonical_key(clean_name), metadata_json))
    if cursor.rowcount != 1:
        # A concurrent insert hit the UNIQUE key first; reuse the surviving id.
        cursor.execute(
            "SELECT id FROM knowledge_nodes WHERE user_id = %s AND name = %s AND entity_type = %s LIMIT 1",
            (user_id, clean_name, entity_type),
        )
        row = cursor.fetchone()
        if row:
            node_id = row["id"] if isinstance(row, dict) else row[0]
    return node_id


def _find_canonical_node(cursor, user_id: str, name: str, entity_type: str) -> Optional[Dict[str, Any]]:
    """Nodo canónico existente para `name`, o None si no hay ninguno inequívoco.

    Orden de resolución (todo dentro del mismo user_id y entity_type):
      1. igualdad de `canonical_key` ("doña Carmen" == "Carmen" == "CARMEN ").
      2. forma corta/larga: "Carmen González" resuelve contra un nodo "Carmen"
         (y viceversa) SOLO si hay exactamente una candidata; con dos candidatas
         ("Carmen González" y "Carmen Riquelme") la forma corta es ambigua y NO
         se fusiona: es preferible un nodo duplicado a borrar una persona.
    """
    key = _entity_canonical_key(name)
    if not key:
        return None

    cursor.execute("""
        SELECT id, name, entity_type, canonical_key, metadata_json, mention_count, created_at
        FROM knowledge_nodes
        WHERE user_id = %s AND entity_type = %s AND canonical_key = %s
        ORDER BY mention_count DESC, created_at ASC, id ASC
        LIMIT 1
    """, (user_id, entity_type, key))
    row = cursor.fetchone()
    if row:
        node = _node_identity(row)
        node["user_id"] = user_id
        return node

    token = _canonical_primary_token(key)
    if not token or len(token) < 4:
        return None

    if " " in key:
        # Llegamos con forma larga ("carmen gonzalez"): buscar el nodo "carmen".
        clause, param = "canonical_key = %s", token
    else:
        # Llegamos con forma corta ("carmen"): buscar "carmen ..." (prefija).
        clause, param = "canonical_key LIKE %s", f"{token} %"

    cursor.execute(f"""
        SELECT id, name, entity_type, canonical_key, metadata_json, mention_count, created_at
        FROM knowledge_nodes
        WHERE user_id = %s AND entity_type = %s AND {clause}
        ORDER BY mention_count DESC, created_at ASC, id ASC
        LIMIT 2
    """, (user_id, entity_type, param))
    rows = cursor.fetchall() or []
    if len(rows) != 1:
        return None  # cero candidatas o ambigüedad: no se fusiona
    node = _node_identity(rows[0])
    node["user_id"] = user_id
    return node


def resolve_or_create_knowledge_node(cursor, user_id: str, name: str, entity_type: str, metadata_json: str) -> str:
    """Upsert de nodo con resolución de entidades (issue #22).

    A diferencia de ``upsert_knowledge_node`` (que resuelve por nombre exacto),
    este helper evita la fragmentación: si "doña Carmen" ya vive como "Carmen",
    reutiliza ese nodo, sube su ``mention_count`` y UNE el metadata nuevo (más el
    alias) en vez de crear un segundo nodo con aristas propias.
    """
    clean_name = (name or "").strip()
    if not clean_name:
        return ""

    canonical = _find_canonical_node(cursor, user_id, clean_name, entity_type)
    if canonical and canonical.get("id"):
        survivor_id = canonical["id"]
        merged_meta = _merge_metadata_json(canonical.get("metadata_json"), metadata_json)
        if (canonical.get("name") or "").strip() != clean_name:
            merged_meta = _merge_metadata_json(
                merged_meta, json.dumps({"aliases": [clean_name]}, ensure_ascii=False)
            )
        cursor.execute(
            "UPDATE knowledge_nodes SET mention_count = mention_count + 1, metadata_json = %s WHERE id = %s AND user_id = %s",
            (merged_meta, survivor_id, user_id),
        )
        return survivor_id

    return upsert_knowledge_node(cursor, user_id, clean_name, entity_type, metadata_json)


def upsert_knowledge_edge(
    cursor,
    user_id: str,
    src_node_id: str,
    dst_node_id: str,
    relation_type: str,
    weight_delta: float = 1.0,
    evidence_conversation_id: Optional[str] = None,
) -> Optional[str]:
    """Inserta o sube el peso de una arista del grafo del usuario.

    Devuelve el id canónico de la arista, o ``None`` si se rechazó. Razones de
    rechazo (todas garantizadas aquí, no delegadas al llamador):
      * `relation_type` fuera del vocabulario ``_KNOWLEDGE_EDGE_RELATIONS``.
      * extremo propio (src == dst) o id vacío.
      * **cualquiera de los dos nodos no pertenece a `user_id`**: una arista
        cruzando usuarios es imposible, no depende de que el llamador sea cuidadoso.
      * los `entity_type` no calzan la regla declarada para la relación.

    Upsert monótono: el UNIQUE (user_id, src, dst, relation_type) hace que una
    re-co-mención suba `weight` (topado a KNOWLEDGE_EDGE_MAX_WEIGHT) en lugar de
    crear una fila nueva; nunca se duplica la arista ni se baja su peso.
    """
    rule = _KNOWLEDGE_EDGE_RELATIONS.get(relation_type)
    if rule is None:
        return None
    if not user_id or not src_node_id or not dst_node_id or src_node_id == dst_node_id:
        return None

    try:
        delta = float(weight_delta)
    except (TypeError, ValueError):
        return None
    if delta <= 0:
        return None

    # Los extremos tienen que ser nodos del MISMO usuario (el grafo no cruza user_id).
    cursor.execute("""
        SELECT id, entity_type FROM knowledge_nodes
        WHERE user_id = %s AND id IN (%s, %s)
    """, (user_id, src_node_id, dst_node_id))
    types = {}
    for row in cursor.fetchall():
        types[_col(row, "id", 0)] = _col(row, "entity_type", 1)
    if src_node_id not in types or dst_node_id not in types:
        return None
    if rule["dst"] is not None and types[dst_node_id] not in rule["dst"]:
        return None
    if rule["src"] is not None and types[src_node_id] not in rule["src"]:
        return None

    if rule["symmetric"] and src_node_id > dst_node_id:
        src_node_id, dst_node_id = dst_node_id, src_node_id

    edge_id = f"kedge_{uuid.uuid4().hex[:12]}"
    cursor.execute("""
        INSERT INTO knowledge_edges (id, user_id, src_node_id, dst_node_id, relation_type, weight, evidence_conversation_id)
        VALUES (%s, %s, %s, %s, %s, %s, %s)
        ON DUPLICATE KEY UPDATE
            weight = LEAST(weight + VALUES(weight), %s),
            evidence_conversation_id = COALESCE(evidence_conversation_id, VALUES(evidence_conversation_id))
    """, (
        edge_id, user_id, src_node_id, dst_node_id, relation_type,
        min(delta, KNOWLEDGE_EDGE_MAX_WEIGHT), evidence_conversation_id, KNOWLEDGE_EDGE_MAX_WEIGHT,
    ))
    return edge_id


def build_co_mention_edges(cursor, user_id: str, conversation_id: str) -> int:
    """Aristas `co_mentioned` entre nodos que comparten una conversación.

    Deriva de datos ya escritos (`knowledge_node_mentions`): coste LLM cero.
    Fan-out acotado por conversación: se toman como mucho
    KNOWLEDGE_CO_MENTION_MAX_NODES_PER_CONVERSATION nodos (los más mencionados)
    y se emiten como máximo KNOWLEDGE_CO_MENTION_MAX_EDGES_PER_CONVERSATION
    parejas. Un nodo hub con cientos de menciones no genera aristas ilimitadas.
    Devuelve el número de aristas escritas.
    """
    if not user_id or not conversation_id:
        return 0

    cursor.execute("""
        SELECT node_id, COUNT(*) AS hits, MIN(chunk_index) AS first_chunk
        FROM knowledge_node_mentions
        WHERE user_id = %s AND conversation_id = %s
        GROUP BY node_id
        ORDER BY hits DESC, first_chunk ASC, node_id ASC
        LIMIT %s
    """, (user_id, conversation_id, KNOWLEDGE_CO_MENTION_MAX_NODES_PER_CONVERSATION))
    node_ids = []
    for row in cursor.fetchall():
        n_id = _col(row, "node_id", 0)
        if n_id and n_id not in node_ids:
            node_ids.append(n_id)
    if len(node_ids) < 2:
        return 0

    written = 0
    for i in range(len(node_ids)):
        for j in range(i + 1, len(node_ids)):
            if written >= KNOWLEDGE_CO_MENTION_MAX_EDGES_PER_CONVERSATION:
                return written
            if upsert_knowledge_edge(
                cursor, user_id, node_ids[i], node_ids[j], "co_mentioned",
                KNOWLEDGE_EDGE_CO_MENTION_STEP, conversation_id,
            ):
                written += 1
    return written


def _mentions_family_role(role: str) -> bool:
    """True si un rol de contacto describe un parentesco."""
    norm = _entity_canonical_key(role or "")
    return any(token in _FAMILY_ROLE_TOKENS for token in norm.split())


def build_typed_edges(
    cursor,
    user_id: str,
    conversation_id: str,
    contacts: Optional[List[Dict[str, Any]]] = None,
    nodes: Optional[List[Dict[str, Any]]] = None,
    turns: Optional[List[Dict[str, Any]]] = None,
    taste_names: Optional[List[str]] = None,
) -> int:
    """Aristas tipadas a partir del resultado de consolidación ya calculado.

    No hace NINGUNA llamada a un modelo: consume `contacts_insights` (nombre y
    `relationship_role`), los nodos indexados en esta conversación y los turnos.
    Reglas de evidencia, por turno (coincidencia de palabra completa sobre texto
    normalizado, misma insensibilidad de mayúsculas/acentos que la collation):
      * person -> concept con el rol declarados: `has_role`.
      * person y otra person en el mismo turno, con rol de parentesco: `family_of`.
      * person y place en el mismo turno: `located_at`.
      * person y medical en el mismo turno: `related_to_medical`.
      * nodo de gusto y otro nodo en el mismo turno: `interested_in` (gusto↔contexto).
    Topado por KNOWLEDGE_TYPED_EDGES_MAX para acotar el fan-out. Devuelve el
    número de aristas escritas.
    """
    contacts = contacts or []
    nodes = nodes or []
    turns = turns or []
    taste_lookup = {_entity_canonical_key(t) for t in (taste_names or []) if t}

    indexed = []
    for node in nodes:
        name = (node.get("name") or "").strip()
        node_id = node.get("id")
        if not node_id or not name:
            continue
        key = node.get("canonical_key") or _entity_canonical_key(name)
        indexed.append({
            "id": node_id,
            "name": name,
            "entity_type": node.get("entity_type") or "concept",
            "canonical_key": key,
            "is_taste": key in taste_lookup,
        })
    if len(indexed) < 2 and not contacts:
        return 0

    written = 0

    def emit(src_id, dst_id, relation):
        nonlocal written
        if written >= KNOWLEDGE_TYPED_EDGES_MAX:
            return
        if upsert_knowledge_edge(cursor, user_id, src_id, dst_id, relation, 1.0, conversation_id):
            written += 1

    # 1. has_role: el rol que la consolidación ya asignó se vuelve nodo concept.
    for contact in contacts:
        c_name = (contact.get("name") or "").strip()
        c_role = (contact.get("role") or "").strip()
        if not c_name or not c_role:
            continue
        person = _find_canonical_node(cursor, user_id, c_name, "person")
        if not person:
            continue
        role_id = resolve_or_create_knowledge_node(
            cursor, user_id, c_role, "concept",
            json.dumps({"source": "relationship_role"}, ensure_ascii=False),
        )
        if role_id:
            emit(person["id"], role_id, "has_role")

    # 2. Correlaciones dentro del mismo turno (evidencia de vecindad real).
    for turn in turns[:40]:
        text = turn.get("text", turn.get("content", "")) if isinstance(turn, dict) else ""
        norm = _entity_canonical_key(text)
        if not norm:
            continue
        padded = f" {norm} "
        hits = [n for n in indexed if n["canonical_key"] and f" {n['canonical_key']} " in padded]
        if len(hits) < 2:
            continue
        persons = [h for h in hits if h["entity_type"] == "person"]
        roles_by_person = {}
        for contact in contacts:
            c_name = _entity_canonical_key(contact.get("name") or "")
            if c_name:
                roles_by_person[c_name] = contact.get("role") or ""
        for person in persons:
            for other in hits:
                if other["id"] == person["id"]:
                    continue
                if other["entity_type"] == "place":
                    emit(person["id"], other["id"], "located_at")
                elif other["entity_type"] == "medical":
                    emit(person["id"], other["id"], "related_to_medical")
                elif other["entity_type"] == "person":
                    if _mentions_family_role(roles_by_person.get(person["canonical_key"], "")):
                        emit(person["id"], other["id"], "family_of")
        for taste in [h for h in hits if h["is_taste"]]:
            for other in hits:
                if other["id"] == taste["id"]:
                    continue
                emit(taste["id"], other["id"], "interested_in")

    return written


def call_ai_engine(prompt: str, system_prompt: str, user_groq_key: Optional[str] = None) -> Optional[Dict[str, Any]]:
    """Invoca un modelo LLM analítico libre de costo (Groq Qwen/Llama o Gemini) para conectar patrones."""
    effective_groq_key = (user_groq_key or "").strip() or GROQ_API_KEY.strip()
    if effective_groq_key:
        models = ["llama-3.3-70b-versatile", "qwen/qwen3.8-27b", "llama-3.1-8b-instant"]
        for m in models:
            try:
                payload = {
                    "model": m,
                    "messages": [
                        {"role": "system", "content": system_prompt},
                        {"role": "user", "content": prompt}
                    ],
                    "temperature": 0.2,
                    "response_format": {"type": "json_object"}
                }
                req = urllib.request.Request(
                    "https://api.groq.com/openai/v1/chat/completions",
                    data=json.dumps(payload).encode("utf-8"),
                    headers={
                        "Authorization": f"Bearer {effective_groq_key}",
                        "Content-Type": "application/json",
                        "User-Agent": "FifoBackend/1.1"
                    }
                )
                with urllib.request.urlopen(req, timeout=18) as resp:
                    resp_data = json.loads(resp.read().decode("utf-8"))
                    content_str = resp_data["choices"][0]["message"]["content"]
                    return json.loads(content_str)
            except Exception as e:
                print(f"[AIEngine] Aviso con Groq {m}: {e}")
                continue

    effective_gemini_key = GEMINI_API_KEY.strip()
    if effective_gemini_key:
        try:
            url = f"https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key={effective_gemini_key}"
            payload = {
                "systemInstruction": {"parts": [{"text": system_prompt}]},
                "contents": [{"parts": [{"text": prompt}]}],
                "generationConfig": {
                    "temperature": 0.2,
                    "responseMimeType": "application/json"
                }
            }
            req = urllib.request.Request(
                url,
                data=json.dumps(payload).encode("utf-8"),
                headers={
                    "Content-Type": "application/json",
                    "User-Agent": "FifoBackend/1.1"
                }
            )
            with urllib.request.urlopen(req, timeout=18) as resp:
                resp_data = json.loads(resp.read().decode("utf-8"))
                text_content = resp_data["candidates"][0]["content"]["parts"][0]["text"]
                return json.loads(text_content)
        except Exception as e:
            print(f"[AIEngine] Aviso con Gemini: {e}")

    return None


def parse_json_col(val: Any, default: Any = None):
    if val is None:
        return default if default is not None else []
    if isinstance(val, (list, dict)):
        return val
    try:
        return json.loads(val)
    except Exception:
        return default if default is not None else []


# -----------------------------------------------------------------------------
# Modelos Pydantic para Peticiones de Skills y App Android
# -----------------------------------------------------------------------------
class GoogleAuthRequest(BaseModel):
    # `id_token` es la única fuente de identidad. `google_id` y `email` se
    # aceptan solo por compatibilidad de clientes y se ignoran.
    id_token: str
    google_id: Optional[str] = None
    email: Optional[str] = None
    full_name: Optional[str] = None
    avatar_url: Optional[str] = None
    estimated_age: Optional[int] = 68
    gender_identity: Optional[str] = "No especificado"
    city: Optional[str] = "Santiago, Chile"


class UserCreateRequest(BaseModel):
    full_name: str
    email: Optional[str] = None
    birth_date: Optional[str] = None
    birth_year: Optional[int] = None
    estimated_age: Optional[int] = None
    gender_identity: Optional[str] = "Mujer"
    city: Optional[str] = "Santiago, Chile"
    avatar_url: Optional[str] = None
    initial_tastes: Optional[List[str]] = None
    emergency_contact_name: Optional[str] = None
    emergency_contact_phone: Optional[str] = None
    preferred_address: Optional[str] = None
    short_quote: Optional[str] = None


class UserLoginRequest(BaseModel):
    identifier: str
    password: Optional[str] = None


class DemographicsUpdateRequest(BaseModel):
    full_name: Optional[str] = None
    birth_date: Optional[str] = None
    birth_year: Optional[int] = None
    gender_identity: Optional[str] = None
    city: Optional[str] = None


class BioUpdateRequest(BaseModel):
    bio_ai: str


class TasteActionRequest(BaseModel):
    action: str = Field(default="add", description="add o remove")
    taste_name: str
    category: str = "general"


class TasteStoryCreateRequest(BaseModel):
    title: str
    subtitle: str
    description: str
    tags: List[str] = []
    icon_category: str = "heart"
    is_sensitive: bool = False
    explicit_consent: bool = False
    privacy_level: str = "public_profile"
    learned_from: str = "Conversación con Fifo"


class SocialPostCreateRequest(BaseModel):
    content: str
    category: str = "Bienestar"
    is_sensitive: bool = False
    explicit_consent: bool = False
    accent_color_hex: int = 0xFF38BDF8


class ReminderCreateRequest(BaseModel):
    title: str
    time_str: str
    category: str = "medication"
    repeat_rule: str = "daily"
    spoken_text: Optional[str] = None


class ReminderUpdateRequest(BaseModel):
    title: Optional[str] = None
    time_str: Optional[str] = None
    category: Optional[str] = None
    repeat_rule: Optional[str] = None
    is_completed: Optional[bool] = None
    spoken_text: Optional[str] = None


class InterestTagsUpdateRequest(BaseModel):
    interest_tags: List[str]


class MemoryCreateRequest(BaseModel):
    emoji: str = "⭐"
    title: str
    detail: str
    learned_date_label: str = "Aprendido recién"


class RelationalContactCreateRequest(BaseModel):
    contact_name: str
    phone_number: Optional[str] = None
    relationship_role: str = "Contacto del teléfono"
    closeness_score: float = Field(default=0.5, ge=0.0, le=1.0)
    trust_tier: int = Field(default=2, ge=1, le=4)
    emotional_valence: str = "afectuoso"
    contextual_memory: Optional[str] = None
    alias: Optional[str] = None
    linked_conversation_ids: Optional[List[str]] = None


class RelationalContactUpdateRequest(BaseModel):
    closeness_score: Optional[float] = Field(default=None, ge=0.0, le=1.0)
    relationship_role: Optional[str] = None
    phone_number: Optional[str] = None
    emotional_valence: Optional[str] = None
    contextual_memory: Optional[str] = None
    alias: Optional[str] = None
    linked_conversation_ids: Optional[List[str]] = None


class DailyRoutineCreateRequest(BaseModel):
    routine_name: str
    category: str = "medication"
    time_anchor: str = "morning"
    typical_time_str: Optional[str] = None
    frequency_rule: str = "daily"
    confidence_score: float = Field(default=0.8, ge=0.0, le=1.0)
    notes: Optional[str] = None


class DailyRoutineUpdateRequest(BaseModel):
    confidence_score: Optional[float] = None
    typical_time_str: Optional[str] = None
    notes: Optional[str] = None
    is_active: Optional[bool] = None


class ConversationSaveRequest(BaseModel):
    title: str
    summary: str
    primary_tag: str = "Conversación"
    duration_seconds: int = 180
    detected_mood: str = "tranquilo"
    key_topics: List[str] = []
    named_entities: List[str] = []
    turns: List[Dict[str, Any]] = []
    full_transcript: Optional[str] = None


class ConversationAnalyzeAndConsolidateRequest(BaseModel):
    turns: List[Dict[str, Any]]
    session_id: Optional[str] = None
    duration_seconds: int = 180
    primary_tag: str = "Conversación"
    mentioned_persons: Optional[List[Dict[str, Any]]] = None
    groq_api_key: Optional[str] = None


class RecallContextRequest(BaseModel):
    query: str


class IdentifyContactRequest(BaseModel):
    caller_name: Optional[str] = None
    phone_number: Optional[str] = None


class LogCallEventRequest(BaseModel):
    action: str = Field(description="answer, hangup, incoming, dialed, missed")
    caller_name: str
    phone_number: Optional[str] = None
    duration_seconds: int = 0
    notes: Optional[str] = None


class NavigationContextRequest(BaseModel):
    destination: str
    current_lat: Optional[float] = None
    current_lon: Optional[float] = None
    hour: Optional[int] = None


class DeviceLocationUpdateRequest(BaseModel):
    is_connected: Optional[bool] = None
    last_connected_time: Optional[str] = None
    latitude: Optional[float] = None
    longitude: Optional[float] = None
    address: Optional[str] = None
    room_hint: Optional[str] = None
    rssi: Optional[int] = None
    is_beeping: Optional[bool] = None



# -----------------------------------------------------------------------------
# Endpoints de Salud y Listado General de Usuarios
# -----------------------------------------------------------------------------
@app.get("/health")
def health_check():
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("SELECT COUNT(*) AS total_users FROM users")
        users_cnt = cursor.fetchone()["total_users"]
        cursor.execute("SELECT COUNT(*) AS total_posts FROM social_posts")
        posts_cnt = cursor.fetchone()["total_posts"]
        cursor.execute("SELECT COUNT(*) AS total_fragments FROM conversation_fragments")
        frags_cnt = cursor.fetchone()["total_fragments"]
        return {
            "status": "ok",
            "database": DB_NAME,
            "counts": {
                "users": users_cnt,
                "social_posts": posts_cnt,
                "conversation_fragments": frags_cnt
            }
        }
    except Exception:
        raise HTTPException(status_code=500, detail="Error de conexión a la base de datos")
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.get("/users", dependencies=[Depends(require_device_token)])
def list_all_users(
    limit: int = Query(default=50, ge=1, le=100, description="Máximo de perfiles por página"),
    offset: int = Query(default=0, ge=0, description="Desplazamiento de la página"),
):
    """Lista paginada y minimizada de perfiles para el dispositivo de confianza.

    No expone email, contactos de emergencia, dirección ni intereses: solo lo
    necesario para el selector de perfiles de la app.
    """
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("""
            SELECT u.id, u.full_name, u.estimated_age, u.city, u.short_quote,
                   u.avatar_bg_hex, p.bio_ai
            FROM users u
            LEFT JOIN user_profiles p ON p.user_id = u.id
            ORDER BY u.id ASC
            LIMIT %s OFFSET %s
        """, (limit, offset))
        users = cursor.fetchall()
        for u in users:
            cursor.execute("SELECT name FROM tastes WHERE user_id = %s AND is_active = 1", (u["id"],))
            u["tastes"] = [r["name"] for r in cursor.fetchall()]
        return {"users": users, "limit": limit, "offset": offset}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/auth/google")
def authenticate_google_user(req: GoogleAuthRequest):
    """Autentica o vincula una cuenta de Google verificando el `id_token`.

    La identidad (`sub` y `email`) sale únicamente del token verificado por
    Google. No se fusionan cuentas por email: si el correo ya pertenece a otro
    perfil, se responde 409 y el usuario debe entrar por su método original.
    """
    claims = verify_google_id_token(req.id_token)
    google_id = claims["google_id"]
    verified_email = claims["email"] if claims["email_verified"] else ""
    display_name = claims["name"] or (req.full_name or "").strip() or "Usuario de Google"
    avatar_url = claims["picture"] or req.avatar_url

    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        # 1. Solo se reconoce la cuenta por su google_id verificado.
        cursor.execute("""
            SELECT u.*, p.bio_ai, p.emergency_contact_name, p.emergency_contact_phone, p.preferred_address
            FROM users u
            LEFT JOIN user_profiles p ON p.user_id = u.id
            WHERE u.google_id = %s
            LIMIT 1
        """, (google_id,))
        existing = cursor.fetchone()

        if existing:
            updates = []
            params = []
            if avatar_url and avatar_url != existing.get("avatar_url"):
                updates.append("avatar_url = %s")
                params.append(avatar_url)
            if updates:
                params.append(existing["id"])
                cursor.execute(f"UPDATE users SET {', '.join(updates)} WHERE id = %s", tuple(params))

            return {
                "status": "ok",
                "action": "login",
                "user_id": existing["id"],
                "user": existing,
                "message": f"Sesión iniciada con Google para {existing['full_name']}"
            }

        # 2. Sin fusión por email: un correo ya registrado exige su flujo original.
        if verified_email:
            cursor.execute("SELECT id FROM users WHERE LOWER(email) = %s LIMIT 1", (verified_email,))
            if cursor.fetchone():
                raise HTTPException(
                    status_code=409,
                    detail="Ese correo ya tiene una cuenta. Inicia sesión con el método original.",
                )

        # 3. Crear un perfil nuevo a partir de las claims verificadas.
        raw_slug = re.sub(r'[^a-zA-Z0-9]', '', display_name.lower().split()[0])[:8] or "user"
        user_id = f"usr_g_{raw_slug}_{uuid.uuid4().hex[:6]}"

        age = req.estimated_age if (req.estimated_age and 18 <= req.estimated_age <= 120) else 68
        birth_year = CURRENT_YEAR - age
        birth_date = f"Año {birth_year}"
        gender = req.gender_identity or "No especificado"
        city = req.city or "Santiago, Chile"
        avatar_bg = 4293514751

        short_quote = "Conociendo a Fifo a través de Google."
        cursor.execute("""
            INSERT INTO users (id, google_id, full_name, email, birth_date, birth_year, estimated_age, gender_identity, city, avatar_url, avatar_bg_hex, short_quote)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
        """, (user_id, google_id, display_name, verified_email or None, birth_date, birth_year, age,
              gender, city, avatar_url, avatar_bg, short_quote))

        bio_ai = f"¡Hola! Soy {display_name}. Me alegra mucho unirme a Fifo mediante Google para compartir anécdotas, recordar momentos y descubrir nuevas amistades."
        default_tags = ["Música clásica", "Paseos al aire libre", "Conversaciones con Fifo", "Recuerdos familiares"]
        cursor.execute("""
            INSERT INTO user_profiles (user_id, bio_ai, interest_tags, emergency_contact_name, emergency_contact_phone, preferred_address, continuous_listening_enabled)
            VALUES (%s, %s, %s, NULL, NULL, NULL, 0)
        """, (user_id, bio_ai, json.dumps(default_tags)))

        initial_tastes = [
            ("Música clásica", "musica"),
            ("Paseos al aire libre", "naturaleza"),
            ("Conversaciones con Fifo", "bienestar")
        ]
        for tname, tcat in initial_tastes:
            cursor.execute("""
                INSERT INTO tastes (id, user_id, name, category, is_active)
                VALUES (%s, %s, %s, %s, 1)
            """, (f"tst_{uuid.uuid4().hex[:8]}", user_id, tname, tcat))

        cursor.execute("""
            INSERT INTO memories (id, user_id, emoji, title, detail, learned_date_label)
            VALUES (%s, %s, '👋', 'Bienvenida con Google', %s, 'Hoy')
        """, (
            f"mem_{uuid.uuid4().hex[:8]}",
            user_id,
            f"Iniciaste sesión con tu cuenta de Google ({verified_email or 'verificada'}). ¡Fifo está feliz de acompañarte cada día!"
        ))

        cursor.execute("""
            INSERT INTO device_locations (device_id, user_id, is_connected, last_known_room)
            VALUES (%s, %s, 0, 'Sala de estar')
        """, (f"dev_{user_id}", user_id))

        return {
            "status": "ok",
            "action": "created",
            "user_id": user_id,
            "user": {
                "id": user_id,
                "full_name": display_name,
                "email": verified_email,
                "estimated_age": age,
                "city": city,
                "bio_ai": bio_ai
            },
            "message": f"Nuevo perfil creado para {display_name} con Google"
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users")
def create_user_profile(req: UserCreateRequest):
    """Crea un nuevo perfil de usuario en la base de datos MySQL (onboarding o registro manual)."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        try:
            clean_name = req.full_name.strip()
            if not clean_name:
                raise HTTPException(status_code=400, detail="El nombre completo es obligatorio")

            raw_slug = re.sub(r'[^a-zA-Z0-9]', '', clean_name.lower().split()[0])[:8] or "user"
            user_id = f"usr_{raw_slug}_{uuid.uuid4().hex[:6]}"

            age = req.estimated_age
            byear = req.birth_year
            if byear and not age:
                age = max(18, min(120, 2026 - byear))
            elif age and not byear:
                byear = 2026 - age
            else:
                age = age or 68
                byear = byear or 1958

            bdate = req.birth_date or f"Año {byear}"
            gender = req.gender_identity or "Mujer"
            city = req.city or "Santiago, Chile"

            if req.email and req.email.strip():
                clean_email = req.email.strip().lower()
                cursor.execute("SELECT id FROM users WHERE LOWER(email) = %s", (clean_email,))
                if cursor.fetchone():
                    clean_email = f"{raw_slug}_{uuid.uuid4().hex[:4]}@fifo.app"
            else:
                clean_email = f"{raw_slug}_{uuid.uuid4().hex[:6]}@fifo.app"

            short_quote = req.short_quote or "Me alegra compartir mi día a día con Fifo."
            avatar_bg = 4293514751

            cursor.execute("""
                INSERT INTO users (id, full_name, email, birth_date, birth_year, estimated_age, gender_identity, city, avatar_url, avatar_bg_hex, short_quote)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
            """, (user_id, clean_name, clean_email, bdate, byear, age, gender, city, req.avatar_url, avatar_bg, short_quote))

            tastes_list = req.initial_tastes or ["Música clásica", "Paseos en el parque", "Cocina tradicional"]
            tastes_snippet = ", ".join(tastes_list[:3])
            bio_ai = f"Amante de {tastes_snippet}. Disfruta conversar con calma sobre sus pasatiempos favoritos y compartir anécdotas de su vida diaria con Fifo."

            cursor.execute("""
                INSERT INTO user_profiles (user_id, bio_ai, interest_tags, emergency_contact_name, emergency_contact_phone, preferred_address, continuous_listening_enabled)
                VALUES (%s, %s, %s, %s, %s, %s, 0)
            """, (user_id, bio_ai, json.dumps(tastes_list), req.emergency_contact_name, req.emergency_contact_phone, req.preferred_address))

            for tname in tastes_list:
                tname_clean = tname.strip()
                if not tname_clean:
                    continue
                cursor.execute("""
                    INSERT INTO tastes (id, user_id, name, category, is_active)
                    VALUES (%s, %s, %s, 'general', 1)
                    ON DUPLICATE KEY UPDATE is_active = 1
                """, (f"tst_{uuid.uuid4().hex[:8]}", user_id, tname_clean))

            cursor.execute("""
                INSERT INTO memories (id, user_id, emoji, title, detail, learned_date_label)
                VALUES (%s, %s, '🌱', 'Inicio de tu camino con Fifo', %s, 'Hoy')
            """, (
                f"mem_{uuid.uuid4().hex[:8]}",
                user_id,
                f"¡Hola {clean_name}! Hoy creamos tu espacio en Fifo. Comenzaremos recordando tus gustos por {tastes_snippet}."
            ))

            cursor.execute("""
                INSERT INTO device_locations (device_id, user_id, is_connected, last_known_room)
                VALUES (%s, %s, 0, 'Sala de estar')
            """, (f"dev_{user_id}", user_id))


            return {
                "status": "ok",
                "action": "created",
                "user_id": user_id,
                "user": {
                    "id": user_id,
                    "full_name": clean_name,
                    "email": clean_email,
                    "birth_date": bdate,
                    "birth_year": byear,
                    "estimated_age": age,
                    "gender_identity": gender,
                    "city": city,
                    "bio_ai": bio_ai,
                    "tastes": tastes_list
                },
                "message": f"Perfil creado exitosamente para {clean_name}"
            }
        except HTTPException:
            raise
        except Exception:
            raise HTTPException(status_code=500, detail="Error creando perfil de usuario")
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/auth/login", dependencies=[Depends(require_device_token)])
def login_user(req: UserLoginRequest):
    """Inicia sesión con un usuario existente desde el dispositivo de confianza.

    Ya no existe el inicio de sesión anónimo por nombre: la credencial es el
    secreto del dispositivo (`X-Fifo-Device-Token`). En producción sin ese
    secreto configurado la ruta falla cerrada (ver `require_device_token`).
    """
    ident = (req.identifier or "").strip()
    if not ident or len(ident) > 180:
        raise HTTPException(status_code=400, detail="Identificador inválido")

    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        # Coincidencia exacta por id, email o nombre completo; sin LIKE difuso.
        cursor.execute("""
            SELECT u.*, p.bio_ai, p.emergency_contact_name, p.emergency_contact_phone, p.preferred_address
            FROM users u
            LEFT JOIN user_profiles p ON p.user_id = u.id
            WHERE u.id = %s OR LOWER(u.email) = LOWER(%s) OR LOWER(u.full_name) = LOWER(%s)
            LIMIT 1
        """, (ident, ident, ident))
        user = cursor.fetchone()
        if not user:
            raise HTTPException(status_code=404, detail=f"No se encontró ningún usuario con '{ident}'")

        return {
            "status": "ok",
            "user_id": user["id"],
            "user": user,
            "message": f"Sesión iniciada como {user['full_name']}"
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# Endpoint Maestro de Sincronización para FifoDataRepository.kt (Android)
# -----------------------------------------------------------------------------
@app.get("/users/{user_id}/sync")
def sync_user_bundle(user_id: str):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        # 1. Usuario y perfil
        cursor.execute("""
            SELECT u.*, p.bio_ai, p.emergency_contact_name, p.emergency_contact_phone,
                   p.preferred_address, p.continuous_listening_enabled, p.interest_tags
            FROM users u
            LEFT JOIN user_profiles p ON p.user_id = u.id
            WHERE u.id = %s
        """, (user_id,))
        user = cursor.fetchone()
        if not user:
            raise HTTPException(status_code=404, detail=f"Usuario '{user_id}' no encontrado")

        # 2. Gustos activos
        cursor.execute("""
            SELECT id, name, category FROM tastes
            WHERE user_id = %s AND is_active = 1
            ORDER BY learned_at ASC
        """, (user_id,))
        tastes = [row["name"] for row in cursor.fetchall()]

        # 3. Historias detalladas de gustos (taste_stories)
        cursor.execute("""
            SELECT id, title, subtitle, description, tags, icon_category, learned_from
            FROM taste_stories
            WHERE user_id = %s
            ORDER BY created_at DESC
        """, (user_id,))
        taste_stories = []
        for row in cursor.fetchall():
            row["tags"] = parse_json_col(row["tags"], [])
            taste_stories.append(row)

        # 4. Publicaciones sociales del usuario y feed general de Fifo Amigos
        cursor.execute("""
            SELECT id, user_id, author_name AS author, author_age AS age, relation_label AS relation,
                   category, time_ago_label AS timeAgo, content, likes_count AS likes,
                   comments_count AS commentsCount, accent_color_hex AS accentColorHex
            FROM social_posts
            ORDER BY created_at DESC
        """)
        all_social_posts = cursor.fetchall()
        user_social_posts = [p for p in all_social_posts if p["user_id"] == user_id]

        # 5. Recuerdos puntuales (memories)
        cursor.execute("""
            SELECT id, emoji, title, detail, learned_date_label AS learnedDate
            FROM memories
            WHERE user_id = %s
            ORDER BY created_at DESC
        """, (user_id,))
        memories = cursor.fetchall()

        # 6. Recordatorios y alarmas
        cursor.execute("""
            SELECT id, title, time_str AS timeStr, category, is_completed AS isCompleted, repeat_rule, spoken_text
            FROM reminders_and_events
            WHERE user_id = %s
            ORDER BY is_completed ASC, time_str ASC
        """, (user_id,))
        reminders = []
        for r in cursor.fetchall():
            r["isCompleted"] = bool(r["isCompleted"])
            reminders.append(r)

        # 7. Conversaciones pasadas resumidas (UI)
        cursor.execute("""
            SELECT id, title, date_label AS date, duration_label AS duration,
                   summary, topic_tag AS tag, icon_name AS iconName
            FROM past_conversations
            WHERE user_id = %s
            ORDER BY recorded_at DESC
        """, (user_id,))
        past_conversations = cursor.fetchall()

        # 8. Fragmentos compactos para el LLM (conversation_fragments)
        cursor.execute("""
            SELECT id, server_conversation_id AS serverConversationId,
                   key_topics AS keyTopics, named_entities AS namedEntities,
                   detected_mood AS detectedMood, compact_summary AS compactSummary,
                   primary_tag AS primaryTag, duration_seconds AS durationSeconds,
                   CAST(recorded_at AS CHAR) AS recordedAt
            FROM conversation_fragments
            WHERE user_id = %s
            ORDER BY recorded_at DESC
        """, (user_id,))
        fragments = []
        for f in cursor.fetchall():
            f["keyTopics"] = parse_json_col(f["keyTopics"], [])
            f["namedEntities"] = parse_json_col(f["namedEntities"], [])
            fragments.append(f)

        # 9. Ubicación del dispositivo físico ESP32
        cursor.execute("""
            SELECT device_id AS deviceId, is_connected AS isConnected,
                   last_connected_time AS lastConnectedTime,
                   last_known_latitude AS lastKnownLatitude,
                   last_known_longitude AS lastKnownLongitude,
                   last_known_address AS lastKnownAddress,
                   last_known_room AS lastKnownRoom,
                   signal_strength_rssi AS signalStrengthRssi,
                   is_beeping AS isBeeping
            FROM device_locations
            WHERE user_id = %s
            LIMIT 1
        """, (user_id,))
        device_loc = cursor.fetchone()
        if device_loc:
            device_loc["isConnected"] = bool(device_loc["isConnected"])
            device_loc["isBeeping"] = bool(device_loc["isBeeping"])

        # 10. Comunidad: Perfiles de otros usuarios y Actividades
        cursor.execute("""
            SELECT u.id, u.full_name, u.estimated_age AS age, u.short_quote AS quote,
                   u.avatar_bg_hex AS avatarBgHex,
                   uf.status AS friendshipStatus, uf.shared_tastes_count AS sharedTastesCount
            FROM users u
            LEFT JOIN user_friendships uf ON uf.user_id = %s AND uf.friend_user_id = u.id
            WHERE u.id != %s
            ORDER BY u.id ASC
        """, (user_id, user_id))
        community_profiles = cursor.fetchall()
        for cp in community_profiles:
            cursor.execute("SELECT name FROM tastes WHERE user_id = %s AND is_active = 1", (cp["id"],))
            cp["tags"] = [t["name"] for t in cursor.fetchall()]

        cursor.execute("""
            SELECT a.id, a.title, a.spots_label AS spots, a.date_label AS date,
                   a.location_name AS location, a.distance_label AS distance, a.icon_category AS iconCategory,
                   CASE WHEN ap.status = 'joined' THEN 1 ELSE 0 END AS isJoined
            FROM community_activities a
            LEFT JOIN activity_participants ap ON ap.activity_id = a.id AND ap.user_id = %s
            ORDER BY a.id ASC
        """, (user_id,))
        activities = []
        for act in cursor.fetchall():
            act["isJoined"] = bool(act["isJoined"])
            activities.append(act)

        # 11. Grafo Social & Contactos Relacionales con Puntuación de Cercanía
        cursor.execute("""
            SELECT id, contact_name AS contactName, phone_number AS phoneNumber,
                   relationship_role AS relationshipRole, closeness_score AS closenessScore,
                   trust_tier AS trustTier, emotional_valence AS emotionalValence,
                   contextual_memory AS contextualMemory, mention_count AS mentionCount,
                   linked_conversation_ids AS linkedConversationIds,
                   CAST(last_mentioned_at AS CHAR) AS lastMentionedAt
            FROM user_contacts_relational
            WHERE user_id = %s
            ORDER BY closeness_score DESC, mention_count DESC
        """, (user_id,))
        relational_contacts = cursor.fetchall()
        for rc in relational_contacts:
            rc["linkedConversationIds"] = parse_json_col(rc.get("linkedConversationIds"), [])

        # 12. Hábitos y Patrones de Vida Diaria (Rutinas Circadianas)
        cursor.execute("""
            SELECT id, routine_name AS routineName, category, time_anchor AS timeAnchor,
            typical_time_str AS typicalTimeStr, frequency_rule AS frequencyRule,
            confidence_score AS confidenceScore, notes, is_active AS isActive
            FROM user_daily_routines
            WHERE user_id = %s AND is_active = 1
            ORDER BY typical_time_str ASC, confidence_score DESC
        """, (user_id,))
        daily_routines = []
        for r in cursor.fetchall():
            r["isActive"] = bool(r["isActive"])
            daily_routines.append(r)


        return {
            "userProfile": {
                "id": user["id"],
                "fullName": user["full_name"],
                "email": user["email"],
                "birthDate": user["birth_date"],
                "birthYear": user["birth_year"],
                "estimatedAge": user["estimated_age"],
                "genderIdentity": user["gender_identity"],
                "city": user["city"],
                "bioAi": user["bio_ai"] or "",
                "emergencyContactName": user["emergency_contact_name"] or "",
                "emergencyContactPhone": user["emergency_contact_phone"] or "",
                "preferredAddress": user["preferred_address"] or "",
                "interestTags": parse_json_col(user.get("interest_tags"), [])
            },
            "tastes": tastes,
            "tasteStories": taste_stories,
            "userSocialPosts": user_social_posts,
            "communityFeedPosts": all_social_posts,
            "memories": memories,
            "reminders": reminders,
            "pastConversations": past_conversations,
            "conversationFragments": fragments,
            "deviceLocation": device_loc,
            "communityProfiles": community_profiles,
            "activities": activities,
            "relationalContacts": relational_contacts,
            "dailyRoutines": daily_routines
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# Endpoints de Mutaciones (Skills de Fifo y Acciones de Usuario)
# -----------------------------------------------------------------------------
@app.patch("/users/{user_id}/demographics")
def update_demographics(user_id: str, req: DemographicsUpdateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("SELECT * FROM users WHERE id = %s", (user_id,))
        current = cursor.fetchone()
        if not current:
            raise HTTPException(status_code=404, detail="Usuario no encontrado")

        new_name = req.full_name if req.full_name else current["full_name"]
        new_bdate = req.birth_date if req.birth_date else current["birth_date"]
        new_byear = req.birth_year if req.birth_year else current["birth_year"]
        new_age = (2026 - req.birth_year) if req.birth_year else current["estimated_age"]
        new_gender = req.gender_identity if req.gender_identity else current["gender_identity"]
        new_city = req.city if req.city else current["city"]

        cursor.execute("""
            UPDATE users
            SET full_name = %s, birth_date = %s, birth_year = %s,
                estimated_age = %s, gender_identity = %s, city = %s
            WHERE id = %s
        """, (new_name, new_bdate, new_byear, new_age, new_gender, new_city, user_id))
        return {"status": "updated", "user_id": user_id, "estimated_age": new_age}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.put("/users/{user_id}/bio")
def update_bio(user_id: str, req: BioUpdateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        cursor.execute("""
            INSERT INTO user_profiles (user_id, bio_ai)
            VALUES (%s, %s)
            ON DUPLICATE KEY UPDATE bio_ai = VALUES(bio_ai)
        """, (user_id, req.bio_ai))
        return {"status": "updated", "user_id": user_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/tastes")
def manage_tastes(user_id: str, req: TasteActionRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        if req.action.lower() == "remove":
            cursor.execute("""
                UPDATE tastes SET is_active = 0
                WHERE user_id = %s AND LOWER(name) = LOWER(%s)
            """, (user_id, req.taste_name.strip()))
            affected = cursor.rowcount
            return {"status": "removed", "taste": req.taste_name, "affected": affected}
        else:
            taste_id = f"tst_{uuid.uuid4().hex[:8]}"
            cursor.execute("""
                INSERT INTO tastes (id, user_id, name, category, is_active)
                VALUES (%s, %s, %s, %s, 1)
                ON DUPLICATE KEY UPDATE is_active = 1, category = VALUES(category)
            """, (taste_id, user_id, req.taste_name.strip(), req.category))
            return {"status": "added", "id": taste_id, "taste": req.taste_name}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/taste-stories")
def create_taste_story(user_id: str, req: TasteStoryCreateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        story_id = f"t_{uuid.uuid4().hex[:8]}"
        try:
            cursor.execute("""
                INSERT INTO taste_stories (
                    id, user_id, title, subtitle, description, tags,
                    icon_category, is_sensitive, explicit_consent, privacy_level, learned_from
                ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
            """, (
                story_id, user_id, req.title, req.subtitle, req.description,
                json.dumps(req.tags, ensure_ascii=False), req.icon_category,
                1 if req.is_sensitive else 0,
                1 if req.explicit_consent else 0,
                req.privacy_level, req.learned_from
            ))
        except MySQLError:
            raise HTTPException(status_code=400, detail="No se pudo guardar la historia")
        return {"status": "created", "id": story_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/social-posts")
def publish_social_post(user_id: str, req: SocialPostCreateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("SELECT full_name, estimated_age FROM users WHERE id = %s", (user_id,))
        u = cursor.fetchone()
        if not u:
            raise HTTPException(status_code=404, detail="Usuario no encontrado")

        first_name = u["full_name"].split(" ")[0]
        post_id = f"post_{uuid.uuid4().hex[:8]}"
        try:
            cursor.execute("""
                INSERT INTO social_posts (
                    id, user_id, author_name, author_age, relation_label,
                    category, content, time_ago_label, is_sensitive, explicit_consent,
                    likes_count, comments_count, accent_color_hex
                ) VALUES (%s, %s, %s, %s, %s, %s, %s, 'Recién publicado', %s, %s, 1, 0, %s)
            """, (
                post_id, user_id, first_name, u["estimated_age"],
                f"Comunidad Fifo · {req.category}", req.category, req.content,
                1 if req.is_sensitive else 0,
                1 if req.explicit_consent else 0,
                req.accent_color_hex
            ))
        except MySQLError:
            raise HTTPException(status_code=400, detail="No se pudo publicar la entrada")
        return {"status": "published", "id": post_id, "author": first_name}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/reminders")
def create_reminder(user_id: str, req: ReminderCreateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("SELECT full_name FROM users WHERE id = %s", (user_id,))
        u = cursor.fetchone()
        first_name = u["full_name"].split(" ")[0] if u else "Amiga"
        spoken = req.spoken_text or f"{first_name}, son las {req.time_str}: le recuerdo {req.title}."
        rem_id = f"rem_{uuid.uuid4().hex[:8]}"
        cursor.execute("""
            INSERT INTO reminders_and_events (
                id, user_id, title, time_str, repeat_rule, category, is_completed, spoken_text
            ) VALUES (%s, %s, %s, %s, %s, %s, 0, %s)
        """, (rem_id, user_id, req.title, req.time_str, req.repeat_rule, req.category, spoken))
        return {"status": "scheduled", "id": rem_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.patch("/reminders/{reminder_id}/complete")
def complete_reminder(reminder_id: str):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        cursor.execute("UPDATE reminders_and_events SET is_completed = 1 WHERE id = %s", (reminder_id,))
        return {"status": "completed", "id": reminder_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.patch("/reminders/{reminder_id}")
def update_reminder(reminder_id: str, req: ReminderUpdateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        updates = []
        vals = []
        if req.title is not None:
            updates.append("title = %s")
            vals.append(req.title)
        if req.time_str is not None:
            updates.append("time_str = %s")
            vals.append(req.time_str)
        if req.category is not None:
            updates.append("category = %s")
            vals.append(req.category)
        if req.repeat_rule is not None:
            updates.append("repeat_rule = %s")
            vals.append(req.repeat_rule)
        if req.is_completed is not None:
            updates.append("is_completed = %s")
            vals.append(1 if req.is_completed else 0)
        if req.spoken_text is not None:
            updates.append("spoken_text = %s")
            vals.append(req.spoken_text)

        if updates:
            vals.append(reminder_id)
            cursor.execute(f"UPDATE reminders_and_events SET {', '.join(updates)} WHERE id = %s", vals)

        return {"status": "updated", "id": reminder_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.delete("/reminders/{reminder_id}")
def delete_reminder(reminder_id: str):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        cursor.execute("DELETE FROM reminders_and_events WHERE id = %s", (reminder_id,))
        return {"status": "deleted", "id": reminder_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.put("/users/{user_id}/interest-tags")
def update_user_interest_tags(user_id: str, req: InterestTagsUpdateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        cursor.execute("""
            INSERT INTO user_profiles (user_id, interest_tags)
            VALUES (%s, %s)
            ON DUPLICATE KEY UPDATE interest_tags = VALUES(interest_tags)
        """, (user_id, json.dumps(req.interest_tags, ensure_ascii=False)))
        return {"status": "updated", "interestTags": req.interest_tags}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/memories")
def create_memory(user_id: str, req: MemoryCreateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        mem_id = f"m_{uuid.uuid4().hex[:8]}"
        cursor.execute("""
            INSERT INTO memories (id, user_id, emoji, title, detail, learned_date_label)
            VALUES (%s, %s, %s, %s, %s, %s)
        """, (mem_id, user_id, req.emoji, req.title, req.detail, req.learned_date_label))
        return {"status": "saved", "id": mem_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/conversations")
def save_conversation_dual_layer(user_id: str, req: ConversationSaveRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        srv_id = f"srv_conv_{uuid.uuid4().hex[:8]}"
        frag_id = f"frag_{uuid.uuid4().hex[:8]}"
        past_id = f"c_{uuid.uuid4().hex[:8]}"
        transcript = req.full_transcript or req.summary
        mins = max(1, req.duration_seconds // 60)

        cursor.execute("""
            INSERT INTO conversations_full (
                id, user_id, duration_seconds, turns_json, full_transcript,
                extracted_topics, named_entities, sentiment_trend
            ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
        """, (
            srv_id, user_id, req.duration_seconds,
            json.dumps(req.turns, ensure_ascii=False),
            transcript,
            json.dumps(req.key_topics, ensure_ascii=False),
            json.dumps(req.named_entities, ensure_ascii=False),
            req.detected_mood
        ))

        cursor.execute("""
            INSERT INTO conversation_fragments (
                id, user_id, server_conversation_id, key_topics, named_entities,
                detected_mood, compact_summary, primary_tag, duration_seconds
            ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s)
        """, (
            frag_id, user_id, srv_id,
            json.dumps(req.key_topics, ensure_ascii=False),
            json.dumps(req.named_entities, ensure_ascii=False),
            req.detected_mood, req.summary, req.primary_tag, req.duration_seconds
        ))

        cursor.execute("""
            INSERT INTO past_conversations (
                id, user_id, title, date_label, duration_label, duration_seconds, summary, topic_tag
            ) VALUES (%s, %s, %s, 'Hoy', %s, %s, %s, %s)
        """, (
            past_id, user_id, req.title, f"{mins} min", req.duration_seconds, req.summary, req.primary_tag
        ))

        return {
            "status": "saved",
            "server_conversation_id": srv_id,
            "fragment_id": frag_id,
            "past_conversation_id": past_id
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.patch("/users/{user_id}/device-location")
def update_device_location(user_id: str, req: DeviceLocationUpdateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("SELECT * FROM device_locations WHERE user_id = %s LIMIT 1", (user_id,))
        cur = cursor.fetchone()
        if not cur:
            raise HTTPException(status_code=404, detail="Dispositivo no encontrado para este usuario")

        is_conn = (1 if req.is_connected else 0) if req.is_connected is not None else cur["is_connected"]
        last_time = req.last_connected_time or ("Conectado ahora" if req.is_connected else cur["last_connected_time"])
        lat = req.latitude if req.latitude is not None else cur["last_known_latitude"]
        lon = req.longitude if req.longitude is not None else cur["last_known_longitude"]
        addr = req.address if req.address is not None else cur["last_known_address"]
        room = req.room_hint if req.room_hint is not None else cur["last_known_room"]
        rssi = req.rssi if req.rssi is not None else cur["signal_strength_rssi"]
        beep = (1 if req.is_beeping else 0) if req.is_beeping is not None else cur["is_beeping"]

        cursor.execute("""
            UPDATE device_locations
            SET is_connected = %s, last_connected_time = %s,
                last_known_latitude = %s, last_known_longitude = %s,
                last_known_address = %s, last_known_room = %s,
                signal_strength_rssi = %s, is_beeping = %s
            WHERE device_id = %s
        """, (is_conn, last_time, lat, lon, addr, room, rssi, beep, cur["device_id"]))
        return {"status": "updated", "device_id": cur["device_id"]}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# Endpoints de Grafo Social & Contactos Relacionales (Closeness Scoring)
# -----------------------------------------------------------------------------
@app.get("/users/{user_id}/contacts-relational")
def list_user_relational_contacts(user_id: str):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("""
            SELECT id, contact_name AS contactName, phone_number AS phoneNumber,
                   relationship_role AS relationshipRole, closeness_score AS closenessScore,
                   trust_tier AS trustTier, emotional_valence AS emotionalValence,
                   contextual_memory AS contextualMemory, mention_count AS mentionCount,
                   linked_conversation_ids AS linkedConversationIds,
                   CAST(last_mentioned_at AS CHAR) AS lastMentionedAt
            FROM user_contacts_relational
            WHERE user_id = %s
            ORDER BY closeness_score DESC, mention_count DESC
        """, (user_id,))
        contacts = []
        for row in cursor.fetchall():
            row["linkedConversationIds"] = parse_json_col(row["linkedConversationIds"], [])
            contacts.append(row)
        return {"contacts": contacts}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/contacts-relational")
def create_user_relational_contact(user_id: str, req: RelationalContactCreateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        c_name = req.contact_name.strip()
        c_phone = req.phone_number.strip() if req.phone_number else None

        # Verificar si el contacto ya existe para evitar duplicados
        cursor.execute("""
            SELECT id, closeness_score, contextual_memory, relationship_role, phone_number, linked_conversation_ids
            FROM user_contacts_relational
            WHERE user_id = %s AND (
                LOWER(contact_name) = LOWER(%s)
                OR (%s IS NOT NULL AND phone_number = %s)
            ) LIMIT 1
        """, (user_id, c_name, c_phone, c_phone))
        existing = cursor.fetchone()

        req_linked = req.linked_conversation_ids or []

        if existing:
            contact_id = existing["id"]
            new_score = max(float(existing["closeness_score"]), float(req.closeness_score))
            new_phone = c_phone or existing["phone_number"]
            new_role = req.relationship_role if existing["relationship_role"] in ("Contacto del teléfono", "Desconocido") else existing["relationship_role"]
            new_memory = req.contextual_memory or existing["contextual_memory"]
            existing_linked = parse_json_col(existing["linked_conversation_ids"], [])
            merged_linked = list(dict.fromkeys(existing_linked + req_linked))

            cursor.execute("""
                UPDATE user_contacts_relational
                SET phone_number = %s, relationship_role = %s, closeness_score = %s,
                    trust_tier = %s, emotional_valence = %s, contextual_memory = %s,
                    linked_conversation_ids = %s
                WHERE id = %s
            """, (new_phone, new_role, new_score, req.trust_tier, req.emotional_valence, new_memory,
                  json.dumps(merged_linked, ensure_ascii=False), contact_id))
            return {"status": "updated", "id": contact_id, "linkedConversationIds": merged_linked}
        else:
            contact_id = f"ctc_rel_{uuid.uuid4().hex[:8]}"
            cursor.execute("""
                INSERT INTO user_contacts_relational (
                    id, user_id, contact_name, phone_number, relationship_role,
                    closeness_score, trust_tier, emotional_valence, contextual_memory,
                    mention_count, linked_conversation_ids
                ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, 1, %s)
            """, (
                contact_id, user_id, c_name, c_phone,
                req.relationship_role.strip(), req.closeness_score, req.trust_tier,
                req.emotional_valence, req.contextual_memory,
                json.dumps(req_linked, ensure_ascii=False)
            ))
            return {"status": "created", "id": contact_id, "linkedConversationIds": req_linked}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/contacts-relational/sync")
def sync_user_relational_contacts_batch(user_id: str, contacts: List[RelationalContactCreateRequest]):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        synced_count = 0
        for req in contacts:
            c_name = req.contact_name.strip()
            c_phone = req.phone_number.strip() if req.phone_number else None
            if not c_name:
                continue
            cursor.execute("""
                SELECT id, relationship_role, phone_number, linked_conversation_ids
                FROM user_contacts_relational
                WHERE user_id = %s AND (
                    LOWER(contact_name) = LOWER(%s)
                    OR (%s IS NOT NULL AND phone_number = %s)
                ) LIMIT 1
            """, (user_id, c_name, c_phone, c_phone))
            existing = cursor.fetchone()
            req_linked = req.linked_conversation_ids or []

            if existing:
                contact_id = existing["id"]
                new_phone = c_phone or existing["phone_number"]
                new_role = req.relationship_role if existing["relationship_role"] in ("Contacto del teléfono", "Desconocido") else existing["relationship_role"]
                existing_linked = parse_json_col(existing["linked_conversation_ids"], [])
                merged_linked = list(dict.fromkeys(existing_linked + req_linked))

                cursor.execute("""
                    UPDATE user_contacts_relational
                    SET phone_number = %s, relationship_role = %s, linked_conversation_ids = %s
                    WHERE id = %s
                """, (new_phone, new_role, json.dumps(merged_linked, ensure_ascii=False), contact_id))
            else:
                contact_id = f"ctc_rel_{uuid.uuid4().hex[:8]}"
                cursor.execute("""
                    INSERT INTO user_contacts_relational (
                        id, user_id, contact_name, phone_number, relationship_role,
                        closeness_score, trust_tier, emotional_valence, contextual_memory,
                        mention_count, linked_conversation_ids
                    ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, 0, %s)
                """, (
                    contact_id, user_id, c_name, c_phone,
                    req.relationship_role.strip(), req.closeness_score, req.trust_tier,
                    req.emotional_valence, req.contextual_memory,
                    json.dumps(req_linked, ensure_ascii=False)
                ))
            synced_count += 1
        return {"status": "synced", "count": synced_count}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.patch("/users/{user_id}/contacts-relational/{contact_id}")
def update_user_relational_contact(user_id: str, contact_id: str, req: RelationalContactUpdateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("SELECT * FROM user_contacts_relational WHERE id = %s AND user_id = %s", (contact_id, user_id))
        cur = cursor.fetchone()
        if not cur:
            raise HTTPException(status_code=404, detail="Contacto relacional no encontrado")

        score = req.closeness_score if req.closeness_score is not None else cur["closeness_score"]
        role = req.relationship_role if req.relationship_role is not None else cur["relationship_role"]
        phone = req.phone_number if req.phone_number is not None else cur["phone_number"]
        valence = req.emotional_valence if req.emotional_valence is not None else cur["emotional_valence"]
        memory = req.contextual_memory if req.contextual_memory is not None else cur["contextual_memory"]
        existing_linked = parse_json_col(cur.get("linked_conversation_ids"), [])
        new_linked = req.linked_conversation_ids if req.linked_conversation_ids is not None else existing_linked

        cursor.execute("""
            UPDATE user_contacts_relational
            SET closeness_score = %s, relationship_role = %s, phone_number = %s,
                emotional_valence = %s, contextual_memory = %s, linked_conversation_ids = %s
            WHERE id = %s AND user_id = %s
        """, (score, role, phone, valence, memory, json.dumps(new_linked, ensure_ascii=False), contact_id, user_id))
        return {"status": "updated", "id": contact_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.get("/users/{user_id}/contacts-relational/{contact_id}/conversations")
def get_contact_linked_conversations(user_id: str, contact_id: str):
    """Recupera todas las conversaciones completas asociadas a una persona en el servidor."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("""
            SELECT id, contact_name AS contactName, relationship_role AS relationshipRole,
                   closeness_score AS closenessScore, contextual_memory AS contextualMemory,
                   linked_conversation_ids AS linkedConversationIds
            FROM user_contacts_relational
            WHERE id = %s AND user_id = %s
        """, (contact_id, user_id))
        contact = cursor.fetchone()
        if not contact:
            raise HTTPException(status_code=404, detail="Contacto no encontrado")

        linked_ids = parse_json_col(contact["linkedConversationIds"], [])
        cursor.execute("""
            SELECT conversation_id, snippet_mention
            FROM contact_conversation_mentions
            WHERE contact_id = %s AND user_id = %s
        """, (contact_id, user_id))
        for m in cursor.fetchall():
            if m["conversation_id"] not in linked_ids:
                linked_ids.append(m["conversation_id"])

        conversations = []
        if linked_ids:
            fmt = ",".join(["%s"] * len(linked_ids))
            cursor.execute(f"""
                SELECT cfull.id, cfull.duration_seconds AS durationSeconds,
                       cfull.turns_json AS turnsJson, cfull.full_transcript AS fullTranscript,
                       cfull.sentiment_trend AS sentimentTrend,
                       CAST(cfull.created_at AS CHAR) AS createdAt,
                       cf.compact_summary AS compactSummary, cf.primary_tag AS primaryTag
                FROM conversations_full cfull
                LEFT JOIN conversation_fragments cf ON cf.server_conversation_id = cfull.id
                WHERE cfull.id IN ({fmt}) AND cfull.user_id = %s
                ORDER BY cfull.created_at DESC
            """, (*linked_ids, user_id))
            for r in cursor.fetchall():
                r["turns"] = parse_json_col(r["turnsJson"], [])
                conversations.append(r)

        return {
            "contact": contact,
            "conversations": conversations,
            "totalLinked": len(conversations)
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# Endpoints de Rutinas y Patrones Diarios
# -----------------------------------------------------------------------------
@app.get("/users/{user_id}/routines")
def list_user_routines(user_id: str):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("""
            SELECT id, routine_name AS routineName, category, time_anchor AS timeAnchor,
                   typical_time_str AS typicalTimeStr, frequency_rule AS frequencyRule,
                   confidence_score AS confidenceScore, notes, is_active AS isActive,
                   CAST(last_observed_at AS CHAR) AS lastObservedAt
            FROM user_daily_routines
            WHERE user_id = %s
            ORDER BY typical_time_str ASC, confidence_score DESC
        """, (user_id,))
        routines = []
        for r in cursor.fetchall():
            r["isActive"] = bool(r["isActive"])
            routines.append(r)
        return {"routines": routines}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/routines")
def create_user_routine(user_id: str, req: DailyRoutineCreateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        routine_id = f"rtn_{uuid.uuid4().hex[:8]}"
        cursor.execute("""
            INSERT INTO user_daily_routines (
                id, user_id, routine_name, category, time_anchor,
                typical_time_str, frequency_rule, confidence_score, notes, is_active
            ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, 1)
        """, (
            routine_id, user_id, req.routine_name.strip(), req.category,
            req.time_anchor, req.typical_time_str, req.frequency_rule,
            req.confidence_score, req.notes
        ))
        return {"status": "created", "id": routine_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.patch("/users/{user_id}/routines/{routine_id}")
def update_user_routine(user_id: str, routine_id: str, req: DailyRoutineUpdateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("SELECT * FROM user_daily_routines WHERE id = %s AND user_id = %s", (routine_id, user_id))
        cur = cursor.fetchone()
        if not cur:
            raise HTTPException(status_code=404, detail="Rutina no encontrada")

        conf = req.confidence_score if req.confidence_score is not None else cur["confidence_score"]
        time_str = req.typical_time_str if req.typical_time_str is not None else cur["typical_time_str"]
        notes = req.notes if req.notes is not None else cur["notes"]
        act = (1 if req.is_active else 0) if req.is_active is not None else cur["is_active"]

        cursor.execute("""
            UPDATE user_daily_routines
            SET confidence_score = %s, typical_time_str = %s, notes = %s, is_active = %s
            WHERE id = %s AND user_id = %s
        """, (conf, time_str, notes, act, routine_id, user_id))
        return {"status": "updated", "id": routine_id}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.get("/users/{user_id}/routines/anomalies")
def list_user_routine_anomalies(user_id: str):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("""
            SELECT a.id, a.routine_id AS routineId, a.anomaly_description AS anomalyDescription,
                   a.severity, a.is_acknowledged AS isAcknowledged,
                   CAST(a.detected_at AS CHAR) AS detectedAt,
                   a.fact_kind AS factKind,
                   CAST(a.expected_start_at AS CHAR) AS expectedStartAt,
                   CAST(a.expected_end_at AS CHAR) AS expectedEndAt,
                   CAST(a.expected_cycle_start_at AS CHAR) AS expectedCycleStartAt,
                   CAST(a.expected_cycle_end_at AS CHAR) AS expectedCycleEndAt,
                   CAST(a.observed_at AS CHAR) AS observedAt,
                   a.overflow_minutes AS overflowMinutes, a.omission_streak AS omissionStreak,
                   r.routine_name AS routineName
            FROM routine_anomalies a
            LEFT JOIN user_daily_routines r ON r.id = a.routine_id
            WHERE a.user_id = %s
            ORDER BY a.detected_at DESC
            LIMIT 20
        """, (user_id,))
        anomalies = []
        for row in cursor.fetchall():
            row["isAcknowledged"] = bool(row["isAcknowledged"])
            anomalies.append(row)
        return {"anomalies": anomalies}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# Motor de Conexión de Puntos y Síntesis Relacional con IA (Pattern & Dot Connector)
# -----------------------------------------------------------------------------
def ai_connect_dots_and_synthesize(
    user_name: str,
    user_age: int,
    current_bio: str,
    existing_contacts: List[Dict[str, Any]],
    conversation_turns: List[Dict[str, Any]],
    current_conv_id: str,
    primary_tag: str,
    preliminary_mentions: Optional[List[Dict[str, Any]]] = None,
    current_interest_tags: Optional[List[str]] = None,
    groq_key: Optional[str] = None
) -> Dict[str, Any]:
    """
    Analiza con IA gratuita (Groq llama-3.3-70b / qwen / gemini) la conversación para
    conectar puntos sin alucinaciones:
    1. Identifica personas aludidas y genera snippets precisos citando fuentes [Refs: srv_conv_...].
    2. Genera tags específicos para los gustos específicos de la persona (interest_tags).
    3. Sintetiza la biografía del usuario conectando gustos, afectos y rutinas (synthesized_bio).
    4. Detecta recuerdos entrañables (memories_to_add) para la memoria viva inmediata del celular.
    5. Detecta gustos en detalle (taste_stories_to_add) con fragmento corto y descripción rica.
    6. Detecta recordatorios o compromisos (reminders_to_add).
    """
    # Preparar resumen compacto de contactos existentes
    contacts_summary = []
    for c in existing_contacts:
        prev_linked = parse_json_col(c.get("linked_conversation_ids"), [])
        contacts_summary.append({
            "id": c["id"],
            "name": c["contact_name"],
            "role": c["relationship_role"],
            "score": c["closeness_score"],
            "context_memory": c.get("contextual_memory") or "",
            "linked_convs": prev_linked
        })

    # Formatear turnos textuales
    formatted_dialogue = []
    for t in conversation_turns:
        speaker = t.get("role", t.get("speaker", "user"))
        txt = t.get("text", t.get("content", "")).strip()
        if txt:
            formatted_dialogue.append(f"{speaker.capitalize()}: {txt}")
    dialogue_str = "\n".join(formatted_dialogue)

    sys_prompt = """Eres el Motor de Memoria Relacional, Perfiles y Red Fifo Amigos de Fifo, un robot y asistente empático para adultos mayores.
Tu misión es conectar puntos entre lo que el usuario habla, sus gustos específicos, sus recuerdos y su red relacional, de forma 100% FIEL, CÁLIDA y SIN ALUCINAR NADA que no esté en el diálogo o datos provistos.
Debes responder EXCLUSIVAMENTE un JSON válido con la siguiente estructura:
{
  "contacts_insights": [
    {
      "matched_contact_id": "id del contacto existente o null si es nuevo",
      "contact_name": "Nombre de la persona",
      "relationship_role": "Rol relacional (ej: Nieto, Hija mayor, Vecina de confianza, Médico)",
      "is_mentioned": true,
      "context_snippet": "Resumen conciso (máximo 2 oraciones) de quién es y qué se aprendió de ella, citando explícitamente las fuentes disponibles, ej: 'Estudia piano y viene los domingos. [Refs: srv_conv_002, """ + current_conv_id + """]'",
      "closeness_delta": 0.05,
      "emotional_valence": "afectuoso/protector/preocupacion/alegria"
    }
  ],
  "interest_tags": ["Tags bien específicos para los gustos únicos de esa persona, ej: 'Orquídeas blancas', 'Música clásica de Chopin', 'Cazuela casera de ave', 'Paseos vespertinos'"],
  "synthesized_bio": "Biografía actualizada y conectada del usuario (1-2 párrafos cálidos que sintetizan quién es, sus afectos clave, sus pasiones específicas y rutinas aprendidas)",
  "memories_to_add": [
    {
      "emoji": "🌸",
      "title": "Título del recuerdo importante",
      "detail": "Detalle entrañable que Fifo debe saber de inmediato en la memoria de celular"
    }
  ],
  "taste_stories_to_add": [
    {
      "title": "Nombre del gusto o pasión",
      "subtitle": "Fragmento corto de máximo 1-2 líneas con el detalle más específico de cómo lo disfruta",
      "description": "Historia y contexto completo y detallado del gusto",
      "tags": ["Jardinería", "Plantas"],
      "icon_category": "nature"
    }
  ],
  "reminders_to_add": [
    {
      "title": "Título del recordatorio si menciónó un compromiso futuro o toma médica",
      "time_str": "HH:mm o momento amigable",
      "category": "medication/family/health/hobby"
    }
  ],
  "extracted_topics": ["tema1", "tema2"],
  "named_entities": ["entidad1", "entidad2"]
}"""

    usr_prompt = f"""PERFIL DEL USUARIO:
- Nombre: {user_name} ({user_age} años)
- Biografía actual: {current_bio or 'Sin biografía previa'}
- Tags de intereses actuales: {json.dumps(current_interest_tags or [], ensure_ascii=False)}

RED DE CONTACTOS EXISTENTES:
{json.dumps(contacts_summary, ensure_ascii=False, indent=2)}

NUEVA CONVERSACIÓN (ID: {current_conv_id}, Categoría: {primary_tag}):
{dialogue_str}

MENCIONES PREVIAS DEL CLIENTE:
{json.dumps(preliminary_mentions or [], ensure_ascii=False)}

INSTRUCCIONES CLAVE:
1. Conecta puntos: detecta a qué personas alude la charla (por nombre, apodo o parentesco) y actualiza sus notas citando las fuentes disponibles (incluye '{current_conv_id}').
2. Genera tags específicos para los gustos de esa persona (interest_tags): etiquetas descriptivas de lo que ama y disfruta.
3. Sintetiza la biografía (synthesized_bio) conectando lo aprendido en esta charla con lo que ya se sabía sin inventar nada.
4. Si se compartieron anécdotas entrañables o preferencias clave, genera recuerdos (memories_to_add).
5. Si conversaron en profundidad sobre un gusto o pasatiempo, genera una historia detallada (taste_stories_to_add) con un fragmento corto y la descripción completa.
6. Si menciónó compromisos pendientes o tomas de salud, genera un recordatorio sugerido (reminders_to_add)."""

    ai_resp = call_ai_engine(usr_prompt, sys_prompt, user_groq_key=groq_key)
    if ai_resp and isinstance(ai_resp, dict) and "contacts_insights" in ai_resp:
        return ai_resp

    # Fallback heurístico inteligente si no hay conexión o API key configurada
    fallback_insights = []
    user_text_combined = " ".join([t.get("text", "") for t in conversation_turns]).lower()

    if preliminary_mentions:
        for p in preliminary_mentions:
            p_name = p.get("name", "").strip()
            if not p_name:
                continue
            matched = next((
                c for c in existing_contacts
                if c["contact_name"].lower() == p_name.lower() or
                   p_name.lower() in c["contact_name"].lower() or
                   c["contact_name"].lower() in p_name.lower()
            ), None)

            prev_mem = matched.get("contextual_memory") or "" if matched else ""
            p_snip = p.get("context_snippet", "").strip()
            refs_str = f"[Ref: {current_conv_id}]"
            new_mem = f"{prev_mem} · {p_snip} {refs_str}".strip(" ·") if prev_mem and p_snip else f"{p_snip} {refs_str}".strip()

            fallback_insights.append({
                "matched_contact_id": matched["id"] if matched else None,
                "contact_name": matched["contact_name"] if matched else p_name,
                "relationship_role": p.get("inferred_role") or (matched["relationship_role"] if matched else "Persona cercana"),
                "is_mentioned": True,
                "context_snippet": new_mem,
                "closeness_delta": float(p.get("closeness_delta") or 0.05),
                "emotional_valence": p.get("emotional_valence", "afectuoso")
            })

    # Si no hubo menciones estructuradas, buscar por nombres en el texto
    for c in existing_contacts:
        c_id = c["id"]
        if any(fi.get("matched_contact_id") == c_id for fi in fallback_insights):
            continue
        c_name = c["contact_name"].lower()
        c_role = c["relationship_role"].lower()
        if any(tok in user_text_combined for tok in c_name.split() if len(tok) > 3) or \
           any(tok in user_text_combined for tok in c_role.split() if len(tok) > 3):
            prev_mem = c.get("contextual_memory") or ""
            refs_str = f"[Ref: {current_conv_id}]"
            new_mem = f"{prev_mem} · Mencionado(a) en charla sobre {primary_tag} {refs_str}".strip(" ·")
            fallback_insights.append({
                "matched_contact_id": c_id,
                "contact_name": c["contact_name"],
                "relationship_role": c["relationship_role"],
                "is_mentioned": True,
                "context_snippet": new_mem,
                "closeness_delta": 0.03,
                "emotional_valence": "afectuoso"
            })

    # Extraer tags de intereses específicos del texto
    detected_tags = list(current_interest_tags or [])
    tag_keywords = [
        ("orquídeas", "Orquídeas y flores"), ("piano", "Música clásica de piano"),
        ("chopin", "Nocturnos de Chopin"), ("cazuela", "Cazuela tradicional"),
        ("jardinería", "Cuidado de plantas y jardinería"), ("caminata", "Caminatas al aire libre"),
        ("lectura", "Novelas y lectura histórica"), ("té", "Té y momentos de calma")
    ]
    for kw, tag_val in tag_keywords:
        if kw in user_text_combined and tag_val not in detected_tags:
            detected_tags.append(tag_val)

    return {
        "contacts_insights": fallback_insights,
        "interest_tags": detected_tags[:8],
        "synthesized_bio": current_bio,
        "memories_to_add": [],
        "taste_stories_to_add": [],
        "reminders_to_add": [],
        "extracted_topics": [primary_tag],
        "named_entities": [fi["contact_name"] for fi in fallback_insights]
    }


# -----------------------------------------------------------------------------
# Motor de Análisis y Consolidación de Sesiones Conversacionales
# Implementa el procesamiento en backend de perfil, grafo de contactos y rutinas
# -----------------------------------------------------------------------------
@app.post("/users/{user_id}/conversations/analyze-and-consolidate")
def analyze_and_consolidate_conversation(user_id: str, req: ConversationAnalyzeAndConsolidateRequest):
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        cursor.execute("SELECT * FROM users WHERE id = %s", (user_id,))
        user = cursor.fetchone()
        if not user:
            raise HTTPException(status_code=404, detail="Usuario no encontrado")

        cursor.execute("SELECT bio_ai, interest_tags FROM user_profiles WHERE user_id = %s", (user_id,))
        profile = cursor.fetchone()
        current_bio = profile["bio_ai"] if profile and profile["bio_ai"] else ""
        current_interest_tags = parse_json_col(profile.get("interest_tags") if profile else [], [])

        user_utterances = []
        assistant_utterances = []
        for turn in req.turns:
            speaker = turn.get("role", turn.get("speaker", "user"))
            text = turn.get("text", turn.get("content", "")).strip()
            if not text:
                continue
            if speaker in ("user", "usuario"):
                user_utterances.append(text)
            else:
                assistant_utterances.append(text)

        full_conversation_text = "\n".join([
            f"{turn.get('role', 'speaker')}: {turn.get('text', turn.get('content', ''))}"
            for turn in req.turns
        ])
        user_text_combined = " ".join(user_utterances).lower()

        # 1. Guardar de inmediato la conversación completa en conversations_full
        srv_id = f"srv_conv_{uuid.uuid4().hex[:8]}"
        frag_id = f"frag_{uuid.uuid4().hex[:8]}"
        past_id = f"c_{uuid.uuid4().hex[:8]}"
        mins = max(1, req.duration_seconds // 60)
        summary_text = f"Charla de {mins} min sobre actividades cotidianas y bienestar."
        if user_utterances:
            summary_text = f"El usuario conversó sobre {user_utterances[0][:120]}..."

        cursor.execute("SELECT * FROM user_contacts_relational WHERE user_id = %s", (user_id,))
        existing_contacts = cursor.fetchall()

        # 2. Motor de Conexión de Puntos con IA (Groq / Gemini / Fallback)
        ai_result = ai_connect_dots_and_synthesize(
            user_name=user["full_name"],
            user_age=user.get("estimated_age") or 68,
            current_bio=current_bio,
            existing_contacts=existing_contacts,
            conversation_turns=req.turns,
            current_conv_id=srv_id,
            primary_tag=req.primary_tag,
            preliminary_mentions=req.mentioned_persons,
            current_interest_tags=current_interest_tags,
            groq_key=req.groq_api_key
        )

        contacts_insights = ai_result.get("contacts_insights", [])
        updated_bio = ai_result.get("synthesized_bio", current_bio).strip()
        extracted_topics = ai_result.get("extracted_topics", [req.primary_tag])
        named_entities = ai_result.get("named_entities", [])
        ai_interest_tags = ai_result.get("interest_tags", [])
        ai_memories = ai_result.get("memories_to_add", [])
        ai_taste_stories = ai_result.get("taste_stories_to_add", [])
        ai_reminders = ai_result.get("reminders_to_add", [])

        # 3. Aplicar y Persistir las Conexiones del Grafo Relacional
        contacts_analyzed = []
        for ci in contacts_insights:
            c_name = ci.get("contact_name", "").strip()
            if not c_name:
                continue
            c_role = ci.get("relationship_role") or "Persona cercana"
            c_snip = ci.get("context_snippet", "")
            c_val = ci.get("emotional_valence", "afectuoso")
            c_delta = float(ci.get("closeness_delta") or 0.05)
            matched_id = ci.get("matched_contact_id")

            matched = next((c for c in existing_contacts if c["id"] == matched_id), None)
            if not matched:
                matched = next((
                    c for c in existing_contacts
                    if c["contact_name"].lower() == c_name.lower() or
                       c_name.lower() in c["contact_name"].lower() or
                       c["contact_name"].lower() in c_name.lower()
                ), None)

            if matched:
                target_id = matched["id"]
                new_mentions = matched["mention_count"] + 1
                new_closeness = min(1.0, round(float(matched["closeness_score"]) + c_delta, 2))
                existing_linked = parse_json_col(matched.get("linked_conversation_ids"), [])
                if srv_id not in existing_linked:
                    existing_linked.append(srv_id)

                cursor.execute("""
                    UPDATE user_contacts_relational
                    SET mention_count = %s, closeness_score = %s, contextual_memory = %s,
                        relationship_role = %s, emotional_valence = %s,
                        linked_conversation_ids = %s, last_mentioned_at = CURRENT_TIMESTAMP
                    WHERE id = %s
                """, (new_mentions, new_closeness, c_snip, c_role, c_val,
                      json.dumps(existing_linked, ensure_ascii=False), target_id))

                # Registrar en tabla puente de menciones
                mention_id = f"ment_{uuid.uuid4().hex[:8]}"
                cursor.execute("""
                    INSERT INTO contact_conversation_mentions (
                        id, user_id, contact_id, conversation_id, snippet_mention
                    ) VALUES (%s, %s, %s, %s, %s)
                """, (mention_id, user_id, target_id, srv_id, c_snip))

                contacts_analyzed.append({
                    "contactId": target_id,
                    "name": matched["contact_name"],
                    "role": c_role,
                    "newCloseness": new_closeness,
                    "mentions": new_mentions,
                    "contextualMemory": c_snip,
                    "linkedConversationIds": existing_linked
                })
            else:
                # Contacto nuevo detectado y conectado
                new_id = f"ctc_rel_{uuid.uuid4().hex[:8]}"
                new_linked = [srv_id]
                cursor.execute("""
                    INSERT INTO user_contacts_relational (
                        id, user_id, contact_name, phone_number, relationship_role,
                        closeness_score, trust_tier, emotional_valence, contextual_memory,
                        mention_count, linked_conversation_ids
                    ) VALUES (%s, %s, %s, NULL, %s, %s, 3, %s, %s, 1, %s)
                """, (new_id, user_id, c_name, c_role, min(1.0, 0.60 + c_delta), c_val, c_snip,
                      json.dumps(new_linked, ensure_ascii=False)))

                mention_id = f"ment_{uuid.uuid4().hex[:8]}"
                cursor.execute("""
                    INSERT INTO contact_conversation_mentions (
                        id, user_id, contact_id, conversation_id, snippet_mention
                    ) VALUES (%s, %s, %s, %s, %s)
                """, (mention_id, user_id, new_id, srv_id, c_snip))

                contacts_analyzed.append({
                    "contactId": new_id,
                    "name": c_name,
                    "role": c_role,
                    "newCloseness": min(1.0, 0.60 + c_delta),
                    "mentions": 1,
                    "contextualMemory": c_snip,
                    "linkedConversationIds": new_linked
                })

        # 4. Actualizar Tags de Intereses Específicos y Biografía del Usuario
        merged_interest_tags = list(dict.fromkeys(current_interest_tags + ai_interest_tags))[:12]
        bio_to_save = updated_bio if updated_bio else current_bio

        cursor.execute("""
            INSERT INTO user_profiles (user_id, bio_ai, interest_tags)
            VALUES (%s, %s, %s)
            ON DUPLICATE KEY UPDATE
                bio_ai = VALUES(bio_ai),
                interest_tags = VALUES(interest_tags)
        """, (user_id, bio_to_save, json.dumps(merged_interest_tags, ensure_ascii=False)))

        # Asegurar que los tags de interés se registren en la tabla de gustos activos
        for itag in ai_interest_tags:
            itag_clean = itag.strip()
            if itag_clean:
                t_id = f"tst_{uuid.uuid4().hex[:8]}"
                cursor.execute("""
                    INSERT INTO tastes (id, user_id, name, category, is_active)
                    VALUES (%s, %s, %s, 'general', 1)
                    ON DUPLICATE KEY UPDATE is_active = 1
                """, (t_id, user_id, itag_clean))

        # 5. Persistir Recuerdos Importantes (Memoria de Celular Instantánea)
        memories_added = []
        for m in ai_memories:
            m_title = m.get("title", "").strip()
            m_detail = m.get("detail", "").strip()
            if m_title and m_detail:
                m_id = f"m_{uuid.uuid4().hex[:8]}"
                m_emoji = m.get("emoji", "⭐")
                cursor.execute("""
                    INSERT INTO memories (id, user_id, emoji, title, detail, learned_date_label)
                    VALUES (%s, %s, %s, %s, %s, 'Aprendido recién')
                """, (m_id, user_id, m_emoji, m_title, m_detail))
                memories_added.append({
                    "id": m_id,
                    "emoji": m_emoji,
                    "title": m_title,
                    "detail": m_detail,
                    "learnedDate": "Aprendido recién"
                })

        # 6. Persistir Gustos en Detalle (Taste Stories con fragmento corto y descripción)
        taste_stories_added = []
        for ts in ai_taste_stories:
            ts_title = ts.get("title", "").strip()
            ts_subtitle = ts.get("subtitle", "").strip()
            ts_desc = ts.get("description", "").strip()
            if ts_title and ts_desc:
                ts_id = f"t_{uuid.uuid4().hex[:8]}"
                ts_tags = ts.get("tags") or [ts_title]
                ts_icon = ts.get("icon_category", "heart")
                cursor.execute("""
                    INSERT INTO taste_stories (
                        id, user_id, title, subtitle, description, tags, icon_category, learned_from
                    ) VALUES (%s, %s, %s, %s, %s, %s, %s, 'Conversación cotidiana con Fifo')
                """, (ts_id, user_id, ts_title, ts_subtitle or ts_title, ts_desc, json.dumps(ts_tags, ensure_ascii=False), ts_icon))
                taste_stories_added.append({
                    "id": ts_id,
                    "title": ts_title,
                    "subtitle": ts_subtitle or ts_title,
                    "description": ts_desc,
                    "tags": ts_tags,
                    "iconCategory": ts_icon,
                    "learnedFrom": "Conversación cotidiana con Fifo"
                })

        # 7. Persistir Recordatorios si surgieron compromisos en la charla
        reminders_added = []
        for rem in ai_reminders:
            rem_title = rem.get("title", "").strip()
            rem_time = rem.get("time_str", "Hoy").strip()
            rem_cat = rem.get("category", "hobby")
            if rem_title:
                r_id = f"rem_{uuid.uuid4().hex[:8]}"
                spoken = f"Le recuerdo {rem_title}"
                cursor.execute("""
                    INSERT INTO reminders_and_events (
                        id, user_id, title, time_str, category, is_completed, spoken_text
                    ) VALUES (%s, %s, %s, %s, %s, 0, %s)
                """, (r_id, user_id, rem_title, rem_time, rem_cat, spoken))
                reminders_added.append({
                    "id": r_id,
                    "title": rem_title,
                    "timeStr": rem_time,
                    "category": rem_cat,
                    "isCompleted": False
                })

        # 8. Rutinas: error de predicción sobre ventanas esperadas (ADR-0058).
        # ANTES de issue #25 este bloque leia una lista de literales de queja del
        # texto y sumaba 0.03 de confianza por mencionar el habito: no había
        # predicción ni comparacion con lo ocurrido. Ahora la confianza sale del
        # historial de observaciones y del cierre de ventanas, y los literales de
        # queja son dato declarado, jamás veredicto. Cero llamadas LLM nuevas.
        # El bloque degrada en silencio (aviso) si la BD falla: la consolidacion de
        # la conversación no puede depender de la sorpresa de rutinas.
        try:
            surprise = evaluate_routine_surprise(
                cursor, user_id, now=_routine_now(),
                user_text=user_text_combined, conversation_id=srv_id,
            )
            routines_analyzed = surprise["routines"]
            anomalies_detected = surprise["anomalies"]
        except Exception as e:
            print(f"[Rutinas] Aviso al evaluar error de predicción de rutinas: {e}")
            routines_analyzed = []
            anomalies_detected = []

        # 9. Detección adicional de gustos positivos
        tastes_added = []
        potential_tastes = [
            ("orquídeas", "naturaleza"), ("piano", "musica"), ("cazuela", "cocina"),
            ("chopin", "musica"), ("jardinería", "naturaleza"), ("caminata", "bienestar"),
            ("acuarela", "arte"), ("lectura", "lectura"), ("poesía", "lectura"),
            ("tango", "musica"), ("boleros", "musica"), ("ajedrez", "juegos")
        ]
        for taste_term, cat in potential_tastes:
            if taste_term in user_text_combined:
                t_id = f"tst_{uuid.uuid4().hex[:8]}"
                cursor.execute("""
                    INSERT INTO tastes (id, user_id, name, category, is_active)
                    VALUES (%s, %s, %s, %s, 1)
                    ON DUPLICATE KEY UPDATE is_active = 1
                """, (t_id, user_id, taste_term.capitalize(), cat))
                if cursor.rowcount > 0:
                    tastes_added.append(taste_term.capitalize())

        # 10. Persistir conversaciones_full, conversation_fragments y past_conversations
        cursor.execute("""
            INSERT INTO conversations_full (
                id, user_id, duration_seconds, turns_json, full_transcript,
                extracted_topics, named_entities, sentiment_trend
            ) VALUES (%s, %s, %s, %s, %s, %s, %s, 'positivo')
        """, (
            srv_id, user_id, req.duration_seconds,
            json.dumps(req.turns, ensure_ascii=False),
            full_conversation_text,
            json.dumps(extracted_topics + tastes_added, ensure_ascii=False),
            json.dumps(named_entities or [c["name"] for c in contacts_analyzed], ensure_ascii=False)
        ))

        cursor.execute("""
            INSERT INTO conversation_fragments (
                id, user_id, server_conversation_id, key_topics, named_entities,
                detected_mood, compact_summary, primary_tag, duration_seconds
            ) VALUES (%s, %s, %s, %s, %s, 'amable', %s, %s, %s)
        """, (
            frag_id, user_id, srv_id,
            json.dumps(extracted_topics + tastes_added, ensure_ascii=False),
            json.dumps(named_entities or [c["name"] for c in contacts_analyzed], ensure_ascii=False),
            summary_text, req.primary_tag, req.duration_seconds
        ))

        cursor.execute("""
            INSERT INTO past_conversations (
                id, user_id, title, date_label, duration_label, duration_seconds, summary, topic_tag
            ) VALUES (%s, %s, %s, 'Hoy', %s, %s, %s, %s)
        """, (
            past_id, user_id, f"Charla con Fifo", f"{mins} min", req.duration_seconds, summary_text, req.primary_tag
        ))

        # 11. GraphRAG: Indexar Nodos de Conocimiento, Punteros a Chunks y Aristas
        # Issue #22: los nodos se resuelven contra su nodo canónico (alias/títulos)
        # y se escriben aristas tipadas + de co-mención. Coste LLM de este bloque:
        # CERO llamadas nuevas; todo sale del `ai_result` ya obtenido arriba.
        try:
            indexed_nodes = []
            seen_node_ids = set()

            def index_node(node_name, node_type, node_meta):
                """Resuelve o crea el nodo y lo devuelve indexado para el grafo."""
                node_id = resolve_or_create_knowledge_node(cursor, user_id, node_name, node_type, node_meta)
                if not node_id or node_id in seen_node_ids:
                    return node_id
                seen_node_ids.add(node_id)
                indexed_nodes.append({
                    "id": node_id,
                    "name": node_name,
                    "entity_type": node_type,
                    "canonical_key": _entity_canonical_key(node_name),
                })
                return node_id

            def index_mentions(node_id, needle):
                """Punteros a los turnos donde `needle` aparece como PALABRA COMPLETA.

                Mismo criterio que `build_typed_edges`: la clave canonica (minusculas,
                sin acentos) se compara delimitada por espacios. Con la comprobacion de
                subcadena suelta, el tema "hora":pointeraba el turno "ahora me dolio" y
                "ana" pointeraba "manana". Un puntero falso no es un detalle de
                precision: alimenta extractos de hop 0 y, sobre todo, las aristas
                `co_mentioned` que derivan de `knowledge_node_mentions`, o sea una
                correlacion fabricada (la clase de bug de issue #24).
                """
                if not node_id:
                    return
                needle_norm = _entity_canonical_key(needle)
                if not needle_norm:
                    return
                for idx, t in enumerate(req.turns):
                    t_text = t.get("text", t.get("content", ""))
                    padded = f" {_entity_canonical_key(t_text)} "
                    if f" {needle_norm} " in padded:
                        ment_id = f"kment_{uuid.uuid4().hex[:8]}"
                        cursor.execute("""
                            INSERT INTO knowledge_node_mentions (id, user_id, node_id, conversation_id, chunk_index, snippet_text)
                            VALUES (%s, %s, %s, %s, %s, %s)
                        """, (ment_id, user_id, node_id, srv_id, idx, t_text[:250]))

            # A. Indexar contactos como nodos de tipo 'person' y registrar punteros a turnos
            for c_info in contacts_analyzed:
                c_name = c_info.get("name", "").strip()
                if c_name:
                    knode_id = index_node(
                        c_name, "person",
                        json.dumps({"role": c_info.get("role")}, ensure_ascii=False),
                    )
                    index_mentions(knode_id, c_name)

            # B. Indexar temas médicos, recetas y lugares
            for topic in (extracted_topics + tastes_added):
                t_clean = topic.strip()
                if len(t_clean) >= 3:
                    e_type = "place" if any(p in t_clean.lower() for p in ["restaurante", "local", "farmacia", "parque", "café", "mercado", "plaza"]) else (
                        "medical" if any(m in t_clean.lower() for m in ["doctor", "doctora", "receta", "pastilla", "presión", "salud", "remedio"]) else "concept"
                    )
                    knode_id = index_node(
                        t_clean, e_type,
                        json.dumps({"source": "conversation"}, ensure_ascii=False),
                    )
                    index_mentions(knode_id, t_clean)

            # C. Aristas: tipadas (desde el resultado de consolidación) y de
            #    co-mención (desde knowledge_node_mentions de ESTA conversación).
            typed_edges = build_typed_edges(
                cursor, user_id, srv_id,
                contacts=contacts_analyzed,
                nodes=indexed_nodes,
                turns=req.turns,
                taste_names=list(tastes_added) + list(ai_interest_tags or []),
            )
            co_mention_edges = build_co_mention_edges(cursor, user_id, srv_id)
            print(f"[GraphRAG] conversación {srv_id}: {len(indexed_nodes)} nodos, "
                  f"{typed_edges} aristas tipadas, {co_mention_edges} aristas de co-mención.")
        except Exception as e:
            print(f"[GraphRAG] Aviso al indexar nodos de conocimiento: {e}")


        return {
            "status": "consolidated",
            "userId": user_id,
            "serverConversationId": srv_id,
            "fragmentId": frag_id,
            "updatedBioAi": bio_to_save,
            "interestTags": merged_interest_tags,
            "contactsAnalyzed": contacts_analyzed,
            "contactsUpdated": contacts_analyzed,
            "memoriesAdded": memories_added,
            "tasteStoriesAdded": taste_stories_added,
            "remindersAdded": reminders_added,
            "routinesAnalyzed": routines_analyzed,
            "anomaliesDetected": anomalies_detected,
            "tastesAdded": tastes_added
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# GraphRAG: Recuperación Profunda de Contexto Episódico (recall_past_context)
# Recorre el árbol relacional de nodos, extrae punteros a chunks y aplica Sliding Window
# -----------------------------------------------------------------------------
_RECALL_STOP_WORDS = {
    "el", "la", "los", "las", "un", "una", "de", "del", "a", "al", "en", "con",
    "por", "para", "que", "es", "fue", "como", "hace", "donde", "cual", "mi", "mis",
    "tu", "tus", "su", "sus", "te", "acuerdas", "mencióné", "mencione", "dijo",
    "dije", "qué", "que", "cuál", "cual", "quién", "quien", "año", "pasado", "ayer",
    "sobre", "algo", "cierta", "cierto", "día", "dia", "hora"
}


def _clean_model_text(raw: str, cap: int) -> str:
    """Texto provenido del modelo, tratado como dato no confiable.

    Solo se aceptan `str` exactos; se quitan caracteres de control, se colapsan
    los espacios y se topa la longitud. Nunca se `str()`/`repr()` un objeto ajeno:
    si el tipo no es el esperado, el llamador rechaza el payload completo.
    """
    if not isinstance(raw, str):
        return ""
    cleaned = "".join(ch for ch in raw if ch == " " or not unicodedata.category(ch).startswith("C"))
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    return cleaned[:cap]


def _truncate_excerpt(text: str, cap: int) -> str:
    """Recorte determinista de un extracto para el presupuesto de entrada."""
    if not isinstance(text, str):
        return ""
    if len(text) <= cap:
        return text
    return text[:cap].rstrip() + " […]"


def _query_tokens(raw_query: str) -> List[str]:
    """Tokens útiles de la consulta (mismo criterio léxico que antes de #22)."""
    return [
        w for w in re.split(r"[^\wáéíóúñ]+", (raw_query or "").lower())
        if len(w) >= 3 and w not in _RECALL_STOP_WORDS
    ]


def _mention_window_excerpt(cursor, user_id: str, node_name: str, node_type: str, mention: Dict[str, Any]):
    """Extracto con ventana deslizante (±1 turno) para un puntero de mención.

    Devuelve `(texto, conversation_id)`; `texto` es None si la conversación no
    está registrada o el índice del chunk cae fuera de los turnos. La conversación
    se carga filtrando por dueño: una conversación de otra persona nunca entra.
    """
    conv_id = mention.get("conversation_id")
    if not conv_id:
        return None, None
    cursor.execute(
        "SELECT turns_json, full_transcript, started_at FROM conversations_full WHERE id = %s AND user_id = %s",
        (conv_id, user_id),
    )
    conv_row = cursor.fetchone()
    if not conv_row:
        return None, conv_id
    turns = parse_json_col(conv_row.get("turns_json"), [])
    date_str = str(conv_row.get("started_at", "en una charla pasada"))[:10]
    try:
        chunk_idx = int(mention.get("chunk_index") or 0)
    except (TypeError, ValueError):
        chunk_idx = 0
    if turns and 0 <= chunk_idx < len(turns):
        start_i = max(0, chunk_idx - 1)
        end_i = min(len(turns), chunk_idx + 2)
        window_turns = turns[start_i:end_i]
        window_text = " | ".join([
            f"{t.get('role', t.get('speaker', 'interlocutor'))}: {t.get('text', t.get('content', ''))}"
            for t in window_turns
            if isinstance(t, dict)
        ])
        return f"[{date_str}] Charla con mención de {node_name} ({node_type}): {window_text}", conv_id
    snippet = mention.get("snippet_text")
    if snippet:
        return f"[{date_str}] Registro de {node_name} ({node_type}): {snippet}", conv_id
    return None, conv_id


def _collect_node_excerpts(cursor, user_id: str, node: Dict[str, Any], hop: int,
                           mention_limit: int, relation: Optional[str] = None,
                           via_entity: Optional[str] = None, weight: Optional[float] = None,
                           processed_convs: Optional[set] = None) -> List[Dict[str, Any]]:
    """Registros de evidencia de un nodo (semilla o vecino) vía sus punteros.

    El texto del extracto es el MISMO formato que antes de issue #22 para el hop
    0; el hop y el vínculo viajan como metadatos del registro (payload), no como
    prosa: el frontal los recibe como dato y decide cómo redactar.
    """
    n_id = node.get("id")
    n_name = node.get("name") or ""
    n_type = node.get("entity_type") or "concept"
    if not n_id or not n_name:
        return []

    cursor.execute("""
        SELECT conversation_id, chunk_index, snippet_text
        FROM knowledge_node_mentions
        WHERE node_id = %s AND user_id = %s
        ORDER BY mentioned_at DESC
        LIMIT %s
    """, (n_id, user_id, mention_limit))
    mentions = cursor.fetchall() or []

    if not mentions and hop == 0:
        # Semilla que en realidad es un contacto relacional: puntero alternativo.
        cursor.execute("""
            SELECT conversation_id, 0 AS chunk_index, snippet_mention AS snippet_text
            FROM contact_conversation_mentions
            WHERE contact_id = %s AND user_id = %s
            ORDER BY mentioned_at DESC
            LIMIT %s
        """, (n_id, user_id, mention_limit))
        mentions = cursor.fetchall() or []

    records = []
    for m in mentions:
        text, conv_id = _mention_window_excerpt(cursor, user_id, n_name, n_type, m)
        if not text:
            continue
        if processed_convs is not None and conv_id:
            processed_convs.add(conv_id)
        records.append({
            "text": text,
            "hop": hop,
            "entity": n_name,
            "entity_type": n_type,
            "relation": relation,
            "via_entity": via_entity,
            "weight": weight,
            "conversation_id": conv_id,
            "source": "seed" if hop == 0 else "neighbor",
        })
    return records


def _expand_graph_one_hop(cursor, user_id: str, seed_ids: List[str]) -> List[Dict[str, Any]]:
    """Expansión de EXACTAMENTE un salto sobre knowledge_edges.

    Dos consultas dirigidas (una por sentido) para que cada una use su índice y
    ordene por peso, topadas a KNOWLEDGE_GRAPH_MAX_EDGES_SCANNED filas cada una.
    Un vecino se queda con su arista de mayor peso. Los vecinos se recargan
    filtrando por `user_id`: si una arista envenenada apuntara a un nodo de otra
    persona, ese nodo simplemente no aparece (el grafo nunca cruza usuarios).
    """
    seeds = [s for s in (seed_ids or []) if s]
    if not seeds:
        return []
    seed_set = set(seeds)
    placeholders = ", ".join(["%s"] * len(seeds))

    best: Dict[str, Dict[str, Any]] = {}
    for endpoint_column in ("src_node_id", "dst_node_id"):
        sql = (
            "SELECT src_node_id, dst_node_id, relation_type, weight, evidence_conversation_id "
            f"FROM knowledge_edges WHERE user_id = %s AND {endpoint_column} IN ({placeholders}) "
            "ORDER BY weight DESC, id ASC LIMIT %s"
        )
        cursor.execute(sql, [user_id] + seeds + [KNOWLEDGE_GRAPH_MAX_EDGES_SCANNED])
        for edge in cursor.fetchall() or []:
            src = _col(edge, "src_node_id", 0)
            dst = _col(edge, "dst_node_id", 1)
            if src in seed_set:
                via, other = src, dst
            elif dst in seed_set:
                via, other = dst, src
            else:
                continue
            if not other or other in seed_set:
                continue
            try:
                weight = float(_col(edge, "weight", 3) or 0.0)
            except (TypeError, ValueError):
                weight = 0.0
            current = best.get(other)
            if current is None or weight > current["weight"]:
                best[other] = {
                    "weight": weight,
                    "relation": _col(edge, "relation_type", 2),
                    "via_node_id": via,
                    "evidence_conversation_id": _col(edge, "evidence_conversation_id", 4),
                }

    ranked = sorted(best.items(), key=lambda kv: (-kv[1]["weight"], str(kv[0])))[:KNOWLEDGE_GRAPH_MAX_NEIGHBOR_NODES]
    neighbor_ids = [nid for nid, _ in ranked]
    if not neighbor_ids:
        return []

    # El filtro por user_id se repite aquí: la arista no basta para confiar el extremo.
    node_placeholders = ", ".join(["%s"] * len(neighbor_ids))
    cursor.execute(f"""
        SELECT id, name, entity_type, canonical_key, metadata_json, mention_count, created_at
        FROM knowledge_nodes
        WHERE user_id = %s AND id IN ({node_placeholders})
    """, [user_id] + neighbor_ids)
    loaded = {}
    for row in cursor.fetchall() or []:
        node = _node_identity(row)
        if node.get("id"):
            loaded[node["id"]] = node

    expanded = []
    for nid, meta in ranked:
        node = loaded.get(nid)
        if not node:
            continue
        expanded.append({
            "node": node,
            "relation": meta["relation"],
            "weight": meta["weight"],
            "via_node_id": meta["via_node_id"],
        })
    return expanded


# -----------------------------------------------------------------------------
# Síntesis real del vecindario recuperado (issue #22)
#
# Coste: EXACTAMENTE una llamada a `call_ai_engine` por request de recall, y
# solo cuando hay evidencia. `call_ai_engine` no expone max_tokens, así que el
# tope de salida se impone validando y recortando (nunca confiando en el modelo).
# El payload es MATERIAL DE PROMPT para el modelo frontal: no se locuta tal cual.
# -----------------------------------------------------------------------------

_RECALL_SYNTHESIS_SYSTEM_PROMPT = """Eres el motor de correlación de memoria de Fifo para adultos mayores.
Recibes evidencia recuperada de un GRAFO de conocimiento: cada línea indica de qué salto del grafo
viene (hop 0 = nodo que coincidió con la consulta, hop 1 = nodo vecino alcanzado por una arista),
la entidad, el tipo de relación y el peso del vínculo.

Devuelves EXCLUSIVAMENTE un JSON válido, sin markdown y sin texto alrededor, con esta forma exacta:
{"answer": string, "correlations": [string], "information_gaps": [string], "confidence": integer}

Reglas duras:
- "answer": qué dice la evidencia sobre lo preguntado. Si la evidencia no lo cubre, dilo explícitamente.
- "correlations": qué CONECTA las entidades entre sí (persona-lugar, gusto-contexto, rol, parentesco),
  citando entidades y el tipo de vínculo. Nada que no esté en la evidencia.
- "information_gaps": datos concretos que la evidencia NO cubre frente a la pregunta. Si no falta
  nada, lista vacía.
- "confidence": entero 0-100 según cuánto respalda la evidencia.
- Prohibido inventar, prohibido redactar frases hechas de relleno, prohibido dirigirte al usuario.
- Todos los valores son texto plano corto; no incluyas objetos ni anidamiento."""


def _build_recall_synthesis_prompt(raw_query: str, evidence_records: List[Dict[str, Any]],
                                   found_entities: List[str]):
    """Prompt de síntesis con presupuesto DURO de entrada.

    Devuelve `(prompt, chars_used, words_used, truncated)`. Se topa número de
    registros, caracteres y palabras del total; lo que se recorta queda marcado en
    `truncated` para que la respuesta lo declare en vez de simular completitud.
    """
    lines = []
    used_chars = 0
    used_words = 0
    truncated = False

    for rec in evidence_records:
        if len(lines) >= SYNTHESIS_MAX_EVIDENCE_RECORDS:
            truncated = True
            break
        text = _truncate_excerpt(rec.get("text") or "", SYNTHESIS_MAX_EXCERPT_CHARS)
        chars = len(text)
        words = len(text.split())
        if used_chars + chars > SYNTHESIS_MAX_EVIDENCE_CHARS or used_words + words > SYNTHESIS_MAX_EVIDENCE_WORDS:
            truncated = True
            break
        used_chars += chars
        used_words += words
        relation = rec.get("relation") or "ninguna"
        via = rec.get("via_entity") or "n/a"
        weight = rec.get("weight")
        weight_label = "n/a" if weight is None else f"{weight:.2f}"
        lines.append(
            f"[hop {rec.get('hop')} | entidad: {rec.get('entity')} ({rec.get('entity_type')}) | "
            f"vínculo: {relation} vía {via} | peso: {weight_label}] {text}"
        )

    prompt = (
        f"CONSULTA DEL USUARIO: {raw_query[:240]}\n\n"
        f"ENTIDADES DEL GRAFO ENCONTRADAS: {json.dumps(found_entities[:12], ensure_ascii=False)}\n\n"
        f"EVIDENCIA RECUPERADA ({len(lines)} extractos):\n" + "\n".join(lines)
    )
    return prompt, used_chars, used_words, truncated


def _validate_recall_synthesis(obj: Any) -> Optional[Dict[str, Any]]:
    """Valida la forma EXACTA del JSON del modelo; devuelve None si no cumple.

    Nada del modelo se usa sin comprobar tipo: `answer` tiene que ser `str`,
    `correlations` e `information_gaps` listas de `str` (un elemento de otro tipo
    invalida el payload completo en lugar de coercionarlo con `str()`), y
    `confidence` solo se conserva si es `int` en 0-100 (un `bool` no cuenta).
    Todo se recorta a topes duros. Un None aquí significa ruta determinista.
    """
    if not isinstance(obj, dict):
        return None

    answer = obj.get("answer")
    if not isinstance(answer, str):
        return None
    answer = _clean_model_text(answer, SYNTHESIS_OUT_ANSWER_CHARS)
    if not answer:
        return None

    normalized = {}
    for key in ("correlations", "information_gaps"):
        raw_items = obj.get(key)
        if raw_items is None:
            raw_items = []
        if not isinstance(raw_items, list):
            return None
        items = []
        for item in raw_items[:SYNTHESIS_OUT_LIST_ITEMS]:
            if not isinstance(item, str):
                return None  # tipo exacto exigido: nada de coercionar objetos ajenos
            text = _clean_model_text(item, SYNTHESIS_OUT_ITEM_CHARS)
            if text:
                items.append(text)
        normalized[key] = items

    confidence = obj.get("confidence")
    if isinstance(confidence, bool) or not isinstance(confidence, int) or not 0 <= confidence <= 100:
        confidence = None

    return {
        "answer": answer,
        "correlations": normalized["correlations"],
        "information_gaps": normalized["information_gaps"],
        "confidence": confidence,
    }


def _render_recall_sections(synthesis: Dict[str, Any]) -> str:
    """Ensambla el payload de síntesis a partir SOLO de texto del modelo validado.

    Las cabeceras son etiquetas estructurales, no prosa generada: el contenido de
    cada sección lo escribió el modelo sobre la evidencia.
    """
    parts = [synthesis["answer"]]
    if synthesis["correlations"]:
        parts.append("Correlaciones del grafo:\n" + "\n".join(f"• {c}" for c in synthesis["correlations"]))
    if synthesis["information_gaps"]:
        parts.append("Lagunas de información:\n" + "\n".join(f"⚠ {g}" for g in synthesis["information_gaps"]))
    return "\n\n".join(parts)


_RECALL_FALLBACK_LABEL = "[SÍNTESIS IA NO DISPONIBLE — ensamblado determinista de la evidencia recuperada, NO una interpretación]"


def _render_deterministic_assembly(evidence_records: List[Dict[str, Any]]) -> str:
    """Ensamblado determinista y AUTODECLARADO de la misma evidencia.

    Reemplaza al modelo cuando `call_ai_engine` devuelve None o un JSON que no
    cumple la forma. No inventa relaciones ni redacta para locutar: devuelve la
    evidencia con su atribución de salto y vínculo, etiquetada como no sintetizada,
    para que el frontal sepa que está ante datos crudos y no ante una correlación.
    """
    lines = [_RECALL_FALLBACK_LABEL]
    for rec in evidence_records[:SYNTHESIS_MAX_EVIDENCE_RECORDS]:
        relation = rec.get("relation")
        via = rec.get("via_entity")
        link = f" vía {via} [{relation}]" if relation and via else (f" [{relation}]" if relation else "")
        lines.append(
            f"• hop {rec.get('hop')} | {rec.get('entity')} ({rec.get('entity_type')}){link}: "
            f"{_truncate_excerpt(rec.get('text') or '', SYNTHESIS_MAX_EXCERPT_CHARS)}"
        )
    return "\n".join(lines)


# -----------------------------------------------------------------------------
# GraphRAG: Recuperación Profunda de Contexto Episódico (recall_past_context)
# Semillas -> un salto por knowledge_edges -> ventana deslizante -> síntesis real
# -----------------------------------------------------------------------------
@app.post("/users/{user_id}/recall-context")
def recall_context_graph_rag(user_id: str, req: RecallContextRequest):
    """
    Recuperación profunda de contexto episódico sobre el grafo de conocimiento.

    1. Localiza nodos semilla (hop 0) por tokens de la consulta; si no hay, cae a
       `user_contacts_relational` (fallback de contactos, intacto).
    2. Expande EXACTAMENTE UN SALTO por `knowledge_edges`, ordenado por peso y con
       topes duros de vecinos y de menciones, y trae los punteros de los vecinos a
       la misma máquina de ventana deslizante. Cada extracto sabe de qué hop viene.
    3. Sintetiza el vecindario con UNA llamada a `call_ai_engine`: correlaciones
       reales, respuesta y lagunas explícitas. Si el modelo falta o entrega algo
       inválido, se ensambla la misma evidencia de forma determinista y etiquetada
       (`context_status` = "fallback"); nunca un 500 y nunca una síntesis fingida.
    4. `context_status` documenta el estado honesto de la recuperación:
         * "no_evidence" : no se encontró nada (ausencia real, sin prosa enlatada).
         * "synthesized" : el modelo sintetizó la evidencia.
         * "fallback"    : evidencia recuperada, ensamblado determinista (degradado).
    Las claves legacy (`relevantExcerpts`, `foundEntities`, `synthesizedContext`,
    `conversationsSearched`) conservan nombre y tipo: el cliente Android no se rompe.
    """
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        raw_query = req.query.strip()
        query_lower = raw_query.lower()

        tokens = _query_tokens(query_lower)

        found_entities = set()
        evidence_records: List[Dict[str, Any]] = []
        processed_convs = set()

        # 1. BÚSQUEDA EN NODOS DE CONOCIMIENTO (semillas, hop 0)
        matched_nodes = []
        if tokens:
            token_clause = " OR ".join(["LOWER(name) LIKE %s" for _ in tokens])
            params = [user_id] + [f"%{t}%" for t in tokens]
            cursor.execute(f"""
                SELECT id, name, entity_type, metadata_json, mention_count
                FROM knowledge_nodes
                WHERE user_id = %s AND ({token_clause})
                ORDER BY mention_count DESC
                LIMIT 6
            """, params)
            matched_nodes = cursor.fetchall()

        # Si no hubo match por tokens, intentar búsqueda en personas relacionales
        if not matched_nodes and tokens:
            p_clause = " OR ".join(["LOWER(contact_name) LIKE %s OR LOWER(relationship_role) LIKE %s" for _ in tokens])
            p_params = [user_id] + [f"%{t}%" for t in tokens for _ in range(2)]
            cursor.execute(f"""
                SELECT id, contact_name AS name, 'person' AS entity_type, contextual_memory, linked_conversation_ids
                FROM user_contacts_relational
                WHERE user_id = %s AND ({p_clause})
                LIMIT 4
            """, p_params)
            for c in cursor.fetchall():
                matched_nodes.append({
                    "id": c["id"],
                    "name": c["name"],
                    "entity_type": "person",
                    "metadata_json": json.dumps({"contextual_memory": c.get("contextual_memory")}),
                    "mention_count": 1
                })

        # 2. SEGUIMIENTO DE PUNTEROS A CHUNKS CON VENTANA DESLIZANTE (Sliding Window)
        for node in matched_nodes:
            n_name = node["name"]
            n_type = node["entity_type"]
            found_entities.add(f"{n_name} ({n_type})")
            evidence_records.extend(_collect_node_excerpts(
                cursor, user_id, node, hop=0, mention_limit=4, processed_convs=processed_convs,
            ))

        # 3. EXPANSIÓN DE UN SALTO POR EL GRAFO (issue #22: aquí estaba el hueco)
        hop = 0
        neighbor_count = 0
        seed_ids = [n["id"] for n in matched_nodes if n.get("id")]
        neighbor_budget = KNOWLEDGE_GRAPH_MAX_TOTAL_NEIGHBOR_MENTIONS
        if seed_ids:
            try:
                neighbors = _expand_graph_one_hop(cursor, user_id, seed_ids)
            except Exception as e:
                print(f"[GraphRAG] Aviso al expandir el grafo: {e}")
                neighbors = []
            seed_names = {n["name"]: n.get("entity_type") for n in matched_nodes}
            for entry in neighbors:
                node = entry["node"]
                if neighbor_budget <= 0:
                    break
                neighbor_count += 1
                hop = 1
                via_name = seed_names.get(entry["via_node_id"]) or entry["via_node_id"]
                found_entities.add(f"{node['name']} ({node['entity_type']})")
                records = _collect_node_excerpts(
                    cursor, user_id, node,
                    hop=1,
                    mention_limit=min(KNOWLEDGE_GRAPH_MAX_MENTIONS_PER_NEIGHBOR, neighbor_budget),
                    relation=entry.get("relation"),
                    via_entity=via_name,
                    weight=entry.get("weight"),
                    processed_convs=processed_convs,
                )
                neighbor_budget -= len(records)
                evidence_records.extend(records)

        relevant_excerpts = [r["text"] for r in evidence_records]

        # 4. FALLBACK: fragmentos compactos y recuerdos persistentes (compatibles)
        if not relevant_excerpts:
            cursor.execute("""
                SELECT compact_summary, primary_tag, key_topics, named_entities, recorded_at
                FROM conversation_fragments
                WHERE user_id = %s
                ORDER BY recorded_at DESC
                LIMIT 5
            """, (user_id,))
            frags = cursor.fetchall()
            for f in frags:
                f_summary = f.get("compact_summary", "")
                f_tag = f.get("primary_tag", "")
                f_topics = parse_json_col(f.get("key_topics"), [])
                f_entities = parse_json_col(f.get("named_entities"), [])
                f_text = f"{f_summary} {f_tag} {' '.join(f_topics)} {' '.join(f_entities)}".lower()
                if any(t in f_text for t in tokens) or not tokens:
                    evidence_records.append({
                        "text": f"Fragmento ({f_tag}): {f_summary}",
                        "hop": 0,
                        "entity": f_tag or "fragmento",
                        "entity_type": "fragment",
                        "relation": None,
                        "via_entity": None,
                        "weight": None,
                        "conversation_id": None,
                        "source": "fragment",
                    })
                    found_entities.update(e for e in f_entities if isinstance(e, str))
                    processed_convs.add(f.get("recorded_at"))
            relevant_excerpts = [r["text"] for r in evidence_records]

        # Buscar en recuerdos persistentes (memories)
        cursor.execute("SELECT title, detail, learned_date_label FROM memories WHERE user_id = %s", (user_id,))
        mems = cursor.fetchall()
        for mem in mems:
            m_text = f"{mem['title']} {mem['detail']}".lower()
            if any(t in m_text for t in tokens):
                evidence_records.append({
                    "text": f"Recuerdo '{mem['title']}': {mem['detail']}",
                    "hop": 0,
                    "entity": mem["title"],
                    "entity_type": "memory",
                    "relation": None,
                    "via_entity": None,
                    "weight": None,
                    "conversation_id": None,
                    "source": "memory",
                })
                found_entities.add(mem['title'])
        relevant_excerpts = [r["text"] for r in evidence_records]

        conversations_searched = len(processed_convs) or len(relevant_excerpts)

        # 5. SÍNTESIS: el vecindario recuperado se correlaciona con una sola
        #    llamada al modelo; sin evidencia no se llama a nadie y la ausencia se
        #    reporta como hecho (antes había prosa enlatada de "no encontré").
        if not evidence_records:
            context_status = "no_evidence"
            synthesis_engine = "none"
            synthesized = ""
            correlations: List[str] = []
            information_gaps: List[str] = []
            budget_truncated = False
            chars_used = 0
            words_used = 0
        else:
            prompt, chars_used, words_used, budget_truncated = _build_recall_synthesis_prompt(
                raw_query, evidence_records, list(found_entities)
            )
            ai_payload = None
            try:
                ai_payload = call_ai_engine(prompt, _RECALL_SYNTHESIS_SYSTEM_PROMPT)
            except Exception as e:
                print(f"[GraphRAG] Aviso en la síntesis: {e}")
                ai_payload = None

            synthesis = _validate_recall_synthesis(ai_payload) if ai_payload is not None else None
            if synthesis is not None:
                context_status = "synthesized"
                synthesis_engine = "model"
                synthesized = _render_recall_sections(synthesis)
                correlations = synthesis["correlations"]
                information_gaps = synthesis["information_gaps"]
            else:
                # Ruta degradada HONESTA: mismos datos, ensamblado determinista y etiquetado.
                context_status = "fallback"
                synthesis_engine = "deterministic"
                synthesized = _render_deterministic_assembly(evidence_records)
                correlations = []
                information_gaps = []

        return {
            # --- contrato legacy (Android BackendMemoryAdapter) ---
            "relevantExcerpts": relevant_excerpts[:5],
            "foundEntities": list(found_entities),
            "synthesizedContext": synthesized,
            "conversationsSearched": conversations_searched,
            # --- contrato nuevo (issue #22) ---
            "context_status": context_status,
            "synthesis_engine": synthesis_engine,
            "graph_hops_used": hop,
            "neighbor_nodes": neighbor_count,
            "correlations": correlations,
            "information_gaps": information_gaps,
            "evidence": evidence_records[:12],
            "truncated": bool(budget_truncated or len(relevant_excerpts) > 5),
            "budget": {
                "excerpt_chars": chars_used,
                "excerpt_words": words_used,
                "max_excerpt_chars": SYNTHESIS_MAX_EVIDENCE_CHARS,
                "max_excerpt_words": SYNTHESIS_MAX_EVIDENCE_WORDS,
                "max_evidence_records": SYNTHESIS_MAX_EVIDENCE_RECORDS,
            },
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# Telefonía Inteligente: Catalogación de Interlocutores y Registro de Eventos
# -----------------------------------------------------------------------------
@app.post("/users/{user_id}/telephony/identify-contact")
def identify_contact_and_catalog(user_id: str, req: IdentifyContactRequest):
    """
    Identifica quién es la persona que llama o a quien se llama.
    1. Busca en user_contacts_relational y knowledge_nodes (tipo 'person', 'family', 'doctor').
    2. Si existe: extrae el parentesco, notas contextuales y menciones recientes de charlas pasadas.
    3. Si no existe: cataloga automáticamente a la persona en knowledge_nodes para que forme parte del grafo.
    4. Devuelve contexto conversacional enriquecido para que el agente NUNCA dé respuestas genéricas.
    """
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        caller_name = (req.caller_name or "").strip()
        phone_number = (req.phone_number or "").strip()

        matched_contact = None
        recent_mentions = []

        # 1. Buscar en contactos relacionales
        if caller_name or phone_number:
            conditions = []
            params = [user_id]
            if caller_name:
                conditions.append("(LOWER(contact_name) LIKE %s OR LOWER(relationship_role) LIKE %s)")
                params.extend([f"%{caller_name.lower()}%", f"%{caller_name.lower()}%"])
            if phone_number and len(phone_number) >= 4:
                clean_phone = re.sub(r"[^\d+]", "", phone_number)
                conditions.append("phone_number LIKE %s")
                params.append(f"%{clean_phone}%")

            if conditions:
                cursor.execute(f"""
                    SELECT id, contact_name, relationship_role, phone_number, contextual_memory, closeness_score
                    FROM user_contacts_relational
                    WHERE user_id = %s AND ({" OR ".join(conditions)})
                    LIMIT 1
                """, params)
                matched_contact = cursor.fetchone()

        # 2. Si no encontró en user_contacts_relational, buscar en knowledge_nodes
        if not matched_contact and (caller_name or phone_number):
            c_clause = "user_id = %s AND entity_type IN ('person', 'family', 'doctor', 'friend')"
            c_params = [user_id]
            if caller_name:
                c_clause += " AND LOWER(name) LIKE %s"
                c_params.append(f"%{caller_name.lower()}%")
            cursor.execute(f"""
                SELECT id, name, entity_type, metadata_json, mention_count
                FROM knowledge_nodes
                WHERE {c_clause}
                LIMIT 1
            """, c_params)
            knode = cursor.fetchone()
            if knode:
                meta = parse_json_col(knode.get("metadata_json"), {})
                raw_closeness = meta.get("closeness_score", meta.get("closeness", 0.5))
                try:
                    node_closeness = float(raw_closeness)
                except (TypeError, ValueError):
                    node_closeness = 0.5
                matched_contact = {
                    "id": knode["id"],
                    "contact_name": knode["name"],
                    "relationship_role": meta.get("role", "Conocido"),
                    "phone_number": meta.get("phone", phone_number),
                    "contextual_memory": meta.get("notes", ""),
                    "closeness_score": node_closeness
                }

        # 3. Buscar menciones recientes en charlas
        if matched_contact:
            c_id = matched_contact["id"]
            cursor.execute("""
                SELECT snippet_text, mentioned_at
                FROM knowledge_node_mentions
                WHERE node_id = %s
                ORDER BY mentioned_at DESC
                LIMIT 2
            """, (c_id,))
            k_mentions = cursor.fetchall()
            for km in k_mentions:
                recent_mentions.append(km["snippet_text"])

            if not recent_mentions:
                cursor.execute("""
                    SELECT snippet_mention, mentioned_at
                    FROM contact_conversation_mentions
                    WHERE contact_id = %s
                    ORDER BY mentioned_at DESC
                    LIMIT 2
                """, (c_id,))
                for cm in cursor.fetchall():
                    if cm.get("snippet_mention"):
                        recent_mentions.append(cm["snippet_mention"])

        # 4. Si el contacto es nuevo pero tiene un nombre legible, catalogarlo en el grafo
        is_known = matched_contact is not None
        final_name = matched_contact["contact_name"] if matched_contact else (caller_name if caller_name else (f"Número {phone_number}" if phone_number else "Desconocido"))
        final_role = matched_contact["relationship_role"] if matched_contact else "Contacto telefónico"
        final_notes = matched_contact.get("contextual_memory", "") if matched_contact else ""

        if not is_known and caller_name and caller_name.lower() not in ["desconocido", "privado", "spam", "llamada", "la llamada"]:
            meta_json = json.dumps({"phone": phone_number, "role": "Contacto catalogado", "cataloged_via": "telephony"})
            new_node_id = upsert_knowledge_node(cursor, user_id, caller_name, "person", meta_json)
            final_role = "Contacto nuevo catalogado"

        recent_summary = " | ".join(recent_mentions) if recent_mentions else (final_notes or "Sin charlas previas registradas")

        # Sugerencias conversacionales empáticas para evitar frases robóticas
        greeting_hint = f"Llama {final_name} ({final_role})." if is_known else f"Llama {final_name}."
        followup_hint = f"Preguntar si desea anotar un recado o recordatorio sobre lo hablado con {final_name}."


        return {
            "isKnown": is_known,
            "contactName": final_name,
            "relationshipRole": final_role,
            "phoneNumber": phone_number or (matched_contact.get("phone_number") if matched_contact else ""),
            "contextualNotes": final_notes,
            "recentTopics": recent_summary,
            "suggestedGreeting": greeting_hint,
            "suggestedFollowup": followup_hint
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/users/{user_id}/telephony/log-call-event")
def log_telephony_event(user_id: str, req: LogCallEventRequest):
    """
    Registra un evento de llamada (answer, hangup, incoming, dialed, missed) y lo vincula al grafo.
    """
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        event_id = f"call_{uuid.uuid4().hex[:12]}"

        cursor.execute("""
            INSERT INTO call_history_log (id, user_id, action, caller_name, phone_number, duration_seconds, notes)
            VALUES (%s, %s, %s, %s, %s, %s, %s)
        """, (event_id, user_id, req.action, req.caller_name, req.phone_number, req.duration_seconds, req.notes))

        # Actualizar o incrementar menciones en knowledge_nodes si existe la persona
        cursor.execute("""
            UPDATE knowledge_nodes
            SET mention_count = mention_count + 1
            WHERE user_id = %s AND LOWER(name) = LOWER(%s)
        """, (user_id, req.caller_name))


        return {
            "status": "logged",
            "eventId": event_id,
            "action": req.action,
            "callerName": req.caller_name
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# Navegación y Destinos: Comprensión Contextual de Necesidades y Recomendaciones
# -----------------------------------------------------------------------------
@app.post("/users/{user_id}/navigation/contextual-intent")
def get_navigation_contextual_intent(user_id: str, req: NavigationContextRequest):
    """
    Analiza la necesidad profunda del destino solicitado (salud, comida, compras, paseo)
    cruzándola con el perfil, recetas médicas, gustos y hábitos del usuario para prevenir
    respuestas genéricas y ofrecer sugerencias proactivas.
    """
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)
        dest_lower = req.destination.lower()

        purpose_type = "general"
        contextual_notes = []
        recommendations = []
        safety_alerts = None

        # 1. Caso Salud / Farmacia / Médico
        if any(k in dest_lower for k in ["farmacia", "ahumada", "cruz verde", "salcobrand", "doctor", "doctora", "médico", "medico", "hospital", "cesfam", "clínica", "clinica"]):
            purpose_type = "health"
            cursor.execute("""
                SELECT title, detail FROM memories
                WHERE user_id = %s AND (LOWER(title) LIKE '%receta%' OR LOWER(title) LIKE '%doctor%' OR LOWER(detail) LIKE '%remedio%' OR LOWER(detail) LIKE '%pastilla%')
                ORDER BY created_at DESC LIMIT 2
            """, (user_id,))
            for m in cursor.fetchall():
                contextual_notes.append(f"Nota médica previa: {m['title']} - {m['detail']}")

            cursor.execute("""
                SELECT title, time_str, spoken_text FROM reminders_and_events
                WHERE user_id = %s AND category = 'medication' AND is_completed = 0
                LIMIT 2
            """, (user_id,))
            for r in cursor.fetchall():
                contextual_notes.append(f"Medicamento pendiente: {r['title']} ({r['time_str']})")

            recommendations.append("Llevar la cédula de identidad y la receta médica si va a retirar medicamentos.")
            recommendations.append("Verificar si el establecimiento cuenta con atención preferencial.")

        # 2. Caso Comida / Restaurante / Cafetería
        elif any(k in dest_lower for k in ["restaurante", "restaurant", "almuerzo", "café", "cafe", "pastas", "comida", "panaderia", "panadería"]):
            purpose_type = "food"
            cursor.execute("SELECT name, category FROM tastes WHERE user_id = %s AND is_active = 1 LIMIT 4", (user_id,))
            tastes = [f"{t['name']} ({t['category']})" for t in cursor.fetchall()]
            if tastes:
                contextual_notes.append(f"Gustos favoritos del usuario: {', '.join(tastes)}")
                recommendations.append(f"Basado en sus preferencias por {tastes[0]}, es una muy buena elección.")

            cursor.execute("""
                SELECT name, metadata_json FROM knowledge_nodes
                WHERE user_id = %s AND entity_type = 'place'
                ORDER BY mention_count DESC LIMIT 2
            """, (user_id,))
            for p in cursor.fetchall():
                contextual_notes.append(f"Lugar previo recurrente: {p['name']}")

        # 3. Caso Supermercado / Compras
        elif any(k in dest_lower for k in ["supermercado", "lider", "jumbo", "unimarc", "santa isabel", "oxxo", "minimarket"]):
            purpose_type = "shopping"
            recommendations.append("Llevar bolsa reutilizable para mayor comodidad.")


        return {
            "destination": req.destination,
            "purposeType": purpose_type,
            "contextualNotes": contextual_notes,
            "proactiveRecommendations": recommendations,
            "safetyAlerts": safety_alerts
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# -----------------------------------------------------------------------------
# Red Comunitaria "Fifo Amigos": Recomendaciones por Tags y Afinidad de Gustos
# -----------------------------------------------------------------------------
@app.get("/users/{user_id}/fifo-friends/recommendations")
def get_fifo_friends_recommendations(user_id: str):
    """
    Conecta personas afines en la red de Fifo Amigos:
    Utiliza los interest_tags y gustos de cada usuario para calcular compatibilidad,
    sugerir temas de conversación cálidos y mostrar publicaciones afines.
    """
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)

        # 1. Obtener perfil, gustos y tags de interés del usuario actual
        cursor.execute("""
            SELECT u.id, u.full_name, p.bio_ai, p.interest_tags
            FROM users u
            LEFT JOIN user_profiles p ON p.user_id = u.id
            WHERE u.id = %s
        """, (user_id,))
        current_u = cursor.fetchone()
        if not current_u:
            raise HTTPException(status_code=404, detail="Usuario no encontrado")

        cursor.execute("SELECT name FROM tastes WHERE user_id = %s AND is_active = 1", (user_id,))
        user_tastes = [r["name"] for r in cursor.fetchall()]
        user_interest_tags = parse_json_col(current_u.get("interest_tags"), [])
        user_all_tags = list(dict.fromkeys(user_interest_tags + user_tastes))
        user_tags_lower = {t.lower().strip() for t in user_all_tags}

        # 2. Consultar otros miembros de la comunidad Fifo Amigos
        cursor.execute("""
            SELECT u.id, u.full_name, u.estimated_age AS age, u.short_quote AS quote,
                   u.avatar_bg_hex AS avatarBgHex, p.bio_ai, p.interest_tags,
                   uf.status AS friendshipStatus
            FROM users u
            LEFT JOIN user_profiles p ON p.user_id = u.id
            LEFT JOIN user_friendships uf ON uf.user_id = %s AND uf.friend_user_id = u.id
            WHERE u.id != %s
            ORDER BY u.id ASC
        """, (user_id, user_id))
        candidates = cursor.fetchall()

        recommendations = []
        for cand in candidates:
            cand_id = cand["id"]
            cursor.execute("SELECT name FROM tastes WHERE user_id = %s AND is_active = 1", (cand_id,))
            cand_tastes = [r["name"] for r in cursor.fetchall()]
            cand_interest_tags = parse_json_col(cand.get("interest_tags"), [])
            cand_all_tags = list(dict.fromkeys(cand_interest_tags + cand_tastes))

            # Encontrar tags compartidos y afinidad
            shared = []
            for t in cand_all_tags:
                t_low = t.lower().strip()
                if t_low in user_tags_lower or any(ut in t_low or t_low in ut for ut in user_tags_lower):
                    shared.append(t)

            shared_unique = list(dict.fromkeys(shared))
            total_unique_tags = max(1, len(user_tags_lower.union({t.lower().strip() for t in cand_all_tags})))
            raw_affinity = (len(shared_unique) / float(total_unique_tags)) * 1.8
            affinity_score = min(0.99, max(0.40, round(raw_affinity, 2))) if shared_unique else 0.35

            # Generar tema de conversación sugerido
            if shared_unique:
                shared_str = " y ".join(shared_unique[:2])
                suggested_topic = f"Ambos comparten gran interés en {shared_str}. ¡Podrían conversar sobre sus experiencias y recomendaciones!"
            else:
                suggested_topic = f"Ambos forman parte de la comunidad Fifo Amigos en Santiago y disfrutan de momentos de tranquilidad."

            recommendations.append({
                "friendId": cand_id,
                "fullName": cand["full_name"],
                "age": cand["age"] or 70,
                "quote": cand["quote"] or "Disfrutando de la comunidad",
                "avatarBgHex": cand["avatarBgHex"] or 4293963402,
                "bioAi": cand["bio_ai"] or "",
                "sharedTags": shared_unique,
                "candTags": cand_all_tags[:6],
                "affinityScore": affinity_score,
                "suggestedTopic": suggested_topic,
                "friendshipStatus": cand["friendshipStatus"] or "suggested"
            })

        recommendations.sort(key=lambda x: (len(x["sharedTags"]) > 0, x["affinityScore"]), reverse=True)

        # 3. Publicaciones recomendadas basadas en los tags
        cursor.execute("""
            SELECT id, user_id, author_name AS author, author_age AS age, relation_label AS relation,
                   category, time_ago_label AS timeAgo, content, likes_count AS likes,
                   comments_count AS commentsCount, accent_color_hex AS accentColorHex
            FROM social_posts
            ORDER BY created_at DESC
            LIMIT 10
        """)
        all_posts = cursor.fetchall()
        recommended_posts = []
        for post in all_posts:
            p_cat = (post.get("category") or "").lower()
            p_content = (post.get("content") or "").lower()
            matches_tag = any(t in p_cat or t in p_content for t in user_tags_lower)
            if matches_tag or len(recommended_posts) < 3:
                recommended_posts.append(post)


        return {
            "userId": user_id,
            "userInterestTags": user_all_tags,
            "recommendedFriends": recommendations,
            "recommendedPosts": recommended_posts
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# ==============================================================================
#  14. Endpoints de Actividades Comunitarias y Encuentros Vecinales
# ==============================================================================

class CommunityActivityPayload(BaseModel):
    id: Optional[str] = None
    title: str
    description: str
    spots_label: Optional[str] = "10 plazas disponibles"
    spots_max: Optional[int] = 10
    spots_taken: Optional[int] = 0
    date_label: str
    location_name: str
    distance_label: Optional[str] = "Cerca de tu sector"
    icon_category: Optional[str] = "nature"
    organizer_id: str
    organizer_name: str
    organizer_type: Optional[str] = "user"
    target_tastes: Optional[List[str]] = []


@app.get("/activities")
def list_activities(user_id: Optional[str] = None):
    """Retorna las actividades comunitarias registradas con estado de inscripción reactivo."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)

        cursor.execute("""
            SELECT a.id, a.title, a.description, a.spots_label, a.spots_max, a.spots_taken,
                   a.date_label, a.location_name, a.distance_label, a.icon_category,
                   a.organizer_id, a.organizer_name, a.organizer_type, a.target_tastes,
                   a.created_at,
                   (SELECT COUNT(*) FROM activity_participants ap WHERE ap.activity_id = a.id AND ap.user_id = %s AND ap.status = 'joined') AS is_user_joined,
                   (SELECT COUNT(*) FROM activity_participants ap WHERE ap.activity_id = a.id AND ap.status = 'joined') AS real_joined_count
            FROM community_activities a
            ORDER BY a.created_at DESC
        """, (user_id or "",))

        rows = cursor.fetchall()
        activities = []
        for r in rows:
            target_tastes = parse_json_col(r.get("target_tastes"), [])
            real_joined = r.get("real_joined_count") or 0
            base_taken = r.get("spots_taken") or 0
            total_taken = max(real_joined, base_taken)
            max_spots = r.get("spots_max") or 10
            remaining = max(0, max_spots - total_taken)

            activities.append({
                "id": r["id"],
                "title": r["title"],
                "description": r["description"],
                "spotsLabel": f"Quedan {remaining} cupos" if remaining > 0 else "Cupos completos",
                "spotsMax": max_spots,
                "spotsTaken": total_taken,
                "spotsRemaining": remaining,
                "dateLabel": r["date_label"],
                "locationName": r["location_name"],
                "distanceLabel": r["distance_label"] or "Cerca de tu sector",
                "iconCategory": r["icon_category"] or "nature",
                "organizerId": r["organizer_id"],
                "organizerName": r["organizer_name"],
                "organizerType": r["organizer_type"],
                "targetTastes": target_tastes,
                "isJoined": (r.get("is_user_joined") or 0) > 0,
                "createdAt": str(r["created_at"])
            })

        return activities
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/activities")
def create_activity(payload: CommunityActivityPayload):
    """Crea una nueva actividad comunitaria y auto-inscribe al organizador."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()

        act_id = payload.id or ("act_" + str(uuid.uuid4())[:8])
        cursor.execute("""
            INSERT INTO community_activities (
                id, title, description, spots_label, spots_max, spots_taken,
                date_label, location_name, distance_label, icon_category,
                organizer_id, organizer_name, organizer_type, target_tastes
            ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
            ON DUPLICATE KEY UPDATE
                title = VALUES(title),
                description = VALUES(description),
                spots_max = VALUES(spots_max),
                date_label = VALUES(date_label),
                location_name = VALUES(location_name),
                target_tastes = VALUES(target_tastes)
        """, (
            act_id, payload.title, payload.description, payload.spots_label,
            payload.spots_max, 1, payload.date_label, payload.location_name,
            payload.distance_label, payload.icon_category, payload.organizer_id,
            payload.organizer_name, payload.organizer_type, json.dumps(payload.target_tastes, ensure_ascii=False)
        ))

        # Auto-inscribir al organizador
        part_id = "part_" + str(uuid.uuid4())[:8]
        cursor.execute("""
            INSERT INTO activity_participants (id, activity_id, user_id, status)
            VALUES (%s, %s, %s, 'joined')
            ON DUPLICATE KEY UPDATE status = 'joined'
        """, (part_id, act_id, payload.organizer_id))

        return {"status": "success", "activityId": act_id, "message": "Actividad comunitaria creada con éxito"}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/activities/{activity_id}/join")
def join_activity(activity_id: str, user_id: str = Query(...)):
    """Inscribe a un usuario en una actividad comunitaria."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()

        part_id = "part_" + str(uuid.uuid4())[:8]
        cursor.execute("""
            INSERT INTO activity_participants (id, activity_id, user_id, status)
            VALUES (%s, %s, %s, 'joined')
            ON DUPLICATE KEY UPDATE status = 'joined'
        """, (part_id, activity_id, user_id))

        cursor.execute("UPDATE community_activities SET spots_taken = spots_taken + 1 WHERE id = %s", (activity_id,))
        return {"status": "success", "message": "Inscrito con éxito"}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.delete("/activities/{activity_id}/join")
def leave_activity(activity_id: str, user_id: str = Query(...)):
    """Cancela la inscripción de un usuario en una actividad comunitaria."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()

        cursor.execute("DELETE FROM activity_participants WHERE activity_id = %s AND user_id = %s", (activity_id, user_id))
        cursor.execute("UPDATE community_activities SET spots_taken = GREATEST(0, spots_taken - 1) WHERE id = %s", (activity_id,))
        return {"status": "success", "message": "Inscripción cancelada con éxito"}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.delete("/activities/{activity_id}")
def delete_activity(activity_id: str):
    """Elimina una actividad comunitaria y sus participantes."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()
        cursor.execute("DELETE FROM activity_participants WHERE activity_id = %s", (activity_id,))
        cursor.execute("DELETE FROM community_activities WHERE id = %s", (activity_id,))
        return {"status": "success", "message": "Actividad eliminada"}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


# ==============================================================================
#  15. Portal Administrativo para Desarrolladores (/admin)
# ==============================================================================

@app.get("/admin/stats", dependencies=[Depends(require_admin_portal)])
def get_admin_stats():
    """Retorna métricas del sistema para el portal de administración."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor(dictionary=True)

        cursor.execute("SELECT COUNT(*) AS total_users FROM users")
        total_users = cursor.fetchone()["total_users"]

        cursor.execute("SELECT COUNT(*) AS total_activities FROM community_activities")
        total_activities = cursor.fetchone()["total_activities"]

        cursor.execute("SELECT COUNT(*) AS total_participations FROM activity_participants WHERE status = 'joined'")
        total_parts = cursor.fetchone()["total_participations"]

        cursor.execute("SELECT COUNT(*) AS total_posts FROM social_posts")
        total_posts = cursor.fetchone()["total_posts"]

        cursor.execute("SELECT COUNT(*) AS total_tastes FROM tastes WHERE is_active = 1")
        total_tastes = cursor.fetchone()["total_tastes"]


        return {
            "status": "healthy",
            "totalUsers": total_users,
            "totalActivities": total_activities,
            "totalParticipations": total_parts,
            "totalPosts": total_posts,
            "totalTastes": total_tastes,
            "groqConfigured": bool(GROQ_API_KEY),
            "geminiConfigured": bool(GEMINI_API_KEY)
        }
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


@app.post("/dev/seed-mock-data", dependencies=[Depends(require_admin_portal)])
def seed_mock_data():
    """Siembra datos iniciales de prueba (usuarios, perfiles, gustos y actividades)."""
    conn = None
    cursor = None
    try:
        conn = get_db_connection()
        cursor = conn.cursor()

        activities = [
            ("act_fifo_01", "Taller de Pintura y Acuarela Botánica", "Un espacio relajado para pintar flores y paisajes en acuarela. Fifo proveerá los materiales y una guía paso a paso para todos los niveles.", "Quedan 8 cupos", 12, 4, "Jueves 16 oct · 16:30", "Centro Comunitario El Roble, Sala 3", "A 450 m", "palette", "fifo_official", "Fifo", "fifo", json.dumps(["Pintura y arte", "Jardinería y plantas", "Manualidades"], ensure_ascii=False)),
            ("act_comm_02", "Intercambio de Recetas y Dulces Caseros", "Nos reuniremos a compartir secretos culinarios tradicionales: masas, mermeladas y postres de antaño con una taza de té caliente.", "Quedan 8 cupos", 15, 7, "Sábado 18 oct · 17:00", "Café & Taller La Casona", "A 1.1 km", "coffee", "org_casona", "Club Gastronómico Vecinal", "community_group", json.dumps(["Cocina tradicional", "Historias de vida", "Café y tertulias"], ensure_ascii=False)),
            ("act_user_03", "Caminata y Tertulia en el Parque Botánico", "Caminata suave de 30 minutos a paso conversado por los senderos arbolados, terminando con una charla bajo los sauces.", "Quedan 5 cupos", 8, 3, "Domingo 19 oct · 10:30", "Acceso Principal Parque Botánico", "A 600 m", "nature", "usr_carmen_g", "Carmen González", "user", json.dumps(["Paseos al aire libre", "Naturaleza y botánica", "Fotografía"], ensure_ascii=False)),
            ("act_comp_04", "Tarde de Boleros y Música Clásica en Vivo", "Ensamble de cuerdas en vivo interpretando clásicos de Lucho Gatica, Violeta Parra y melodías sinfónicas al atardecer.", "Quedan 9 cupos", 20, 11, "Miércoles 22 oct · 18:00", "Teatro Municipal de Ñuñoa", "A 1.8 km", "music", "org_teatro_mun", "Corporación Cultural Municipal", "company", json.dumps(["Música clásica", "Boleros y tango", "Teatro y cultura"], ensure_ascii=False))
        ]

        for a in activities:
            cursor.execute("""
                INSERT INTO community_activities (
                    id, title, description, spots_label, spots_max, spots_taken,
                    date_label, location_name, distance_label, icon_category,
                    organizer_id, organizer_name, organizer_type, target_tastes
                ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                ON DUPLICATE KEY UPDATE
                    title = VALUES(title),
                    description = VALUES(description)
            """, a)

        return {"status": "success", "message": "Datos de prueba sembrados correctamente"}
    finally:
        if cursor is not None:
            cursor.close()
        if conn is not None:
            conn.close()


ADMIN_PORTAL_HTML = """<!DOCTYPE html>
<html lang="es">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>Fifo Console · Portal de Administración</title>
    <link rel="preconnect" href="https://fonts.googleapis.com">
    <link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
    <link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&display=swap" rel="stylesheet">
    <style>
        :root {
            --bg-base: #090d16;
            --bg-surface: #0f172a;
            --bg-elevated: #1e293b;
            --border: rgba(255, 255, 255, 0.08);
            --border-hover: rgba(255, 255, 255, 0.16);
            --text-primary: #f8fafc;
            --text-secondary: #94a3b8;
            --text-muted: #64748b;
            --accent: #38bdf8;
            --accent-glow: rgba(56, 189, 248, 0.15);
            --emerald: #34d399;
            --amber: #fbbf24;
            --rose: #f43f5e;
            --radius-sm: 8px;
            --radius-md: 14px;
            --radius-lg: 20px;
        }

        * {
            box-sizing: border-box;
            margin: 0;
            padding: 0;
            font-family: 'Inter', -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
            -webkit-font-smoothing: antialiased;
        }

        body {
            background-color: var(--bg-base);
            color: var(--text-primary);
            line-height: 1.5;
            min-height: 100vh;
            display: flex;
            flex-direction: column;
        }

        /* Top Header */
        header {
            background: rgba(15, 23, 42, 0.85);
            backdrop-filter: blur(12px);
            border-bottom: 1px solid var(--border);
            padding: 16px 32px;
            display: flex;
            align-items: center;
            justify-content: space-between;
            position: sticky;
            top: 0;
            z-index: 50;
        }

        .brand-container {
            display: flex;
            align-items: center;
            gap: 12px;
        }

        .brand-logo {
            width: 36px;
            height: 36px;
            border-radius: 10px;
            background: linear-gradient(135deg, #0284c7, #38bdf8);
            display: flex;
            align-items: center;
            justify-content: center;
            font-size: 20px;
            box-shadow: 0 4px 12px var(--accent-glow);
        }

        .brand-title {
            font-size: 18px;
            font-weight: 700;
            letter-spacing: -0.02em;
        }

        .brand-subtitle {
            font-size: 12px;
            color: var(--text-secondary);
        }

        .header-actions {
            display: flex;
            align-items: center;
            gap: 12px;
        }

        .status-pill {
            display: inline-flex;
            align-items: center;
            gap: 6px;
            padding: 6px 12px;
            background: rgba(52, 211, 153, 0.1);
            border: 1px solid rgba(52, 211, 153, 0.25);
            color: var(--emerald);
            font-size: 12px;
            font-weight: 600;
            border-radius: 9999px;
        }

        .status-dot {
            width: 7px;
            height: 7px;
            background-color: var(--emerald);
            border-radius: 50%;
            box-shadow: 0 0 8px var(--emerald);
        }

        /* Main Container */
        main {
            max-width: 1400px;
            width: 100%;
            margin: 0 auto;
            padding: 32px;
            flex: 1;
        }

        /* Stats Grid */
        .stats-grid {
            display: grid;
            grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
            gap: 20px;
            margin-bottom: 32px;
        }

        .stat-card {
            background: var(--bg-surface);
            border: 1px solid var(--border);
            border-radius: var(--radius-md);
            padding: 20px;
            display: flex;
            flex-direction: column;
            gap: 8px;
            transition: transform 0.2s ease, border-color 0.2s ease;
        }

        .stat-card:hover {
            border-color: var(--border-hover);
            transform: translateY(-2px);
        }

        .stat-label {
            font-size: 13px;
            font-weight: 500;
            color: var(--text-secondary);
            display: flex;
            align-items: center;
            justify-content: space-between;
        }

        .stat-value {
            font-size: 28px;
            font-weight: 700;
            letter-spacing: -0.03em;
            color: var(--text-primary);
            font-variant-numeric: tabular-nums;
        }

        .stat-sub {
            font-size: 11px;
            color: var(--text-muted);
        }

        /* Tabs Nav */
        .tabs-nav {
            display: flex;
            gap: 8px;
            border-bottom: 1px solid var(--border);
            margin-bottom: 28px;
        }

        .tab-btn {
            background: none;
            border: none;
            padding: 12px 20px;
            color: var(--text-secondary);
            font-size: 14px;
            font-weight: 600;
            cursor: pointer;
            border-bottom: 2px solid transparent;
            transition: all 0.2s ease;
        }

        .tab-btn:hover {
            color: var(--text-primary);
        }

        .tab-btn.active {
            color: var(--accent);
            border-bottom-color: var(--accent);
        }

        /* Content Sections */
        .tab-content {
            display: none;
        }

        .tab-content.active {
            display: block;
        }

        /* Controls Bar */
        .section-header {
            display: flex;
            justify-content: space-between;
            align-items: center;
            margin-bottom: 20px;
        }

        .section-title {
            font-size: 20px;
            font-weight: 700;
            letter-spacing: -0.02em;
        }

        .actions-row {
            display: flex;
            gap: 10px;
        }

        /* Buttons */
        .btn {
            display: inline-flex;
            align-items: center;
            gap: 8px;
            padding: 9px 16px;
            font-size: 13px;
            font-weight: 600;
            border-radius: var(--radius-sm);
            cursor: pointer;
            border: none;
            transition: all 0.2s ease;
        }

        .btn-primary {
            background: #0284c7;
            color: white;
        }

        .btn-primary:hover {
            background: #0369a1;
        }

        .btn-secondary {
            background: var(--bg-elevated);
            color: var(--text-primary);
            border: 1px solid var(--border);
        }

        .btn-secondary:hover {
            background: rgba(255, 255, 255, 0.08);
            border-color: var(--border-hover);
        }

        .btn-danger {
            background: rgba(244, 63, 94, 0.12);
            color: var(--rose);
            border: 1px solid rgba(244, 63, 94, 0.25);
        }

        .btn-danger:hover {
            background: rgba(244, 63, 94, 0.22);
        }

        /* Data Tables */
        .table-container {
            background: var(--bg-surface);
            border: 1px solid var(--border);
            border-radius: var(--radius-md);
            overflow: hidden;
        }

        table {
            width: 100%;
            border-collapse: collapse;
            text-align: left;
        }

        th {
            background: rgba(255, 255, 255, 0.02);
            padding: 14px 18px;
            font-size: 12px;
            font-weight: 600;
            color: var(--text-muted);
            text-transform: uppercase;
            letter-spacing: 0.04em;
            border-bottom: 1px solid var(--border);
        }

        td {
            padding: 16px 18px;
            font-size: 13px;
            border-bottom: 1px solid var(--border);
            color: var(--text-secondary);
        }

        tr:last-child td {
            border-bottom: none;
        }

        tr:hover td {
            background: rgba(255, 255, 255, 0.015);
        }

        .td-title {
            color: var(--text-primary);
            font-weight: 600;
            font-size: 14px;
        }

        /* Organizer Badges */
        .badge {
            display: inline-flex;
            align-items: center;
            gap: 5px;
            padding: 4px 9px;
            font-size: 11px;
            font-weight: 600;
            border-radius: 6px;
        }

        .badge-fifo {
            background: rgba(56, 189, 248, 0.12);
            color: var(--accent);
            border: 1px solid rgba(56, 189, 248, 0.25);
        }

        .badge-user {
            background: rgba(52, 211, 153, 0.12);
            color: var(--emerald);
            border: 1px solid rgba(52, 211, 153, 0.25);
        }

        .badge-community {
            background: rgba(251, 191, 36, 0.12);
            color: var(--amber);
            border: 1px solid rgba(251, 191, 36, 0.25);
        }

        /* Tag Chips */
        .tags-cell {
            display: flex;
            flex-wrap: wrap;
            gap: 5px;
        }

        .tag-chip {
            padding: 2px 7px;
            background: rgba(255, 255, 255, 0.05);
            border: 1px solid var(--border);
            border-radius: 4px;
            font-size: 11px;
            color: var(--text-secondary);
        }

        /* Form Modal */
        .modal-overlay {
            position: fixed;
            inset: 0;
            background: rgba(0, 0, 0, 0.7);
            backdrop-filter: blur(4px);
            display: none;
            align-items: center;
            justify-content: center;
            z-index: 100;
        }

        .modal-card {
            background: var(--bg-surface);
            border: 1px solid var(--border);
            border-radius: var(--radius-lg);
            width: 100%;
            max-width: 580px;
            padding: 28px;
            box-shadow: 0 20px 40px rgba(0, 0, 0, 0.5);
        }

        .modal-header {
            display: flex;
            justify-content: space-between;
            align-items: center;
            margin-bottom: 20px;
        }

        .form-group {
            margin-bottom: 16px;
        }

        .form-label {
            display: block;
            font-size: 12px;
            font-weight: 600;
            color: var(--text-secondary);
            margin-bottom: 6px;
        }

        .form-input, .form-select, .form-textarea {
            width: 100%;
            padding: 10px 14px;
            background: var(--bg-base);
            border: 1px solid var(--border);
            border-radius: var(--radius-sm);
            color: var(--text-primary);
            font-size: 13px;
            outline: none;
            transition: border-color 0.2s ease;
        }

        .form-input:focus, .form-select:focus, .form-textarea:focus {
            border-color: var(--accent);
        }

        /* Toast feedback */
        .toast {
            position: fixed;
            bottom: 24px;
            right: 24px;
            background: var(--bg-elevated);
            border: 1px solid var(--border);
            color: var(--text-primary);
            padding: 12px 20px;
            border-radius: var(--radius-sm);
            font-size: 13px;
            font-weight: 500;
            box-shadow: 0 10px 25px rgba(0, 0, 0, 0.4);
            display: none;
            z-index: 1000;
        }
    </style>
</head>
<body>
    <header>
        <div class="brand-container">
            <div class="brand-logo">FIFO</div>
            <div>
                <div class="brand-title">Fifo Console</div>
                <div class="brand-subtitle">Plataforma Administrativa & Pipeline de Voz</div>
            </div>
        </div>
        <div class="header-actions">
            <span class="status-pill"><span class="status-dot"></span> Backend Activo</span>
            <button class="btn btn-secondary" onclick="loadAllData()">Actualizar</button>
        </div>
    </header>

    <main>
        <!-- KPIs Overview -->
        <div class="stats-grid">
            <div class="stat-card">
                <div class="stat-label">Usuarios Registrados</div>
                <div class="stat-value" id="kpi-users">-</div>
                <div class="stat-sub">Comunidad senior en Santiago</div>
            </div>
            <div class="stat-card">
                <div class="stat-label">Encuentros Comunitarios</div>
                <div class="stat-value" id="kpi-activities">-</div>
                <div class="stat-sub">Planes activos creados</div>
            </div>
            <div class="stat-card">
                <div class="stat-label">Inscripciones Activas</div>
                <div class="stat-value" id="kpi-participations">-</div>
                <div class="stat-sub">Personas que asisten a eventos</div>
            </div>
            <div class="stat-card">
                <div class="stat-label">Gustos e Intereses</div>
                <div class="stat-value" id="kpi-tastes">-</div>
                <div class="stat-sub">Afinidades categorizadas</div>
            </div>
        </div>

        <!-- Navigation Tabs -->
        <div class="tabs-nav">
            <button class="tab-btn active" onclick="switchTab('activities')">Encuentros Comunitarios</button>
            <button class="tab-btn" onclick="switchTab('users')">Directorio de Usuarios</button>
            <button class="tab-btn" onclick="switchTab('agent')">Simulador Asistente Fifo</button>
            <button class="tab-btn" onclick="switchTab('tools')">Herramientas BD</button>
        </div>

        <!-- TAB 1: ACTIVIDADES -->
        <div id="tab-activities" class="tab-content active">
            <div class="section-header">
                <div>
                    <h2 class="section-title">Actividades Comunitarias</h2>
                    <p style="font-size: 13px; color: var(--text-secondary);">Encuentros organizados por Fifo, vecinos o talleres comunales.</p>
                </div>
                <div class="actions-row">
                    <button class="btn btn-primary" onclick="openCreateActivityModal()">+ Nuevo Encuentro</button>
                    <button class="btn btn-secondary" onclick="seedSampleData()">Cargar Ejemplos</button>
                </div>
            </div>

            <div class="table-container">
                <table>
                    <thead>
                        <tr>
                            <th>Título & Descripción</th>
                            <th>Organizador</th>
                            <th>Fecha & Lugar</th>
                            <th>Gustos Afines</th>
                            <th>Plazas</th>
                            <th>Acciones</th>
                        </tr>
                    </thead>
                    <tbody id="activities-table-body">
                        <tr><td colspan="6" style="text-align: center; padding: 28px;">Cargando actividades...</td></tr>
                    </tbody>
                </table>
            </div>
        </div>

        <!-- TAB 2: USUARIOS -->
        <div id="tab-users" class="tab-content">
            <div class="section-header">
                <div>
                    <h2 class="section-title">Usuarios & Perfiles de Comunidad</h2>
                    <p style="font-size: 13px; color: var(--text-secondary);">Directorio de adultos mayores vinculados al sistema.</p>
                </div>
            </div>

            <div class="table-container">
                <table>
                    <thead>
                        <tr>
                            <th>Nombre Completo</th>
                            <th>Edad & Ciudad</th>
                            <th>Gustos e Intereses</th>
                            <th>Bio Generada por Fifo</th>
                        </tr>
                    </thead>
                    <tbody id="users-table-body">
                        <tr><td colspan="4" style="text-align: center; padding: 28px;">Cargando usuarios...</td></tr>
                    </tbody>
                </table>
            </div>
        </div>

        <!-- TAB 3: SIMULADOR AGENTE -->
        <div id="tab-agent" class="tab-content">
            <div class="section-header">
                <div>
                    <h2 class="section-title">Simulador Asistente Fifo para Encuentros</h2>
                    <p style="font-size: 13px; color: var(--text-secondary);">Prueba en vivo cómo Fifo interpreta una idea libre y estructura la ficha comunitaria.</p>
                </div>
            </div>

            <div style="background: var(--bg-surface); border: 1px solid var(--border); border-radius: var(--radius-md); padding: 24px; max-width: 700px;">
                <div class="form-group">
                    <label class="form-label">Idea libre del usuario</label>
                    <input type="text" id="ai-prompt-input" class="form-input" placeholder="Ej: Me gustaría organizar una once para compartir recetas antiguas de empanadas" value="Juntarnos a pintar flores en acuarela en el parque botánico">
                </div>
                <button class="btn btn-primary" onclick="runAiSimulation()">Planificar con Fifo</button>

                <div id="ai-sim-result" style="margin-top: 20px; display: none; background: var(--bg-base); padding: 16px; border-radius: var(--radius-sm); border: 1px solid var(--border);">
                    <div style="color: var(--accent); font-weight: 600; font-size: 14px; margin-bottom: 8px;" id="sim-title">-</div>
                    <p style="font-size: 13px; color: var(--text-secondary); margin-bottom: 8px;" id="sim-desc">-</p>
                    <div style="font-size: 12px; color: var(--emerald); font-weight: 500;" id="sim-meta">-</div>
                </div>
            </div>
        </div>

        <!-- TAB 4: HERRAMIENTAS -->
        <div id="tab-tools" class="tab-content">
            <div class="section-header">
                <div>
                    <h2 class="section-title">Herramientas de Mantenimiento</h2>
                    <p style="font-size: 13px; color: var(--text-secondary);">Acciones de diagnóstico y datos de prueba.</p>
                </div>
            </div>

            <div style="display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 20px;">
                <div class="stat-card">
                    <div class="stat-label">Sembrar Datos de Prueba</div>
                    <p style="font-size: 12px; color: var(--text-secondary);">Restaura los 4 eventos comunitarios de prueba recomendados.</p>
                    <button class="btn btn-secondary" style="margin-top: 12px;" onclick="seedSampleData()">Sembrar Datos Ahora</button>
                </div>
                <div class="stat-card">
                    <div class="stat-label">Documentación Swagger</div>
                    <p style="font-size: 12px; color: var(--text-secondary);">Inspecciona todos los endpoints OpenAPI en /docs.</p>
                    <a href="/docs" target="_blank" class="btn btn-primary" style="margin-top: 12px; text-decoration: none;">Abrir Swagger /docs</a>
                </div>
            </div>
        </div>
    </main>

    <!-- Modal Crear Actividad -->
    <div id="create-modal" class="modal-overlay">
        <div class="modal-card">
            <div class="modal-header">
                <h3 style="font-size: 17px; font-weight: 700;">Crear Actividad Comunitaria</h3>
                <button onclick="closeCreateActivityModal()" style="background: none; border: none; color: var(--text-secondary); font-size: 18px; cursor: pointer;">✕</button>
            </div>
            <div class="form-group">
                <label class="form-label">Título</label>
                <input type="text" id="form-act-title" class="form-input" placeholder="Nombre de la actividad">
            </div>
            <div class="form-group">
                <label class="form-label">Descripción</label>
                <textarea id="form-act-desc" class="form-textarea" rows="3" placeholder="Detalles de la reunión"></textarea>
            </div>
            <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 12px;">
                <div class="form-group">
                    <label class="form-label">Tipo de Organizador</label>
                    <select id="form-act-type" class="form-select">
                        <option value="fifo">Organizado por Fifo</option>
                        <option value="community_group">Taller Comunitario</option>
                        <option value="user">Vecino(a)</option>
                    </select>
                </div>
                <div class="form-group">
                    <label class="form-label">Nombre del Organizador</label>
                    <input type="text" id="form-act-org" class="form-input" value="Fifo">
                </div>
            </div>
            <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 12px;">
                <div class="form-group">
                    <label class="form-label">Fecha y Hora</label>
                    <input type="text" id="form-act-date" class="form-input" value="Sábado 25 oct · 17:00">
                </div>
                <div class="form-group">
                    <label class="form-label">Cupos Máximos</label>
                    <input type="number" id="form-act-spots" class="form-input" value="12">
                </div>
            </div>
            <div class="form-group">
                <label class="form-label">Lugar o Punto de Encuentro</label>
                <input type="text" id="form-act-loc" class="form-input" value="Centro Comunitario El Roble">
            </div>
            <div class="form-group">
                <label class="form-label">Gustos Afines (separados por coma)</label>
                <input type="text" id="form-act-tastes" class="form-input" value="Pintura y arte, Manualidades">
            </div>
            <div style="display: flex; justify-content: flex-end; gap: 10px; margin-top: 20px;">
                <button class="btn btn-secondary" onclick="closeCreateActivityModal()">Cancelar</button>
                <button class="btn btn-primary" onclick="submitCreateActivity()">Guardar y Publicar</button>
            </div>
        </div>
    </div>

    <!-- Toast Notification -->
    <div id="toast" class="toast">Acción completada con éxito</div>

    <script>
        function showToast(msg) {
            const t = document.getElementById('toast');
            t.innerText = msg;
            t.style.display = 'block';
            setTimeout(() => { t.style.display = 'none'; }, 3000);
        }

        function switchTab(tabId) {
            document.querySelectorAll('.tab-btn').forEach(b => b.classList.remove('active'));
            document.querySelectorAll('.tab-content').forEach(c => c.classList.remove('active'));
            event.target.classList.add('active');
            document.getElementById('tab-' + tabId).classList.add('active');
        }

        async function loadAllData() {
            try {
                // 1. Stats
                const statsRes = await fetch('/admin/stats');
                const stats = await statsRes.json();
                document.getElementById('kpi-users').innerText = stats.totalUsers || 0;
                document.getElementById('kpi-activities').innerText = stats.totalActivities || 0;
                document.getElementById('kpi-participations').innerText = stats.totalParticipations || 0;
                document.getElementById('kpi-tastes').innerText = stats.totalTastes || 0;

                // 2. Activities
                const actRes = await fetch('/activities');
                const activities = await actRes.json();
                const tbody = document.getElementById('activities-table-body');
                if (!activities || activities.length === 0) {
                    tbody.innerHTML = '<tr><td colspan="6" style="text-align: center; padding: 24px;">No hay actividades registradas aún.</td></tr>';
                } else {
                    tbody.innerHTML = activities.map(a => {
                        let badgeClass = 'badge-user';
                        let badgeLabel = 'Vecino';
                        if (a.organizerType === 'fifo') {
                            badgeClass = 'badge-fifo';
                            badgeLabel = 'Oficial Fifo';
                        } else if (a.organizerType === 'community_group' || a.organizerType === 'company') {
                            badgeClass = 'badge-community';
                            badgeLabel = a.organizerName;
                        } else {
                            badgeLabel = a.organizerName;
                        }

                        const tagsHtml = (a.targetTastes || []).map(t => `<span class="tag-chip">${t}</span>`).join('');
                        return `
                            <tr>
                                <td>
                                    <div class="td-title">${a.title}</div>
                                    <div style="font-size: 12px; color: var(--text-muted); max-width: 380px;">${a.description}</div>
                                </td>
                                <td><span class="badge ${badgeClass}">${badgeLabel}</span></td>
                                <td>
                                    <div>${a.dateLabel}</div>
                                    <div style="font-size: 11px; color: var(--text-muted);">${a.locationName}</div>
                                </td>
                                <td><div class="tags-cell">${tagsHtml}</div></td>
                                <td>
                                    <strong>${a.spotsTaken} / ${a.spotsMax}</strong>
                                    <div style="font-size: 11px; color: var(--emerald);">${a.spotsRemaining} libres</div>
                                </td>
                                <td>
                                    <button class="btn btn-danger" style="padding: 4px 8px; font-size: 11px;" onclick="deleteActivity('${a.id}')">Eliminar</button>
                                </td>
                            </tr>
                        `;
                    }).join('');
                }

                // 3. Users
                const usersRes = await fetch('/admin/users');
                const users = await usersRes.json();
                const ubody = document.getElementById('users-table-body');
                if (users && users.length > 0) {
                    ubody.innerHTML = users.map(u => {
                        const tHtml = (u.tastes || []).map(t => `<span class="tag-chip">${t}</span>`).join('');
                        return `
                            <tr>
                                <td>
                                    <div class="td-title">${u.full_name}</div>
                                    <div style="font-size: 11px; color: var(--text-muted);">${u.id}</div>
                                </td>
                                <td>${u.estimated_age || 70} años · ${u.city || 'Santiago'}</td>
                                <td><div class="tags-cell">${tHtml}</div></td>
                                <td style="font-size: 12px; color: var(--text-secondary); max-width: 350px;">${u.bio_ai || 'Sin biografía'}</td>
                            </tr>
                        `;
                    }).join('');
                }
            } catch (e) {
                console.error(e);
            }
        }

        async function seedSampleData() {
            try {
                const res = await fetch('/dev/seed-mock-data', { method: 'POST' });
                const data = await res.json();
                showToast(data.message || 'Datos de prueba sembrados');
                loadAllData();
            } catch (e) {
                showToast('Error al sembrar datos');
            }
        }

        async function deleteActivity(id) {
            if (!confirm('¿Deseas eliminar este encuentro comunitario?')) return;
            try {
                await fetch('/activities/' + id, { method: 'DELETE' });
                showToast('Actividad eliminada');
                loadAllData();
            } catch (e) {
                showToast('Error al eliminar');
            }
        }

        function openCreateActivityModal() {
            document.getElementById('create-modal').style.display = 'flex';
        }

        function closeCreateActivityModal() {
            document.getElementById('create-modal').style.display = 'none';
        }

        async function submitCreateActivity() {
            const title = document.getElementById('form-act-title').value.trim();
            const desc = document.getElementById('form-act-desc').value.trim();
            const orgType = document.getElementById('form-act-type').value;
            const orgName = document.getElementById('form-act-org').value.trim();
            const date = document.getElementById('form-act-date').value.trim();
            const spots = parseInt(document.getElementById('form-act-spots').value) || 10;
            const loc = document.getElementById('form-act-loc').value.trim();
            const tastes = document.getElementById('form-act-tastes').value.split(',').map(t => t.trim()).filter(Boolean);

            if (!title) {
                alert('Ingresa un título');
                return;
            }

            try {
                await fetch('/activities', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({
                        title: title,
                        description: desc || 'Encuentro vecinal ameno en la comunidad.',
                        date_label: date,
                        location_name: loc,
                        spots_max: spots,
                        organizer_id: 'admin_console',
                        organizer_name: orgName || 'Fifo',
                        organizer_type: orgType,
                        target_tastes: tastes
                    })
                });
                closeCreateActivityModal();
                showToast('Encuentro creado con éxito');
                loadAllData();
            } catch (e) {
                showToast('Error creando actividad');
            }
        }

        function runAiSimulation() {
            const prompt = document.getElementById('ai-prompt-input').value;
            const resultBox = document.getElementById('ai-sim-result');
            resultBox.style.display = 'block';

            let category = 'nature';
            let title = prompt.length > 5 ? prompt : 'Encuentro comunitario ameno';
            let desc = 'Propuesta de reunión para adultos mayores con intereses compartidos en ' + prompt;
            let meta = 'Capacidad sugerida: 10 personas · Ubicación: Centro Comunitario o Parque';

            if (prompt.toLowerCase().includes('pint') || prompt.toLowerCase().includes('acuarel')) {
                category = 'palette';
                meta = 'Categoría: Pintura y Arte · Cupos: 8 · Sala con buena iluminación natural';
            } else if (prompt.toLowerCase().includes('recet') || prompt.toLowerCase().includes('cocin')) {
                category = 'coffee';
                meta = 'Categoría: Cocina Tradicional · Cupos: 12 · Taller con mesones amplios';
            }

            document.getElementById('sim-title').innerText = title;
            document.getElementById('sim-desc').innerText = desc;
            document.getElementById('sim-meta').innerText = meta;
        }

        window.onload = loadAllData;
    </script>
</body>
</html>
"""


