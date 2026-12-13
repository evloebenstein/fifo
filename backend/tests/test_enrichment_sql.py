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
import logging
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
    assert sel.args[1] == ("usr_1", "Carmen", "person")


def test_upsert_resolves_by_entity_type():
    """Issue #20 hardening (finding 3): the resolve-or-create lookup must filter
    by entity_type, so 'Carmen' the person and 'Carmen' the place are different
    nodes. Reverting the key to (user_id, name) only goes red."""
    cursor = mock.MagicMock()
    cursor.fetchone.return_value = None
    cursor.rowcount = 1
    main.upsert_knowledge_node(cursor, "usr_1", "Carmen", "place", "{}")
    sel = next(c for c in cursor.execute.call_args_list if "SELECT id FROM knowledge_nodes" in c.args[0])
    assert "entity_type = %s" in sel.args[0]
    assert sel.args[1] == ("usr_1", "Carmen", "place")


def test_upsert_same_name_different_type_stays_distinct():
    """Two upserts sharing a name but differing in entity_type must query
    different keys -- the UNIQUE key must not collapse distinct entities."""
    cursor = mock.MagicMock()
    cursor.fetchone.return_value = None
    cursor.rowcount = 1
    main.upsert_knowledge_node(cursor, "usr_1", "Carmen", "person", "{}")
    main.upsert_knowledge_node(cursor, "usr_1", "Carmen", "place", "{}")
    keys = [c.args[1] for c in cursor.execute.call_args_list if "SELECT id FROM knowledge_nodes" in c.args[0]]
    assert ("usr_1", "Carmen", "person") in keys
    assert ("usr_1", "Carmen", "place") in keys


def test_upsert_race_reresolve_filters_entity_type():
    """The post-INSERT race re-resolve must also key on entity_type."""
    cursor = mock.MagicMock()
    cursor.fetchone.side_effect = [None, {"id": "knode_winner"}]
    cursor.rowcount = 2
    main.upsert_knowledge_node(cursor, "usr_1", "Carmen", "person", "{}")
    selects = [c for c in cursor.execute.call_args_list if "SELECT id FROM knowledge_nodes" in c.args[0]]
    assert len(selects) == 2
    assert all("entity_type = %s" in c.args[0] for c in selects)
    assert all(c.args[1] == ("usr_1", "Carmen", "person") for c in selects)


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
    assert "UNIQUE KEY uq_knodes_user_name (user_id, name, entity_type)" in create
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
    assert not cursor.find("GROUP BY user_id, name, entity_type")
    conn.start_transaction.assert_not_called()


# --------------------------------------------------------------------------- #
# Bug 3 (migration): data-safe merge order + UNIQUE add + plain index drop
# --------------------------------------------------------------------------- #
def test_migration_merges_duplicates_then_adds_unique():
    cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),     # not unique yet
        ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", [("usr_1", "Carmen", "person")]),
        ("SELECT id, mention_count, metadata_json FROM knowledge_nodes", [
            ("knode_old", 2, json.dumps({"role": "Hija"})),
            ("knode_dup1", 3, json.dumps({"phone": "+56911111111"})),
            ("knode_dup2", 1, None),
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

    # Data-safe order: repoint pointers, sum counts + merge metadata, delete dupes, THEN add unique.
    assert i_repoint < i_sum < i_delete < i_unique < i_drop

    # Survivor = earliest created (knode_old); total = 2 + 3 + 1 = 6.
    repoint_params = cursor.executed[i_repoint][1]
    assert repoint_params == ["knode_old", "knode_dup1", "knode_dup2"]
    sum_params = cursor.executed[i_sum][1]
    assert sum_params[0] == 6
    assert sum_params[2] == "knode_old"
    merged = json.loads(sum_params[1])
    assert merged["role"] == "Hija" and merged["phone"] == "+56911111111"
    assert cursor.executed[i_delete][1] == ["knode_dup1", "knode_dup2"]

    # Finding 3: the UNIQUE key and the per-group lookup both cover entity_type.
    assert "(user_id, name, entity_type)" in sqls[i_unique]
    group_sel = cursor.find("SELECT id, mention_count, metadata_json FROM knowledge_nodes")[0]
    assert "entity_type = %s" in group_sel[0]
    assert group_sel[1] == ("usr_1", "Carmen", "person")

    conn.start_transaction.assert_called_once()
    conn.commit.assert_called_once()
    conn.rollback.assert_not_called()


def test_migration_no_duplicates_still_adds_unique():
    """With no duplicate groups the merge is a no-op but the UNIQUE key is still
    added (and the redundant plain index dropped)."""
    cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
        ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", []),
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
            ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", [("usr_1", "Carmen", "person")]),
            ("SELECT id, mention_count, metadata_json FROM knowledge_nodes", [("knode_old", 2, "{}"), ("knode_dup1", 3, "{}")]),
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
        ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", []),
        ("INDEX_NAME = 'idx_knodes_user_name'", [(0,)]),
    ])
    conn = _conn_with(cursor)

    main._migrate_knowledge_nodes_unique(conn, cursor)

    assert cursor.find("ADD UNIQUE KEY uq_knodes_user_name")
    assert not cursor.find("DROP INDEX idx_knodes_user_name")


