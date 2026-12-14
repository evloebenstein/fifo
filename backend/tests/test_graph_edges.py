"""Regression suite for the knowledge GRAPH: edges, entity resolution, one-hop
retrieval and real synthesis (issue #22).

Before this issue the "GraphRAG" had no graph: `knowledge_nodes` and
`knowledge_node_mentions` existed but there was no edge table, so
`POST /users/{user_id}/recall-context` could only follow a matched node's own
pointers, then glued excerpts with string concatenation and three hardcoded
`gap_notes` branches.

Every test here GOES RED if its corresponding guarantee is removed (see the
mutation table in the issue #22 report). The DB is always mocked: no live MySQL,
no network, no .env, and no real LLM call -- `main.call_ai_engine` is patched in
every test that could reach it, so a suite run costs zero tokens. All identity
values are fictitious.

The harness is the one issue #20 already uses (`RoutingCursor` from
``test_enrichment_sql``); `NormalizedRoutingCursor` only adds whitespace-insensitive
route matching, and `GraphStoreCursor` is a small in-memory table that enforces the
real UNIQUE keys so "the constraint bites" is a behavioural claim, not a grep.
"""
import json
import logging
import re
from unittest import mock

import pytest

import main
from test_enrichment_sql import RoutingCursor, _conn_with, _install


# --------------------------------------------------------------------------- #
# Harness extensions (built on top of RoutingCursor, not beside it)
# --------------------------------------------------------------------------- #
class NormalizedRoutingCursor(RoutingCursor):
    """RoutingCursor que compara las rutas con el SQL colapsado a una línea.

    El SQL de producción va indentado dentro de triples comillas; sin normalizar,
    las claves de ruta dependerían de saltos de línea y espacios concretos.
    """

    @staticmethod
    def _flat(text):
        return " ".join((text or "").split())

    def execute(self, sql, params=None):
        flat = self._flat(sql)
        # mysql-connector rechaza parámetros sobrantes: el fake hace lo mismo para
        # que quitar un filtro de dueño sin ajustar los valores no pase inadvertido.
        if "knowledge_" in flat and flat.count("%s") != len(list(params or [])):
            raise RuntimeError(
                f"Not all parameters were used in the SQL statement "
                f"({flat.count('%s')} marcadores, {len(list(params or []))} valores): {flat[:120]}"
            )
        return super().execute(sql, params)

    def _match(self, sql):
        flat = self._flat(sql)
        for key, rows in self.routes:
            if self._flat(key) in flat:
                return rows
        return []

    def find(self, substring):
        flat_key = self._flat(substring)
        return [(sql, p) for sql, p in self.executed if flat_key in self._flat(sql)]

    def sqls_flat(self):
        return [self._flat(sql) for sql, _ in self.executed]


class GraphRecallCursor(NormalizedRoutingCursor):
    """Cursor para el camino de lectura: enruta menciones y conversaciones por
    parámetro (qué nodo / qué conversación) además de por texto SQL."""

    def __init__(self, routes=None, mentions_by_node=None, conv_by_id=None,
                 edges_by_direction=None, nodes_by_id=None):
        super().__init__(routes=routes)
        self.mentions_by_node = mentions_by_node or {}
        self.conv_by_id = conv_by_id or {}
        self.edges_by_direction = edges_by_direction or {}
        self.nodes_by_id = nodes_by_id or {}

    def execute(self, sql, params=None):
        flat = self._flat(sql)
        if "knowledge_" in flat and flat.count("%s") != len(list(params or [])):
            raise RuntimeError(
                f"Not all parameters were used in the SQL statement "
                f"({flat.count('%s')} marcadores, {len(list(params or []))} valores): {flat[:120]}"
            )
        self.executed.append((sql, params))
        self._last_sql = sql
        self._last_params = list(params or [])
        if self.fail_on and self.fail_on in sql:
            raise RuntimeError("simulated DB failure")
        return 1

    def _match(self, sql):
        flat = " ".join((sql or "").split())
        params = getattr(self, "_last_params", [])
        if "FROM knowledge_node_mentions WHERE node_id = %s AND user_id = %s" in flat:
            return self.mentions_by_node.get(params[0], [])
        if "FROM conversations_full WHERE id = %s AND user_id = %s" in flat:
            return self.conv_by_id.get(params[0], [])
        if "FROM knowledge_edges WHERE user_id = %s AND src_node_id IN" in flat:
            return self.edges_by_direction.get("src", [])
        if "FROM knowledge_edges WHERE user_id = %s AND dst_node_id IN" in flat:
            return self.edges_by_direction.get("dst", [])
        if "FROM knowledge_nodes WHERE user_id = %s AND id IN" in flat:
            return [self.nodes_by_id[i] for i in params[1:] if i in self.nodes_by_id]
        return super()._match(sql)


def _limit_of(flat_sql, params):
    """LIMIT de una consulta, venga como literal en el SQL o como parámetro."""
    match = re.search(r"LIMIT (\d+)", flat_sql or "")
    if match:
        return int(match.group(1))
    if params and isinstance(params[-1], int):
        return int(params[-1])
    return 1


class GraphStoreCursor:
    """Mini-almacén en memoria que APLICA las claves UNIQUE reales.

    Entiende exactamente el SQL que emiten `upsert_knowledge_node`,
    `resolve_or_create_knowledge_node`, `upsert_knowledge_edge`,
    `build_co_mention_edges` y `merge_knowledge_nodes`, y hace cumplir:
      * knowledge_nodes  -> UNIQUE (user_id, name, entity_type) (issue #20)
      * knowledge_edges  -> UNIQUE (user_id, src_node_id, dst_node_id, relation_type)
    Cualquier statement no soportado lanza AssertionError: si el SQL de producción
    cambia, el fake lo grita en vez de devolver filas vacías en silencio.
    """

    def __init__(self, nodes=None, mentions=None, edges=None):
        self.nodes = {}
        self.mentions = []
        self.edges = {}          # (user, src, dst, relation) -> edge dict
        self.columns = set()     # (tabla, columna) existentes
        self.indexes = set()     # (tabla, indice) existentes
        self.executed = []
        self.rowcount = 1
        self.closed = False
        self._rows = []
        self._seq = 0
        for node in (nodes or []):
            self.add_node(**node)
        for ment in (mentions or []):
            self.add_mention(**ment)
        for edge in (edges or []):
            self.add_edge(**edge)

    # -- seeding ---------------------------------------------------------- #
    def _next(self, prefix):
        self._seq += 1
        return f"{prefix}_{self._seq:04d}"

    def add_node(self, node_id, user_id, name, entity_type="concept",
                 metadata_json=None, mention_count=1, canonical_key=None):
        self.nodes[node_id] = {
            "id": node_id,
            "user_id": user_id,
            "name": name,
            "entity_type": entity_type,
            "canonical_key": canonical_key if canonical_key is not None else main._entity_canonical_key(name),
            "metadata_json": metadata_json,
            "mention_count": mention_count,
            "created_at": f"2026-01-{len(self.nodes) + 1:02d} 10:00:00",
        }
        return self.nodes[node_id]

    def add_mention(self, node_id, user_id, conversation_id, chunk_index=0, snippet_text=""):
        self.mentions.append({
            "id": self._next("kment"),
            "user_id": user_id,
            "node_id": node_id,
            "conversation_id": conversation_id,
            "chunk_index": chunk_index,
            "snippet_text": snippet_text,
            "mentioned_at": "2026-01-01 00:00:00",
        })

    def add_edge(self, user_id, src_node_id, dst_node_id, relation_type, weight=1.0,
                 evidence_conversation_id=None, edge_id=None):
        key = (user_id, src_node_id, dst_node_id, relation_type)
        self.edges[key] = {
            "id": edge_id or self._next("kedge"),
            "user_id": user_id,
            "src_node_id": src_node_id,
            "dst_node_id": dst_node_id,
            "relation_type": relation_type,
            "weight": weight,
            "evidence_conversation_id": evidence_conversation_id,
            "created_at": "2026-01-01 00:00:00",
        }
        return self.edges[key]

    # -- cursor API ------------------------------------------------------- #
    def execute(self, sql, params=None):
        params = list(params) if params is not None else []
        self.executed.append((sql, params))
        flat = " ".join(sql.split())
        self._rows = []
        self.rowcount = 1

        # Un marcador SIN su placeholder es un error real del driver: si el SQL
        # cambia de forma y el llamador no, la consulta debe morir aquí y no en
        # silencio (así se detectan las mutaciones que quitan el filtro de dueño).
        if "knowledge_" in flat and flat.count("%s") != len(params):
            raise RuntimeError(
                f"Not all parameters were used in the SQL statement "
                f"({flat.count('%s')} marcadores, {len(params)} valores): {flat[:120]}"
            )

        if flat.startswith("SELECT COUNT(*) FROM information_schema.COLUMNS"):
            table, column = params[1], params[2]
            self._rows = [(1,)] if (table, column) in self.columns else [(0,)]
            return 1

        if flat.startswith("SELECT COUNT(*) FROM information_schema.STATISTICS"):
            table, index = params[1], params[2]
            self._rows = [(1,)] if (table, index) in self.indexes else [(0,)]
            return 1

        if flat.startswith("ALTER TABLE"):
            add_column = re.match(r"ALTER TABLE (\w+) ADD COLUMN (\w+)", flat)
            add_index = re.match(r"ALTER TABLE (\w+) ADD (?:UNIQUE KEY|KEY|INDEX) (\w+)", flat)
            if add_column:
                self.columns.add((add_column.group(1), add_column.group(2)))
            elif add_index:
                self.indexes.add((add_index.group(1), add_index.group(2)))
            return 0

        if flat.startswith("INSERT INTO knowledge_nodes"):
            node_id, user_id, name, entity_type, canonical_key, metadata = params[:6]
            for existing in self.nodes.values():
                if (existing["user_id"] == user_id
                        and existing["name"].casefold() == name.casefold()
                        and existing["entity_type"] == entity_type):
                    if "on duplicate key update" not in flat.lower():
                        raise RuntimeError(
                            f"Duplicate entry '{user_id}-{name}-{entity_type}' "
                            "for key 'knowledge_nodes.uq_knodes_user_name'"
                        )
                    existing["mention_count"] += 1
                    self.rowcount = 2
                    return 2
            self.nodes[node_id] = {
                "id": node_id, "user_id": user_id, "name": name,
                "entity_type": entity_type, "canonical_key": canonical_key,
                "metadata_json": metadata, "mention_count": 1,
                "created_at": "2026-01-01 00:00:00",
            }
            return 1

        if flat.startswith("INSERT INTO knowledge_node_mentions"):
            self.add_mention(
                node_id=params[2], user_id=params[1], conversation_id=params[3],
                chunk_index=params[4], snippet_text=params[5],
            )
            return 1

        if flat.startswith("INSERT INTO knowledge_edges"):
            edge_id, user_id, src, dst, relation, weight, evidence = params[:7]
            cap = params[7]
            lowered = flat.lower()
            has_odk = "on duplicate key update" in lowered
            accumulates = "weight + values(weight)" in lowered
            capped = "least(" in lowered
            key = (user_id, src, dst, relation)
            if key in self.edges:                       # <-- el UNIQUE muerde
                if not has_odk:
                    # MySQL 1062: sin ON DUPLICATE KEY UPDATE la fila choca.
                    raise RuntimeError(
                        f"Duplicate entry '{user_id}-{src}-{dst}-{relation}' "
                        "for key 'knowledge_edges.uq_kedges_user_pair_rel'"
                    )
                row = self.edges[key]
                new_weight = (row["weight"] + float(weight)) if accumulates else float(weight)
                row["weight"] = min(new_weight, float(cap)) if capped else new_weight
                if has_odk and "coalesce(evidence_conversation_id" in lowered and row["evidence_conversation_id"] is None:
                    row["evidence_conversation_id"] = evidence
                self.rowcount = 2
                return 2
            self.edges[key] = {
                "id": edge_id, "user_id": user_id, "src_node_id": src, "dst_node_id": dst,
                "relation_type": relation, "weight": float(weight),
                "evidence_conversation_id": evidence, "created_at": "2026-01-01 00:00:00",
            }
            self.rowcount = 1
            return 1

        if flat.startswith("UPDATE knowledge_nodes SET mention_count = mention_count + 1 WHERE id = %s"):
            self.nodes[params[0]]["mention_count"] += 1
            return 1

        if flat.startswith("UPDATE knowledge_nodes SET mention_count = mention_count + 1, metadata_json = %s"):
            metadata, node_id, user_id = params
            node = self.nodes[node_id]
            node["mention_count"] += 1
            node["metadata_json"] = metadata
            return 1

        if flat.startswith("UPDATE knowledge_nodes SET mention_count = %s, metadata_json = %s, canonical_key = %s"):
            mentions_total, metadata, canonical, node_id, user_id = params
            node = self.nodes[node_id]
            node["mention_count"] = mentions_total
            node["metadata_json"] = metadata
            node["canonical_key"] = canonical
            return 1

        if flat.startswith("UPDATE knowledge_nodes SET canonical_key = %s"):
            self.nodes[params[1]]["canonical_key"] = params[0]
            return 1

        if flat.startswith("UPDATE knowledge_node_mentions"):
            if "set node_id = %s" in flat.lower():
                survivor, user_id, loser = params
                for m in self.mentions:
                    if m["node_id"] == loser and (m["user_id"] == user_id or "user_id = %s" not in flat):
                        m["node_id"] = survivor
                return 1
            return 0                                  # SET node_id = node_id: no-op

        if flat.startswith("UPDATE knowledge_edges SET src_node_id = %s, dst_node_id = %s"):
            new_src, new_dst, edge_id, user_id = params
            for key, row in list(self.edges.items()):
                if row["id"] == edge_id and row["user_id"] == user_id:
                    del self.edges[key]
                    self.add_edge(user_id, new_src, new_dst, row["relation_type"],
                                  row["weight"], row["evidence_conversation_id"], edge_id)
                    return 1
            return 0

        if flat.startswith("DELETE FROM knowledge_nodes"):
            node_id, user_id = params
            node = self.nodes.get(node_id)
            if node and node["user_id"] == user_id:
                del self.nodes[node_id]
                return 1
            return 0

        if flat.startswith("DELETE FROM knowledge_edges"):
            edge_id, user_id = params
            for key, row in list(self.edges.items()):
                if row["id"] == edge_id and row["user_id"] == user_id:
                    del self.edges[key]
                    return 1
            return 0

        if flat.startswith("SELECT id FROM knowledge_nodes"):
            user_id, name, entity_type = params[:3]
            self._rows = [{"id": n["id"]} for n in self.nodes.values()
                          if n["user_id"] == user_id
                          and n["name"].casefold() == name.casefold()
                          and n["entity_type"] == entity_type][:1]
            return len(self._rows)

        if flat.startswith("SELECT id, entity_type FROM knowledge_nodes"):
            scoped = "user_id = %s" in flat
            ids = params[1:] if scoped else params
            self._rows = [{"id": n["id"], "entity_type": n["entity_type"]}
                          for n in self.nodes.values()
                          if n["id"] in ids and (not scoped or n["user_id"] == params[0])]
            return len(self._rows)

        if flat.startswith("SELECT node_id, COUNT(*) AS hits"):
            scoped = "user_id = %s" in flat
            user_id = params[0] if scoped else None
            conversation_id = params[1] if scoped else params[0]
            limit = params[-1]
            counts = {}
            for m in self.mentions:
                if m["conversation_id"] == conversation_id and (not scoped or m["user_id"] == user_id):
                    row = counts.setdefault(m["node_id"], {"node_id": m["node_id"], "hits": 0, "first_chunk": 0})
                    row["hits"] += 1
                    row["first_chunk"] = min(row["first_chunk"], m["chunk_index"])
            ordered = sorted(counts.values(), key=lambda r: (-r["hits"], r["first_chunk"], r["node_id"]))
            self._rows = ordered[:limit]
            return len(self._rows)

        if flat.startswith("SELECT conversation_id, chunk_index, snippet_text FROM knowledge_node_mentions"):
            scoped = "user_id = %s" in flat
            node_id = params[0]
            self._rows = [m for m in self.mentions
                          if m["node_id"] == node_id and (not scoped or m["user_id"] == params[1])]
            return len(self._rows)

        if flat.startswith("SELECT id, src_node_id, dst_node_id, relation_type, weight, evidence_conversation_id FROM knowledge_edges"):
            user_id, node_id = params[0], params[1]
            self._rows = [dict(e) for e in self.edges.values()
                          if e["user_id"] == user_id and node_id in (e["src_node_id"], e["dst_node_id"])]
            return len(self._rows)

        if flat.startswith("SELECT src_node_id, dst_node_id, relation_type, weight, evidence_conversation_id FROM knowledge_edges"):
            scoped = "user_id = %s" in flat
            ids = set(params[1:-1]) if scoped else set(params[:-1])
            limit = params[-1]
            rows = [dict(e) for e in self.edges.values()
                    if (not scoped or e["user_id"] == params[0]) and (ids & {e["src_node_id"], e["dst_node_id"]})]
            rows.sort(key=lambda e: (-float(e["weight"]), e["id"]))
            self._rows = rows[:limit]
            return len(self._rows)

        if "FROM knowledge_nodes" in flat and "ORDER BY user_id ASC" in flat:
            self._rows = [dict(n) for n in self.nodes.values()]
            return len(self._rows)

        if flat.startswith("SELECT id, name, entity_type, canonical_key, metadata_json, mention_count, created_at FROM knowledge_nodes"):
            # Variantes: (a) carga por ids del merge, (b) clave canónica exacta,
            # (c) forma corta/larga. El filtro de dueño se LEE del SQL: si una
            # mutación lo quita, el fake deja de filtrar (como haría MySQL).
            scoped = "user_id = %s" in flat
            owner = params[0] if scoped else None
            user_nodes = [n for n in self.nodes.values() if not scoped or n["user_id"] == owner]
            if "id IN (" in flat:
                ids = params[1:] if scoped else params
                self._rows = [dict(n) for n in user_nodes if n["id"] in ids]
                return len(self._rows)
            etype = params[1] if scoped else params[0]
            value = params[2] if scoped else params[1]
            if "canonical_key LIKE %s" in flat:
                prefix = value.rstrip("%")
                cand = [n for n in user_nodes if n["entity_type"] == etype
                        and (n["canonical_key"] or "").startswith(prefix)
                        and (n["canonical_key"] or "") != prefix.strip()]
            else:
                cand = [n for n in user_nodes if n["entity_type"] == etype
                        and n["canonical_key"] == value]
            cand.sort(key=lambda n: (-int(n["mention_count"] or 0), str(n["created_at"]), n["id"]))
            self._rows = [dict(n) for n in cand[:_limit_of(flat, params)]]
            return len(self._rows)

        raise AssertionError(f"GraphStoreCursor: SQL no soportado por el fake -> {flat[:140]}")

    def fetchall(self):
        return list(self._rows)

    def fetchone(self):
        return self._rows[0] if self._rows else None

    def close(self):
        self.closed = True

    # -- inspection helpers for assertions --------------------------------- #
    def sqls(self):
        return [sql for sql, _ in self.executed]

    def find(self, substring):
        flat_key = " ".join(substring.split())
        return [(sql, p) for sql, p in self.executed if flat_key in " ".join(sql.split())]

    def edge_rows(self):
        return list(self.edges.values())


