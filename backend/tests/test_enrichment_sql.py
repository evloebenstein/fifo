"""Regression suite for backend enrichment SQL + knowledge-node dedup (issue #20).

Three verified bugs broke enrichment branches in ``backend/api/main.py``:

  1. ``identify-contact`` selected the NONEXISTENT column ``closeness_level``
     (real column: ``closeness_score``) -> SQL error whenever a name/phone was
     supplied.
  2. ``navigation/contextual-intent`` queried NONEXISTENT tables ``reminders``
     and ``user_tastes`` (real: ``reminders_and_events`` and ``tastes`` with
     column ``name``) -> HTTP 500 on the health/food branches.
  3. ``knowledge_nodes`` dedup was broken: a plain (non-unique) index plus a
     fresh UUID on every INSERT meant ``ON DUPLICATE KEY UPDATE`` never fired,
     so nodes duplicated per session and ``mention_count`` stayed at 1.

Every test here GOES RED if its corresponding fix is reverted. The DB is always
mocked (no live MySQL, no network, no .env); all identity values are fictitious.
``RoutingCursor`` records executed SQL and returns canned rows by substring so
assertions can inspect the exact statements a handler emits.
"""
import json
import re
from unittest import mock

import pytest

import main


# --------------------------------------------------------------------------- #
# Helpers
# --------------------------------------------------------------------------- #
class RoutingCursor:
    """Stand-in for a MySQL cursor that records SQL and routes canned rows.

    ``routes`` is an ordered list of ``(substring, rows)``; the first substring
    found in the most-recently-executed SQL wins. ``fetchone`` returns the first
    row (or None), ``fetchall`` returns all rows (or []). Rows may be dicts
    (dictionary cursor) or tuples (plain cursor) depending on the test.
    ``fail_on`` raises RuntimeError when an executed statement contains it, to
    exercise rollback paths.
    """

    def __init__(self, routes=None, fail_on=None):
        self.routes = routes or []
        self.executed = []          # list of (sql, params)
        self._last_sql = ""
        self.rowcount = 1
        self.fail_on = fail_on
        self.closed = False

    def execute(self, sql, params=None):
        self.executed.append((sql, params))
        self._last_sql = sql
        if self.fail_on and self.fail_on in sql:
            raise RuntimeError("simulated DB failure")
        return 1

    def _match(self, sql):
        for key, rows in self.routes:
            if key in sql:
                return rows
        return []

    def fetchall(self):
        return list(self._match(self._last_sql))

    def fetchone(self):
        rows = self._match(self._last_sql)
        return rows[0] if rows else None

    def close(self):
        self.closed = True

    # Convenience accessors for assertions.
    def sqls(self):
        return [sql for sql, _ in self.executed]

    def find(self, substring):
        return [(sql, p) for sql, p in self.executed if substring in sql]


def _conn_with(cursor):
    conn = mock.MagicMock()
    conn.cursor.return_value = cursor
    return conn


def _install(monkeypatch, cursor):
    conn = _conn_with(cursor)
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    return conn


# --------------------------------------------------------------------------- #
# Bug 3 (engine): upsert_knowledge_node resolve-or-create contract
# --------------------------------------------------------------------------- #
def test_upsert_reuses_existing_id_and_increments_not_insert():
    """An existing (user_id, name) row must be UPDATEd (mention_count + 1) and
    its id REUSED -- never a duplicate INSERT. Reverting to insert-only goes red."""
    cursor = mock.MagicMock()
    cursor.fetchone.return_value = {"id": "knode_existing"}

    node_id = main.upsert_knowledge_node(cursor, "usr_1", "Carmen", "person", "{}")

    assert node_id == "knode_existing"
    sqls = [c.args[0] for c in cursor.execute.call_args_list]
    assert any("SELECT id FROM knowledge_nodes" in s for s in sqls)
    assert any("UPDATE knowledge_nodes SET mention_count = mention_count + 1" in s for s in sqls)
    assert not any("INSERT INTO knowledge_nodes" in s for s in sqls)
    upd = next(c for c in cursor.execute.call_args_list if "UPDATE knowledge_nodes" in c.args[0])
    assert upd.args[1] == ("knode_existing",)


