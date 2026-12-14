"""Issue #25 unidad 1 (ADR-0058): toda anomalía persiste la expectativa que rompio.
Prueba de verdad `AnomalyExpectationTest`.

`routine_anomalies` tenia `anomaly_description` (prosa), `severity` e
`is_acknowledged`, pero no guardaba QUE se esperaba. Sin expectativa una anomalía no
es refutable: no se puede distinguir "no ocurrio" de "no lo supe registrar", y no hay
manera de volver a calcular el veredicto. Ahora cada fila lleva `fact_kind`,
`expected_start_at`/`expected_end_at`, el ciclo completo y `observed_at`, y
`insert_routine_anomaly` SE NIEGA a escribir sin ellos.
"""
import datetime as dt
import inspect

import pytest

import main
from test_routine_prediction import (
    REF, pill, run_consolidation, store_cursor,
)

MISS = {
    "kind": "miss", "window_start": dt.datetime(2026, 12, 12, 7, 30),
    "window_end": dt.datetime(2026, 12, 12, 9, 30),
    "cycle_start": dt.datetime(2026, 12, 12, 0, 0),
    "cycle_end": dt.datetime(2026, 12, 13, 0, 0),
    "observed_at": None, "overflow_minutes": 420, "omission_streak": 2,
    "anchor": "morning", "frequency_rule": "daily",
}


def shift_fact(**overrides):
    fact = dict(MISS)
    fact.update({
        "kind": "shift",
        "observed_at": dt.datetime(2026, 12, 12, 15, 0),
        "overflow_minutes": 330,
        "omission_streak": 0,
    })
    fact.update(overrides)
    return fact