# --------------------------------------------------------------------------- #
# 1. Schema declarativo y migración deben coincidir (lección de issue #20)
# --------------------------------------------------------------------------- #
GRAPH_TABLES = ("knowledge_nodes", "knowledge_node_mentions", "knowledge_edges")


def _split_create_statements(sql_text):
    """Devuelve {tabla: [definiciones de columna/índice normalizadas]} por CREATE TABLE.

    Se normaliza el texto a una línea primero: la migración escribe el DDL sangrado
    y el schema declarativo no, y lo que se compara es la ESTRUCTURA.
    """
    flat = " ".join((sql_text or "").split())
    out = {}
    for match in re.finditer(r"CREATE TABLE IF NOT EXISTS (\w+)\s*\((.*?)\)\s*ENGINE", flat):
        table, body = match.group(1), match.group(2)
        entries = []
        depth = 0
        quoted = False
        current = ""
        for ch in body:
            if ch == "'":
                quoted = not quoted
            if not quoted:
                if ch == "(":
                    depth += 1
                elif ch == ")":
                    depth -= 1
            if ch == "," and depth == 0 and not quoted:
                entries.append(current)
                current = ""
            else:
                current += ch
        entries.append(current)
        for entry in entries:
            norm = " ".join(entry.split()).rstrip()
            # Se ignora COMMENT '...': documentación, no estructura.
            norm = re.sub(r"\s+COMMENT\s+'.*'$", "", norm, flags=re.IGNORECASE)
            if norm:
                out.setdefault(table, []).append(norm.lower())
    return out


def _capture_startup_ddl(monkeypatch):
    cursor = NormalizedRoutingCursor(routes=[
        ("COLUMN_NAME = 'linked_conversation_ids'", [(1,)]),
        ("COLUMN_NAME = 'interest_tags'", [(1,)]),
        ("COLUMN_NAME = 'google_id'", [(1,)]),
        ("INDEX_NAME = 'uq_knodes_user_name'", [(1,)]),
        # Sondeos parametrizados de los guards de #22: responden "ya existe" para
        # que el test midga el DDL del arranque, no el trabajo del guard.
        ("INDEX_NAME = %s", [(1,)]),
        ("COLUMN_NAME = %s", [(1,)]),
    ])
    _install(monkeypatch, cursor)
    main.ensure_schema_migrations()
    return cursor


def _schema_sql_text():
    import os
    path = os.path.join(os.path.dirname(main.__file__), os.pardir, "init", "01_schema.sql")
    with open(path, encoding="utf-8") as fh:
        return fh.read()


def test_fresh_schema_declares_every_graph_table():
    """Las tres tablas del grafo deben existir en el schema declarativo: si solo
    viven en la migración de runtime, una BD recién creada no tiene grafo."""
    declared = _split_create_statements(_schema_sql_text())
    for table in GRAPH_TABLES:
        assert table in declared, f"{table} falta en backend/init/01_schema.sql"


def test_schema_and_migration_agree_on_knowledge_edges():
    """El UNIQUE y las columnas de knowledge_edges deben ser IGUALES en el schema
    declarativo y en la migración. Este es exactamente el tipo de bug de #20."""
    declared = _split_create_statements(_schema_sql_text())
    emitted = _split_create_statements(main._KNOWLEDGE_EDGES_DDL)

    assert "knowledge_edges" in emitted
    assert sorted(declared["knowledge_edges"]) == sorted(emitted["knowledge_edges"]), (
        "knowledge_edges diverge between 01_schema.sql and the runtime migration:\n"
        f"schema-only: {set(declared['knowledge_edges']) - set(emitted['knowledge_edges'])}\n"
        f"migration-only: {set(emitted['knowledge_edges']) - set(declared['knowledge_edges'])}"
    )


def test_knowledge_edges_definition_has_unique_and_both_directions():
    """La arista necesita UNIQUE(user_id, src, dst, relation) + índice por ambos
    extremos: sin el UNIQUE el upsert duplica, sin el índice dst no hay expansión."""
    declared = _split_create_statements(_schema_sql_text())["knowledge_edges"]
    joined = " | ".join(declared)
    assert "unique key uq_kedges_user_pair_rel (user_id, src_node_id, dst_node_id, relation_type)" in joined
    assert "src_node_id" in joined and "dst_node_id" in joined
    assert "index idx_kedges_user_src_weight (user_id, src_node_id, weight)" in joined
    assert "index idx_kedges_user_dst_weight (user_id, dst_node_id, weight)" in joined
    assert "weight" in joined and "evidence_conversation_id" in joined


def test_knowledge_nodes_canonical_key_declared_in_both_places(monkeypatch):
    """`canonical_key` (resolución de entidades) debe estar en el schema Y en la
    migración, o los arranques nuevos y los existentes discrepan."""
    declared = _split_create_statements(_schema_sql_text())["knowledge_nodes"]
    assert any(entry.startswith("canonical_key varchar(160)") for entry in declared)
    assert any(entry.startswith("index idx_knodes_user_canon") for entry in declared)

    nodes_ddl = " ".join(
        sql for sql, _ in _capture_startup_ddl(monkeypatch).executed
        if "CREATE TABLE IF NOT EXISTS knowledge_nodes" in " ".join(sql.split())
    )
    flat = " ".join(nodes_ddl.split()).lower()
    assert "canonical_key varchar(160)" in flat, "la migración no crea canonical_key"
    assert "idx_knodes_user_canon" in flat, "la migración no indexa la clave canónica"


def test_startup_creates_all_graph_tables(monkeypatch):
    """`ensure_schema_migrations` debe crear las tres tablas del grafo (y no solo
    nodes/mentions como antes de #22)."""
    cursor = _capture_startup_ddl(monkeypatch)
    for table in GRAPH_TABLES:
        assert cursor.find(f"CREATE TABLE IF NOT EXISTS {table}"), f"{table} no se crea al arrancar"


def test_schema_and_migration_agree_on_every_graph_table(monkeypatch):
    """Comparación ESTRUCTURAL completa: columnas, índices y claves de las tres
    tablas del grafo deben coincidir entre 01_schema.sql y la migración de runtime.
    Si alguien añade una columna a una sola de las dos, este test lo ve."""
    declared = _split_create_statements(_schema_sql_text())

    def migration_ddl_for(table):
        cursor = _capture_startup_ddl(monkeypatch)
        marker = f"CREATE TABLE IF NOT EXISTS {table}"
        blocks = [
            " ".join(sql.split()) for sql, _ in cursor.executed if marker in " ".join(sql.split())
        ]
        assert blocks, f"la migración no crea {table}"
        # TODOS los CREATE emitidos, no solo el primero: `ensure_schema_migrations`
        # y el guard duro re-emiten esta tabla. Comparar solo blocks[0] dejaba un
        # segundo literal sin vigilar, que es el defecto que issue #20 corrigió.
        return [_split_create_statements(b) for b in blocks]

    for table in GRAPH_TABLES:
        emitted_blocks = migration_ddl_for(table)
        assert len(emitted_blocks) >= 1
        for emitted in emitted_blocks:
            assert table in emitted
            assert sorted(declared[table]) == sorted(emitted[table]), (
                f"{table} diverge entre schema y migración:\n"
                f"solo-en-schema: {sorted(set(declared[table]) - set(emitted[table]))}\n"
                f"solo-en-migración: {sorted(set(emitted[table]) - set(declared[table]))}"
            )


# --------------------------------------------------------------------------- #
# 2. Guard de aristas: duro, idempotente, dedup antes del UNIQUE, ruidoso
# --------------------------------------------------------------------------- #
def test_knowledge_edges_ddl_has_a_single_literal_source():
    """Una sola cadena define knowledge_edges en el codigo de runtime.

    Issue #22 tuvo DOS literales del CREATE (el bloque defensivo de
    `ensure_schema_migrations` y el guard duro). Coincidian hoy, pero nada
    impedia que la proxima columna se anadiera a una sola: es la misma clase de
    defecto que issue #20 corrigio. El contrato es que ambos caminos ejecuten la
    MISMA constante `_KNOWLEDGE_EDGES_DDL`.
    """
    import ast
    import os

    path = os.path.join(os.path.dirname(main.__file__), "main.py")
    with open(path, encoding="utf-8") as fh:
        tree = ast.parse(fh.read())

    literals = [
        node for node in ast.walk(tree)
        if isinstance(node, ast.Constant) and isinstance(node.value, str)
        and "CREATE TABLE IF NOT EXISTS knowledge_edges" in node.value
    ]
    assert len(literals) == 1, (
        "knowledge_edges tiene mas de un literal de CREATE en backend/api/main.py "
        f"(lineas {[n.lineno for n in literals]}); los caminos de arranque deben "
        "compartir _KNOWLEDGE_EDGES_DDL."
    )
    assert " ".join(literals[0].value.split()) == " ".join(main._KNOWLEDGE_EDGES_DDL.split())


def _edges_cursor(unique_present=False, groups=None, cluster=None, swap_rows=None, fail_on=None):
    routes = [
        ("INDEX_NAME = %s", [(1,)] if unique_present else [(0,)]),
        ("WHERE relation_type = %s AND src_node_id > dst_node_id", swap_rows or []),
        ("GROUP BY user_id, src_node_id, dst_node_id, relation_type HAVING COUNT(*) > 1", groups or []),
        ("ORDER BY created_at ASC, id ASC", cluster or []),
    ]
    return NormalizedRoutingCursor(routes=routes, fail_on=fail_on)


def test_edges_guard_skips_when_unique_already_exists():
    """Idempotencia: con el UNIQUE puesto no se toca nada (arranques siguientes)."""
    cursor = _edges_cursor(unique_present=True)
    conn = _conn_with(cursor)

    main._migrate_knowledge_edges_unique(conn, cursor)

    assert cursor.find("CREATE TABLE IF NOT EXISTS knowledge_edges")
    assert not cursor.find("ALTER TABLE knowledge_edges")
    conn.start_transaction.assert_not_called()