def test_upsert_inserts_fresh_node_when_absent():
    cursor = mock.MagicMock()
    cursor.fetchone.return_value = None
    cursor.rowcount = 1  # plain INSERT succeeded

    node_id = main.upsert_knowledge_node(cursor, "usr_1", "Nuevo", "concept", "{}")

    assert node_id.startswith("knode_")
    sqls = [c.args[0] for c in cursor.execute.call_args_list]
    assert any("INSERT INTO knowledge_nodes" in s for s in sqls)
    assert not any("UPDATE knowledge_nodes SET mention_count" in s for s in sqls)
    ins = next(c for c in cursor.execute.call_args_list if "INSERT INTO knowledge_nodes" in c.args[0])
    # params: (node_id, user_id, name, entity_type, metadata_json)
    assert ins.args[1][0] == node_id
    assert ins.args[1][1] == "usr_1"
    assert ins.args[1][2] == "Nuevo"
    assert ins.args[1][3] == "concept"


def test_upsert_race_reresolves_canonical_id():
    """If a concurrent request wins the INSERT (ON DUPLICATE fires, rowcount != 1),
    the helper must re-resolve and return the SURVIVING id, not the dead UUID."""
    cursor = mock.MagicMock()
    cursor.fetchone.side_effect = [None, {"id": "knode_winner"}]
    cursor.rowcount = 2  # ON DUPLICATE KEY UPDATE branch

    node_id = main.upsert_knowledge_node(cursor, "usr_1", "Carmen", "person", "{}")

    assert node_id == "knode_winner"
    selects = [c for c in cursor.execute.call_args_list if "SELECT id FROM knowledge_nodes" in c.args[0]]
    assert len(selects) == 2  # pre-check + post-insert re-resolve


def test_upsert_accepts_tuple_cursor():
    cursor = mock.MagicMock()
    cursor.fetchone.return_value = ("knode_tuple",)
    assert main.upsert_knowledge_node(cursor, "usr_1", "Carmen", "person", "{}") == "knode_tuple"


def test_upsert_strips_name_before_lookup():
    cursor = mock.MagicMock()
    cursor.fetchone.return_value = None
    cursor.rowcount = 1
    main.upsert_knowledge_node(cursor, "usr_1", "  Carmen  ", "person", "{}")
    sel = next(c for c in cursor.execute.call_args_list if "SELECT id FROM knowledge_nodes" in c.args[0])
    assert sel.args[1] == ("usr_1", "Carmen")


# --------------------------------------------------------------------------- #
# Bug 1: identify-contact selects closeness_score (NOT closeness_level)
# --------------------------------------------------------------------------- #
def test_identify_contact_relational_select_uses_closeness_score(monkeypatch):
    cursor = RoutingCursor(routes=[
        ("FROM user_contacts_relational", [{
            "id": "ctc_1", "contact_name": "Carmen González", "relationship_role": "Hija mayor",
            "phone_number": "+56911111111", "contextual_memory": "Llama los domingos",
            "closeness_score": 0.9,
        }]),
        ("FROM knowledge_node_mentions", []),
        ("FROM contact_conversation_mentions", []),
    ])
    _install(monkeypatch, cursor)

    resp = main.identify_contact_and_catalog(
        "usr_1", main.IdentifyContactRequest(caller_name="Carmen")
    )

    relational_sql = cursor.find("FROM user_contacts_relational")[0][0]
    assert "closeness_score" in relational_sql
    assert "closeness_level" not in relational_sql
    assert resp["isKnown"] is True
    assert resp["contactName"] == "Carmen González"


def test_identify_contact_phone_only_select_uses_closeness_score(monkeypatch):
    """The broken column also fired when only a phone number was supplied."""
    cursor = RoutingCursor(routes=[
        ("FROM user_contacts_relational", [{
            "id": "ctc_2", "contact_name": "Dr. Pérez", "relationship_role": "Médico",
            "phone_number": "+56922222222", "contextual_memory": "", "closeness_score": 0.4,
        }]),
        ("FROM knowledge_node_mentions", []),
        ("FROM contact_conversation_mentions", []),
    ])
    _install(monkeypatch, cursor)

    resp = main.identify_contact_and_catalog(
        "usr_1", main.IdentifyContactRequest(phone_number="+56922222222")
    )

    relational_sql = cursor.find("FROM user_contacts_relational")[0][0]
    assert "closeness_score" in relational_sql
    assert "closeness_level" not in relational_sql
    assert resp["isKnown"] is True