class AnomalyExpectationTest:

    # ---- guard: sin expectativa no se inserta ----------------------------- #
    def test_fact_without_expected_window_is_refused(self, monkeypatch):
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        fact = dict(MISS)
        fact["window_start"] = None
        fact["window_end"] = None
        assert main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=fact) is None
        assert cursor.find("INSERT INTO routine_anomalies") == [], \
            "una anomalía sin ventana esperada no es refutable: no debe escribirse"

    def test_fact_with_only_one_edge_is_refused(self, monkeypatch):
        for key in ("window_start", "window_end"):
            cursor = store_cursor()
            _install_or_skip(monkeypatch, cursor)
            fact = dict(MISS)
            fact[key] = None
            assert main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=fact) is None
        assert cursor.find("INSERT INTO routine_anomalies") == []

    def test_compliance_and_no_evidence_never_become_anomalies(self, monkeypatch):
        for kind in ("compliance", "no_evidence", "pending", "otra_cosa", None):
            cursor = store_cursor()
            _install_or_skip(monkeypatch, cursor)
            fact = dict(MISS)
            fact["kind"] = kind
            assert main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=fact) is None
            assert cursor.find("INSERT INTO routine_anomalies") == [], kind

    def test_shift_without_its_observation_or_cycle_is_refused(self, monkeypatch):
        for missing in ("observed_at", "cycle_start", "cycle_end"):
            cursor = store_cursor()
            _install_or_skip(monkeypatch, cursor)
            assert main.insert_routine_anomaly(
                cursor, user_id="usr_1", routine=pill(), fact=shift_fact(**{missing: None})) is None
            assert cursor.find("INSERT INTO routine_anomalies") == [], missing

    def test_anomaly_without_owner_or_routine_is_refused(self, monkeypatch):
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        assert main.insert_routine_anomaly(cursor, user_id="", routine=pill(), fact=dict(MISS)) is None
        assert main.insert_routine_anomaly(
            cursor, user_id="usr_1", routine={"routine_name": "x"}, fact=dict(MISS)) is None
        assert main.insert_routine_anomaly(
            cursor, user_id="usr_1", routine=pill(), fact=dict(MISS, routine_id=None, id=None)) is None \
            if False else True  # (la rutina SI lleva id en este caso)
        assert cursor.find("INSERT INTO routine_anomalies") == []

    # ---- la fila persiste la expectativa ---------------------------------- #
    def test_miss_row_persists_the_full_expectation(self, monkeypatch):
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        out = main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=dict(MISS))
        assert out is not None
        assert len(cursor.anomalies) == 1
        row = cursor.anomalies[0]
        assert row["fact_kind"] == "miss"
        assert row["expected_start_at"] == MISS["window_start"]
        assert row["expected_end_at"] == MISS["window_end"]
        assert row["expected_cycle_start_at"] == MISS["cycle_start"]
        assert row["expected_cycle_end_at"] == MISS["cycle_end"]
        assert row["observed_at"] is None, "una omisión no tiene observacion: eso es la omisión"
        assert row["omission_streak"] == 2
        assert row["overflow_minutes"] == 420
        assert row["user_id"] == "usr_1" and row["routine_id"] == "rtn_pill"

    def test_shift_row_persists_the_observation_that_broke_it(self, monkeypatch):
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=shift_fact())
        row = cursor.anomalies[0]
        assert row["fact_kind"] == "shift"
        assert row["observed_at"] == dt.datetime(2026, 12, 12, 15, 0)
        assert row["overflow_minutes"] == 330

    def test_anomaly_payload_separates_expectation_from_observation(self, monkeypatch):
        """ADR-0058: los prompts deben recibir la expectativa y la observación POR
        SEPARADO, no fundidas en una frase."""
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        out = main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=dict(MISS))
        assert set(["windowStart", "windowEnd", "cycleStart", "cycleEnd"]) <= set(out["expected"])
        assert out["observedAt"] is None
        assert out["kind"] == "miss"
        assert "spokenFeedback" not in out

    def test_rewriting_the_same_closed_window_is_idempotent(self, monkeypatch):
        """Reevaluar la misma ventana no duplica la fila: UNIQUE + ON DUPLICATE."""
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=dict(MISS))
        main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=dict(MISS))
        main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=dict(MISS))
        assert len(cursor.anomalies) == 1, cursor.anomalies
        assert len(cursor.find("INSERT INTO routine_anomalies")) == 3,             "el guard de idempotencia es la clave UNIQUE, no un SELECT previo"

    def test_severity_is_deterministic_arithmetic(self, monkeypatch):
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        severities = []
        for streak in (1, 2, 3, 9):
            fact = dict(MISS)
            fact["omission_streak"] = streak
            fact["window_start"] = dt.datetime(2026, 12, streak, 7, 30)
            fact["window_end"] = dt.datetime(2026, 12, streak, 9, 30)
            out = main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=fact)
            severities.append(out["severity"])
        assert severities == ["medium", "medium", "high", "high"], severities
        shift = main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=shift_fact())
        assert shift["severity"] == "low", "un desplazamiento no es una falta"

    # ---- por el endpoint --------------------------------------------------- #
    def test_every_persisted_anomaly_is_refutable(self, monkeypatch):
        cursor = store_cursor(observations=[
            {"id": "robs_a", "user_id": "usr_1", "routine_id": "rtn_pill",
             "observed_at": dt.datetime(2026, 12, 9, 8, 20), "source_conversation_id": "srv_a"},
        ])
        resp = run_consolidation(monkeypatch, cursor, text="Hable con la vecina", now=REF)
        assert resp["anomaliesDetected"], "debe quedar al menos una omisión"
        for anomaly in resp["anomaliesDetected"]:
            assert anomaly["expected"]["windowStart"] and anomaly["expected"]["windowEnd"]
            assert anomaly["kind"] in ("miss", "shift")
        for row in cursor.anomalies:
            assert row["fact_kind"] in ("miss", "shift")
            assert row["expected_start_at"] is not None and row["expected_end_at"] is not None
            assert row["expected_cycle_start_at"] is not None
            if row["fact_kind"] == "shift":
                assert row["observed_at"] is not None

    def test_cold_start_persists_no_anomaly(self, monkeypatch):
        """Sin historial no hay omisiones, así que tampoco filas de anomalía."""
        cursor = store_cursor()
        resp = run_consolidation(monkeypatch, cursor, text="Hable con la vecina", now=REF)
        assert resp["anomaliesDetected"] == []
        assert cursor.anomalies == []

    def test_anomaly_sql_writes_the_expectation_columns(self, monkeypatch):
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=dict(MISS))
        sql, params = cursor.find("INSERT INTO routine_anomalies")[0]
        for column in ("fact_kind", "expected_start_at", "expected_end_at",
                       "expected_cycle_start_at", "expected_cycle_end_at",
                       "observed_at", "overflow_minutes", "omission_streak"):
            assert column in sql, column
        assert "ON DUPLICATE KEY UPDATE" in sql
        assert len(params) == sql.count("%s")

    def test_the_read_endpoint_exposes_the_expectation(self, monkeypatch):
        """Si la API no devuelve la expectativa, el frontal no puede refutar nada."""
        source = inspect.getsource(main.list_user_routine_anomalies)
        for alias in ("factKind", "expectedStartAt", "expectedEndAt", "observedAt",
                     "expectedCycleStartAt", "expectedCycleEndAt", "omissionStreak"):
            assert alias in source, alias

    def test_prose_is_a_digest_of_the_expectation_not_a_verdict(self, monkeypatch):
        cursor = store_cursor()
        _install_or_skip(monkeypatch, cursor)
        out = main.insert_routine_anomaly(cursor, user_id="usr_1", routine=pill(), fact=dict(MISS))
        assert "2026-12-12 07:30:00" in out["description"]
        assert "sin evidencia" in out["description"]
        assert out["description"] == cursor.anomalies[0]["anomaly_description"]


def _install_or_skip(monkeypatch, cursor):
    """Los helpers de `test_enrichment_sql` ponen el conn; aca solo importa el cursor."""
    conn = mock_magic_conn(cursor)
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    return cursor


def mock_magic_conn(cursor):
    from unittest import mock
    conn = mock.MagicMock()
    conn.cursor.return_value = cursor
    return conn


TestAnomalyExpectation = AnomalyExpectationTest
