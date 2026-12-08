"""Focused guard suite for the backend verified-auth contract (issue #10).

Each guard gets a positive case AND a negative case proving it bites. The guards
read module globals (DEVICE_TOKEN, IS_PRODUCTION, DEV_INSECURE_AUTH,
GOOGLE_CLIENT_ID, ADMIN_TOKEN); every test sets them explicitly with monkeypatch
so ambient configuration cannot mask a regression.

``verify_google_id_token`` is exercised against a stubbed ``_TOKENINFO_OPENER``
so no request ever reaches Google. Redirect refusal is additionally proven
end-to-end against two loopback servers (the second must never be contacted).
All identity values are fictitious placeholders; no secret or real token appears.
"""
import io
import json
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

import pytest
from fastapi import HTTPException
from pydantic import ValidationError

import main

# Fictitious placeholders only (public repo: no real secrets/tokens/hostnames).
DEVICE_TOKEN = "test-device-token"
ADMIN_TOKEN = "test-admin-token"
CLIENT_ID = "test-google-client-id"
FAKE_ID_TOKEN = "fake-id-token"
TOKENINFO_PREFIX = "https://oauth2.googleapis.com/tokeninfo?id_token="


# --------------------------------------------------------------------------- #
# Helpers
# --------------------------------------------------------------------------- #
class _FakeResponse:
    """Context-manager response stub backed by an in-memory byte buffer."""

    def __init__(self, payload: bytes):
        self._buf = io.BytesIO(payload)

    def read(self, size: int = -1) -> bytes:
        return self._buf.read(size)

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class _FakeOpener:
    """Stands in for ``main._TOKENINFO_OPENER``; records calls, never networks."""

    def __init__(self, payload: bytes = b"", exc: Exception = None):
        self._payload = payload
        self._exc = exc
        self.calls = []

    def open(self, req, timeout=None):
        self.calls.append(
            {"url": req.full_url, "timeout": timeout, "headers": dict(req.header_items())}
        )
        if self._exc is not None:
            raise self._exc
        return _FakeResponse(self._payload)


def _install_opener(monkeypatch, payload: bytes = b"", exc: Exception = None) -> _FakeOpener:
    fake = _FakeOpener(payload=payload, exc=exc)
    monkeypatch.setattr(main, "_TOKENINFO_OPENER", fake)
    return fake


def _tokeninfo_payload(**overrides) -> bytes:
    """A otherwise-valid Google tokeninfo JSON document, with overrides applied."""
    base = {
        "iss": "https://accounts.google.com",
        "aud": CLIENT_ID,
        "sub": "1234567890",
        "exp": int(time.time()) + 3600,
        "email": "User@Example.com",
        "email_verified": True,
        "name": "Test User",
        "picture": "https://example.com/pic.png",
    }
    base.update(overrides)
    return json.dumps(base).encode("utf-8")


def _route_deps(path: str, method: str):
    for route in main.app.routes:
        if getattr(route, "path", None) == path and method in getattr(route, "methods", set()):
            return [dep.call for dep in route.dependant.dependencies]
    raise AssertionError(f"route {method} {path} not found")


# Case matrices are asserted non-empty so a silently-empty parametrization
# cannot pass vacuously (collect loosely, assert strictly).
_FAIL_CLOSED_CASES = [
    # (is_production, dev_insecure_auth) -> empty DEVICE_TOKEN must fail closed.
    (True, True),    # the dev bypass must NEVER work in production
    (True, False),
    (False, False),
]
_ADMIN_CASES = [
    # (configured_admin_token, header, expected_status_or_None)
    (ADMIN_TOKEN, ADMIN_TOKEN, None),   # correct token passes
    (ADMIN_TOKEN, "wrong-token", 401),
    (ADMIN_TOKEN, None, 401),
    ("", None, None),                   # dev with no configured token passes
    ("", "anything", None),
]


def test_case_matrices_are_nonempty():
    assert _FAIL_CLOSED_CASES
    assert _ADMIN_CASES