# --------------------------------------------------------------------------- #
# Hardening finding 1: dedup must UNION dupe metadata_json into the survivor
# --------------------------------------------------------------------------- #
def test_migration_merges_dupe_metadata_into_survivor_before_delete():
    """The dedup must merge EVERY duplicate's metadata_json into the survivor
    BEFORE deleting it -- no enrichment field may be lost. Reverting to a
    mention_count-only update (dropping metadata) goes red."""
    survivor_meta = json.dumps({"role": "Hija", "notes": "Llama los domingos"})
    dup1_meta = json.dumps({"phone": "+56911111111", "closeness_score": 0.8})
    dup2_meta = json.dumps({"role": "Hija mayor", "extra": "vive cerca"})
    cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
        ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", [("usr_1", "Carmen", "person")]),
        ("SELECT id, mention_count, metadata_json FROM knowledge_nodes", [
            ("knode_old", 2, survivor_meta), ("knode_dup1", 3, dup1_meta), ("knode_dup2", 1, dup2_meta),
        ]),
        ("INDEX_NAME = 'idx_knodes_user_name'", [(0,)]),
    ])
    conn = _conn_with(cursor)

    main._migrate_knowledge_nodes_unique(conn, cursor)

    meta_updates = cursor.find("UPDATE knowledge_nodes SET mention_count = %s, metadata_json = %s")
    assert meta_updates, "survivor metadata_json must be written (merged), not discarded"
    sqls = cursor.sqls()
    i_meta = sqls.index(meta_updates[0][0])
    i_delete = next(i for i, s in enumerate(sqls) if "DELETE FROM knowledge_nodes" in s)
    assert i_meta < i_delete, "metadata must be merged BEFORE the dupes are deleted"

    params = meta_updates[0][1]
    assert params[0] == 6 and params[2] == "knode_old"
    merged = json.loads(params[1])
    # Union of every key across survivor + dupes is preserved.
    for key in ("role", "notes", "phone", "closeness_score", "extra"):
        assert key in merged, f"enrichment field {key!r} was dropped by the dedup"
    assert merged["notes"] == "Llama los domingos"
    assert merged["phone"] == "+56911111111"
    assert merged["closeness_score"] == 0.8
    assert merged["extra"] == "vive cerca"
    # Survivor wins a conflicting scalar (deterministic).
    assert merged["role"] == "Hija"


def test_merge_metadata_json_unions_nested_and_lists():
    """The merge helper is lossless: deep-merges dicts, unions lists, fills empty
    base values, and keeps the survivor's value on a scalar conflict."""
    base = json.dumps({"a": 1, "nested": {"x": 1}, "tags": ["t1"], "empty": ""})
    extra = json.dumps({"b": 2, "nested": {"y": 2}, "tags": ["t2", "t1"], "empty": "filled", "a": 9})
    merged = json.loads(main._merge_metadata_json(base, extra))
    assert merged["a"] == 1                       # survivor wins scalar conflict
    assert merged["b"] == 2                       # dupe-only field preserved
    assert merged["nested"] == {"x": 1, "y": 2}   # deep union, no nested field lost
    assert merged["tags"] == ["t1", "t2"]         # list union, dedup
    assert merged["empty"] == "filled"            # empty base filled from dupe


def test_merge_metadata_json_handles_null_and_invalid():
    assert main._merge_metadata_json(None, None) is None
    assert json.loads(main._merge_metadata_json(None, '{"k": 1}')) == {"k": 1}
    assert json.loads(main._merge_metadata_json('{"k": 1}', None)) == {"k": 1}
    # Invalid JSON on one side must not crash nor drop the other side's data.
    assert json.loads(main._merge_metadata_json('not-json', '{"k": 2}')) == {"k": 2}