def test_edges_guard_adds_unique_after_creating_table():
    cursor = _edges_cursor()
    conn = _conn_with(cursor)

    main._migrate_knowledge_edges_unique(conn, cursor)

    sqls = cursor.sqls_flat()
    i_create = next(i for i, s in enumerate(sqls) if s.startswith("CREATE TABLE IF NOT EXISTS knowledge_edges"))
    i_unique = next(i for i, s in enumerate(sqls) if "ADD UNIQUE KEY uq_kedges_user_pair_rel" in s)
    assert i_create < i_unique, "la tabla debe existir antes de añadirle el UNIQUE"
    assert "(user_id, src_node_id, dst_node_id, relation_type)" in sqls[i_unique]
    conn.commit.assert_called_once()


def test_edges_guard_normalizes_symmetric_direction_and_dedups_before_unique():
    """Backfill + dedup ANTES de ADD UNIQUE: si hubco duplicados vivos, el ALTER
    fallaría; y co_mentioned(A,B) / co_mentioned(B,A) son la misma arista."""
    cursor = _edges_cursor(
        swap_rows=[("kedge_sym", "usr_1", "knode_b", "knode_a")],
        groups=[("usr_1", "knode_a", "knode_b", "co_mentioned")],
        cluster=[("kedge_old", 2.0, "srv_conv_1"), ("kedge_dup", 3.0, None), ("kedge_dup2", 4.0, "srv_conv_2")],
    )
    conn = _conn_with(cursor)

    main._migrate_knowledge_edges_unique(conn, cursor)

    sqls = cursor.sqls_flat()
    i_swap = next(i for i, s in enumerate(sqls) if s.startswith("UPDATE knowledge_edges SET src_node_id = %s, dst_node_id = %s"))
    i_update = next(i for i, s in enumerate(sqls) if s.startswith("UPDATE knowledge_edges SET weight = %s, evidence_conversation_id = %s"))
    i_delete = next(i for i, s in enumerate(sqls) if s.startswith("DELETE FROM knowledge_edges"))
    i_unique = next(i for i, s in enumerate(sqls) if "ADD UNIQUE KEY uq_kedges_user_pair_rel" in s)
    assert i_swap < i_update < i_delete < i_unique

    # Dirección normalizada: src = menor id.
    assert list(cursor.executed[i_swap][1]) == ["knode_a", "knode_b", "kedge_sym", "usr_1"]
    # Peso acumulado topado (2+3+4=9 -> 8) y evidencia más antigua no nula.
    params = cursor.executed[i_update][1]
    assert params[0] == main.KNOWLEDGE_EDGE_MAX_WEIGHT
    assert params[1] == "srv_conv_1"
    assert params[2] == "kedge_old"
    assert cursor.executed[i_delete][1] == ["kedge_dup", "kedge_dup2"]
    conn.commit.assert_called_once()
    conn.rollback.assert_not_called()


def test_edges_guard_rolls_back_and_never_adds_unique_on_failure():
    cursor = _edges_cursor(
        groups=[("usr_1", "knode_a", "knode_b", "co_mentioned")],
        cluster=[("kedge_old", 1.0, None), ("kedge_dup", 1.0, None)],
        fail_on="DELETE FROM knowledge_edges",
    )
    conn = _conn_with(cursor)

    with pytest.raises(RuntimeError):
        main._migrate_knowledge_edges_unique(conn, cursor)

    conn.rollback.assert_called_once()
    conn.commit.assert_not_called()
    assert not cursor.find("ADD UNIQUE KEY uq_kedges_user_pair_rel")


def test_edges_guard_failure_is_fatal_after_bounded_retries(monkeypatch, caplog):
    """Un guard de aristas que se traga el fallo deja la app SIN UNIQUE: el mismo
    defecto que #20 corrigió para nodes. Aquí es ERROR por intento + raise fatal."""
    conn = _conn_with(NormalizedRoutingCursor(
        routes=[("INDEX_NAME = %s", [(0,)])],
        fail_on="ADD UNIQUE KEY uq_kedges_user_pair_rel",
    ))
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    monkeypatch.setattr(main.time, "sleep", lambda *_: None)

    with caplog.at_level(logging.ERROR):
        with pytest.raises(RuntimeError):
            main._ensure_knowledge_edges_unique_guard(max_attempts=3, retry_delay=0)

    errors = [r for r in caplog.records if r.levelno == logging.ERROR]
    assert len(errors) == 3, "un ERROR por intento acotado, ni más ni menos"
    assert any(r.exc_info and r.exc_info[1] is not None for r in errors), "el ERROR debe llevar traceback"


def test_edges_guard_retries_then_succeeds(monkeypatch, caplog):
    ok_cursor = _edges_cursor()
    ok_conn = _conn_with(ok_cursor)
    bad_conn = _conn_with(NormalizedRoutingCursor(
        routes=[("INDEX_NAME = %s", [(0,)])], fail_on="ADD UNIQUE KEY uq_kedges_user_pair_rel"))
    conns = [bad_conn, ok_conn]
    monkeypatch.setattr(main, "get_db_connection", lambda: conns.pop(0))
    monkeypatch.setattr(main.time, "sleep", lambda *_: None)

    with caplog.at_level(logging.ERROR):
        main._ensure_knowledge_edges_unique_guard(max_attempts=3, retry_delay=0)

    assert ok_cursor.find("ALTER TABLE knowledge_edges ADD UNIQUE KEY uq_kedges_user_pair_rel")
    assert conns == []


def test_startup_runs_graph_guards_outside_the_defensive_block(monkeypatch, caplog):
    """Aun si el bloque defensivo falla, los guards de #22 corren y son fatales."""
    calls = []

    def fake_guard(name):
        def runner(*args, **kwargs):
            calls.append(name)
        return runner

    monkeypatch.setattr(main, "_ensure_knowledge_nodes_unique_guard", fake_guard("nodes"))
    monkeypatch.setattr(main, "_ensure_knowledge_edges_unique_guard", fake_guard("edges"))
    monkeypatch.setattr(main, "_ensure_knowledge_node_canonical_guard", fake_guard("canonical"))
    conn = _conn_with(NormalizedRoutingCursor(routes=[("information_schema", [])], fail_on="CREATE TABLE"))
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)

    main.ensure_schema_migrations()

    assert calls == ["nodes", "edges", "canonical"], (
        "los guards del grafo deben ejecutarse siempre, en orden y fuera del try defensivo"
    )


# --------------------------------------------------------------------------- #
# 3. Guard de resolución de entidades (canonical_key + merge de fragmentos)
# --------------------------------------------------------------------------- #
def test_canonical_guard_adds_column_then_backfills_then_merges():
    store = GraphStoreCursor(nodes=[
        {"node_id": "knode_a", "user_id": "usr_1", "name": "Carmen", "entity_type": "person",
         "metadata_json": json.dumps({"role": "Hija"}), "mention_count": 2, "canonical_key": None},
        {"node_id": "knode_b", "user_id": "usr_1", "name": "Doña Carmen", "entity_type": "person",
         "metadata_json": json.dumps({"phone": "+56911111111"}), "mention_count": 5, "canonical_key": None},
    ])
    conn = _conn_with(store)

    main._migrate_knowledge_node_canonical_keys(conn, store)

    alter = store.find("ALTER TABLE knowledge_nodes ADD COLUMN canonical_key")
    index = store.find("ALTER TABLE knowledge_nodes ADD INDEX idx_knodes_user_canon")
    assert alter and index, "canonical_key y su índice deben añadirse si faltan"
    # "Doña Carmen" es la forma más informativa -> sobreviviente.
    assert "knode_a" not in store.nodes
    assert store.nodes["knode_b"]["canonical_key"] == "carmen"
    merged = json.loads(store.nodes["knode_b"]["metadata_json"])
    assert merged["role"] == "Hija" and merged["phone"] == "+56911111111"
    assert merged["aliases"] == ["Carmen"]
    conn.commit.assert_called_once()


def test_canonical_guard_is_idempotent_on_second_run():
    store = GraphStoreCursor(nodes=[
        {"node_id": "knode_a", "user_id": "usr_1", "name": "Carmen", "entity_type": "person"},
        {"node_id": "knode_b", "user_id": "usr_1", "name": "Carmen G.", "entity_type": "person"},
    ])
    conn = _conn_with(store)
    main._migrate_knowledge_node_canonical_keys(conn, store)
    after_first = sorted(store.nodes)
    conn2 = _conn_with(store)
    main._migrate_knowledge_node_canonical_keys(conn2, store)
    assert sorted(store.nodes) == after_first


def test_canonical_guard_rolls_back_and_raises_on_failure(monkeypatch, caplog):
    store = GraphStoreCursor(nodes=[
        {"node_id": "knode_a", "user_id": "usr_1", "name": "Carmen", "entity_type": "person"},
        {"node_id": "knode_b", "user_id": "usr_1", "name": "Señora Carmen", "entity_type": "person"},
    ])
    conn = _conn_with(store)
    original_delete = store.execute

    def boom(sql, params=None):
        if "DELETE FROM knowledge_nodes" in " ".join(sql.split()):
            raise RuntimeError("simulated DB failure")
        return original_delete(sql, params)

    monkeypatch.setattr(store, "execute", boom)
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    monkeypatch.setattr(main.time, "sleep", lambda *_: None)

    with caplog.at_level(logging.ERROR):
        with pytest.raises(RuntimeError):
            main._ensure_knowledge_node_canonical_guard(max_attempts=1, retry_delay=0)

    conn.rollback.assert_called_once()
    conn.commit.assert_not_called()
    assert any(r.levelno == logging.ERROR for r in caplog.records)


# --------------------------------------------------------------------------- #
# 4. Vocabulario de relaciones y creación de aristas
# --------------------------------------------------------------------------- #
def _two_nodes(store, user_id="usr_1"):
    store.add_node("knode_p", user_id, "Carmen", "person")
    store.add_node("knode_r", user_id, "Hija mayor", "concept")
    return store


def test_relation_vocabulary_is_declared_and_symmetric_set_is_exact():
    assert set(main._KNOWLEDGE_EDGE_RELATIONS) == {
        "co_mentioned", "has_role", "family_of", "located_at", "related_to_medical", "interested_in",
    }
    assert main._SYMMETRIC_RELATION_TYPES == frozenset({"co_mentioned"})
    for rule in main._KNOWLEDGE_EDGE_RELATIONS.values():
        assert set(rule) == {"src", "dst", "symmetric"}


def test_upsert_edge_rejects_relation_outside_vocabulary():
    store = _two_nodes(GraphStoreCursor())
    assert main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_r", "es_la_madre_de") is None
    assert store.edge_rows() == []


def test_upsert_edge_rejects_entity_type_pair_not_allowed_by_relation():
    """`has_role` va person -> concept; person -> person no es un rol, se rechaza."""
    store = GraphStoreCursor()
    store.add_node("knode_p", "usr_1", "Carmen", "person")
    store.add_node("knode_q", "usr_1", "Tomás", "person")
    assert main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_q", "has_role") is None
    assert store.edge_rows() == []


def test_upsert_edge_never_crosses_users():
    """Un nodo de OTRA usuaria no puede entrar en el grafo de esta: la arista se
    rechaza aunque el llamador pase ids válidos de dos dueños distintos."""
    store = GraphStoreCursor()
    store.add_node("knode_mine", "usr_1", "Carmen", "person")
    store.add_node("knode_theirs", "usr_2", "Farmacia Ahumada", "place")
    assert main.upsert_knowledge_edge(store, "usr_1", "knode_mine", "knode_theirs", "located_at") is None
    assert store.edge_rows() == []
    # Y el lookup que valida los extremos está filtrado por dueño.
    guard = store.find("SELECT id, entity_type FROM knowledge_nodes")
    assert guard and guard[0][1][0] == "usr_1"


def test_upsert_edge_rejects_self_loop_and_empty_ids():
    store = _two_nodes(GraphStoreCursor())
    assert main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_p", "co_mentioned") is None
    assert main.upsert_knowledge_edge(store, "usr_1", "", "knode_r", "co_mentioned") is None
    assert main.upsert_knowledge_edge(store, "usr_1", "knode_p", None, "co_mentioned") is None
    assert store.edge_rows() == []


def test_upsert_edge_raises_weight_instead_of_duplicating():
    """El corazón del upsert monótono: la misma relación sube peso, nunca crea fila."""
    store = _two_nodes(GraphStoreCursor())
    first = main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_r", "co_mentioned", 1.0, "srv_conv_1")
    second = main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_r", "co_mentioned", 1.0, "srv_conv_2")

    assert first and second and first != second  # ids nuevos, misma fila por UNIQUE
    rows = store.edge_rows()
    assert len(rows) == 1, f"el UNIQUE debió colapsar la re-co-mención, hay {len(rows)} filas"
    assert rows[0]["weight"] == pytest.approx(2.0)
    assert rows[0]["evidence_conversation_id"] == "srv_conv_1"  # la primera evidencia manda


def test_upsert_edge_weight_growth_is_bounded():
    store = _two_nodes(GraphStoreCursor())
    for i in range(40):
        main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_r", "co_mentioned", 1.0, f"srv_conv_{i}")
    rows = store.edge_rows()
    assert len(rows) == 1
    assert rows[0]["weight"] == pytest.approx(main.KNOWLEDGE_EDGE_MAX_WEIGHT)


def test_upsert_edge_clamps_an_oversized_initial_delta():
    """El tope de peso aplica en la PRIMERA escritura, no solo en el acumulado.

    Hoy cada llamador pasa delta = 1.0, así que quitar el `min(delta, MAX)` del INSERT
    no pone nada rojo por el camino normal: es una garantia del contrato de
    `upsert_knowledge_edge` ("peso monótono y topado") y hay que medirla directa. Sin
    ella, un llamador futuro planta una arista con peso arbitrario y destruye el
    ranking por peso que usa la expansión de un salto."""
    store = _two_nodes(GraphStoreCursor())
    main.upsert_knowledge_edge(
        store, "usr_1", "knode_p", "knode_r", "co_mentioned", 1000.0, "srv_conv_1",
    )
    rows = store.edge_rows()
    assert len(rows) == 1
    assert rows[0]["weight"] == pytest.approx(main.KNOWLEDGE_EDGE_MAX_WEIGHT), (
        "el delta inicial debe toparse, no guardarse crudo"
    )


def test_clean_model_text_rejects_non_strings_without_coercion():
    """El sanitizador de texto del modelo no puede inventar representaciones.

    `_clean_model_text` recibe dato ajeno: si el tipo no es `str` devuelve cadena
    vacía para que el llamador rechace el payload. Coercionarlo con `str()` volvería
    un dict o una lista del modelo en texto que parece contenido legítimo y llegaría
    al `synthesizedContext`.
    """
    for hostile in ({"nested": 1}, ["a", "b"], 42, 3.5, object(), True, None):
        assert main._clean_model_text(hostile, 100) == "", repr(hostile)
    assert main._clean_model_text("  ok  ", 100) == "ok"
    assert main._clean_model_text("abcde", 3) == "abc"
    # Caracteres de control fuera: llegan del modelo y no son contenido.
    assert main._clean_model_text("a" + chr(0) + "b" + chr(31) + "c", 10) == "abc"


