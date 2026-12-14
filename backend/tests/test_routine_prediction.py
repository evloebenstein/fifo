"""Issue #25 unidad 1 (ADR-0058): ventana esperada de rutina, historial de
ocurrencias y error de predicción. Prueba de verdad `RoutinePredictionTest`.

ANTES de esta unidad, el bloque 8 de `analyze_and_consolidate_conversation` no
predicia nada: buscaba literales de queja en el texto y, si la rutina había sido
mencionada, sumaba 0.03 a `confidence_score`. El punto premiaba HABLAR del habito,
no tenerlo. Aquí se prueba el camino nuevo: de la rutina se deriva una ventana
esperada PURA (la referencia horaria entra como argumento; no se lee el reloj), cada
ocurrencia declarada entra a `routine_observations` y, al cerrar la ventana, se emite
un hecho distinguible: compliance / shift / miss / no_evidence.

Cada garantia de este archivo MUEDE: la tabla de mutaciones del reporte de issue #25
relaciona guard eliminado -> prueba que queda roja. La BD siempre esta simulada: sin
MySQL vivo, sin red, sin .env. `main.call_ai_engine` se parchea en los tests que tocan
el endpoint, así que la suite cuesta cero tokens.
"""
import datetime as dt
import inspect
import os
import re
from unittest import mock

import pytest

import main
from test_enrichment_sql import _install


# --------------------------------------------------------------------------- #
# Reloj y datos de prueba: valores concretos, nada de now() real
# --------------------------------------------------------------------------- #
REF = dt.datetime(2026, 12, 14, 20, 0)      # lunes 14, 20:00 (ventana de hoy cerrada)
SAT = dt.datetime(2026, 12, 12, 20, 0)      # sábado
SUN = dt.datetime(2026, 12, 13, 20, 0)      # domingo
OPEN_NOW = dt.datetime(2026, 12, 14, 8, 0)  # lunes 14, ventana de hoy aun abierta
D10 = dt.datetime(2026, 12, 10, 8, 0)       # dentro del lookback de 5 días


def pill(**overrides):
    """Rutina de pastilla a las 08:30, diaria, creada el 1 de noviembre."""
    row = {
        "id": "rtn_pill",
        "user_id": "usr_1",
        "routine_name": "Pastilla de la presion",
        "category": "medication",
        "time_anchor": "morning",
        "typical_time_str": "08:30",
        "frequency_rule": "daily",
        "confidence_score": 0.8,
        "last_observed_at": dt.datetime(2026, 12, 1, 8, 30),
        "created_at": dt.datetime(2026, 11, 1, 9, 0),
        "is_active": 1,
    }
    row.update(overrides)
    return row


