"""Issue #25 unidad 1 (ADR-0058): los literales de queja dejan de ser veredicto.
Prueba de verdad `KeywordDetectorRemovalTest`.

El bloque 8 de `analyze_and_consolidate_conversation` decidia si una rutina tuvo
anomalía con `any(neg in user_text_combined for neg in [...])`. Eso no es un modelo
del mundo: es un detector de sentimiento. Dos consecuencias directas:

  * una conversación con "me dolió" sobre una rutina SI cumplida generaba anomalía;
  * una omisión silenciosa (la rutina no se menciona nunca) no generaba nada y, de
    paso, no restaba confianza.

Aquí los literales de queja siguen existiendo como DATO declarado por la usuario
(`declared_impediment` en `routine_observations` y `declaredImpediments` en el
payload), pero NINGUNA decision de anomalía, omisión o confianza los lee.

NOTA DE COLLATION (asuncion declarada, no escondida): MySQL corre con
`utf8mb4_es_0900_ai_ci`, que es sensible a MAYUSCULAS y ACENTOS por igual. La
normalización de Python (`_routine_norm_text`) replica ese criterio a proposito, así
que "presion" y "presión" son el mismo token y "dolor" coincide dentro de
"dolorida". NO se escribe aquí ninguna prueba que exija distinguir acentos: pasaria
en pytest y mentiria contra produccion.
"""
import datetime as dt
import inspect

import pytest

import main
from test_routine_prediction import (
    REF, pill, run_consolidation, store_cursor, ddl_contract,  # noqa: F401
)

# Funciones que DECIDEN. Ninguna puede leer el léxico de queja.
_DECISION_FUNCTIONS = (
    main.evaluate_routine_surprise,
    main.evaluate_routine_prediction,
    main.routine_window_fact,
    main.routine_confidence_from_facts,
    main.routine_miss_is_admissible,
    main.insert_routine_anomaly,
    main.record_routine_observation,
    main.load_routine_observations,
    main.analyze_and_consolidate_conversation,
)