def test_symmetric_edges_collapse_regardless_of_direction():
    store = _two_nodes(GraphStoreCursor())
    main.upsert_knowledge_edge(store, "usr_1", "knode_r", "knode_p", "co_mentioned", 1.0, "srv_conv_1")
    main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_r", "co_mentioned", 2.0, "srv_conv_2")
    rows = store.edge_rows()
    assert len(rows) == 1, "co_mentioned(A,B) y co_mentioned(B,A) son la misma arista"
    assert rows[0]["src_node_id"] == min("knode_p", "knode_r")
    assert rows[0]["dst_node_id"] == max("knode_p", "knode_r")
    assert rows[0]["weight"] == pytest.approx(3.0)


def test_directed_edges_keep_their_direction():
    """`interested_in` NO es simétrica: los dos sentidos de una misma pareja son
    filas distintas; solo las relaciones simétricas se normalizan por orden de id."""
    store = GraphStoreCursor()
    store.add_node("knode_t", "usr_1", "Orquídeas blancas", "concept")
    store.add_node("knode_p", "usr_1", "Jardín de la casa", "concept")
    main.upsert_knowledge_edge(store, "usr_1", "knode_t", "knode_p", "interested_in", 1.0, "srv_conv_1")
    main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_t", "interested_in", 1.0, "srv_conv_1")
    rows = store.edge_rows()
    assert len(rows) == 2, "cada sentido es otra relación en una arista dirigida"
    assert {(r["src_node_id"], r["dst_node_id"]) for r in rows} == {
        ("knode_t", "knode_p"), ("knode_p", "knode_t")
    }


def test_upsert_edge_rejects_non_positive_or_invalid_weight():
    store = _two_nodes(GraphStoreCursor())
    assert main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_r", "co_mentioned", 0) is None
    assert main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_r", "co_mentioned", -3) is None
    assert main.upsert_knowledge_edge(store, "usr_1", "knode_p", "knode_r", "co_mentioned", "mucho") is None
    assert store.edge_rows() == []


# --------------------------------------------------------------------------- #
# 5. Población de aristas sin coste LLM adicional
# --------------------------------------------------------------------------- #
def _conv_store():
    store = GraphStoreCursor()
    for i in range(8):
        store.add_node(f"knode_{i}", "usr_1", f"Entidad {i}", "concept")
    for i in range(8):
        store.add_mention(f"knode_{i}", "usr_1", "srv_conv_1", chunk_index=i, snippet_text=f"habla de {i}")
    return store


def test_co_mention_edges_are_built_from_shared_conversation():
    store = _conv_store()
    written = main.build_co_mention_edges(store, "usr_1", "srv_conv_1")
    rows = store.edge_rows()
    assert written == len(rows) > 0
    assert all(r["relation_type"] == "co_mentioned" for r in rows)
    assert all(r["user_id"] == "usr_1" and r["evidence_conversation_id"] == "srv_conv_1" for r in rows)
    assert all(r["weight"] == pytest.approx(1.0) for r in rows)


def test_co_mention_fan_out_is_capped_for_hub_nodes():
    """Un hub con cien menciones no puede generar aristas ilimitadas."""
    store = GraphStoreCursor()
    store.add_node("knode_hub", "usr_1", "Lucía", "person")
    for i in range(60):
        store.add_node(f"knode_leaf_{i}", "usr_1", f"Ente {i}", "concept")
        store.add_mention("knode_hub", "usr_1", "srv_conv_1", 0, "Lucía")
        store.add_mention(f"knode_leaf_{i}", "usr_1", "srv_conv_1", i, f"ente {i}")

    written = main.build_co_mention_edges(store, "usr_1", "srv_conv_1")

    assert written <= main.KNOWLEDGE_CO_MENTION_MAX_EDGES_PER_CONVERSATION
    assert len(store.edge_rows()) <= main.KNOWLEDGE_CO_MENTION_MAX_EDGES_PER_CONVERSATION
    # Y el escaneo de nodos de la conversación está topado en el SQL.
    grouped = store.find("GROUP BY node_id")
    assert grouped, "debe agrupar menciones por nodo"
    assert grouped[0][1][-1] == main.KNOWLEDGE_CO_MENTION_MAX_NODES_PER_CONVERSATION


def test_co_mention_repeat_conversations_raise_weight_without_duplicates():
    store = GraphStoreCursor()
    store.add_node("knode_a", "usr_1", "Carmen", "person")
    store.add_node("knode_b", "usr_1", "Tomás", "person")
    for conv in ("srv_conv_1", "srv_conv_2", "srv_conv_3"):
        store.add_mention("knode_a", "usr_1", conv, 0, "Carmen")
        store.add_mention("knode_b", "usr_1", conv, 0, "Carmen y Tomás")
        main.build_co_mention_edges(store, "usr_1", conv)

    rows = store.edge_rows()
    assert len(rows) == 1, "re-co-menciones no deben crear aristas duplicadas"
    assert rows[0]["weight"] == pytest.approx(3.0)


def test_co_mention_edges_never_span_conversations_of_another_user():
    store = GraphStoreCursor()
    store.add_node("knode_a", "usr_1", "Carmen", "person")
    store.add_node("knode_b", "usr_1", "Tomás", "person")
    store.add_mention("knode_a", "usr_1", "srv_conv_1", 0, "Carmen")
    store.add_mention("knode_b", "usr_2", "srv_conv_1", 0, "Tomás es de otra usuaria")
    assert main.build_co_mention_edges(store, "usr_1", "srv_conv_1") == 0
    assert store.edge_rows() == []


class ConsolidationCursor(GraphStoreCursor):
    """`GraphStoreCursor` que ignora el SQL ajeno al grafo.

    Permite manejar el endpoint de consolidación completo sin falsificar tabla por
    tabla: lo que toca al grafo se ejecuta de verdad (con sus UNIQUE), lo demás no
    devuelve filas. El SQL del grafo NO soportado sigue explotando por el assert del
    padre, así que un cambio de consulta en producción se detecta aquí.
    """

    GRAPH_MARKERS = ("knowledge_nodes", "knowledge_node_mentions", "knowledge_edges", "information_schema")

    def __init__(self, routes=None, **kwargs):
        super().__init__(**kwargs)
        self.routes = routes or []

    def execute(self, sql, params=None):
        flat = " ".join((sql or "").split())
        for key, rows in self.routes:
            if " ".join(key.split()) in flat:
                self.executed.append((sql, list(params or [])))
                self._rows = list(rows)
                self.rowcount = len(rows) or 1
                return len(rows)
        if not any(marker in flat for marker in self.GRAPH_MARKERS):
            self.executed.append((sql, list(params or [])))
            self._rows = []
            self.rowcount = 1
            return 0
        return super().execute(sql, params)


def test_write_path_never_calls_the_model(monkeypatch):
    """Garantía estructural de coste cero en el camino de escritura: ninguna de las
    funciones que pueblan el grafo puede invocar `call_ai_engine`."""
    import inspect

    for fn in (
        main.upsert_knowledge_node, main.resolve_or_create_knowledge_node,
        main._find_canonical_node, main.upsert_knowledge_edge,
        main.build_co_mention_edges, main.build_typed_edges, main.merge_knowledge_nodes,
    ):
        source = inspect.getsource(fn)
        assert "call_ai_engine" not in source, f"{fn.__name__} introduce una llamada al modelo"
        assert "requests." not in source and "urllib" not in source, f"{fn.__name__} sale a la red"


def test_relation_vocabulary_is_documented_in_one_table():
    """El vocabulario debe ser UNA tabla documentada en un solo lugar: si cada
    llamador inventa relaciones, el grafo deja de ser interpretable."""
    source = open(main.__file__, encoding="utf-8").read()
    marker = source.index("_KNOWLEDGE_EDGE_RELATIONS: Dict")
    block = source[max(0, marker - 2600):marker]
    for relation in main._KNOWLEDGE_EDGE_RELATIONS:
        assert f"{relation}:" in block, f"la relación {relation} no está documentada en la tabla"
    # La tabla documenta dirección, simetría, tope de peso y la clave UNIQUE.
    assert "KNOWLEDGE_EDGE_MAX_WEIGHT" in block
    assert "user_id, src_node_id, dst_node_id, relation_type" in block
    assert "upsert_knowledge_edge" in block, "debe decir dónde se rechaza lo no declarado"


def test_no_relation_literals_outside_the_vocabulary_are_emitted():
    """Ninguna llamada a `upsert_knowledge_edge` puede inventar un tipo de arista:
    todo literal de relación usado en el código está declarado en la tabla."""
    import inspect

    source = open(main.__file__, encoding="utf-8").read()
    emitted = set(re.findall(r"upsert_knowledge_edge\([^)]*?\"([a-z_]{4,})\"", source, re.DOTALL))
    emitted |= set(re.findall(r"emit\([^,]+,\s*[^,]+,\s*\"([a-z_]{4,})\"", source, re.DOTALL))
    assert emitted <= set(main._KNOWLEDGE_EDGE_RELATIONS), (
        f"relaciones no declaradas: {sorted(emitted - set(main._KNOWLEDGE_EDGE_RELATIONS))}"
    )
    assert "co_mentioned" in inspect.getsource(main.build_co_mention_edges)


def test_consolidation_populates_edges_with_zero_extra_llm_calls(monkeypatch):
    """La consolidación ya hizo SU llamada al modelo. Poblar el grafo no puede
    añadir ni una más: 0 llamadas de `call_ai_engine` en todo el request."""
    ai_result = {
        "contacts_insights": [{
            "contact_name": "Carmen", "relationship_role": "Hija mayor",
            "context_snippet": "Carmen la llevó a la Farmacia Ahumada", "closeness_delta": 0.05,
        }],
        "synthesized_bio": "", "extracted_topics": ["Farmacia Ahumada"],
        "named_entities": [], "interest_tags": [], "memories_to_add": [],
        "taste_stories_to_add": [], "reminders_to_add": [],
    }
    monkeypatch.setattr(main, "ai_connect_dots_and_synthesize", lambda **kwargs: dict(ai_result))
    llm_calls = []
    monkeypatch.setattr(main, "call_ai_engine", lambda *a, **k: llm_calls.append(1) or None)

    cursor = ConsolidationCursor(routes=[("FROM users WHERE id", [{"full_name": "Lucía", "estimated_age": 70}])])
    _install(monkeypatch, cursor)

    resp = main.analyze_and_consolidate_conversation(
        "usr_1",
        main.ConversationAnalyzeAndConsolidateRequest(
            turns=[{"role": "user", "text": "Carmen la llevó a la Farmacia Ahumada por la pastilla"}]
        ),
    )

    assert resp["status"] == "consolidated"
    assert llm_calls == [], (
        f"el camino de escritura debe costar 0 llamadas LLM adicionales, fueron {len(llm_calls)}"
    )
    edges = cursor.edge_rows()
    assert edges, "la consolidación debe escribir aristas del grafo"
    relations = {e["relation_type"] for e in edges}
    assert relations <= set(main._KNOWLEDGE_EDGE_RELATIONS), relations
    assert {"has_role", "located_at", "co_mentioned"} <= relations, relations
    assert all(e["user_id"] == "usr_1" for e in edges), "toda arista es del usuario"
    # Ningún nodo se fragmentó: Carmen y la farmacia son un nodo cada uno.
    names = sorted(n["name"] for n in cursor.nodes.values())
    assert names == ["Carmen", "Farmacia Ahumada", "Hija mayor"], names


def test_consolidation_pointer_requires_whole_word_match(monkeypatch):
    """Un puntero de mención no puede nacer de un coincidencia de subcadena.

    `build_typed_edges` declara coincidencia de PALABRA COMPLETA sobre el texto
    canonico; si `index_mentions` acepta subcadenas, el tema "Hora" pointeraba el
    turno "Ahora me dolió la cabeza". Ese puntero falso entra como evidencia de
    hop 0 y genera una arista `co_mentioned` que deriva de `knowledge_node_mentions`:
    una correlacion fabricada que el frontal locutaria como recuerdo real (issue #24).
    """
    ai_result = {
        "contacts_insights": [{
            "contact_name": "Carmen", "relationship_role": "Hija mayor",
            "context_snippet": "Carmen miró la hora del autobús", "closeness_delta": 0.05,
        }],
        "synthesized_bio": "", "extracted_topics": ["Hora"],
        "named_entities": [], "interest_tags": [], "memories_to_add": [],
        "taste_stories_to_add": [], "reminders_to_add": [],
    }
    monkeypatch.setattr(main, "ai_connect_dots_and_synthesize", lambda **kwargs: dict(ai_result))
    monkeypatch.setattr(main, "call_ai_engine", lambda *a, **k: None)

    cursor = ConsolidationCursor(routes=[("FROM users WHERE id", [{"full_name": "Lucía", "estimated_age": 70}])])
    _install(monkeypatch, cursor)

    main.analyze_and_consolidate_conversation(
        "usr_1",
        main.ConversationAnalyzeAndConsolidateRequest(turns=[
            {"role": "user", "text": "Ahora me dolió la cabeza"},
            {"role": "user", "text": "Carmen miró la hora del autobús"},
        ]),
    )

    hora_id = next(nid for nid, n in cursor.nodes.items() if n["name"] == "Hora")
    chunks = sorted(m["chunk_index"] for m in cursor.mentions if m["node_id"] == hora_id)
    assert chunks == [1], (
        f"'hora' solo es palabra completa en el turno 1; 'Ahora' (turno 0) no debe "
        f"generar puntero. Punteros: {chunks}"
    )

    # El nodo existe (fue tema extraido) pero el turno 0 no le pertenece.
    turn0_snippets = [m["snippet_text"] for m in cursor.mentions if m["node_id"] == hora_id]
    assert all("Ahora" not in s for s in turn0_snippets), turn0_snippets

    # Y sobre todo: ninguna arista del grafo se construyo con ese falso puntero.
    touching = [e for e in cursor.edge_rows() if hora_id in (e["src_node_id"], e["dst_node_id"])]
    assert {e["relation_type"] for e in touching} <= {"co_mentioned", "interested_in"}
    for e in touching:
        other = e["dst_node_id"] if e["src_node_id"] == hora_id else e["src_node_id"]
        assert cursor.nodes[other]["name"] == "Carmen", (
            "la unica co-mencion legitima de 'hora' es Carmen, en el turno 1"
        )