# --------------------------------------------------------------------------- #
# Criterion 5: _secure_equals (constant-time comparison)
# --------------------------------------------------------------------------- #
def test_secure_equals_equal_is_true():
    assert main._secure_equals(DEVICE_TOKEN, DEVICE_TOKEN) is True


def test_secure_equals_unequal_is_false():
    assert main._secure_equals("wrong-token", DEVICE_TOKEN) is False


def test_secure_equals_none_left_is_false():
    # A missing header must never match a configured (non-empty) secret.
    assert main._secure_equals(None, DEVICE_TOKEN) is False


def test_secure_equals_unicode():
    assert main._secure_equals("café-token", "café-token") is True
    assert main._secure_equals("café-token", "cafe-token") is False


def test_secure_equals_uses_hmac_compare_digest(monkeypatch):
    calls = []
    real = main.hmac.compare_digest

    def spy(a, b):
        calls.append((a, b))
        return real(a, b)

    monkeypatch.setattr(main.hmac, "compare_digest", spy)
    assert main._secure_equals("abc", "abc") is True
    assert calls == [(b"abc", b"abc")]


# --------------------------------------------------------------------------- #
# Criterion 1: GoogleAuthRequest model + identity derived from the token
# --------------------------------------------------------------------------- #
def test_google_auth_request_requires_id_token():
    with pytest.raises(ValidationError):
        main.GoogleAuthRequest()


def test_google_auth_request_rejects_fabricated_identity_without_token():
    with pytest.raises(ValidationError):
        main.GoogleAuthRequest(google_id="attacker-sub", email="attacker@evil.example")


@pytest.mark.parametrize("bad", [12345, None])
def test_google_auth_request_id_token_must_be_str(bad):
    with pytest.raises(ValidationError):
        main.GoogleAuthRequest(id_token=bad)


def test_google_auth_request_identity_fields_optional_default_none():
    req = main.GoogleAuthRequest(id_token=FAKE_ID_TOKEN)
    assert req.id_token == FAKE_ID_TOKEN
    assert req.google_id is None
    assert req.email is None


def test_auth_google_route_ignores_fabricated_body_identity(monkeypatch):
    """The route derives identity from verified claims, not the request body."""
    claims = {
        "google_id": "verified-sub-123",
        "email": "user@example.com",
        "email_verified": True,
        "name": "Verified Name",
        "picture": "",
    }
    monkeypatch.setattr(main, "verify_google_id_token", lambda token: claims)

    cursor = mock.MagicMock()
    cursor.fetchone.return_value = None  # no existing google_id, no existing email
    conn = mock.MagicMock()
    conn.cursor.return_value = cursor
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)

    req = main.GoogleAuthRequest(
        id_token=FAKE_ID_TOKEN,
        google_id="attacker-sub",
        email="attacker@evil.example",
    )
    result = main.authenticate_google_user(req)

    assert result["action"] == "created"
    inserts = [c for c in cursor.execute.call_args_list if "INSERT INTO users" in c.args[0]]
    assert inserts, "expected an INSERT INTO users statement"
    params = inserts[0].args[1]
    # params: (id, google_id, full_name, email, ...)
    assert params[1] == "verified-sub-123"
    assert params[3] == "user@example.com"
    assert "attacker-sub" not in params
    assert "attacker@evil.example" not in params


# --------------------------------------------------------------------------- #
# Criterion 2: require_device_token
# --------------------------------------------------------------------------- #
def test_device_token_configured_correct_header_passes(monkeypatch):
    monkeypatch.setattr(main, "DEVICE_TOKEN", DEVICE_TOKEN)
    monkeypatch.setattr(main, "IS_PRODUCTION", True)
    assert main.require_device_token(x_fifo_device_token=DEVICE_TOKEN) is None