# --------------------------------------------------------------------------- #
# Harness: mini-almacena que APLICA contratos, no un eco de SQL
# --------------------------------------------------------------------------- #
class RoutineStoreCursor:
    """Simula `user_daily_routines`, `routine_observations` y `routine_anomalies`.

    Hace cumplir lo que sostiene la unidad 1:
      * toda lectura/escritura de historial y de rutinas exige filtro de dueño
        (`user_id = %s`); si produccion lo quita, esto explota.
      * `routine_observations` aplica UNIQUE (routine_id, source_conversation_id)
        colapsando la fila, que es lo que hace el ON DUPLICATE de produccion.
      * `routine_anomalies` aplica UNIQUE (routine_id, fact_kind, expected_start_at)
        y EXPLOTA si le llegan filas sin ventana esperada: eso es exactamente lo que
        garantiza `insert_routine_anomaly`.
      * los UPDATE de confianza y de `last_observed_at` se aplican a la fila sembrada:
        "la confianza cambio" es una asercion de estado, no de texto SQL.
    Lo que no conoce se registra y devuelve filas vacias (como `ConsolidationCursor`
    de issue #22) para poder manejar el endpoint de consolidacion completo.
    """

    def __init__(self, routines=None, observations=None, anomalies=None):
        self.routines = {r["id"]: dict(r) for r in (routines or [])}
        self.observations = list(observations or [])
        self.anomalies = list(anomalies or [])
        self.executed = []
        self._rows = []
        self.rowcount = 1
        self.closed = False
        self.inserted_anomalies = []
        self.inserted_observations = []

    @staticmethod
    def _flat(sql):
        return " ".join((sql or "").split())

    def execute(self, sql, params=None):
        flat = self._flat(sql)
        params = list(params or [])
        self.executed.append((sql, params))
        self.rowcount = 1

        if "FROM user_daily_routines WHERE user_id = %s AND is_active = 1" in flat:
            self._rows = [dict(r) for r in self.routines.values() if r.get("user_id") == params[0]]
            return len(self._rows)

        if "FROM users WHERE id = %s" in flat:
            self._rows = [{"id": "usr_1", "full_name": "Lucia", "estimated_age": 78}]
            return 1

        if flat.startswith("SELECT observed_at FROM routine_observations"):
            if "user_id = %s" not in flat:
                raise AssertionError("la lectura del historial debe filtrar por dueño")
            routine_id, user_id = params[0], params[1]
            rows = [o for o in self.observations
                    if o["routine_id"] == routine_id and o["user_id"] == user_id]
            if len(params) > 2:
                rows = [o for o in rows if o["observed_at"] >= params[2]]
            self._rows = sorted(rows, key=lambda o: o["observed_at"])
            return len(self._rows)

        if "INSERT INTO routine_observations" in flat:
            return self._insert_observation(params)

        if "INSERT INTO routine_anomalies" in flat:
            return self._insert_anomaly(params)

        if flat.startswith("UPDATE user_daily_routines SET confidence_score"):
            if "user_id = %s" not in flat:
                raise AssertionError("el UPDATE de confianza debe filtrar por dueño")
            conf, routine_id, user_id = params
            row = self.routines.get(routine_id)
            if row is None or row.get("user_id") != user_id:
                self.rowcount = 0
                return 0
            row["confidence_score"] = conf
            return 1

        if flat.startswith("UPDATE user_daily_routines SET last_observed_at"):
            if "user_id = %s" not in flat:
                raise AssertionError("el UPDATE de last_observed_at debe filtrar por dueño")
            moment, routine_id, user_id = params
            row = self.routines.get(routine_id)
            if row is None or row.get("user_id") != user_id:
                self.rowcount = 0
                return 0
            row["last_observed_at"] = moment
            return 1

        self._rows = []
        return 0

    def _insert_observation(self, params):
        (row_id, user_id, routine_id, observed_at, conv_id, evidence, fact_kind,
         window_start, window_end, overflow, impediment) = params
        for existing in self.observations:
            if conv_id is not None and (existing["routine_id"], existing.get("source_conversation_id")) \
                    == (routine_id, conv_id):
                self.rowcount = 0            # ON DUPLICATE KEY UPDATE id = id
                return 0
        row = {
            "id": row_id, "user_id": user_id, "routine_id": routine_id,
            "observed_at": observed_at, "source_conversation_id": conv_id,
            "evidence": evidence, "fact_kind": fact_kind,
            "expected_window_start": window_start, "expected_window_end": window_end,
            "overflow_minutes": overflow, "declared_impediment": impediment,
        }
        self.observations.append(row)
        self.inserted_observations.append(row)
        self._rows = []
        return 1

    def _insert_anomaly(self, params):
        (anom_id, user_id, routine_id, description, severity, fact_kind,
         expected_start, expected_end, cycle_start, cycle_end, observed_at,
         overflow, streak) = params
        if expected_start is None or expected_end is None:
            raise AssertionError(
                "insert_routine_anomaly debe rechazar un hecho sin ventana esperada: "
                "una anomalía sin expectativa no es refutable"
            )
        key = (routine_id, fact_kind, expected_start)
        for existing in self.anomalies:
            if (existing["routine_id"], existing["fact_kind"], existing["expected_start_at"]) == key:
                existing["severity"] = severity          # ON DUPLICATE KEY UPDATE
                existing["omission_streak"] = streak
                self.rowcount = 2
                return 1
        row = {
            "id": anom_id, "user_id": user_id, "routine_id": routine_id,
            "anomaly_description": description, "severity": severity,
            "fact_kind": fact_kind, "expected_start_at": expected_start,
            "expected_end_at": expected_end, "expected_cycle_start_at": cycle_start,
            "expected_cycle_end_at": cycle_end, "observed_at": observed_at,
            "overflow_minutes": overflow, "omission_streak": streak,
        }
        self.anomalies.append(row)
        self.inserted_anomalies.append(row)
        return 1

    def fetchall(self):
        return list(self._rows)

    def fetchone(self):
        return self._rows[0] if self._rows else None

    def close(self):
        self.closed = True

    # -- accesores de asercion --------------------------------------------- #
    def find(self, substring):
        flat_key = self._flat(substring)
        return [(s, p) for s, p in self.executed if flat_key in self._flat(s)]

    def confidence_of(self, routine_id):
        return self.routines[routine_id]["confidence_score"]

    def observations_of(self, routine_id):
        return [o for o in self.observations if o["routine_id"] == routine_id]