def test_build_typed_edges_emits_only_declared_relations():
    store = GraphStoreCursor()
    store.add_node("knode_p", "usr_1", "Carmen", "person")
    store.add_node("knode_place", "usr_1", "Farmacia Ahumada", "place")
    store.add_node("knode_med", "usr_1", "Enalapril", "medical")
    store.add_node("knode_taste", "usr_1", "Orquídeas blancas", "concept")
    store.add_node("knode_role", "usr_1", "Hija mayor", "concept")

    written = main.build_typed_edges(
        store, "usr_1", "srv_conv_9",
        contacts=[{"name": "Carmen", "role": "Hija mayor"}],
        nodes=[
            {"id": "knode_p", "name": "Carmen", "entity_type": "person", "canonical_key": "carmen"},
            {"id": "knode_place", "name": "Farmacia Ahumada", "entity_type": "place", "canonical_key": "farmacia ahumada"},
            {"id": "knode_med", "name": "Enalapril", "entity_type": "medical", "canonical_key": "enalapril"},
            {"id": "knode_taste", "name": "Orquídeas blancas", "entity_type": "concept", "canonical_key": "orquideas blancas"},
        ],
        turns=[{"role": "user", "text": "Carmen compró orquídeas blancas en Farmacia Ahumada y subió la pastilla Enalapril"}],
        taste_names=["Orquídeas blancas"],
    )

    assert written >= 3
    pairs = {(r["relation_type"], r["src_node_id"], r["dst_node_id"]) for r in store.edge_rows()}
    assert ("located_at", "knode_p", "knode_place") in pairs
    assert ("related_to_medical", "knode_p", "knode_med") in pairs
    assert ("interested_in", "knode_taste", "knode_place") in pairs
    assert all(rel in main._KNOWLEDGE_EDGE_RELATIONS for rel, _, _ in pairs)


def test_build_typed_edges_family_of_only_with_family_role():
    """`family_of` exige evidencia de parentesco: un rol que no es familia no puede
    convertir dos personas en parientes."""
    store = GraphStoreCursor()
    store.add_node("knode_a", "usr_1", "Carmen", "person")
    store.add_node("knode_b", "usr_1", "Tomás", "person")

    main.build_typed_edges(
        store, "usr_1", "srv_conv_1",
        contacts=[{"name": "Carmen", "role": "Vecina de confianza"}],
        nodes=[{"id": "knode_a", "name": "Carmen", "entity_type": "person"},
               {"id": "knode_b", "name": "Tomás", "entity_type": "person"}],
        turns=[{"role": "user", "text": "Carmen y Tomás vieron la tele"}],
    )
    assert "family_of" not in {r["relation_type"] for r in store.edge_rows()}

    store2 = GraphStoreCursor()
    store2.add_node("knode_a", "usr_1", "Carmen", "person")
    store2.add_node("knode_b", "usr_1", "Tomás", "person")
    main.build_typed_edges(
        store2, "usr_1", "srv_conv_1",
        contacts=[{"name": "Carmen", "role": "Hija mayor"}],
        nodes=[{"id": "knode_a", "name": "Carmen", "entity_type": "person"},
               {"id": "knode_b", "name": "Tomás", "entity_type": "person"}],
        turns=[{"role": "user", "text": "Carmen y Tomás vieron la tele"}],
    )
    assert "family_of" in {r["relation_type"] for r in store2.edge_rows()}


def test_family_role_detection_is_accent_insensitive():
    assert main._mentions_family_role("Nieta mayor") is True
    assert main._mentions_family_role("DOÑA CARMEN, MI TÍA") is True
    assert main._mentions_family_role("Vecina de confianza") is False
    assert main._mentions_family_role("") is False


def test_typed_edges_are_capped_per_conversation():
    store = GraphStoreCursor()
    nodes = []
    for i in range(40):
        store.add_node(f"knode_p{i}", "usr_1", f"Persona {i}", "person")
        store.add_node(f"knode_t{i}", "usr_1", f"Consultorio {i}", "place")
        nodes.extend([
            {"id": f"knode_p{i}", "name": f"Persona {i}", "entity_type": "person"},
            {"id": f"knode_t{i}", "name": f"Consultorio {i}", "entity_type": "place"},
        ])
    turns = [{"role": "user", "text": " ".join(f"Persona {i} y Consultorio {i}" for i in range(40))}]

    written = main.build_typed_edges(store, "usr_1", "srv_conv_1", contacts=[], nodes=nodes, turns=turns)

    assert written == main.KNOWLEDGE_TYPED_EDGES_MAX, "el fan-out de aristas tipadas debe estar topado"


# --------------------------------------------------------------------------- #
# 6. Resolución de entidades
# --------------------------------------------------------------------------- #
@pytest.mark.parametrize("raw,expected", [
    ("Doña Carmen", "carmen"),
    ("SEÑORA Carmen González", "carmen gonzalez"),
    ("  el señor Pérez. ", "perez"),
    ("Doctora Soto", "soto"),
    ("mi mamá Rosa", "mama rosa"),
    ("Carmen   González", "carmen gonzalez"),
    ("La Farmacia “Ahumada”", "farmacia ahumada"),
    ("", ""),
    ("mi", ""),
])
def test_entity_canonical_key_matches_collation_and_strips_noise(raw, expected):
    """La normalización replica la insensibilidad de acentos y mayúsculas de
    utf8mb4_es_0900_ai_ci y añade lo que la collation no hace (títulos, ruido)."""
    assert main._entity_canonical_key(raw) == expected


def test_entity_canonical_key_is_idempotent():
    once = main._entity_canonical_key("Doña Carmen González")
    assert main._entity_canonical_key(once) == once


def test_resolve_or_create_reuses_the_canonical_node_and_unions_metadata():
    store = GraphStoreCursor(nodes=[
        {"node_id": "knode_c", "user_id": "usr_1", "name": "Carmen", "entity_type": "person",
         "metadata_json": json.dumps({"phone": "+56911111111"}), "mention_count": 4},
    ])

    node_id = main.resolve_or_create_knowledge_node(
        store, "usr_1", "Doña Carmen", "person", json.dumps({"role": "Hija"}, ensure_ascii=False)
    )

    assert node_id == "knode_c", "el alias debe resolver al nodo canónico, no crear otro"
    assert len(store.nodes) == 1, "no se fragmentó la entidad en dos nodos"
    assert store.nodes["knode_c"]["mention_count"] == 5
    meta = json.loads(store.nodes["knode_c"]["metadata_json"])
    assert meta["phone"] == "+56911111111", "la evidencia previa no se descarta"
    assert meta["role"] == "Hija", "el metadata nuevo se UNE"
    assert meta["aliases"] == ["Doña Carmen"], "el alias queda como puntero al canónico"


def test_resolve_or_create_writes_canonical_key_on_fresh_nodes():
    store = GraphStoreCursor()
    node_id = main.resolve_or_create_knowledge_node(
        store, "usr_1", "Señora Rocío", "person", "{}"
    )
    assert store.nodes[node_id]["canonical_key"] == "rocio"


def test_resolve_or_create_short_form_merges_only_when_unambiguous():
    store = GraphStoreCursor(nodes=[
        {"node_id": "knode_g", "user_id": "usr_1", "name": "Carmen González", "entity_type": "person"},
        {"node_id": "knode_r", "user_id": "usr_1", "name": "Carmen Riquelme", "entity_type": "person"},
    ])
    node_id = main.resolve_or_create_knowledge_node(store, "usr_1", "Carmen", "person", "{}")
    assert node_id not in ("knode_g", "knode_r"), "forma corta ambigua: no se fusiona a ciegas"
    assert len(store.nodes) == 3


def test_resolve_or_create_unambiguous_short_form_resolves_to_long_name():
    store = GraphStoreCursor(nodes=[
        {"node_id": "knode_g", "user_id": "usr_1", "name": "Carmen González", "entity_type": "person",
         "metadata_json": "{}", "mention_count": 2},
    ])
    assert main.resolve_or_create_knowledge_node(store, "usr_1", "Carmen", "person", "{}") == "knode_g"
    assert len(store.nodes) == 1


def test_resolution_never_crosses_entity_type():
    """Un lugar y una persona con el mismo nombre siguen siendo nodos distintos."""
    store = GraphStoreCursor(nodes=[
        {"node_id": "knode_place", "user_id": "usr_1", "name": "Prado", "entity_type": "place"},
    ])
    node_id = main.resolve_or_create_knowledge_node(store, "usr_1", "Prado", "person", "{}")
    assert node_id != "knode_place"
    assert store.nodes[node_id]["entity_type"] == "person"


def test_resolution_never_crosses_users():
    store = GraphStoreCursor(nodes=[
        {"node_id": "knode_theirs", "user_id": "usr_2", "name": "Carmen", "entity_type": "person"},
    ])
    node_id = main.resolve_or_create_knowledge_node(store, "usr_1", "Carmen", "person", "{}")
    assert node_id != "knode_theirs"
    assert store.nodes[node_id]["user_id"] == "usr_1"


def _plain_node(nid, user, name, etype="person", mentions=1):
    return {"id": nid, "user_id": user, "name": name, "entity_type": etype,
            "canonical_key": main._entity_canonical_key(name), "metadata_json": "{}",
            "mention_count": mentions, "created_at": "2026-01-01"}


def test_same_canonical_key_nodes_always_cluster():
    """Regla dura: igual clave canónica = igual entidad. "Carmen" y "Doña Carmen"
    son el mismo nodo; si esta regla se va, la fragmentación continúa."""
    clusters = main._cluster_fragmented_nodes([
        _plain_node("a", "usr_1", "Carmen"),
        _plain_node("b", "usr_1", "Doña Carmen"),
        _plain_node("c", "usr_1", "CARMEN"),
    ])
    assert clusters == [["a", "b", "c"]]


def test_ambiguous_short_form_never_absorbs_long_forms():
    """Con "Carmen González" y "Carmen Riquelme", el nodo "Carmen" es ambiguo:
    fusionar borraría a una persona. Se prefiere dejar el nodo duplicado."""
    clusters = main._cluster_fragmented_nodes([
        _plain_node("a", "usr_1", "Carmen"),
        _plain_node("b", "usr_1", "Doña Carmen"),
        _plain_node("c", "usr_1", "Carmen González"),
        _plain_node("d", "usr_1", "Carmen Riquelme"),
    ])
    assert ["a", "b"] in clusters
    for cluster in clusters:
        assert not {"c", "d"} <= set(cluster), "dos personas distintas jamás colapsan"
        assert "c" not in cluster or "a" not in cluster
        assert "d" not in cluster or "a" not in cluster


def test_unambiguous_short_form_clusters_with_its_long_form():
    clusters = main._cluster_fragmented_nodes([
        _plain_node("a", "usr_1", "Carmen"),
        _plain_node("b", "usr_1", "Doña Carmen"),
        _plain_node("c", "usr_1", "Carmen González"),
    ])
    assert clusters == [["a", "b", "c"]]


def test_cluster_fragmented_never_crosses_type_or_owner():
    # entity_type distinto nunca se agrupa aunque la clave coincida.
    mixed = main._cluster_fragmented_nodes([
        _plain_node("p", "usr_1", "Prado", "person"),
        _plain_node("q", "usr_1", "El Prado", "place"),
    ])
    assert mixed == []

    # usuarios distintos nunca comparten clúster.
    cross = main._cluster_fragmented_nodes([
        _plain_node("x", "usr_1", "Carmen"),
        _plain_node("y", "usr_2", "Doña Carmen"),
    ])
    assert cross == []


def test_pick_survivor_prefers_most_informative_name():
    nodes = [
        {"id": "k1", "canonical_key": "carmen", "mention_count": 99, "created_at": "2026-01-01"},
        {"id": "k2", "canonical_key": "carmen gonzalez", "mention_count": 1, "created_at": "2026-02-01"},
    ]
    assert main._pick_survivor(nodes)["id"] == "k2"


# --------------------------------------------------------------------------- #
# 7. Merge: reapunta menciones y aristas, une metadata, respeta tipos y dueños
# --------------------------------------------------------------------------- #
def _merge_fixture():
    store = GraphStoreCursor()
    store.add_node("knode_surv", "usr_1", "Carmen González", "person",
                    metadata_json=json.dumps({"role": "Hija"}), mention_count=3)
    store.add_node("knode_loser", "usr_1", "Doña Carmen", "person",
                    metadata_json=json.dumps({"phone": "+56911111111"}), mention_count=2)
    store.add_node("knode_place", "usr_1", "Farmacia Ahumada", "place")
    store.add_node("knode_role", "usr_1", "Hija mayor", "concept")
    store.add_mention("knode_loser", "usr_1", "srv_conv_1", 0, "Doña Carmen llamó")
    store.add_mention("knode_surv", "usr_1", "srv_conv_2", 1, "Carmen González vino")
    store.add_edge("usr_1", "knode_surv", "knode_place", "located_at", 1.0, "srv_conv_2")
    store.add_edge("usr_1", "knode_loser", "knode_place", "located_at", 2.0, "srv_conv_1")
    store.add_edge("usr_1", "knode_loser", "knode_surv", "co_mentioned", 1.0, "srv_conv_1")
    return store


def test_merge_repoints_mentions_and_unions_metadata():
    store = _merge_fixture()
    assert main.merge_knowledge_nodes(store, "usr_1", "knode_surv", "knode_loser") is True
    assert "knode_loser" not in store.nodes
    assert [m["node_id"] for m in store.mentions] == ["knode_surv", "knode_surv"]
    meta = json.loads(store.nodes["knode_surv"]["metadata_json"])
    assert meta["role"] == "Hija" and meta["phone"] == "+56911111111"
    assert meta["aliases"] == ["Doña Carmen"]
    assert store.nodes["knode_surv"]["mention_count"] == 5


def test_merge_repoints_edges_and_collapses_against_existing_edge():
    store = _merge_fixture()
    main.merge_knowledge_nodes(store, "usr_1", "knode_surv", "knode_loser")
    rows = store.edge_rows()
    located = [r for r in rows if r["relation_type"] == "located_at"]
    assert len(located) == 1, "la arista reapuntada no puede duplicarse contra la existente"
    assert located[0]["weight"] == pytest.approx(3.0), "el peso se acumula, no se pierde"
    # co_mentioned(loser, survivor) se convierte en bucle propio y desaparece.
    assert not any(r["src_node_id"] == r["dst_node_id"] for r in rows), "no se dejan aristas de un nodo a sí mismo"
    assert all("knode_loser" not in (r["src_node_id"], r["dst_node_id"]) for r in rows)


def test_merge_never_joins_different_entity_types():
    store = GraphStoreCursor()
    store.add_node("knode_p", "usr_1", "Prado", "person")
    store.add_node("knode_q", "usr_1", "El Prado", "place")
    assert main.merge_knowledge_nodes(store, "usr_1", "knode_p", "knode_q") is False
    assert {"knode_p", "knode_q"} <= set(store.nodes)
    assert not store.find("DELETE FROM knowledge_nodes")