def test_device_token_configured_wrong_header_401(monkeypatch):
    monkeypatch.setattr(main, "DEVICE_TOKEN", DEVICE_TOKEN)
    with pytest.raises(HTTPException) as ei:
        main.require_device_token(x_fifo_device_token="wrong-token")
    assert ei.value.status_code == 401
    assert ei.value.headers.get("WWW-Authenticate") == "DeviceToken"


def test_device_token_configured_missing_header_401(monkeypatch):
    monkeypatch.setattr(main, "DEVICE_TOKEN", DEVICE_TOKEN)
    with pytest.raises(HTTPException) as ei:
        main.require_device_token(x_fifo_device_token=None)
    assert ei.value.status_code == 401


def test_device_token_empty_dev_bypass_passes(monkeypatch):
    monkeypatch.setattr(main, "DEVICE_TOKEN", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    monkeypatch.setattr(main, "DEV_INSECURE_AUTH", True)
    assert main.require_device_token(x_fifo_device_token=None) is None


@pytest.mark.parametrize("is_production,dev_insecure", _FAIL_CLOSED_CASES)
def test_device_token_empty_fails_closed_503(monkeypatch, is_production, dev_insecure):
    monkeypatch.setattr(main, "DEVICE_TOKEN", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", is_production)
    monkeypatch.setattr(main, "DEV_INSECURE_AUTH", dev_insecure)
    with pytest.raises(HTTPException) as ei:
        main.require_device_token(x_fifo_device_token=None)
    assert ei.value.status_code == 503


def test_device_token_uses_constant_time_compare(monkeypatch):
    monkeypatch.setattr(main, "DEVICE_TOKEN", DEVICE_TOKEN)
    calls = []
    real = main._secure_equals

    def spy(left, right):
        calls.append((left, right))
        return real(left, right)

    monkeypatch.setattr(main, "_secure_equals", spy)
    main.require_device_token(x_fifo_device_token=DEVICE_TOKEN)
    assert calls == [(DEVICE_TOKEN, DEVICE_TOKEN)]


# --------------------------------------------------------------------------- #
# Criterion 3: require_admin_portal
# --------------------------------------------------------------------------- #
def test_admin_portal_production_404(monkeypatch):
    monkeypatch.setattr(main, "IS_PRODUCTION", True)
    monkeypatch.setattr(main, "ADMIN_TOKEN", ADMIN_TOKEN)
    with pytest.raises(HTTPException) as ei:
        main.require_admin_portal(x_admin_token=ADMIN_TOKEN)
    assert ei.value.status_code == 404


def test_admin_portal_production_404_even_without_token(monkeypatch):
    monkeypatch.setattr(main, "IS_PRODUCTION", True)
    monkeypatch.setattr(main, "ADMIN_TOKEN", "")
    with pytest.raises(HTTPException) as ei:
        main.require_admin_portal(x_admin_token=None)
    assert ei.value.status_code == 404


@pytest.mark.parametrize("configured,header,expected", _ADMIN_CASES)
def test_admin_portal_non_production(monkeypatch, configured, header, expected):
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    monkeypatch.setattr(main, "ADMIN_TOKEN", configured)
    if expected is None:
        assert main.require_admin_portal(x_admin_token=header) is None
    else:
        with pytest.raises(HTTPException) as ei:
            main.require_admin_portal(x_admin_token=header)
        assert ei.value.status_code == expected


# --------------------------------------------------------------------------- #
# Criterion 4: verify_google_id_token
# --------------------------------------------------------------------------- #
def test_verify_valid_token_returns_claims(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", CLIENT_ID)
    fake = _install_opener(monkeypatch, payload=_tokeninfo_payload(aud=CLIENT_ID))
    claims = main.verify_google_id_token(FAKE_ID_TOKEN)
    assert claims["google_id"] == "1234567890"
    assert claims["email"] == "user@example.com"
    assert claims["email_verified"] is True
    assert claims["name"] == "Test User"
    # A bounded timeout is always set, and the call goes to Google tokeninfo.
    assert fake.calls and fake.calls[0]["timeout"] == 6
    assert fake.calls[0]["url"].startswith(TOKENINFO_PREFIX)


@pytest.mark.parametrize("bad", ["", "   ", None])
def test_verify_empty_token_400_without_network(monkeypatch, bad):
    fake = _install_opener(monkeypatch, payload=_tokeninfo_payload())
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(bad)
    assert ei.value.status_code == 400
    assert fake.calls == []  # never reached the network


def test_verify_wrong_issuer_401(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    _install_opener(monkeypatch, payload=_tokeninfo_payload(iss="https://evil.example"))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


def test_verify_missing_issuer_401(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    payload = json.loads(_tokeninfo_payload())
    del payload["iss"]
    _install_opener(monkeypatch, payload=json.dumps(payload).encode("utf-8"))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


@pytest.mark.parametrize("iss", ["accounts.google.com", "https://accounts.google.com"])
def test_verify_accepts_both_google_issuers(monkeypatch, iss):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(iss=iss))
    claims = main.verify_google_id_token(FAKE_ID_TOKEN)
    assert claims["google_id"] == "1234567890"


def test_verify_wrong_audience_401(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", CLIENT_ID)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(aud="someone-else"))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


def test_verify_audience_not_checked_when_client_id_unset(monkeypatch):
    # Dev opt-in: an unset client id skips the audience check ONLY outside production.
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(aud="any-audience"))
    claims = main.verify_google_id_token(FAKE_ID_TOKEN)
    assert claims["google_id"] == "1234567890"


def test_verify_expired_token_401(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(exp=int(time.time()) - 10))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


def test_verify_exp_equal_now_401(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(exp=int(time.time())))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


@pytest.mark.parametrize("exp", ["not-a-number", None, {}])
def test_verify_invalid_exp_401(monkeypatch, exp):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(exp=exp))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


@pytest.mark.parametrize("sub", ["", "   ", None, 12345])
def test_verify_invalid_sub_401(monkeypatch, sub):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(sub=sub))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


def test_verify_rejects_oversized_response(monkeypatch):
    """A otherwise-valid document one byte over the cap is rejected by SIZE.

    The payload is valid JSON of exactly _MAX_TOKENINFO_BYTES + 1 bytes, so only
    the size cap can reject it: deleting the cap would let it parse and return
    claims (the negative case that proves the cap bites).
    """
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    base = json.loads(_tokeninfo_payload())
    base["name"] = ""
    short = json.dumps(base).encode("utf-8")
    pad = main._MAX_TOKENINFO_BYTES + 1 - len(short)
    assert pad > 0
    base["name"] = "a" * pad
    payload = json.dumps(base).encode("utf-8")
    assert len(payload) == main._MAX_TOKENINFO_BYTES + 1
    _install_opener(monkeypatch, payload=payload)
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


def test_verify_invalid_json_401(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    _install_opener(monkeypatch, payload=b"this is not json")
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


@pytest.mark.parametrize("payload", [b"[1,2,3]", b'"a string"', b"123"])
def test_verify_non_dict_json_401(monkeypatch, payload):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    _install_opener(monkeypatch, payload=payload)
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


def test_verify_http_error_401(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    exc = urllib.error.HTTPError(TOKENINFO_PREFIX, 400, "Bad Request", {}, None)
    _install_opener(monkeypatch, exc=exc)
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


@pytest.mark.parametrize(
    "exc",
    [urllib.error.URLError("boom"), TimeoutError("slow"), OSError("net down")],
)
def test_verify_transport_error_503(monkeypatch, exc):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    _install_opener(monkeypatch, exc=exc)
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 503


@pytest.mark.parametrize(
    "raw,expected",
    [(True, True), ("true", True), ("True", True), (False, False),
     ("false", False), (None, False), ("yes", False)],
)
def test_verify_email_verified_parsing(monkeypatch, raw, expected):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(email_verified=raw))
    claims = main.verify_google_id_token(FAKE_ID_TOKEN)
    assert claims["email_verified"] is expected


def test_verify_email_lowercased_and_stripped(monkeypatch):
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(email="  MiXeD@Example.COM  "))
    claims = main.verify_google_id_token(FAKE_ID_TOKEN)
    assert claims["email"] == "mixed@example.com"


# --------------------------------------------------------------------------- #
# Criterion 4: redirect refusal (_RejectRedirects + the production opener)
# --------------------------------------------------------------------------- #
def test_reject_redirects_handler_returns_none():
    handler = main._RejectRedirects()
    req = urllib.request.Request(TOKENINFO_PREFIX + FAKE_ID_TOKEN)
    out = handler.redirect_request(req, None, 302, "Found", {}, "http://127.0.0.1:1/steal")
    assert out is None


def test_tokeninfo_opener_refuses_cross_host_redirect():
    """Two loopback servers: A answers 302 -> B. The production opener must
    refuse the redirect (raise HTTPError) and B must never be contacted, so the
    id_token in the query string is never carried to another host."""
    received_b = []

    class HandlerB(BaseHTTPRequestHandler):
        def do_GET(self):
            received_b.append((self.path, dict(self.headers)))
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"iss":"https://accounts.google.com"}')

        def log_message(self, *args):
            pass

    server_b = ThreadingHTTPServer(("127.0.0.1", 0), HandlerB)
    port_b = server_b.server_address[1]

    class HandlerA(BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(302)
            self.send_header("Location", f"http://127.0.0.1:{port_b}/steal")
            self.end_headers()

        def log_message(self, *args):
            pass

    server_a = ThreadingHTTPServer(("127.0.0.1", 0), HandlerA)
    port_a = server_a.server_address[1]

    thread_a = threading.Thread(target=server_a.serve_forever, daemon=True)
    thread_b = threading.Thread(target=server_b.serve_forever, daemon=True)
    thread_a.start()
    thread_b.start()
    try:
        url = f"http://127.0.0.1:{port_a}/tokeninfo?id_token={FAKE_ID_TOKEN}"
        req = urllib.request.Request(url, headers={"User-Agent": "FifoBackend/1.2"})
        with pytest.raises(urllib.error.HTTPError):
            main._TOKENINFO_OPENER.open(req, timeout=5)
        assert received_b == []  # the redirect target never saw the token
    finally:
        server_a.shutdown()
        server_b.shutdown()
        server_a.server_close()
        server_b.server_close()
        thread_a.join(timeout=5)
        thread_b.join(timeout=5)


# --------------------------------------------------------------------------- #
# Wiring: the guards are actually attached to the routes they protect
# --------------------------------------------------------------------------- #
def test_user_api_routes_require_device_token():
    assert main.require_device_token in _route_deps("/users", "GET")
    assert main.require_device_token in _route_deps("/auth/login", "POST")


def test_admin_routes_require_admin_portal():
    assert main.require_admin_portal in _route_deps("/admin/stats", "GET")
    assert main.require_admin_portal in _route_deps("/dev/seed-mock-data", "POST")


def test_auth_google_does_not_require_device_token():
    # Identity comes from the verified id_token, not the device secret.
    assert main.require_device_token not in _route_deps("/auth/google", "POST")


# --------------------------------------------------------------------------- #
# Round 2 / F1: audience validation fails closed in production when unset
# --------------------------------------------------------------------------- #
def test_verify_audience_unset_production_fails_closed_503(monkeypatch):
    """Production + unset GOOGLE_CLIENT_ID must reject (503), never accept a
    foreign-audience token. /auth/google is not device-gated, so this is the
    only audience control in the default production deployment."""
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", True)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(aud="foreign-audience"))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 503


@pytest.mark.parametrize("is_production", [True, False])
def test_verify_wrong_audience_401_all_environments(monkeypatch, is_production):
    """A configured client id rejects a mismatched audience in EVERY environment."""
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", CLIENT_ID)
    monkeypatch.setattr(main, "IS_PRODUCTION", is_production)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(aud="someone-else"))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


# --------------------------------------------------------------------------- #
# Round 2 / ADV-1(a): a deleted exp claim must not default to a future time
# --------------------------------------------------------------------------- #
def test_verify_missing_exp_401(monkeypatch):
    """exp DELETED from the tokeninfo payload -> int(info.get('exp', 0)) == 0,
    which is <= now, so the token is rejected. Mutating the default to now+3600
    would let a token with no expiry through (this test goes red)."""
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    payload = json.loads(_tokeninfo_payload())
    del payload["exp"]
    _install_opener(monkeypatch, payload=json.dumps(payload).encode("utf-8"))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


# --------------------------------------------------------------------------- #
# Round 2 / ADV-1(b): the id_token is percent-encoded into the tokeninfo URL
# --------------------------------------------------------------------------- #
def test_verify_token_url_percent_encodes_special_chars(monkeypatch):
    """Reserved characters in the id_token must be percent-encoded with
    quote(token, safe='') so they cannot split the query or alter the path.
    Removing quote, or relaxing safe='' to safe='/', goes red here."""
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    fake = _install_opener(monkeypatch, payload=_tokeninfo_payload())
    token = "abc&def#ghi/jkl+mno pqr"
    main.verify_google_id_token(token)
    assert fake.calls, "expected the tokeninfo opener to be called"
    url = fake.calls[0]["url"]
    assert url == TOKENINFO_PREFIX + urllib.parse.quote(token, safe="")
    # Each reserved character is encoded, never passed raw.
    for encoded in ("%26", "%23", "%2F", "%2B", "%20"):
        assert encoded in url
    assert "&def" not in url and "/jkl" not in url


# --------------------------------------------------------------------------- #
# Round 2 / F3: hostile tokeninfo bodies map to a clean 401, never a 500
# --------------------------------------------------------------------------- #
def test_verify_deep_nested_json_401(monkeypatch):
    """Deeply nested JSON (under the size cap) raises RecursionError in the
    parser; it must be caught and mapped to 401, not escape as a 500."""
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    depth = 10000  # over the C-scanner recursion limit, well under the byte cap
    payload = (b"[" * depth) + b"0" + (b"]" * depth)
    assert len(payload) <= main._MAX_TOKENINFO_BYTES
    _install_opener(monkeypatch, payload=payload)
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


def test_verify_exp_infinity_401(monkeypatch):
    """exp=Infinity parses to float('inf'); int(inf) raises OverflowError, which
    must be caught and mapped to 401, not escape as a 500."""
    monkeypatch.setattr(main, "GOOGLE_CLIENT_ID", "")
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    _install_opener(monkeypatch, payload=_tokeninfo_payload(exp=float("inf")))
    with pytest.raises(HTTPException) as ei:
        main.verify_google_id_token(FAKE_ID_TOKEN)
    assert ei.value.status_code == 401


# --------------------------------------------------------------------------- #
# Round 2 / F4: an operator-set CORS "*" is stripped (never wildcard+credentials)
# --------------------------------------------------------------------------- #
def test_cors_wildcard_only_is_stripped():
    assert main._parse_cors_origins("*") == []


def test_cors_wildcard_mixed_is_dropped():
    assert main._parse_cors_origins("*,https://app.example") == ["https://app.example"]
    assert main._parse_cors_origins("https://app.example,*") == ["https://app.example"]
    assert "*" not in main._parse_cors_origins("*,*")


def test_cors_explicit_origins_preserved():
    assert main._parse_cors_origins("https://a.example, https://b.example") == [
        "https://a.example", "https://b.example"]


def test_cors_empty_is_no_allowlist():
    assert main._parse_cors_origins("") == []
    assert main._parse_cors_origins("  ,  ") == []


def test_cors_wildcard_never_yields_acao_star_with_credentials():
    """End-to-end: with the operator allowlist '*', main's decision rule adds no
    CORS middleware, so a cross-origin response carries no ACAO header at all
    (certainly not '*' with credentials). Removing the '*' filter goes red."""
    from starlette.applications import Starlette
    from starlette.middleware.cors import CORSMiddleware
    from starlette.responses import JSONResponse
    from starlette.routing import Route
    from starlette.testclient import TestClient

    origins = main._parse_cors_origins("*")

    def homepage(request):
        return JSONResponse({"ok": True})

    app = Starlette(routes=[Route("/", homepage)])

    # Mirror main.py: only add CORS when the allowlist is non-empty.
    if origins:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=origins,
            allow_credentials=True,
            allow_methods=["GET"],
            allow_headers=["Authorization"],
        )
    client = TestClient(app)
    resp = client.get("/", headers={"Origin": "https://evil.example"})
    assert resp.headers.get("access-control-allow-origin") != "*"
    assert resp.headers.get("access-control-allow-credentials") != "true"
    assert "access-control-allow-origin" not in resp.headers