def test_identify_contact_knowledge_node_branch_builds_contact(monkeypatch):
    """When the relational lookup misses, the knowledge-node branch synthesizes a
    contact-shaped dict (now keyed closeness_score) without crashing."""
    node = {
        "id": "knode_1", "name": "Tomás", "entity_type": "person",
        "metadata_json": json.dumps({"role": "Hijo", "closeness": "alto", "notes": "Vive cerca"}),
        "mention_count": 3,
    }
    cursor = RoutingCursor(routes=[
        ("FROM user_contacts_relational", []),
        ("SELECT id, name, entity_type, metadata_json, mention_count", [node]),
        ("FROM knowledge_node_mentions", [{"snippet_text": "Tomás vino el domingo", "mentioned_at": "2026-01-01"}]),
    ])
    _install(monkeypatch, cursor)

    resp = main.identify_contact_and_catalog(
        "usr_1", main.IdentifyContactRequest(caller_name="Tomás")
    )

    assert resp["isKnown"] is True
    assert resp["contactName"] == "Tomás"
    assert resp["relationshipRole"] == "Hijo"
    assert "Tomás vino el domingo" in resp["recentTopics"]


# --------------------------------------------------------------------------- #
# Bug 3 (site): identify-contact cataloging reuses an existing node (no dup)
# --------------------------------------------------------------------------- #
def test_identify_contact_cataloging_reuses_existing_node(monkeypatch):
    """A genuinely-new-to-relational caller whose name already exists as a node
    must UPDATE mention_count and reuse the id -- not INSERT a duplicate."""
    cursor = RoutingCursor(routes=[
        ("FROM user_contacts_relational", []),
        ("SELECT id, name, entity_type, metadata_json, mention_count", []),
        ("SELECT id FROM knowledge_nodes", [{"id": "knode_existing"}]),
    ])
    _install(monkeypatch, cursor)

    resp = main.identify_contact_and_catalog(
        "usr_1", main.IdentifyContactRequest(caller_name="Carmen")
    )

    assert resp["isKnown"] is False
    assert resp["relationshipRole"] == "Contacto nuevo catalogado"
    assert cursor.find("UPDATE knowledge_nodes SET mention_count = mention_count + 1")
    assert not cursor.find("INSERT INTO knowledge_nodes")


def test_identify_contact_cataloging_inserts_when_truly_new(monkeypatch):
    cursor = RoutingCursor(routes=[
        ("FROM user_contacts_relational", []),
        ("SELECT id, name, entity_type, metadata_json, mention_count", []),
        ("SELECT id FROM knowledge_nodes", []),
    ])
    cursor.rowcount = 1
    _install(monkeypatch, cursor)

    resp = main.identify_contact_and_catalog(
        "usr_1", main.IdentifyContactRequest(caller_name="Vecina Nueva")
    )

    assert resp["isKnown"] is False
    assert resp["contactName"] == "Vecina Nueva"
    assert cursor.find("INSERT INTO knowledge_nodes")


# --------------------------------------------------------------------------- #
# Bug 2: contextual-intent health branch queries reminders_and_events
# --------------------------------------------------------------------------- #
def test_contextual_intent_health_queries_reminders_and_events(monkeypatch):
    cursor = RoutingCursor(routes=[
        ("FROM memories", [{"title": "Receta Dr. Pérez", "detail": "Tomar pastilla X"}]),
        ("FROM reminders_and_events", [{"title": "Enalapril", "time_str": "20:00", "spoken_text": "Hora de la pastilla"}]),
    ])
    _install(monkeypatch, cursor)

    resp = main.get_navigation_contextual_intent(
        "usr_1", main.NavigationContextRequest(destination="Farmacia Ahumada")
    )

    assert resp["purposeType"] == "health"
    assert cursor.find("FROM reminders_and_events")
    # No statement may target the bare, nonexistent `reminders` table.
    assert not any(re.search(r"FROM reminders\b(?!_and_events)", sql) for sql in cursor.sqls())
    assert any("Medicamento pendiente: Enalapril (20:00)" in n for n in resp["contextualNotes"])