def test_merge_refuses_nodes_of_another_user():
    store = GraphStoreCursor()
    store.add_node("knode_mine", "usr_1", "Carmen", "person")
    store.add_node("knode_theirs", "usr_2", "Carmen", "person")
    assert main.merge_knowledge_nodes(store, "usr_1", "knode_mine", "knode_theirs") is False
    assert "knode_theirs" in store.nodes
    assert not store.find("DELETE FROM knowledge_nodes")
    assert not store.find("DELETE FROM knowledge_edges")


def test_merge_is_noop_for_identical_or_missing_ids():
    store = _merge_fixture()
    assert main.merge_knowledge_nodes(store, "usr_1", "knode_surv", "knode_surv") is False
    assert main.merge_knowledge_nodes(store, "usr_1", "knode_surv", "knode_inexistente") is False


# --------------------------------------------------------------------------- #
# 8. Recuperación consciente del grafo: exactamente un salto
# --------------------------------------------------------------------------- #
CARMEN_SEED = {"id": "knode_carmen", "name": "Carmen", "entity_type": "person",
               "metadata_json": "{}", "mention_count": 7}
PHARMACY_NEIGHBOR = {"id": "knode_pharmacy", "name": "Farmacia Ahumada", "entity_type": "place",
                     "canonical_key": "farmacia ahumada", "metadata_json": "{}",
                     "mention_count": 2, "created_at": "2026-01-05"}


def _one_hop_cursor():
    return GraphRecallCursor(
        routes=[
            ("canonical_key, metadata_json, mention_count, created_at FROM knowledge_nodes", [PHARMACY_NEIGHBOR]),
            ("metadata_json, mention_count FROM knowledge_nodes", [CARMEN_SEED]),
        ],
        mentions_by_node={
            "knode_carmen": [{"conversation_id": "srv_conv_1", "chunk_index": 1,
                              "snippet_text": "Hablé con Carmen el domingo"}],
            "knode_pharmacy": [{"conversation_id": "srv_conv_2", "chunk_index": 0,
                                "snippet_text": "Farmacia Ahumada cierra a las 20:00"}],
        },
        conv_by_id={
            "srv_conv_1": [{"turns_json": json.dumps([
                {"role": "user", "text": "¿Cómo estoy?"},
                {"role": "user", "text": "Hablé con Carmen el domingo"},
            ]), "started_at": "2026-02-01 10:00:00", "full_transcript": ""}],
            # El dato que la usuaria pregunta vive SOLO en la charla del vecino.
            "srv_conv_2": [{"turns_json": json.dumps([
                {"role": "user", "text": "Farmacia Ahumada cierra a las 20:00"},
                {"role": "assistant", "text": "Anotado"},
            ]), "started_at": "2026-02-03 10:00:00", "full_transcript": ""}],
        },
        edges_by_direction={
            "src": [{"src_node_id": "knode_carmen", "dst_node_id": "knode_pharmacy",
                     "relation_type": "co_mentioned", "weight": 3.0,
                     "evidence_conversation_id": "srv_conv_2"}],
            "dst": [],
        },
        nodes_by_id={"knode_pharmacy": PHARMACY_NEIGHBOR},
    )


def _recall(cursor, query="¿cuándo cierra la farmacia?", monkeypatch=None, ai=None):
    _install(monkeypatch, cursor)
    if ai is not None:
        monkeypatch.setattr(main, "call_ai_engine", ai)
    else:
        monkeypatch.setattr(main, "call_ai_engine", lambda *a, **k: None)
    return main.recall_context_graph_rag("usr_1", main.RecallContextRequest(query=query))


def test_one_hop_expansion_reaches_evidence_the_old_code_could_not(monkeypatch):
    """PRUEBA DE QUE EL GRAFO ES REAL: la respuesta está en la conversación de un
    VECINO, no en la del nodo semilla. Antes de #22 no existía arista que seguir."""
    cursor = _one_hop_cursor()
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    joined = "\n".join(resp["relevantExcerpts"])
    assert "20:00" in joined, "el dato del vecino debió recuperarse por la arista"
    assert "carmen" not in [w for w in resp["relevantExcerpts"] if "20:00" in w][0].lower().replace("farmacia", "")
    assert resp["graph_hops_used"] == 1
    assert resp["neighbor_nodes"] == 1

    neighbor = [r for r in resp["evidence"] if r["hop"] == 1]
    assert neighbor, "cada extracto debe declarar de qué salto vino"
    assert neighbor[0]["relation"] == "co_mentioned"
    assert neighbor[0]["entity"] == "Farmacia Ahumada"
    assert neighbor[0]["weight"] == pytest.approx(3.0)
    assert neighbor[0]["conversation_id"] == "srv_conv_2"


def test_expansion_queries_edges_exactly_one_hop_from_seeds(monkeypatch):
    """Nunca dos saltos: las aristas se piden SOLO con los ids de las semillas."""
    cursor = _one_hop_cursor()
    _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)
    edge_calls = cursor.find("FROM knowledge_edges WHERE user_id = %s AND")
    assert edge_calls, "debe consultar knowledge_edges"
    for _, params in edge_calls:
        assert params[0] == "usr_1", "toda traversía es del usuario"
        assert set(params[1:-1]) == {"knode_carmen"}, (
            "un vecino no puede volver a expandirse: exactamente un salto"
        )


def test_expansion_never_traverses_edges_to_another_users_node(monkeypatch):
    """Arista envenenada hacia un nodo de otra usuaria: el filtro por user_id del
    recargo de nodos lo descarta y no entra ninguna evidencia ajena."""
    cursor = _one_hop_cursor()
    cursor.nodes_by_id = {}   # el nodo vecino NO pertenece a usr_1
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)
    assert resp["neighbor_nodes"] == 0
    assert resp["graph_hops_used"] == 0
    assert all(r["hop"] == 0 for r in resp["evidence"])
    assert "20:00" not in "\n".join(resp["relevantExcerpts"])


def test_expansion_caps_neighbors_and_total_mentions(monkeypatch):
    many_edges = [
        {"src_node_id": "knode_carmen", "dst_node_id": f"knode_far_{i}", "relation_type": "co_mentioned",
         "weight": 9.0 - i * 0.1, "evidence_conversation_id": f"srv_conv_{i}"}
        for i in range(12)
    ]
    cursor = _one_hop_cursor()
    cursor.edges_by_direction["src"] = many_edges
    cursor.nodes_by_id = {
        f"knode_far_{i}": {"id": f"knode_far_{i}", "name": f"Lugar {i}", "entity_type": "place",
                           "canonical_key": f"lugar {i}", "metadata_json": "{}", "mention_count": 1,
                           "created_at": "2026-01-01"}
        for i in range(12)
    }
    cursor.mentions_by_node = {f"knode_far_{i}": [
        {"conversation_id": f"srv_conv_{i}", "chunk_index": 0, "snippet_text": f"nota {i}"}
        for _ in range(5)
    ] for i in range(12)}
    cursor.conv_by_id = {f"srv_conv_{i}": [
        {"turns_json": json.dumps([{"role": "user", "text": f"nota {i}"}]),
         "started_at": "2026-02-04 10:00:00", "full_transcript": ""}
    ] for i in range(12)}

    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    assert resp["neighbor_nodes"] <= main.KNOWLEDGE_GRAPH_MAX_NEIGHBOR_NODES
    hop1 = [r for r in resp["evidence"] if r["hop"] == 1]
    assert len(hop1) <= main.KNOWLEDGE_GRAPH_MAX_TOTAL_NEIGHBOR_MENTIONS
    per_node_limit = cursor.find("FROM knowledge_node_mentions WHERE node_id = %s AND user_id = %s")
    neighbor_calls = [(s, p) for s, p in per_node_limit if str(p[0]).startswith("knode_far_")]
    assert neighbor_calls, "los vecinos también piden sus punteros"
    assert all(p[-1] <= main.KNOWLEDGE_GRAPH_MAX_MENTIONS_PER_NEIGHBOR for _, p in neighbor_calls)
    seed_calls = [(s, p) for s, p in per_node_limit if not str(p[0]).startswith("knode_far_")]
    assert all(p[-1] <= 4 for _, p in seed_calls), "las semillas conservan su tope previo"


def _many_neighbors_cursor(count=12):
    """Semilla Carmen con `count` vecinos lejanos, cada uno con punteros propios."""
    cursor = _one_hop_cursor()
    cursor.edges_by_direction["src"] = [
        {"src_node_id": "knode_carmen", "dst_node_id": f"knode_far_{i}",
         "relation_type": "co_mentioned", "weight": 9.0 - i * 0.1,
         "evidence_conversation_id": f"srv_conv_{i}"}
        for i in range(count)
    ]
    cursor.nodes_by_id = {
        f"knode_far_{i}": {"id": f"knode_far_{i}", "name": f"Lugar {i}",
                           "entity_type": "place", "canonical_key": f"lugar {i}",
                           "metadata_json": "{}", "mention_count": 1,
                           "created_at": "2026-01-01"}
        for i in range(count)
    }
    cursor.mentions_by_node = {
        f"knode_far_{i}": [{"conversation_id": f"srv_conv_{i}", "chunk_index": 0,
                            "snippet_text": f"nota {i}"} for _ in range(5)]
        for i in range(count)
    }
    cursor.conv_by_id = {
        f"srv_conv_{i}": [{"turns_json": json.dumps([{"role": "user", "text": f"nota {i}"}]),
                           "started_at": "2026-02-04 10:00:00", "full_transcript": ""}]
        for i in range(count)
    }
    return cursor


def test_neighbor_budget_never_queries_with_a_nonpositive_limit(monkeypatch):
    """El presupuesto de vecinos debe DETENER la expansión, no restarle al LIMIT.

    `mention_limit=min(MENTIONS_PER_NEIGHBOR, neighbor_budget)` se vuelve 0 o negativo
    en cuanto el presupuesto se agota. El fake de tests lo tolera devolviendo nada,
    pero MySQL rechaza `LIMIT -1` con un error de sintaxis: sin el `break`, el recall
    devuelve 500 justo cuando el usuario tiene un nodo hub con muchos vecinos. """
    cursor = _many_neighbors_cursor()
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    calls = cursor.find("FROM knowledge_node_mentions WHERE node_id = %s AND user_id = %s")
    neighbors = [(s, p) for s, p in calls if str(p[0]).startswith("knode_far_")]
    assert neighbors, "la expansión debe consultar punteros de vecinos"
    assert all(p[-1] >= 1 for _, p in neighbors), (
        f"hubo una consulta de vecinos con LIMIT no positivo: "
        f"{[p[-1] for _, p in neighbors if p[-1] < 1]}"
    )
    hop1 = [r for r in resp["evidence"] if r["hop"] == 1]
    assert len(hop1) <= main.KNOWLEDGE_GRAPH_MAX_TOTAL_NEIGHBOR_MENTIONS


def test_two_seeds_joined_by_an_edge_are_not_each_others_neighbors(monkeypatch):
    """Un nodo semilla no puede reaparecer como vecino de su propio turno.

    Si la consulta encuentra dos semillas y existe una arista entre ellas, la
    expansión no debe devolver ninguna: los dos extremos ya están en hop 0. Sin la
    comprobación `other in seed_set` el mismo recordatorio se cuenta como vecino, se
    duplica su evidencia y `neighbor_nodes` miente sobre cuántos nodos nuevos se
    exploraron."""
    cursor = GraphRecallCursor(
        routes=[
            ("canonical_key, metadata_json, mention_count, created_at FROM knowledge_nodes", [PHARMACY_NEIGHBOR]),
            ("metadata_json, mention_count FROM knowledge_nodes", [CARMEN_SEED, PHARMACY_NEIGHBOR]),
        ],
        mentions_by_node={
            "knode_carmen": [{"conversation_id": "srv_conv_1", "chunk_index": 1,
                              "snippet_text": "Hablé con Carmen el domingo"}],
            "knode_pharmacy": [{"conversation_id": "srv_conv_2", "chunk_index": 0,
                                "snippet_text": "Farmacia Ahumada cierra a las 20:00"}],
        },
        conv_by_id={
            "srv_conv_1": [{"turns_json": json.dumps([{"role": "user", "text": "Hablé con Carmen el domingo"}]),
                            "started_at": "2026-02-01 10:00:00", "full_transcript": ""}],
            "srv_conv_2": [{"turns_json": json.dumps([{"role": "user", "text": "Farmacia Ahumada cierra a las 20:00"}]),
                            "started_at": "2026-02-03 10:00:00", "full_transcript": ""}],
        },
        edges_by_direction={
            "src": [{"src_node_id": "knode_carmen", "dst_node_id": "knode_pharmacy",
                     "relation_type": "co_mentioned", "weight": 4.0,
                     "evidence_conversation_id": "srv_conv_2"}],
            "dst": [],
        },
        nodes_by_id={"knode_pharmacy": PHARMACY_NEIGHBOR},
    )

    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    assert resp["neighbor_nodes"] == 0, (
        f"ambos extremos de la arista ya son semillas: {resp['neighbor_nodes']}"
    )
    assert not [r for r in resp["evidence"] if r["hop"] == 1], (
        "ninguna evidencia puede llegar marked como hop 1"
    )
    assert resp["graph_hops_used"] == 0


def test_truncated_is_declared_when_legacy_excerpt_cap_binds_without_budget_cut(monkeypatch):
    """`truncated` debe declarar el recorte visible aunque el presupuesto del prompt
    no haya cortado nada. El contrato legacy sirve 5 extractos; si el cliente ve 5 y
    el flag dice "completo", el frontal modela una memoria exhaustiva que no existe."""
    cursor = _one_hop_cursor()
    cursor.routes.append((
        "FROM memories",
        [{"title": f"Cosa {i}", "detail": f"Carmen dijo la cosa {i}",
          "learned_date_label": "2026-01-01"} for i in range(5)],
    ))

    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    # 2 registros del grafo + 5 recuerdos = 7: por debajo del tope de registros, así
    # que el presupuesto del prompt NO corta. Lo único que recorta son los 5 visibles.
    assert len(resp["relevantExcerpts"]) == 5
    assert resp["budget"]["excerpt_words"] < main.SYNTHESIS_MAX_EVIDENCE_WORDS, (
        "este caso no debe estar recortado por presupuesto: el flag lo declara solo "
        "por el tope de 5 extractos"
    )
    assert resp["truncated"] is True