# --------------------------------------------------------------------------- #
# Round 2 / F2: recall-context closes its connection even when the DB raises
# --------------------------------------------------------------------------- #
def test_recall_context_closes_connection_on_db_error(monkeypatch):
    """A DB exception mid-handler must still close cursor+conn exactly once
    (try/finally). Without the finally, both leak and this test goes red."""
    cursor = mock.MagicMock()
    cursor.execute.side_effect = RuntimeError("db blew up mid-handler")
    conn = mock.MagicMock()
    conn.cursor.return_value = cursor
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    req = main.RecallContextRequest(query="algo")  # non-empty tokens -> first execute
    with pytest.raises(RuntimeError):
        main.recall_context_graph_rag("user-1", req)
    cursor.close.assert_called_once()
    conn.close.assert_called_once()


# --------------------------------------------------------------------------- #
# Round 2 / F5: DB error details are never echoed to the client
# --------------------------------------------------------------------------- #
def test_health_check_db_error_does_not_leak_detail(monkeypatch):
    def boom():
        raise RuntimeError("secret-db-connection-detail")
    monkeypatch.setattr(main, "get_db_connection", boom)
    with pytest.raises(HTTPException) as ei:
        main.health_check()
    assert ei.value.status_code == 500
    assert "secret-db-connection-detail" not in ei.value.detail