def store_cursor(routines=None, **kwargs):
    return RoutineStoreCursor(routines=routines if routines is not None else [pill()], **kwargs)


# --------------------------------------------------------------------------- #
# Contrato de DDL: un solo CREATE, schema y migracion coincidentes
# --------------------------------------------------------------------------- #
def ddl_contract(text):
    """Conjunto de (columna, tipo) y nombres de indice/constraint de un CREATE."""
    body = text.split("CREATE TABLE IF NOT EXISTS", 1)[1]
    body = body[body.index("(") + 1:]
    body = body.rsplit(") ENGINE", 1)[0] if ") ENGINE" in body else body
    depth, chunk, chunks = 0, [], []
    for char in body:
        if char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
        if char == "," and depth == 0:
            chunks.append("".join(chunk))
            chunk = []
        else:
            chunk.append(char)
    chunks.append("".join(chunk))
    contract = set()
    for line in chunks:
        tokens = [t for t in re.split(r"\s+", line.strip()) if t]
        if not tokens:
            continue
        head = tokens[0].upper()
        if head in ("CONSTRAINT", "UNIQUE", "INDEX", "KEY", "PRIMARY"):
            contract.add(("key", tokens[1].lower()))
        else:
            contract.add(("col", tokens[0].lower(), " ".join(t.lower() for t in tokens[1:3])))
    return frozenset(contract)


def schema_sql():
    path = os.path.join(os.path.dirname(main.__file__), os.pardir, "init", "01_schema.sql")
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def main_source():
    with open(main.__file__, encoding="utf-8") as handle:
        return handle.read()


def run_migration(monkeypatch):
    """Ejecuta `ensure_schema_migrations` sobre un cursor que graba lo ejecutado."""
    statements = []

    class MigratingCursor:
        def __init__(self):
            self._rows = []
            self.closed = False

        def execute(self, sql, params=None):
            statements.append(" ".join((sql or "").split()))
            self._rows = [(0,)] if "information_schema" in statements[-1] else []
            return 1

        def fetchone(self):
            return self._rows[0] if self._rows else None

        def fetchall(self):
            return list(self._rows)

        def close(self):
            self.closed = True

    cursor = MigratingCursor()
    conn = mock.MagicMock()
    conn.cursor.return_value = cursor
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    monkeypatch.setattr(main, "_ensure_knowledge_nodes_unique_guard", lambda *a, **k: None)
    monkeypatch.setattr(main, "_ensure_knowledge_edges_unique_guard", lambda *a, **k: None)
    monkeypatch.setattr(main, "_ensure_knowledge_node_canonical_guard", lambda *a, **k: None)
    main.ensure_schema_migrations()
    return statements


AI_EMPTY = {
    "contacts_insights": [], "synthesized_bio": "", "extracted_topics": [],
    "named_entities": [], "interest_tags": [], "memories_to_add": [],
    "taste_stories_to_add": [], "reminders_to_add": [],
}


def run_consolidation(monkeypatch, cursor, *, text="Hablamos del jardin toda la tarde",
                      now=REF, user_id="usr_1", llm_calls=None):
    """Sube una conversación de un turno al endpoint de consolidacion.

    `ai_connect_dots_and_synthesize` se sustituye (no hace falta un modelo para
    probar rutinas) y `call_ai_engine` se parchea para CONTAR: cualquier llamada
    nueva del camino de sorpresa queda visible en `llm_calls`.
    """
    calls = llm_calls if llm_calls is not None else []
    _install(monkeypatch, cursor)
    monkeypatch.setattr(main, "ai_connect_dots_and_synthesize", lambda **kw: dict(AI_EMPTY))
    monkeypatch.setattr(main, "call_ai_engine", lambda *a, **k: calls.append(1) or None)
    monkeypatch.setattr(main, "_routine_now", lambda: now)
    return main.analyze_and_consolidate_conversation(
        user_id,
        main.ConversationAnalyzeAndConsolidateRequest(turns=[{"role": "user", "text": text}]),
    )