# --------------------------------------------------------------------------- #
# Bug 2: contextual-intent food branch queries tastes(name), not user_tastes
# --------------------------------------------------------------------------- #
def test_contextual_intent_food_queries_tastes_table(monkeypatch):
    cursor = RoutingCursor(routes=[
        ("FROM tastes", [{"name": "Cazuela", "category": "cocina"}, {"name": "Tango", "category": "musica"}]),
        ("FROM knowledge_nodes", [{"name": "Café del barrio", "metadata_json": "{}"}]),
    ])
    _install(monkeypatch, cursor)

    resp = main.get_navigation_contextual_intent(
        "usr_1", main.NavigationContextRequest(destination="Restaurante Italiano")
    )

    assert resp["purposeType"] == "food"
    tastes_sql = cursor.find("FROM tastes")[0][0]
    assert "name" in tastes_sql
    assert not any("user_tastes" in sql for sql in cursor.sqls())
    assert not any("taste_name" in sql for sql in cursor.sqls())
    assert any("Cazuela (cocina)" in n for n in resp["contextualNotes"])
    assert any("Cazuela" in r for r in resp["proactiveRecommendations"])


# --------------------------------------------------------------------------- #
# Bug 3 (site A): consolidation reuses the existing node id for mention pointers
# --------------------------------------------------------------------------- #
def test_consolidation_reuses_existing_node_id_for_mention_pointers(monkeypatch):
    """End-to-end through analyze-and-consolidate: an existing knowledge node is
    UPDATEd (not duplicated) and knowledge_node_mentions.node_id REUSES its id.
    Reverting site A to a fresh-UUID INSERT goes red on both assertions."""
    ai_result = {
        "contacts_insights": [{
            "contact_name": "Carmen", "relationship_role": "Hija",
            "context_snippet": "Hablé con Carmen", "closeness_delta": 0.05,
        }],
        "synthesized_bio": "",
        "extracted_topics": [],
        "named_entities": [],
        "interest_tags": [],
        "memories_to_add": [],
        "taste_stories_to_add": [],
        "reminders_to_add": [],
    }
    monkeypatch.setattr(main, "ai_connect_dots_and_synthesize", lambda **kwargs: ai_result)

    cursor = RoutingCursor(routes=[
        ("FROM users WHERE id", [{"full_name": "Lucía", "estimated_age": 70}]),
        ("SELECT id FROM knowledge_nodes", [{"id": "knode_existing"}]),
    ])
    _install(monkeypatch, cursor)

    req = main.ConversationAnalyzeAndConsolidateRequest(
        turns=[{"role": "user", "text": "Hablé con Carmen sobre el jardín"}]
    )
    resp = main.analyze_and_consolidate_conversation("usr_1", req)

    assert resp["status"] == "consolidated"
    # The existing node was incremented, never re-inserted.
    assert cursor.find("UPDATE knowledge_nodes SET mention_count = mention_count + 1")
    assert not cursor.find("INSERT INTO knowledge_nodes")
    # Mention pointers reuse the surviving id (params: id, user_id, node_id, ...).
    mention_inserts = cursor.find("INSERT INTO knowledge_node_mentions")
    assert mention_inserts, "expected a mention pointer for the turn naming Carmen"
    assert all(params[2] == "knode_existing" for _, params in mention_inserts)


# --------------------------------------------------------------------------- #
# Bug 3 (migration): fresh-install CREATE TABLE carries the UNIQUE key
# --------------------------------------------------------------------------- #
def test_fresh_install_create_table_has_unique_key(monkeypatch):
    cursor = RoutingCursor(routes=[
        ("COLUMN_NAME = 'linked_conversation_ids'", [(1,)]),
        ("COLUMN_NAME = 'interest_tags'", [(1,)]),
        ("INDEX_NAME = 'uq_knodes_user_name'", [(1,)]),   # unique already present -> migration skips
        ("COLUMN_NAME = 'google_id'", [(1,)]),
    ])
    _install(monkeypatch, cursor)

    main.ensure_schema_migrations()

    create = next(sql for sql in cursor.sqls() if "CREATE TABLE IF NOT EXISTS knowledge_nodes" in sql)
    assert "UNIQUE KEY uq_knodes_user_name (user_id, name)" in create
    assert "INDEX idx_knodes_user_name" not in create


# --------------------------------------------------------------------------- #
# Bug 3 (migration): idempotent skip when the UNIQUE key already exists
# --------------------------------------------------------------------------- #
def test_migration_skips_when_unique_already_exists():
    cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(1,)]),
    ])
    conn = _conn_with(cursor)

    main._migrate_knowledge_nodes_unique(conn, cursor)

    assert not cursor.find("ALTER TABLE knowledge_nodes")
    assert not cursor.find("GROUP BY user_id, name")
    conn.start_transaction.assert_not_called()