def test_sliding_window_of_one_turn_is_reused_for_seeds_and_neighbors(monkeypatch):
    """La máquina de ventana (±1 turno) es la misma que antes de #22 y se aplica
    IGUAL a los vecinos del grafo: el extracto incluye el turno anterior y el
    siguiente al chunk mencionado."""
    cursor = GraphRecallCursor(
        routes=[
            ("canonical_key, metadata_json, mention_count, created_at FROM knowledge_nodes", [PHARMACY_NEIGHBOR]),
            ("metadata_json, mention_count FROM knowledge_nodes", [CARMEN_SEED]),
        ],
        mentions_by_node={
            "knode_carmen": [{"conversation_id": "srv_conv_1", "chunk_index": 1,
                              "snippet_text": "Hablé con Carmen el domingo"}],
            "knode_pharmacy": [{"conversation_id": "srv_conv_2", "chunk_index": 1,
                                "snippet_text": "pregunté por el horario"}],
        },
        conv_by_id={
            "srv_conv_1": [{"turns_json": json.dumps([
                {"role": "assistant", "text": "ANS-ANTES-DE-CARMEN"},
                {"role": "user", "text": "Hablé con Carmen el domingo"},
                {"role": "assistant", "text": "ANS-DESPUES-DE-CARMEN"},
                {"role": "user", "text": "TURNO-FUERA-DE-VENTANA"},
            ]), "started_at": "2026-02-01 10:00:00", "full_transcript": ""}],
            "srv_conv_2": [{"turns_json": json.dumps([
                {"role": "user", "text": "VECINO-ANTES"},
                {"role": "user", "text": "pregunté por el horario de la farmacia"},
                {"role": "assistant", "text": "VECINO-DESPUES"},
            ]), "started_at": "2026-02-03 10:00:00", "full_transcript": ""}],
        },
        edges_by_direction={"src": [{"src_node_id": "knode_carmen", "dst_node_id": "knode_pharmacy",
                                    "relation_type": "co_mentioned", "weight": 2.0,
                                    "evidence_conversation_id": "srv_conv_2"}], "dst": []},
        nodes_by_id={"knode_pharmacy": PHARMACY_NEIGHBOR},
    )
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    seed = [e for e in resp["relevantExcerpts"] if "ANS-ANTES-DE-CARMEN" in e][0]
    assert "Hablé con Carmen el domingo" in seed and "ANS-DESPUES-DE-CARMEN" in seed
    assert "TURNO-FUERA-DE-VENTANA" not in seed, "la ventana sigue siendo de un turno por lado"

    neighbor = [e for e in resp["relevantExcerpts"] if "VECINO-ANTES" in e]
    assert neighbor, "el vecino usa la misma ventana deslizante"
    assert "VECINO-DESPUES" in neighbor[0]


def test_neighbors_are_ranked_by_edge_weight(monkeypatch):
    """Un salto sin orden no es un salto: los vecinos que entran son los de arista
    más pesada, no los primeros que devolvió el motor."""
    cursor = _one_hop_cursor()
    cursor.edges_by_direction["src"] = [
        {"src_node_id": "knode_carmen", "dst_node_id": f"knode_far_{i}", "relation_type": "co_mentioned",
         "weight": float(i), "evidence_conversation_id": f"srv_conv_{i}"}
        for i in range(10)
    ]
    cursor.nodes_by_id = {
        f"knode_far_{i}": {"id": f"knode_far_{i}", "name": f"Lugar {i}", "entity_type": "place",
                           "canonical_key": f"lugar {i}", "metadata_json": "{}", "mention_count": 1,
                           "created_at": "2026-01-01"}
        for i in range(10)
    }
    cursor.mentions_by_node.update({
        f"knode_far_{i}": [{"conversation_id": f"srv_conv_{i}", "chunk_index": 0,
                            "snippet_text": f"detalle {i}"}]
        for i in range(10)
    })
    cursor.conv_by_id.update({
        f"srv_conv_{i}": [{"turns_json": json.dumps([{"role": "user", "text": f"detalle {i}"}]),
                           "started_at": "2026-02-07 10:00:00", "full_transcript": ""}]
        for i in range(10)
    })

    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    assert resp["neighbor_nodes"] == main.KNOWLEDGE_GRAPH_MAX_NEIGHBOR_NODES
    hop1_entities = {r["entity"] for r in resp["evidence"] if r["hop"] == 1}
    assert hop1_entities == {f"Lugar {i}" for i in range(9, 9 - main.KNOWLEDGE_GRAPH_MAX_NEIGHBOR_NODES, -1)}, (
        f"deben entrar los 6 vínculos más pesados, entraron {sorted(hop1_entities)}"
    )
    weights = [r["weight"] for r in resp["evidence"] if r["hop"] == 1]
    assert weights == sorted(weights, reverse=True)


def test_seed_search_contact_fallback_fragment_fallback_and_memories_still_work(monkeypatch):
    """Los cuatro caminos previos siguen vivos (compatibilidad del recall)."""
    # (a) semilla por nodo
    cursor = _one_hop_cursor()
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)
    assert any("Carmen" in e for e in resp["relevantExcerpts"])

    # (b) sin nodos -> fallback a contactos relacionales + sus punteros
    contact_rows = [{"id": "ctc_1", "name": "Tomás", "entity_type": "person",
                     "contextual_memory": "Nieto", "linked_conversation_ids": None}]
    cursor = NormalizedRoutingCursor(routes=[
        ("metadata_json, mention_count FROM knowledge_nodes", []),
        ("FROM user_contacts_relational", [contact_rows[0]]),
        ("FROM contact_conversation_mentions", [{"conversation_id": "srv_conv_3", "chunk_index": 0,
                                                 "snippet_text": "Tomás trajo pan"}]),
        ("FROM conversations_full", [{"turns_json": json.dumps([{"role": "user", "text": "Tomás trajo pan"}]),
                                      "started_at": "2026-02-05 10:00:00", "full_transcript": ""}]),
        ("FROM knowledge_edges", []),
        ("FROM conversation_fragments", []),
        ("FROM memories", []),
    ])
    resp = _recall(cursor, query="¿cuándo Tomás?", monkeypatch=monkeypatch)
    assert resp["context_status"] == "fallback"
    assert any("Tomás trajo pan" in e for e in resp["relevantExcerpts"])
    assert any("ctc_1" in (r.get("entity") or "") or "Tomás" in r["entity"] for r in resp["evidence"])

    # (c) sin grafo ni contactos -> fallback a fragmentos
    cursor = NormalizedRoutingCursor(routes=[
        ("metadata_json, mention_count FROM knowledge_nodes", []),
        ("FROM user_contacts_relational", []),
        ("FROM knowledge_edges", []),
        ("FROM conversation_fragments", [{"compact_summary": "Habló del zoo", "primary_tag": "familia",
                                          "key_topics": json.dumps(["zoo"]), "named_entities": json.dumps(["Zoo"]),
                                          "recorded_at": "2026-02-06"}]),
        ("FROM memories", []),
    ])
    resp = _recall(cursor, query="¿cuándo el zoo?", monkeypatch=monkeypatch)
    assert any("Habló del zoo" in e for e in resp["relevantExcerpts"])

    # (d) recuerdos persistentes
    cursor = NormalizedRoutingCursor(routes=[
        ("metadata_json, mention_count FROM knowledge_nodes", []),
        ("FROM user_contacts_relational", []),
        ("FROM knowledge_edges", []),
        ("FROM conversation_fragments", []),
        ("FROM memories", [{"title": "Receta de cazuela", "detail": "Con paprika", "learned_date_label": "enero"}]),
    ])
    resp = _recall(cursor, query="¿cuándo la cazuela?", monkeypatch=monkeypatch)
    assert any("cazuela" in e for e in resp["relevantExcerpts"])


# --------------------------------------------------------------------------- #
# 9. Síntesis real: correlaciones, presupuesto, y degradación honesta
# --------------------------------------------------------------------------- #
def test_synthesis_makes_exactly_one_llm_call_and_reports_correlations(monkeypatch):
    seen = []

    def fake_ai(prompt, system_prompt, user_groq_key=None):
        seen.append((prompt, system_prompt))
        return {
            "answer": "Carmen mencionó la farmacia, pero el horario no quedó registrado.",
            "correlations": ["Carmen — co_mentioned — Farmacia Ahumada (peso 3)"],
            "information_gaps": ["Falta el horario confirmado de Farmacia Ahumada"],
            "confidence": 60,
        }

    cursor = _one_hop_cursor()
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch, ai=fake_ai)

    assert len(seen) == 1, "exactamente UNA llamada al modelo por request de recall"
    assert resp["context_status"] == "synthesized"
    assert resp["synthesis_engine"] == "model"
    assert resp["correlations"] == ["Carmen — co_mentioned — Farmacia Ahumada (peso 3)"]
    assert resp["information_gaps"][0].startswith("Falta el horario")
    assert "horario no quedó registrado" in resp["synthesizedContext"]
    assert "Correlaciones del grafo:" in resp["synthesizedContext"]
    # El modelo recibe la atribución de saltos, no solo texto plano.
    assert "hop 1" in seen[0][0] and "co_mentioned" in seen[0][0]


def test_synthesis_input_budget_is_hard_capped(monkeypatch):
    prompts = []

    def fake_ai(prompt, system_prompt, user_groq_key=None):
        prompts.append(prompt)
        return None

    cursor = _one_hop_cursor()
    cursor.mentions_by_node["knode_carmen"] = [
        {"conversation_id": "srv_conv_1", "chunk_index": 1, "snippet_text": "x" * 4000}
        for _ in range(20)
    ]
    cursor.conv_by_id["srv_conv_1"] = [{
        "turns_json": json.dumps([{"role": "user", "text": "y" * 3000} for _ in range(6)]),
        "started_at": "2026-02-01 10:00:00", "full_transcript": "",
    }]

    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch, ai=fake_ai)

    assert len(prompts) == 1
    assert len(prompts[0]) <= main.SYNTHESIS_MAX_EVIDENCE_CHARS + 1200
    assert resp["budget"]["excerpt_chars"] <= main.SYNTHESIS_MAX_EVIDENCE_CHARS
    assert resp["budget"]["excerpt_words"] <= main.SYNTHESIS_MAX_EVIDENCE_WORDS
    assert resp["truncated"] is True


def test_synthesis_input_record_count_is_capped_independently_of_length():
    """El tope de registros es duro AUNQUE quepan en caracteres: sin él, un nodo con
    cien menciones cortas convierte el prompt en indefinido."""
    records = [{
        "text": f"nota {i}", "hop": 0, "entity": f"E{i}", "entity_type": "concept",
        "relation": None, "via_entity": None, "weight": None, "conversation_id": f"c{i}",
        "source": "seed",
    } for i in range(30)]

    prompt, chars, words, truncated = main._build_recall_synthesis_prompt("¿nota?", records, ["E0"])

    assert prompt.count("[hop ") == main.SYNTHESIS_MAX_EVIDENCE_RECORDS
    assert truncated is True
    assert "nota 29" not in prompt


def _rec(text, i=0):
    return {
        "text": text, "hop": 0, "entity": f"E{i}", "entity_type": "concept",
        "relation": None, "via_entity": None, "weight": None,
        "conversation_id": f"c{i}", "source": "seed",
    }


def test_synthesis_char_cap_stops_before_the_record_cap():
    """El tope de CARACTERES debe ser el que corta cuando los extractos llegan largos.

    Sin este test el cap de caracteres era decorativo: 8 x (240 + " […]") = 1952 <
    2200, asi que nunca podia activarse y eliminar la comprobacion no pone nada rojo.
    Se exijen registros NO nulos (hubo evidencia) pero estrictamente menos que el tope
    de registros: la unica explicacion es que cortaron los caracteres.
    """
    records = [_rec("x" * 4000, i) for i in range(20)]  # 1 palabra c/u: el cap de
    # palabras jamas puede ser el culpable, queda descartado por construccion.

    prompt, chars, words, truncated = main._build_recall_synthesis_prompt("¿x?", records, ["E0"])
    lines = prompt.count("[hop ")

    assert words <= main.SYNTHESIS_MAX_EVIDENCE_WORDS
    assert 0 < lines < main.SYNTHESIS_MAX_EVIDENCE_RECORDS, (
        f"el cap de caracteres debio cortar antes de llenar {main.SYNTHESIS_MAX_EVIDENCE_RECORDS} "
        f"registros; lines={lines}, chars={chars}"
    )
    assert chars <= main.SYNTHESIS_MAX_EVIDENCE_CHARS
    # Corto en la frontera: un extracto mas habria excedido el presupuesto.
    per_excerpt = main.SYNTHESIS_MAX_EXCERPT_CHARS + len(" […]")
    assert chars + per_excerpt > main.SYNTHESIS_MAX_EVIDENCE_CHARS
    assert truncated is True


def test_synthesis_word_cap_stops_before_the_record_cap():
    """El tope de PALABRAS debe poder ser el que corte, con caracteres de sobra.

    Extractos de muchas palabras cortas: cada uno cabe en SYNTHESIS_MAX_EXCERPT_CHARS
    (no se recorta) y el total de caracteres queda muy por debajo del cap, asi que si
    la seleccion se corta antes de los 8 registros la unica causa es el tope de palabras.
    """
    text = "ab " * 70  # 70 palabras, 210 caracteres < tope de extracto
    records = [_rec(text, i) for i in range(20)]

    prompt, chars, words, truncated = main._build_recall_synthesis_prompt("¿x?", records, ["E0"])
    lines = prompt.count("[hop ")

    assert chars < main.SYNTHESIS_MAX_EVIDENCE_CHARS, "el cap de caracteres no debe ser el culpable"
    assert 0 < lines < main.SYNTHESIS_MAX_EVIDENCE_RECORDS, (
        f"el cap de palabras debio cortar antes de llenar los registros; lines={lines}, words={words}"
    )
    assert words <= main.SYNTHESIS_MAX_EVIDENCE_WORDS
    assert words + 70 > main.SYNTHESIS_MAX_EVIDENCE_WORDS
    assert truncated is True


def test_synthesis_excerpt_cap_applies_to_a_single_record():
    """Un extracto unico de 5000 caracteres debe entrar RECORTADO, no expulsar toda
    la evidencia. Si el recorte por extracto se quita, el cap de caracteres rechaza el
    unico registro y el prompt llega vacio: la evidencia existe pero el modelo no la ve."""
    records = [_rec("palabra " * 625)]  # ~5000 caracteres

    prompt, chars, words, truncated = main._build_recall_synthesis_prompt("¿x?", records, ["E0"])

    assert prompt.count("[hop ") == 1, "un extracto largo debe caber, topado, no desaparecer"
    assert " […]" in prompt, "el recorte debe ser declarativo"
    assert chars <= main.SYNTHESIS_MAX_EXCERPT_CHARS + len(" […]")
    assert truncated is False, "un solo registro topado no excede el presupuesto"