def test_create_user_profile_db_error_does_not_leak_detail(monkeypatch):
    cursor = mock.MagicMock()
    cursor.execute.side_effect = RuntimeError("secret-profile-detail")
    conn = mock.MagicMock()
    conn.cursor.return_value = cursor
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    req = main.UserCreateRequest(full_name="Test User")
    with pytest.raises(HTTPException) as ei:
        main.create_user_profile(req)
    assert ei.value.status_code == 500
    assert "secret-profile-detail" not in ei.value.detail


def test_create_taste_story_db_error_does_not_leak_detail(monkeypatch):
    cursor = mock.MagicMock()
    cursor.execute.side_effect = main.MySQLError("secret-taste-detail")
    conn = mock.MagicMock()
    conn.cursor.return_value = cursor
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    req = main.TasteStoryCreateRequest(title="T", subtitle="S", description="D")
    with pytest.raises(HTTPException) as ei:
        main.create_taste_story("user-1", req)
    assert ei.value.status_code == 400
    assert "secret-taste-detail" not in ei.value.detail


def test_publish_social_post_db_error_does_not_leak_detail(monkeypatch):
    cursor = mock.MagicMock()
    cursor.fetchone.return_value = {"full_name": "Test User", "estimated_age": 70}
    cursor.execute.side_effect = [None, main.MySQLError("secret-post-detail")]
    conn = mock.MagicMock()
    conn.cursor.return_value = cursor
    monkeypatch.setattr(main, "get_db_connection", lambda: conn)
    req = main.SocialPostCreateRequest(content="Hola")
    with pytest.raises(HTTPException) as ei:
        main.publish_social_post("user-1", req)
    assert ei.value.status_code == 400
    assert "secret-post-detail" not in ei.value.detail