# --------------------------------------------------------------------------- #
# Hardening finding 2: a migration failure is LOUD + fatal/retried, never swallowed
# --------------------------------------------------------------------------- #
def _failing_merge_cursor():
    return RoutingCursor(
        routes=[
            ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
            ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", [("usr_1", "Carmen", "person")]),
            ("SELECT id, mention_count, metadata_json FROM knowledge_nodes", [("knode_old", 2, "{}"), ("knode_dup1", 3, "{}")]),
        ],
        fail_on="DELETE FROM knowledge_nodes",
    )


def test_migration_failure_is_fatal_not_swallowed(monkeypatch, caplog):
    """Through the startup path (ensure_schema_migrations), a dedup failure must
    RAISE so the app never runs without the UNIQUE race guard, and must be logged
    at ERROR. Reverting to a bare swallowed print goes red on both counts."""
    cursor = RoutingCursor(
        routes=[
            ("COLUMN_NAME = 'linked_conversation_ids'", [(1,)]),
            ("COLUMN_NAME = 'interest_tags'", [(1,)]),
            ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
            ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", [("usr_1", "Carmen", "person")]),
            ("SELECT id, mention_count, metadata_json FROM knowledge_nodes", [("knode_old", 2, "{}"), ("knode_dup1", 3, "{}")]),
            ("COLUMN_NAME = 'google_id'", [(1,)]),
        ],
        fail_on="DELETE FROM knowledge_nodes",
    )
    _install(monkeypatch, cursor)
    monkeypatch.setattr(main.time, "sleep", lambda *_: None)

    with caplog.at_level(logging.ERROR):
        with pytest.raises(RuntimeError):
            main.ensure_schema_migrations()

    assert any(r.levelno == logging.ERROR for r in caplog.records), "failure must be logged at ERROR, not printed"


def test_guard_raises_after_bounded_retries(monkeypatch, caplog):
    """The guard retries a BOUNDED number of times, logging ERROR each attempt,
    then raises (fatal) -- never an silent give-up nor an infinite loop."""
    conn = _conn_with(_failing_merge_cursor())
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    monkeypatch.setattr(main.time, "sleep", lambda *_: None)

    with caplog.at_level(logging.ERROR):
        with pytest.raises(RuntimeError):
            main._ensure_knowledge_nodes_unique_guard(max_attempts=3, retry_delay=0)

    errors = [r for r in caplog.records if r.levelno == logging.ERROR]
    assert len(errors) == 3  # one ERROR per bounded attempt


def test_guard_retries_then_succeeds(monkeypatch, caplog):
    """A transient failure is retried and then succeeds without raising; the
    UNIQUE guard ends up applied and the failure was logged at ERROR."""
    ok_cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
        ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", []),
        ("INDEX_NAME = 'idx_knodes_user_name'", [(0,)]),
    ])
    conns = [_conn_with(_failing_merge_cursor()), _conn_with(ok_cursor)]
    monkeypatch.setattr(main, "get_db_connection", lambda: conns.pop(0))
    monkeypatch.setattr(main.time, "sleep", lambda *_: None)

    with caplog.at_level(logging.ERROR):
        main._ensure_knowledge_nodes_unique_guard(max_attempts=3, retry_delay=0)

    assert ok_cursor.find("ADD UNIQUE KEY uq_knodes_user_name (user_id, name, entity_type)")
    assert any(r.levelno == logging.ERROR for r in caplog.records)
    assert len(conns) == 0  # exactly two attempts: one fail, one success


# --------------------------------------------------------------------------- #
# Hardening finding 3: migration GROUP BY + UNIQUE key cover entity_type
# --------------------------------------------------------------------------- #
def test_migration_groups_and_keys_by_entity_type():
    """Both the dedup GROUP BY and the ADD UNIQUE KEY must include entity_type so
    distinct entities (person vs place with the same name) never collapse."""
    cursor = RoutingCursor(routes=[
        ("INDEX_NAME = 'uq_knodes_user_name'", [(0,)]),
        ("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1", []),
        ("INDEX_NAME = 'idx_knodes_user_name'", [(0,)]),
    ])
    conn = _conn_with(cursor)

    main._migrate_knowledge_nodes_unique(conn, cursor)

    assert cursor.find("GROUP BY user_id, name, entity_type HAVING COUNT(*) > 1")
    alter = cursor.find("ADD UNIQUE KEY uq_knodes_user_name")[0][0]
    assert "(user_id, name, entity_type)" in alter