# --------------------------------------------------------------------------- #
# Bug 3 (migration): data-safe merge order + UNIQUE add + plain index drop
# --------------------------------------------------------------------------- #
def test_migration_merges_duplicates_then_adds_unique():
    cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),     # not unique yet
        ("GROUP BY user_id, name HAVING COUNT(*) > 1", [("usr_1", "Carmen")]),
        ("SELECT id, mention_count FROM knowledge_nodes", [
            ("knode_old", 2), ("knode_dup1", 3), ("knode_dup2", 1),
        ]),
        ("INDEX_NAME = 'idx_knodes_user_name'", [(1,)]),     # plain index present -> drop
    ])
    conn = _conn_with(cursor)

    main._migrate_knowledge_nodes_unique(conn, cursor)

    sqls = cursor.sqls()
    i_repoint = next(i for i, s in enumerate(sqls) if "UPDATE knowledge_node_mentions SET node_id" in s)
    i_sum = next(i for i, s in enumerate(sqls) if "UPDATE knowledge_nodes SET mention_count = %s" in s)
    i_delete = next(i for i, s in enumerate(sqls) if "DELETE FROM knowledge_nodes" in s)
    i_unique = next(i for i, s in enumerate(sqls) if "ADD UNIQUE KEY uq_knodes_user_name" in s)
    i_drop = next(i for i, s in enumerate(sqls) if "DROP INDEX idx_knodes_user_name" in s)

    # Data-safe order: repoint pointers, sum counts, delete dupes, THEN add unique.
    assert i_repoint < i_sum < i_delete < i_unique < i_drop

    # Survivor = earliest created (knode_old); total = 2 + 3 + 1 = 6.
    repoint_params = cursor.executed[i_repoint][1]
    assert repoint_params == ["knode_old", "knode_dup1", "knode_dup2"]
    assert cursor.executed[i_sum][1] == (6, "knode_old")
    assert cursor.executed[i_delete][1] == ["knode_dup1", "knode_dup2"]

    conn.start_transaction.assert_called_once()
    conn.commit.assert_called_once()
    conn.rollback.assert_not_called()


def test_migration_no_duplicates_still_adds_unique():
    """With no duplicate groups the merge is a no-op but the UNIQUE key is still
    added (and the redundant plain index dropped)."""
    cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
        ("GROUP BY user_id, name HAVING COUNT(*) > 1", []),
        ("INDEX_NAME = 'idx_knodes_user_name'", [(1,)]),
    ])
    conn = _conn_with(cursor)

    main._migrate_knowledge_nodes_unique(conn, cursor)

    assert cursor.find("ADD UNIQUE KEY uq_knodes_user_name")
    assert cursor.find("DROP INDEX idx_knodes_user_name")
    assert not cursor.find("DELETE FROM knowledge_nodes")
    conn.commit.assert_called_once()


def test_migration_rolls_back_and_skips_unique_on_failure():
    """A DB failure mid-merge must roll back and NOT add the UNIQUE key (which
    would otherwise fail or strand duplicates). The next startup retries."""
    cursor = RoutingCursor(
        routes=[
            ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
            ("GROUP BY user_id, name HAVING COUNT(*) > 1", [("usr_1", "Carmen")]),
            ("SELECT id, mention_count FROM knowledge_nodes", [("knode_old", 2), ("knode_dup1", 3)]),
        ],
        fail_on="DELETE FROM knowledge_nodes",
    )
    conn = _conn_with(cursor)

    with pytest.raises(RuntimeError):
        main._migrate_knowledge_nodes_unique(conn, cursor)

    conn.rollback.assert_called_once()
    conn.commit.assert_not_called()
    assert not cursor.find("ADD UNIQUE KEY uq_knodes_user_name")


def test_migration_leaves_plain_index_when_unique_added_but_no_plain():
    """If the plain index is already gone, only the UNIQUE add runs (no DROP)."""
    cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
        ("GROUP BY user_id, name HAVING COUNT(*) > 1", []),
        ("INDEX_NAME = 'idx_knodes_user_name'", [(0,)]),
    ])
    conn = _conn_with(cursor)

    main._migrate_knowledge_nodes_unique(conn, cursor)

    assert cursor.find("ADD UNIQUE KEY uq_knodes_user_name")
    assert not cursor.find("DROP INDEX idx_knodes_user_name")