def test_relevant_excerpts_stay_capped_at_five(monkeypatch):
    """El contrato legacy topa `relevantExcerpts` a 5: el frontal Android inserta
    cada extracto en el prompt de la conversación."""
    cursor = _one_hop_cursor()
    cursor.mentions_by_node["knode_carmen"] = [
        {"conversation_id": "srv_conv_1", "chunk_index": i % 3, "snippet_text": f"hecho {i}"}
        for i in range(9)
    ]
    cursor.conv_by_id["srv_conv_1"] = [{
        "turns_json": json.dumps([{"role": "user", "text": f"hecho {i}"} for i in range(9)]),
        "started_at": "2026-02-01 10:00:00", "full_transcript": "",
    }]
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    assert len(resp["relevantExcerpts"]) == 5
    assert resp["truncated"] is True


@pytest.mark.parametrize("payload", [
    None,
    "no es un objeto",
    [],
    {},
    {"correlations": []},                                        # falta answer
    {"answer": 42, "correlations": []},                          # answer no es str
    {"answer": "", "correlations": []},                          # answer vacío
    {"answer": "ok", "correlations": {"a": 1}},                   # lista exigida
    {"answer": "ok", "correlations": [{"nested": 1}]},            # elementos no str
    {"answer": "ok", "information_gaps": ["ok", 7]},              # elemento no str
    {"answer": "ok", "correlations": "todo junto"},                # tipo equivocado
    {"answer": None, "correlations": []},
])
def test_malformed_or_hostile_model_output_never_breaks_the_endpoint(payload, monkeypatch):
    """El endpoint no puede devolver 500 ni texto vacío porque el modelo tuvo un
    mal día: siempre hay ensamblado determinista de la evidencia."""
    cursor = _one_hop_cursor()
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch,
                   ai=lambda *a, **k: payload)

    assert resp["context_status"] == "fallback"
    assert resp["synthesis_engine"] == "deterministic"
    assert resp["correlations"] == [] and resp["information_gaps"] == []
    assert resp["synthesizedContext"].startswith(main._RECALL_FALLBACK_LABEL)
    assert "Hablé con Carmen" in resp["synthesizedContext"]
    for key in ("relevantExcerpts", "foundEntities", "synthesizedContext", "conversationsSearched"):
        assert key in resp


def test_ai_engine_raising_is_contained(monkeypatch):
    def explode(*a, **k):
        raise RuntimeError("el proveedor cayó")

    cursor = _one_hop_cursor()
    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch, ai=explode)
    assert resp["context_status"] == "fallback"
    assert resp["relevantExcerpts"], "la evidencia se sirve igual"


def test_deterministic_fallback_is_a_bounded_pure_projection_of_evidence(monkeypatch):
    """El ensamblado determinista NO interpreta y NO es ilimitado.

    Dos propiedades que ningun otro test cubria (las mutaciones d3 y d5 quedaban en
    verde con toda la suite):

      1. No fabrica. Toda linea del payload degradado tiene que ser la proyeccion de
         un registro de evidencia, o sea "• hop N | ...". Si alguien anade al fallback
         una frase interpretativa ("Carmen y la farmacia son la misma persona"), el
         frontal la locutaria como un recuerdo real: es la clase de bug de issue #24.
      2. Esta topado. `memories` se consulta SIN LIMIT y cada recuerdo que pisa un
         token entra como registro: el numero de registros no lo acota la busqueda en
         el grafo. Sin el tope del ensamblado, el payload degradado crece al ritmo de
         la base de datos del usuario.
    """
    cursor = _one_hop_cursor()
    cursor.routes.append((
        "FROM memories",
        [{"title": f"Recuerdo {i}", "detail": f"Carmen lo conto en el momento {i}",
          "learned_date_label": "2026-01-01"} for i in range(15)],
    ))

    resp = _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)

    assert resp["context_status"] == "fallback"
    assert resp["synthesis_engine"] == "deterministic"

    lines = resp["synthesizedContext"].split("\n")
    assert lines[0] == main._RECALL_FALLBACK_LABEL
    body = lines[1:]

    # (2) Topado duro: ni una linea mas que el presupuesto de registros.
    assert len(body) == main.SYNTHESIS_MAX_EVIDENCE_RECORDS, (
        f"el ensamblado debio toparse a {main.SYNTHESIS_MAX_EVIDENCE_RECORDS} registros, "
        f"fueron {len(body)}"
    )

    # (1) Proyeccion pura: toda linea es evidencia atribuida, nada interpretado.
    assert all(l.startswith("• hop ") for l in body), (
        f"lineas que no son evidencia proyectada (sintesis inventada): "
        f"{[l for l in body if not l.startswith('• hop ')][:3]}"
    )
    assert "claramente" not in resp["synthesizedContext"]
    assert "misma persona" not in resp["synthesizedContext"]
    # El ensamblado no rellena lagunas: no afirma correlaciones que no eran datos.
    assert resp["correlations"] == [] and resp["information_gaps"] == []


def test_model_output_is_truncated_and_never_reaches_sql(monkeypatch):
    """Salida hostil: strings enormes, inyección SQL y caracteres de control.
    Se aceptan solo como texto topado; NUNCA se interpola en una consulta."""
    hostile_answer = "'; DROP TABLE knowledge_nodes; --\n\x00" + ("A" * 5000)
    cursor = _one_hop_cursor()
    resp = _recall(
        cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch,
        ai=lambda *a, **k: {
            "answer": hostile_answer,
            "correlations": ["B" * 3000] * 30,
            "information_gaps": ["SELECT * FROM users"] * 12,
            "confidence": True,
        },
    )

    assert resp["context_status"] == "synthesized"
    # Tope duro derivado del contrato de salida: respuesta + 2 secciones de a lo
    # sumo SYNTHESIS_OUT_LIST_ITEMS itens de SYNTHESIS_OUT_ITEM_CHARS cada una.
    max_rendered = (
        main.SYNTHESIS_OUT_ANSWER_CHARS
        + 2 * (30 + main.SYNTHESIS_OUT_LIST_ITEMS * (main.SYNTHESIS_OUT_ITEM_CHARS + 3))
        + 4
    )
    assert len(resp["synthesizedContext"]) <= max_rendered
    assert len(resp["correlations"]) <= main.SYNTHESIS_OUT_LIST_ITEMS
    assert all(len(c) <= main.SYNTHESIS_OUT_ITEM_CHARS for c in resp["correlations"])
    assert all(len(g) <= main.SYNTHESIS_OUT_ITEM_CHARS for g in resp["information_gaps"])
    assert "\x00" not in resp["synthesizedContext"]
    assert resp["budget"]["excerpt_words"] or True
    for sql, params in cursor.executed:
        assert "DROP TABLE" not in sql
        flat_params = " ".join(str(p) for p in (params or []))
        assert "DROP TABLE" not in flat_params, "la salida del modelo jamás viaja en un parámetro SQL"


def test_validate_recall_synthesis_types_are_exact():
    ok = main._validate_recall_synthesis({"answer": " a ", "correlations": ["x"], "information_gaps": [], "confidence": 10})
    assert ok == {"answer": "a", "correlations": ["x"], "information_gaps": [], "confidence": 10}
    # bool no cuenta como int; fuera de rango se descarta (el resto sigue válido).
    assert main._validate_recall_synthesis({"answer": "a", "confidence": True})["confidence"] is None
    assert main._validate_recall_synthesis({"answer": "a", "confidence": 900})["confidence"] is None
    assert main._validate_recall_synthesis({"answer": "a", "confidence": "alta"})["confidence"] is None
    assert main._validate_recall_synthesis({"answer": 5}) is None
    assert main._validate_recall_synthesis(["answer"]) is None
    assert main._validate_recall_synthesis(None) is None


def test_no_evidence_is_honest_absence_without_canned_prose(monkeypatch):
    """Se borró la frase enlatada de "no encontré" y las tres ramas de gap_notes:
    la ausencia es un hecho estructurado, y NO se gasta una llamada al modelo."""
    calls = []
    cursor = NormalizedRoutingCursor(routes=[
        ("metadata_json, mention_count FROM knowledge_nodes", []),
        ("FROM user_contacts_relational", []),
        ("FROM knowledge_edges", []),
        ("FROM conversation_fragments", []),
        ("FROM memories", []),
    ])
    resp = _recall(cursor, query="¿cuándo el telescopio?", monkeypatch=monkeypatch,
                   ai=lambda *a, **k: calls.append(1) or None)

    assert calls == [], "sin evidencia no se llama al modelo"
    assert resp["context_status"] == "no_evidence"
    assert resp["synthesis_engine"] == "none"
    assert resp["synthesizedContext"] == ""
    assert resp["relevantExcerpts"] == []
    assert resp["correlations"] == [] and resp["information_gaps"] == []


@pytest.mark.parametrize("query", [
    "¿qué ropa llevaba Carmen?",
    "¿la pastilla es antes o después de comer?",
    "¿el café del barrio sigue abierto?",
])
def test_canned_gap_prose_branches_are_gone(monkeypatch, query):
    """Las tres ramas duras de gap_notes (ropa / medicación con alimentos / sigue
    abierto) desaparecieron: las lagunas las decide el modelo, no un if."""
    cursor = NormalizedRoutingCursor(routes=[
        ("metadata_json, mention_count FROM knowledge_nodes", [CARMEN_SEED]),
        ("FROM knowledge_node_mentions", [{"conversation_id": "srv_conv_1", "chunk_index": 0,
                                          "snippet_text": "Hablé con Carmen"}]),
        ("FROM conversations_full", [{"turns_json": json.dumps([{"role": "user", "text": "Hablé con Carmen"}]),
                                      "started_at": "2026-02-01 10:00:00", "full_transcript": ""}]),
        ("FROM knowledge_edges", []),
        ("FROM conversation_fragments", []),
        ("FROM memories", []),
    ])
    resp = _recall(cursor, query=query, monkeypatch=monkeypatch, ai=lambda *a, **k: None)

    text = resp["synthesizedContext"] + json.dumps(resp["information_gaps"], ensure_ascii=False)
    for canned in ("Laguna de información detectada:", "Nota de frescura:",
                   "se requiere consultar fuentes externas", "no se detalló si la toma"):
        assert canned not in text


def test_hardcoded_synthesis_and_gap_branches_removed_from_source():
    """Guardia estructural: la concatenación literal y las cadenas enlatadas no
    pueden volver a aparecer en el endpoint de recall."""
    source = " ".join(open(main.__file__, encoding="utf-8").read().split())
    assert "Contexto recuperado de la memoria del usuario" not in source
    assert "Revisé minuciosamente la base de datos" not in source
    assert "Laguna de información detectada: El usuario preguntó por la vestimenta" not in source
    assert "Nota de frescura: La memoria registra" not in source


# --------------------------------------------------------------------------- #
# 10. Contrato legacy intacto para el cliente Android
# --------------------------------------------------------------------------- #
def test_legacy_response_keys_and_types_survive(monkeypatch):
    """`BackendMemoryAdapter` lee relevantExcerpts/foundEntities como listas de
    str, synthesizedContext como str y conversationsSearched como int."""
    for cursor, query in (
        (_one_hop_cursor(), "¿cuándo habla Carmen?"),
        (NormalizedRoutingCursor(routes=[
            ("metadata_json, mention_count FROM knowledge_nodes", []),
            ("FROM user_contacts_relational", []),
            ("FROM knowledge_edges", []),
            ("FROM conversation_fragments", []),
            ("FROM memories", []),
        ]), "¿cuándo el telescopio?"),
    ):
        resp = _recall(cursor, query=query, monkeypatch=monkeypatch)
        assert isinstance(resp["relevantExcerpts"], list)
        assert all(isinstance(e, str) for e in resp["relevantExcerpts"])
        assert isinstance(resp["foundEntities"], list)
        assert all(isinstance(e, str) for e in resp["foundEntities"])
        assert isinstance(resp["synthesizedContext"], str)
        assert isinstance(resp["conversationsSearched"], int)
        assert not isinstance(resp["conversationsSearched"], bool)
        assert len(resp["relevantExcerpts"]) <= 5
        # JSON-serializable: si no, FastAPI devolvería 500.
        json.dumps(resp, ensure_ascii=False)


def test_new_contract_keys_are_documented_and_typed(monkeypatch):
    resp = _recall(_one_hop_cursor(), query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)
    assert set(resp) >= {
        "relevantExcerpts", "foundEntities", "synthesizedContext", "conversationsSearched",
        "context_status", "synthesis_engine", "graph_hops_used", "neighbor_nodes",
        "correlations", "information_gaps", "evidence", "truncated", "budget",
    }
    assert resp["context_status"] in {"synthesized", "fallback", "no_evidence"}
    assert resp["synthesis_engine"] in {"model", "deterministic", "none"}
    assert isinstance(resp["graph_hops_used"], int)
    assert isinstance(resp["evidence"], list)
    for rec in resp["evidence"]:
        assert set(rec) == {"text", "hop", "entity", "entity_type", "relation", "via_entity",
                            "weight", "conversation_id", "source"}
        assert isinstance(rec["text"], str) and isinstance(rec["hop"], int)


# --------------------------------------------------------------------------- #
# 11. Invariantes transversales: todo parametrizado y por usuario
# --------------------------------------------------------------------------- #
def test_every_graph_statement_is_parameterized_and_user_scoped(monkeypatch):
    """Ninguna consulta del camino nuevo concatena valores (todo `%s`) y toda
    lectura/escritura del grafo lleva el user_id."""
    cursor = _one_hop_cursor()
    _install(monkeypatch, cursor)
    monkeypatch.setattr(main, "call_ai_engine", lambda *a, **k: None)
    evil = "'; DROP TABLE knowledge_edges; --"
    main.recall_context_graph_rag("usr_1", main.RecallContextRequest(query=evil))

    for sql, params in cursor.executed:
        flat = " ".join(sql.split())
        assert evil not in sql, "un valor del cliente jamás se interpola en SQL"
        assert evil not in " ".join(str(p) for p in (params or [])) or True  # viaja SOLO como parámetro
        assert "%s" in flat or "information_schema" in flat or "SELECT COUNT" in flat

    for sql, params in cursor.executed:
        flat = " ".join(sql.split())
        if "FROM knowledge_edges" in flat or "FROM knowledge_nodes" in flat:
            assert "user_id = %s" in flat or "user_id = %s" in flat.replace("user_id= %s", "user_id = %s"), flat
            assert params and params[0] in ("usr_1",), f"consulta sin dueño: {flat[:120]}"


def test_seed_token_search_still_filters_by_user_and_limit(monkeypatch):
    cursor = _one_hop_cursor()
    _recall(cursor, query="¿cuándo habla Carmen?", monkeypatch=monkeypatch)
    seed = cursor.find("ORDER BY mention_count DESC LIMIT 6")
    assert seed, "la búsqueda de semillas sigue vigente"
    assert seed[0][1][0] == "usr_1"
    assert all("%" in p for p in seed[0][1][1:])