class KeywordDetectorRemovalTest:

    # ---- guard estructural: el léxico no decide --------------------------- #
    def test_no_decision_function_reads_the_complaint_literales(self):
        for fn in _DECISION_FUNCTIONS:
            source = inspect.getsource(fn)
            assert "_ROUTINE_DECLARED_IMPEDIMENT_TERMS" not in source, fn.__name__
            assert "_routine_declared_impediments" not in source or fn is main.evaluate_routine_surprise, \
                f"{fn.__name__} convierte la queja en veredicto"
            for term in main._ROUTINE_DECLARED_IMPEDIMENT_TERMS:
                assert f'"{term}"' not in source, f"{fn.__name__} re-inlinea '{term}'"

    def test_complaint_literales_live_in_exactly_one_place(self):
        """Cada literal aparece UNA vez en todo `main.py`: la declaracion del dato.

        Si alguien reinstala la lista inline en un `if`, el conteo sube y esto se
        cae. Es el guard que hace que esta prueba vaya roja ante el léxico-veredicto.
        """
        with open(main.__file__, encoding="utf-8") as handle:
            source = handle.read()
        for term in main._ROUTINE_DECLARED_IMPEDIMENT_TERMS:
            assert source.count(f'"{term}"') == 1, f"'{term}' reaparece como veredicto"
        assert "for neg in [" not in source

    def test_impediment_scan_returns_data_and_no_verdict(self):
        assert main._routine_declared_impediments("Ay, me dolio mucho la cabeza hoy") == ["me dolió"]
        assert main._routine_declared_impediments("tengo dolor de espalda") == ["dolor"]
        assert main._routine_declared_impediments("Camine tres cuadras seguidas") == []
        assert main._routine_declared_impediments("") == []
        assert main._routine_declared_impediments(None) == []

    def test_impediment_matching_is_accent_insensitive_like_the_db_collation(self):
        """Asuncion explícita: comparar como compara MySQL `utf8mb4_es_0900_ai_ci`."""
        # el termino de la lista lleva acento; la transcripcion puede no llevarlo.
        # MySQL con `utf8mb4_es_0900_ai_ci` los igualaria; aca se replica lo mismo.
        assert main._routine_declared_impediments("se me olvido tomarla") == ["se me olvidó"]
        assert main._routine_declared_impediments("me dolió la rodilla") == ["me dolió"]
        assert main._routine_declared_impediments("estoy CANSADO") == ["cansado"]
        assert main._routine_declared_impediments("no salí por la lluvia") == ["no salí"]

    def test_mention_match_is_whole_word(self):
        """Lección de issue #22: con subcadena suelta "hora" cazaba "ahora".

        El borde exigido es el IZQUIERDO: la flexión del español sigue contando
        ("pastillas" nombra la rutina "Tomar la pastilla"), pero una palabra que
        contiene la clave a mitad de cuerpo no.
        """
        row = pill(routine_name="Mirar el pronostico", typical_time_str="20:00")
        assert main.routine_mention_keywords(row) == ["mirar", "pronostico"]
        assert main.routine_was_mentioned(row, "vengo de ver el pronostico") is True
        assert main.routine_was_mentioned(row, "el pronosticador dijo lluvia") is False, \
            "subcadena suelta: 'pronostico' dentro de 'pronosticador' no es mención"
        assert main.routine_was_mentioned(row, "mire los pronosticos del tiempo") is True, \
            "la flexión plural sí nombra la rutina: ignorarla fabricaría una omisión"
        plural = pill(routine_name="Tomar la pastilla", typical_time_str="08:30")
        assert main.routine_mention_keywords(plural) == ["tomar", "pastilla"]
        assert main.routine_was_mentioned(plural, "compré unas pastillas en la farmacia") is True
        post = pill(routine_name="Desayuno", typical_time_str="08:30")
        assert main.routine_mention_keywords(post) == ["desayuno"]
        assert main.routine_was_mentioned(post, "el postdesayuno fue breve") is False, \
            "'desayuno' incrustado en 'postdesayuno' no es mención: falta el borde izquierdo"

    # ---- guard conductual: la queja ya no genera anomalía ------------------ #
    def test_routine_cumplida_con_queja_no_genera_anomalía(self, monkeypatch):
        """El caso exacto del issue: "me dolió" + rutina cumplida -> 0 anomalías."""
        cursor = store_cursor(observations=[
            {"id": "robs_a", "user_id": "usr_1", "routine_id": "rtn_pill",
             "observed_at": dt.datetime(2026, 12, 12, 8, 20), "source_conversation_id": "srv_a"},
            {"id": "robs_b", "user_id": "usr_1", "routine_id": "rtn_pill",
             "observed_at": dt.datetime(2026, 12, 13, 8, 25), "source_conversation_id": "srv_b"},
        ])
        resp = run_consolidation(
            monkeypatch, cursor,
            text="Me tome la pastilla de la presion pero me dolió la cabeza",
            now=dt.datetime(2026, 12, 14, 8, 20),
        )
        assert resp["anomaliesDetected"] == [], (
            f"la queja volvio a ser veredicto: {resp['anomaliesDetected']}"
        )
        assert cursor.anomalies == []
        # y la queja queda como dato de la observación, no como fallo del habito
        newest = cursor.observations_of("rtn_pill")[-1]
        assert newest["declared_impediment"] == 1

    def test_omisión_sin_palabras_de_queja_SI_genera_anomalía(self, monkeypatch):
        """El otro lado del guard: una omisión silenciosa es un hecho real.

        Con el código viejo esto devolvía lista vacía (la rutina nunca fue mencionada,
        así que el bloque jamás entraba en el `if`), que es exactamente el defecto.
        """
        cursor = store_cursor(observations=[
            {"id": "robs_a", "user_id": "usr_1", "routine_id": "rtn_pill",
             "observed_at": dt.datetime(2026, 12, 9, 8, 20), "source_conversation_id": "srv_a"},
        ])
        resp = run_consolidation(monkeypatch, cursor,
                                 text="Charlamos de la novena y de mi nieta", now=REF)
        kinds = {a["kind"] for a in resp["anomaliesDetected"]}
        assert kinds == {"miss"}, resp["anomaliesDetected"]
        assert resp["anomaliesDetected"], "una omisión sin queja debe ser detectable"

    def test_confidence_ignores_the_complaint_words(self, monkeypatch):
        """Misma historia, dos textos: con queja y sin queja -> mismo puntaje."""
        history = [{"id": "robs_a", "user_id": "usr_1", "routine_id": "rtn_pill",
                    "observed_at": dt.datetime(2026, 12, 12, 8, 20),
                    "source_conversation_id": "srv_a"}]
        with_complaint = store_cursor(observations=list(history))
        run_consolidation(monkeypatch, with_complaint,
                          text="Me dolió todo, no pude con la pastilla de la presion",
                          now=dt.datetime(2026, 12, 14, 8, 20))
        without = store_cursor(observations=list(history))
        run_consolidation(monkeypatch, without,
                          text="Me tome la pastilla de la presion temprano",
                          now=dt.datetime(2026, 12, 14, 8, 20))
        assert with_complaint.confidence_of("rtn_pill") == without.confidence_of("rtn_pill")

    def test_no_phrase_generator_was_added(self):
        """AGENTS.md: prohibido agregar generadores de frases para locutar."""
        source = open(main.__file__, encoding="utf-8").read()
        for banned in ("def routine_anomaly_sentence", "def describe_routine",
                       "def speak_routine", "def routine_narration"):
            assert banned not in source, f"aparecio un generador de frases: {banned}"
        for fn in (main.evaluate_routine_surprise, main.insert_routine_anomaly,
                   main.evaluate_routine_prediction, main.routine_window_fact):
            assert "spokenFeedback" not in inspect.getsource(fn)


TestKeywordDetectorRemoval = KeywordDetectorRemovalTest
