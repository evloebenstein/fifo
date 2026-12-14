"""Issue #25 unidad 1 (ADR-0058): la confianza es una tasa de cumplimiento que
BAJA por omisión. Prueba de verdad `RoutineConfidenceTest`.

El defecto que se cierra aquí: `confidence_score` subia `+ 0.03` cada vez que la
conversación MENCIONABA la rutina. Como no había nada que comparar, el puntito
mediaba lo hablado, no lo cumplido: una rutina descuidada pero muy nombrada podia
sentarse en 1.0 mientras una cumplida y callada decaia sin evidencia en contra.

Ahora el puntaje sale del historial `routine_observations` a traves de los hechos de
ventana (compliance = 1, shift = 0.5, miss = 0) con un prior (4,1) que reproduce el
DEFAULT 0.8 del schema. Mencionar no mueve nada; omitir baja.
"""
import datetime as dt

import main
from test_routine_prediction import (
    OPEN_NOW, REF, pill, run_consolidation, store_cursor,
)


def facts_of(*kinds):
    return [{"kind": k, "omission_streak": 0, "window_start": None, "window_end": None}
            for k in kinds]


class RoutineConfidenceTest:

    # ---- el punto ya no se mueve por hablar -------------------------------- #
    def test_mentioning_a_routine_does_not_raise_confidence(self, monkeypatch):
        """Mencionar dentro de una ventana ABIERTA no produce hecho evaluable.

        Con la lista de literales fuera y el `+ 0.03` fuera, un upload que nombra la
        rutina deja `confidence_score` intacto: la prueba queda roja en cuanto alguien
        vuelve a premiar la mención.
        """
        cursor = store_cursor()
        run_consolidation(monkeypatch, cursor,
                          text="Me tome la pastilla de la presion justo ahora", now=OPEN_NOW)
        assert cursor.observations_of("rtn_pill"), "la mencion debe quedar en el historial"
        assert cursor.confidence_of("rtn_pill") == 0.8, "mencionar no sube la confianza"
        assert not cursor.find("UPDATE user_daily_routines SET confidence_score")

    def test_confidence_update_carries_no_nudge_arithmetic(self):
        """El `+ 0.03` del bloque 8 no puede seguir vive en ningun camino."""
        import inspect
        for fn in (main.analyze_and_consolidate_conversation, main.evaluate_routine_surprise,
                   main.routine_confidence_from_facts):
            source = inspect.getsource(fn)
            assert not any(op in source for op in ("+ 0.03", "+0.03")), fn.__name__
        assert "SET confidence_score = %s, last_observed_at = CURRENT_TIMESTAMP" not in \
            inspect.getsource(main.analyze_and_consolidate_conversation)

    def test_no_evidence_facts_never_vote(self):
        assert main.routine_confidence_from_facts(facts_of("no_evidence", "no_evidence")) is None
        assert main.routine_confidence_from_facts([]) is None
        assert main.routine_confidence_from_facts(None) is None

    def test_compliance_raises_above_the_prior(self):
        value = main.routine_confidence_from_facts(facts_of("compliance"))
        assert value == 0.83
        assert value > 0.8, "cumplir si sube; mencionar no"

    def test_omission_lowers_below_the_prior(self):
        value = main.routine_confidence_from_facts(facts_of("miss"))
        assert value == 0.67
        assert value < 0.8

    def test_a_miss_always_scores_below_a_compliance(self):
        for n in range(1, 8):
            assert main.routine_confidence_from_facts(facts_of(*(["miss"] * n))) \
                < main.routine_confidence_from_facts(facts_of(*(["compliance"] * n)))

    def test_more_compliance_monotonically_raises(self):
        values = [main.routine_confidence_from_facts(facts_of(*(["compliance"] * n)))
                  for n in range(1, 10)]
        assert values == sorted(values) and len(set(values)) > 5, values

    def test_streak_of_compliance_recovers_a_previous_degradation(self):
        """Solo cuentan los hechos MAS RECIENTES: una racha nueva levanta el puntaje."""
        degraded = main.routine_confidence_from_facts(facts_of(*(["miss"] * 6)))
        assert degraded < 0.8
        recovered = main.routine_confidence_from_facts(
            facts_of(*(["miss"] * 6 + ["compliance"] * 12)))
        assert recovered > 0.9 > degraded, (degraded, recovered)

    def test_only_the_most_recent_facts_count(self):
        windowed = main.routine_confidence_from_facts(facts_of(*(["miss"] * 50 + ["compliance"] * 12)))
        assert windowed == main.routine_confidence_from_facts(facts_of(*(["compliance"] * 12)))

    def test_shift_counts_half_a_compliance(self):
        only_shift = main.routine_confidence_from_facts(facts_of("shift"))
        assert only_shift == 0.75
        assert main.routine_confidence_from_facts(facts_of("compliance")) > only_shift \
            > main.routine_confidence_from_facts(facts_of("miss"))

    def test_score_stays_in_range(self):
        for kinds in (["compliance"] * 40, ["miss"] * 40, ["shift"] * 40,
                      ["compliance", "miss", "shift", "no_evidence"] * 10):
            value = main.routine_confidence_from_facts(facts_of(*kinds))
            assert 0.0 <= value <= 1.0, (kinds[:2], value)

    def test_confidence_is_recomputed_not_accumulated(self, monkeypatch):
        """Idempotencia: reevaluar la misma historia da el mismo número. Con el viejo
        `+ 0.03` cada upload sumaba y la confianza crecia sin evidencia nueva."""
        cursor = store_cursor(observations=[
            {"id": f"robs_{i}", "user_id": "usr_1", "routine_id": "rtn_pill",
             "observed_at": dt.datetime(2026, 12, 10 + i, 8, 15),
             "source_conversation_id": f"srv_{i}"} for i in range(3)
        ])
        run_consolidation(monkeypatch, cursor, text="Que llueve hoy", now=REF)
        first = cursor.confidence_of("rtn_pill")
        for _ in range(3):
            run_consolidation(monkeypatch, cursor, text="Que llueve hoy", now=REF)
        assert cursor.confidence_of("rtn_pill") == first
        assert first < 0.8, f"hay tres omisiones despues del historial: {first}"

    def test_neglected_but_talked_about_routine_falls(self, monkeypatch):
        """El caso que el issue describe: rutina muy nombrada y nunca cumplida.

        Antes quedaba en 1.0 por acumular menciones; ahora baja, porque lo único que
        vota es la evidencia de cumplimiento dentro de la ventana.
        """
        cursor = store_cursor(routines=[pill(confidence_score=1.0)])
        run_consolidation(monkeypatch, cursor,
                          text="La pastilla de la presion me tiene harta, no pude tomarla",
                          now=REF)
        assert cursor.confidence_of("rtn_pill") < 1.0

    def test_last_observed_at_is_a_projection_of_the_history(self, monkeypatch):
        """`last_observed_at` deja de ser CURRENT_TIMESTAMP del request: es el último
        renglon del historial (ADR-0058). Un upload no puede fingir una ocurrencia."""
        history = dt.datetime(2026, 12, 10, 8, 15)
        cursor = store_cursor(
            routines=[pill(last_observed_at=dt.datetime(2026, 12, 1, 8, 30))],
            observations=[{"id": "robs_1", "user_id": "usr_1", "routine_id": "rtn_pill",
                           "observed_at": history, "source_conversation_id": "srv_1"}])
        run_consolidation(monkeypatch, cursor, text="Charlamos del clima", now=REF)
        assert cursor.routines["rtn_pill"]["last_observed_at"] == history
        assert cursor.routines["rtn_pill"]["last_observed_at"] != REF

    def test_zero_extra_llm_calls_through_the_endpoint(self, monkeypatch):
        cursor = store_cursor(observations=[
            {"id": f"robs_{i}", "user_id": "usr_1", "routine_id": "rtn_pill",
             "observed_at": dt.datetime(2026, 12, 10 + i, 8, 15),
             "source_conversation_id": f"srv_{i}"} for i in range(3)])
        calls = []
        resp = run_consolidation(monkeypatch, cursor, text="La pastilla de la presion",
                                 now=OPEN_NOW, llm_calls=calls)
        assert resp["status"] == "consolidated"
        assert calls == [], f"la sorpresa de rutinas no puede gastar tokens: {len(calls)} llamadas"
        assert resp["routinesAnalyzed"], "el payload debe salir evaluado"

    def test_payload_reports_no_evidence_instead_of_a_number(self, monkeypatch):
        """Sin evidencia la respuesta es 'no_evidence', no un número inventado."""
        cursor = store_cursor()
        resp = run_consolidation(monkeypatch, cursor, text="Hola vecina", now=OPEN_NOW)
        row = next(r for r in resp["routinesAnalyzed"] if r["routineId"] == "rtn_pill")
        assert row["confidenceEvidence"] == "no_evidence"
        assert row["evaluatedFacts"] == 0
        assert row["complianceRate"] is None
        assert row["confidence"] == 0.8


TestRoutineConfidence = RoutineConfidenceTest
