"""Issue #12 (segunda viñeta): ciclo de vida de conexión y cursor en los handlers.

Todo handler que usa MySQL debe adquirir conexión y cursor dentro de un
``try/finally`` que libere ambos aunque la adquisición falle a medias o una
consulta lance. La base se simula por completo: no hay MySQL, red ni ``.env``.
"""
from types import SimpleNamespace
import inspect

import pytest

import main


def _db_handlers():
    handlers = {}
    for route in main.app.routes:
        endpoint = getattr(route, "endpoint", None)
        if endpoint is None:
            continue
        if "get_db_connection" in inspect.getsource(endpoint):
            handlers[endpoint.__name__] = endpoint
    return handlers


DB_HANDLERS = _db_handlers()


class _Conn:
    def __init__(self, cursor_factory):
        self._cursor_factory = cursor_factory
        self.closed = False
        self.cursors = []

    def cursor(self, *args, **kwargs):
        if isinstance(self._cursor_factory, Exception):
            raise self._cursor_factory
        cursor = self._cursor_factory()
        self.cursors.append(cursor)
        return cursor

    def close(self):
        self.closed = True


class _Cursor:
    def __init__(self, execute_error=None):
        self._execute_error = execute_error
        self.closed = False

    def execute(self, *args, **kwargs):
        if self._execute_error is not None:
            raise self._execute_error

    def close(self):
        self.closed = True


def _kwargs(handler_name, endpoint, monkeypatch, contacts=None):
    kwargs = {}
    for name, param in inspect.signature(endpoint).parameters.items():
        if param.kind in (param.VAR_POSITIONAL, param.VAR_KEYWORD):
            continue
        if name in ("req", "payload"):
            if handler_name == "authenticate_google_user":
                monkeypatch.setattr(
                    main,
                    "verify_google_id_token",
                    lambda token: {
                        "google_id": "g_test",
                        "email": "test@example.com",
                        "email_verified": True,
                        "name": "Test",
                        "picture": "",
                    },
                )
                kwargs[name] = SimpleNamespace(id_token="t", full_name="Test", avatar_url="")
            elif handler_name == "login_user":
                kwargs[name] = SimpleNamespace(identifier="usr_test")
            else:
                kwargs[name] = SimpleNamespace()
        elif name == "contacts":
            kwargs[name] = contacts if contacts is not None else []
        elif name in ("limit", "offset"):
            kwargs[name] = 1
        else:
            kwargs[name] = "id_test"
    return kwargs


def _invoke(handler_name, endpoint, monkeypatch, conn, contacts=None):
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    kwargs = _kwargs(handler_name, endpoint, monkeypatch, contacts=contacts)
    with pytest.raises(Exception):
        endpoint(**kwargs)


@pytest.mark.parametrize("handler_name", sorted(DB_HANDLERS))
def test_cursor_acquisition_failure_closes_connection(handler_name, monkeypatch):
    conn = _Conn(RuntimeError("cursor boom"))
    _invoke(handler_name, DB_HANDLERS[handler_name], monkeypatch, conn)
    assert conn.closed is True


@pytest.mark.parametrize("handler_name", sorted(DB_HANDLERS))
def test_query_failure_closes_cursor_and_connection(handler_name, monkeypatch):
    cursor = _Cursor(execute_error=RuntimeError("query boom"))
    conn = _Conn(lambda: cursor)
    contacts = [SimpleNamespace(contact_name="Ana", phone_number=None)]
    _invoke(handler_name, DB_HANDLERS[handler_name], monkeypatch, conn, contacts=contacts)
    assert cursor.closed is True
    assert conn.closed is True


@pytest.mark.parametrize("handler_name", sorted(DB_HANDLERS))
def test_connection_acquisition_failure_propagates(handler_name, monkeypatch):
    def boom():
        raise OSError("connect boom")

    monkeypatch.setattr(main, "get_db_connection", boom)
    kwargs = _kwargs(handler_name, DB_HANDLERS[handler_name], monkeypatch)
    if handler_name == "health_check":
        with pytest.raises(main.HTTPException):
            DB_HANDLERS[handler_name](**kwargs)
    else:
        with pytest.raises(OSError, match="connect boom"):
            DB_HANDLERS[handler_name](**kwargs)