# --------------------------------------------------------------------------- #
# Prueba de verdad 1: predicción, ventana, hechos e historial
# --------------------------------------------------------------------------- #
class RoutinePredictionTest:

    # ---- ventana esperada ------------------------------------------------ #
    def test_typical_time_wins_over_anchor(self):
        assert main.routine_window_for_day(pill(), REF.date()) == (
            dt.datetime(2026, 12, 14, 7, 30),
            dt.datetime(2026, 12, 14, 9, 30),
        ), "typical_time_str + tolerancia, no la franja del ancla"

    def test_anchor_band_used_when_no_typical_time(self):
        assert main.routine_window_for_day(pill(typical_time_str=None), REF.date()) == (
            dt.datetime(2026, 12, 14, 6, 0),
            dt.datetime(2026, 12, 14, 11, 0),
        )

    def test_unparseable_typical_time_degrades_to_anchor(self):
        assert main.routine_window_for_day(pill(typical_time_str="temprano"), REF.date()) \
            == main.routine_window_for_day(pill(typical_time_str=None), REF.date())

    def test_night_anchor_window_wraps_midnight(self):
        row = pill(typical_time_str=None, time_anchor="night")
        start, end = main.routine_window_for_day(row, dt.date(2026, 12, 14))
        assert (start, end) == (dt.datetime(2026, 12, 14, 22, 0), dt.datetime(2026, 12, 15, 6, 0))
        assert end > start, "envolver medianoche debe conservar end > start"

    def test_observation_after_midnight_belongs_to_previous_window(self):
        row = pill(typical_time_str=None, time_anchor="night")
        window = main.routine_window_containing(row, dt.datetime(2026, 12, 15, 1, 30))
        assert window is not None and window[0] == dt.datetime(2026, 12, 14, 22, 0)

    def test_typical_time_late_night_wraps_too(self):
        assert main.routine_window_for_day(pill(typical_time_str="23:30"), dt.date(2026, 12, 14)) == (
            dt.datetime(2026, 12, 14, 22, 30),
            dt.datetime(2026, 12, 15, 0, 30),
        )

    def test_weekdays_rule_skips_weekend(self):
        row = pill(frequency_rule="weekdays")
        assert main.routine_is_expected_on(row, SAT.date(), frequency_rule="weekdays") is False
        assert main.routine_is_expected_on(row, SUN.date(), frequency_rule="weekdays") is False
        assert main.routine_is_expected_on(row, REF.date(), frequency_rule="weekdays") is True
        windows = main.routine_closed_windows(row, REF, lookback_days=13, frequency_rule="weekdays")
        assert windows and all(w[0].weekday() < 5 for w in windows), windows

    def test_weekly_rule_targets_exactly_one_weekday(self):
        row = pill(frequency_rule="weekly")
        weekday = main.routine_weekly_weekday(row, [dt.datetime(2026, 12, 5, 8, 30)], REF)
        assert weekday == 5, "la primera ocurrencia fue sábado"
        windows = main.routine_closed_windows(row, REF, lookback_days=20,
                                              weekly_weekday=weekday, frequency_rule="weekly")
        assert len(windows) == 3, f"tres semanas en 20 días: {[w[0].date() for w in windows]}"
        assert {w[0].weekday() for w in windows} == {5}

    def test_weekly_weekday_is_pinned_to_the_first_observation(self):
        """Si el día objetivo se moviera con cada ocurrencia, las ventanas históricas
        se reescribirian y la tasa de cumplimiento cambiaria retroactivamente."""
        row = pill(frequency_rule="weekly")
        early = main.routine_weekly_weekday(row, [dt.datetime(2026, 12, 5, 8, 0)], REF)
        later = main.routine_weekly_weekday(
            row, [dt.datetime(2026, 12, 5, 8, 0), dt.datetime(2026, 12, 14, 8, 0)], REF)
        assert early == later == 5

    def test_after_meals_degrades_to_fixed_meal_band(self):
        """HUECO CONOCIDO (ADR-0058): no hay comida registrada, la franja es fija."""
        row = pill(typical_time_str=None, frequency_rule="after_meals", time_anchor="noon")
        assert main.routine_window_for_day(row, REF.date()) == (
            dt.datetime(2026, 12, 14, 13, 0),
            dt.datetime(2026, 12, 14, 16, 30),
        )

    def test_unknown_frequency_rule_is_treated_as_daily(self):
        """Una regla que Fifo no entiende sigue siendo una rutina declarada."""
        assert main.routine_frequency_rule(pill(frequency_rule="cada vez que puedo")) == "daily"

    def test_time_of_day_parsing_variants(self):
        for text, (h, m) in {"08:30": (8, 30), "8.30": (8, 30), "0830": (8, 30),
                             "8 pm": (20, 0), "23:30 hrs": (23, 30), "12 am": (0, 0)}.items():
            assert main.routine_time_of_day(text) == dt.timedelta(hours=h, minutes=m), text
        assert main.routine_time_of_day("temprano") is None
        assert main.routine_time_of_day(None) is None
        assert main.routine_time_of_day("99:99") is None

    def test_window_math_reads_no_clock(self):
        """La ventana es pura: la referencia entra como argumento (brief, punto 1)."""
        for fn in (main.routine_window_for_day, main.routine_closed_windows,
                   main.routine_window_containing, main.routine_window_fact,
                   main.evaluate_routine_prediction, main.routine_confidence_from_facts,
                   main.routine_is_expected_on, main.routine_miss_is_admissible,
                   main.routine_expectation_exists_for, main.routine_mention_keywords,
                   main.routine_weekly_weekday):
            source = inspect.getsource(fn)
            assert "_routine_now()" not in source, f"{fn.__name__} lee el reloj"
            assert not re.search(r"datetime\.(datetime\.)?now\s*\(", source), \
                f"{fn.__name__} lee el reloj"
        assert "_routine_now()" in inspect.getsource(main.evaluate_routine_surprise) or \
            "_routine_now" in inspect.getsource(main.analyze_and_consolidate_conversation), \
            "el único lector del reloj debe ser la costura, llamada desde el borde"

    # ---- hechos al cerrar la ventana ------------------------------------- #
    def facts(self, observations, row=None, reference=REF, lookback=5):
        return main.evaluate_routine_prediction(
            row or pill(), observations, reference_time=reference, lookback_days=lookback)

    def test_compliance_inside_window(self):
        fact = next(f for f in self.facts([dt.datetime(2026, 12, 12, 8, 45)])
                    if f["window_start"].day == 12)
        assert fact["kind"] == "compliance"
        assert fact["observed_at"] == dt.datetime(2026, 12, 12, 8, 45)
        assert fact["overflow_minutes"] == 0

    def test_shift_outside_window_but_inside_cycle(self):
        fact = next(f for f in self.facts([dt.datetime(2026, 12, 11, 15, 0)])
                    if f["window_start"].day == 11)
        assert fact["kind"] == "shift"
        assert fact["overflow_minutes"] == 330, "de 09:30 a 15:00"

    def test_miss_when_window_closed_without_evidence(self):
        fact = next(f for f in self.facts([D10]) if f["window_start"].day == 13)
        assert fact["kind"] == "miss"
        assert fact["observed_at"] is None
        assert fact["reason"] == "window_closed_without_evidence"

    def test_compliance_shift_and_miss_are_three_distinct_facts(self):
        by_day = {f["window_start"].day: f["kind"] for f in self.facts([
            dt.datetime(2026, 12, 12, 8, 45),     # compliance
            dt.datetime(2026, 12, 11, 15, 0),     # shift
        ])}
        assert (by_day[11], by_day[12], by_day[13]) == ("shift", "compliance", "miss")

    def test_open_window_emits_no_fact(self):
        assert all(f["window_start"].day != 14 for f in self.facts([], reference=OPEN_NOW)), \
            "una ventana abierta no puede producir omisión"

    def test_window_close_boundary_is_inclusive(self):
        assert all(f["window_start"].day != 14
                   for f in self.facts([], reference=dt.datetime(2026, 12, 14, 9, 29)))
        assert 14 in {f["window_start"].day for f in self.facts([], reference=dt.datetime(2026, 12, 14, 9, 30))}

    def test_cold_start_never_emits_a_false_miss(self):
        """Requisito duro del brief: sin historial el hecho es 'no_evidence'."""
        facts = self.facts([])
        assert facts, "el lookback debe producir ventanas evaluadas"
        assert {f["kind"] for f in facts} == {"no_evidence"}, facts
        assert all(f["reason"] == "cold_start_no_history" for f in facts)
        assert main.routine_confidence_from_facts(facts) is None

    def test_cold_start_miss_only_after_the_first_evidence(self):
        by_day = {f["window_start"].day: f["kind"] for f in self.facts([dt.datetime(2026, 12, 11, 8, 20)])}
        assert by_day[9] == "no_evidence" and by_day[10] == "no_evidence"
        assert by_day[12] == "miss" and by_day[13] == "miss"

    def test_miss_guard_requires_prior_evidence(self):
        """El guard de arranque en frío, llamado directamente (es LA barrera)."""
        window = (dt.datetime(2026, 12, 12, 7, 30), dt.datetime(2026, 12, 12, 9, 30))
        assert main.routine_miss_is_admissible(pill(), window, first_observed_at=None) == \
            (False, "cold_start_no_history")
        assert main.routine_miss_is_admissible(
            pill(), window, first_observed_at=dt.datetime(2026, 12, 12, 10, 0))[0] is False, \
            "la primera evidencia es posterior al cierre: no hay racha que afirmar"
        assert main.routine_miss_is_admissible(
            pill(), window, first_observed_at=dt.datetime(2026, 12, 1, 8, 0)) == (True, "")

    def test_expectation_requires_the_routine_to_predate_the_window(self):
        window = (dt.datetime(2026, 12, 12, 7, 30), dt.datetime(2026, 12, 12, 9, 30))
        assert main.routine_expectation_exists_for(
            pill(created_at=dt.datetime(2026, 12, 12, 8, 0)), window) is False
        assert main.routine_expectation_exists_for(
            pill(created_at=dt.datetime(2026, 12, 1, 8, 0)), window) is True
        assert main.routine_expectation_exists_for(pill(created_at=None), window) is True

    def test_window_before_the_routine_was_declared_is_not_a_miss(self):
        row = pill(created_at=dt.datetime(2026, 12, 12, 10, 0))
        by_day = {f["window_start"].day: f["kind"] for f in
                  self.facts([dt.datetime(2026, 12, 12, 11, 0), dt.datetime(2026, 12, 13, 8, 0)], row=row)}
        assert by_day[12] == "no_evidence", "la rutina nacio despues de abrir la ventana"
        assert by_day[13] == "compliance"

    def test_evidence_in_another_cycle_is_absence_not_shift(self):
        """Fuera del ciclo no hay desplazamiento: la ausencia de evidencia no es evidencia."""
        row = pill(frequency_rule="weekly")
        facts = main.evaluate_routine_prediction(
            row, [dt.datetime(2026, 12, 5, 8, 30), dt.datetime(2026, 12, 14, 8, 30)],
            reference_time=REF, lookback_days=13)
        kinds = {f["window_start"].date().isoformat(): f["kind"] for f in facts}
        assert kinds["2026-12-05"] == "compliance"
        assert kinds["2026-12-12"] == "miss", f"la observacion del 14 es de otro ciclo: {kinds}"

    def test_omission_streak_grows_and_resets(self):
        by_day = {f["window_start"].day: f for f in
                  self.facts([D10, dt.datetime(2026, 12, 11, 15, 0)])}
        assert by_day[10]["omission_streak"] == 0        # compliance
        assert by_day[11]["omission_streak"] == 0        # shift: corta la racha
        assert by_day[12]["omission_streak"] == 1
        assert by_day[13]["omission_streak"] == 2
        assert by_day[14]["omission_streak"] == 3

    def test_lookback_is_bounded(self):
        kinds = {f["window_start"].day for f in self.facts([D10], lookback=2)}
        assert kinds == {12, 13, 14}, kinds

    # ---- historial de observaciones -------------------------------------- #
    def test_mention_records_one_observation_with_its_expectation(self, monkeypatch):
        cursor = store_cursor()
        _install(monkeypatch, cursor)
        main.record_routine_observation(
            cursor, user_id="usr_1", routine=pill(),
            observed_at=dt.datetime(2026, 12, 14, 8, 20),
            window=(dt.datetime(2026, 12, 14, 7, 30), dt.datetime(2026, 12, 14, 9, 30)),
            conversation_id="srv_conv_x",
        )
        rows = cursor.observations_of("rtn_pill")
        assert len(rows) == 1
        assert rows[0]["fact_kind"] == "compliance"
        assert rows[0]["observed_at"] == dt.datetime(2026, 12, 14, 8, 20)
        assert rows[0]["expected_window_start"] == dt.datetime(2026, 12, 14, 7, 30)
        assert rows[0]["user_id"] == "usr_1"

    def test_observation_outside_the_window_is_stored_as_shift(self, monkeypatch):
        cursor = store_cursor()
        _install(monkeypatch, cursor)
        main.record_routine_observation(
            cursor, user_id="usr_1", routine=pill(),
            observed_at=dt.datetime(2026, 12, 14, 15, 0),
            window=(dt.datetime(2026, 12, 14, 7, 30), dt.datetime(2026, 12, 14, 9, 30)),
            conversation_id="srv_conv_y",
        )
        row = cursor.observations_of("rtn_pill")[0]
        assert row["fact_kind"] == "shift"
        assert row["overflow_minutes"] == 330

    def test_one_observation_per_cycle_no_matter_the_mentions(self, monkeypatch):
        """Guard contra volver a premiar hablar: 5 uploads el mismo día = 1 ocurrencia."""
        cursor = store_cursor()
        _install(monkeypatch, cursor)
        window = (dt.datetime(2026, 12, 14, 7, 30), dt.datetime(2026, 12, 14, 9, 30))
        seen = []
        for i in range(5):
            out = main.record_routine_observation(
                cursor, user_id="usr_1", routine=pill(),
                observed_at=dt.datetime(2026, 12, 14, 8, 10 + i),
                window=window, cycle=(dt.datetime(2026, 12, 14, 0, 0), dt.datetime(2026, 12, 15, 0, 0)),
                existing_observations=seen, conversation_id=f"srv_conv_{i}",
            )
            if out:
                seen.append(dt.datetime(2026, 12, 14, 8, 10 + i))
        assert len(cursor.observations_of("rtn_pill")) == 1

    def test_observation_needs_owner_routine_and_moment(self, monkeypatch):
        cursor = store_cursor()
        _install(monkeypatch, cursor)
        assert main.record_routine_observation(
            cursor, user_id="", routine=pill(), observed_at=OPEN_NOW) is None
        assert main.record_routine_observation(
            cursor, user_id="usr_1", routine={}, observed_at=OPEN_NOW) is None
        assert main.record_routine_observation(
            cursor, user_id="usr_1", routine=pill(), observed_at=None) is None
        assert cursor.find("INSERT INTO routine_observations") == []

    def test_history_is_read_owner_scoped(self, monkeypatch):
        cursor = store_cursor(observations=[
            {"id": "robs_1", "user_id": "usr_1", "routine_id": "rtn_pill",
             "observed_at": dt.datetime(2026, 12, 12, 8, 0), "source_conversation_id": "c1"},
            {"id": "robs_2", "user_id": "usr_2", "routine_id": "rtn_pill",
             "observed_at": dt.datetime(2026, 12, 13, 8, 0), "source_conversation_id": "c2"},
        ])
        _install(monkeypatch, cursor)
        assert main.load_routine_observations(cursor, "usr_1", "rtn_pill") == \
            [dt.datetime(2026, 12, 12, 8, 0)], "se colo la fila de otra usuaria"

    def test_table_declared_exactly_once_on_each_side(self):
        """El defecto de issue #22: la misma tabla declarada dos veces en Python."""
        assert main_source().count("CREATE TABLE IF NOT EXISTS routine_observations") == 1
        assert schema_sql().count("CREATE TABLE IF NOT EXISTS routine_observations") == 1

    def test_schema_file_and_migration_ddl_agree(self):
        """Schema declarativo vs migracion: divergir significa que una DB nueva y
        una viva tienen columnas distintas (issue #20 corrigio esto para nodos)."""
        block = schema_sql().split("-- 2.13.1", 1)[1]
        assert ddl_contract(main._ROUTINE_OBSERVATIONS_DDL) == ddl_contract(block)

    def test_migration_creates_the_history_table_from_the_shared_constant(self, monkeypatch):
        statements = run_migration(monkeypatch)
        assert statements.count(" ".join(main._ROUTINE_OBSERVATIONS_DDL.split())) == 1, \
            "la migracion debe ejecutar la constante, no un literal paralelo"

    def test_migration_adds_the_expectation_columns(self, monkeypatch):
        joined = " || ".join(run_migration(monkeypatch))
        for column in main._ROUTINE_ANOMALY_COLUMNS:
            assert f"ADD COLUMN {column}" in joined, f"falta la columna de expectativa {column}"
        assert "ADD UNIQUE INDEX uq_anomaly_routine_fact" in joined

    # ---- garantias estructurales ----------------------------------------- #
    def test_surprise_makes_no_llm_or_network_call(self):
        """Coste cero (ADR-0058 seccion 4): la sorpresa es aritmética determinista."""
        for fn in (main.evaluate_routine_prediction, main.routine_window_fact,
                   main.routine_confidence_from_facts, main.evaluate_routine_surprise,
                   main.record_routine_observation, main.insert_routine_anomaly,
                   main.load_routine_observations):
            source = inspect.getsource(fn)
            assert "call_ai_engine" not in source, f"{fn.__name__} invoca el modelo"
            assert "urllib" not in source and "requests." not in source, f"{fn.__name__} sale a la red"

    def test_facts_are_payload_not_sentences(self):
        """AGENTS.md: los sensores emiten hechos, no frases para locutar."""
        for fact in self.facts([dt.datetime(2026, 12, 11, 15, 0)]):
            assert fact["kind"] in ("compliance", "shift", "miss", "no_evidence")
            assert "spoken_feedback" not in fact
            assert not hasattr(main, "routine_anomaly_sentence")
            assert not hasattr(main, "describe_routine_fact")

    def test_no_second_scheduler_or_context_window(self):
        """La sorpresa corre dentro del request de consolidacion ya existente."""
        source = main_source()
        for banned in ("BackgroundScheduler", "APScheduler", "schedule.", "asyncio.create_task"):
            assert banned not in source, f"{banned}: hay un programador nuevo"

    def test_endpoint_survives_a_broken_routine_path(self, monkeypatch):
        """La consolidacion de la conversación no puede depender de la sorpresa."""
        cursor = store_cursor()

        def boom(sql, params=None):
            if "routine_observations" in (sql or ""):
                raise RuntimeError("Table fifo_db.routine_observations doesn't exist")
            return RoutineStoreCursor.execute(cursor, sql, params)

        monkeypatch.setattr(cursor, "execute", boom)
        _install(monkeypatch, cursor)
        monkeypatch.setattr(main, "ai_connect_dots_and_synthesize", lambda **kw: {
            "contacts_insights": [], "synthesized_bio": "", "extracted_topics": [],
            "named_entities": [], "interest_tags": [], "memories_to_add": [],
            "taste_stories_to_add": [], "reminders_to_add": [],
        })
        monkeypatch.setattr(main, "call_ai_engine", lambda *a, **k: pytest.fail("llamada LLM de mas"))
        monkeypatch.setattr(main, "_routine_now", lambda: REF)

        resp = main.analyze_and_consolidate_conversation(
            "usr_1",
            main.ConversationAnalyzeAndConsolidateRequest(
                turns=[{"role": "user", "text": "Me tome la pastilla tempranito"}]),
        )
        assert resp["status"] == "consolidated"


# alias de colecta: `python_classes` por defecto solo toma nombres que empiezan por
# "Test" y el backend no tiene pytest.ini (anadirlo pertenece a issue #35). El nombre
# exigido por issue #25 es el de la clase; la linea que sigue solo lo hace colectable.
TestRoutinePrediction = RoutinePredictionTest
