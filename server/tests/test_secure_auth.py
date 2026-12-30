import time
from collections.abc import Iterator
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.auth import FINANCIAL_SCOPE, ChallengeStore, derive_session_server_id, issue_token, verify_token
from app.config import Settings
from app.main import create_app

SECRET = "test-secret-0123456789"
UUID = "0123456789abcdef0123456789abcdef"
SERVER_ID = "0123456789abcdef0123456789abcdef01234567"
CLIENT_NONCE = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
# SHA-256 of the ASCII string ppltrades-auth-v2:<SERVER_ID>:<CLIENT_NONCE>,
# truncated to the first 40 lowercase hex characters (not signed Minecraft SHA-1).
SESSION_SERVER_ID = "9adc201261739e42e1bee1e8eb5d91ec5d7de7c3"
OLD_TOKEN = (
    "eyJ1dWlkIjoiMDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWYiLCJuYW1lIjoiU3RldmUiLCJleHAiOjIxNDc0ODM2NDh9"
    ".4_0tb3d8yyiw-cyH9G2M94IpLtY7Li-6Ba5Icc4RZ9g"
)


@pytest.fixture
def auth_session(tmp_path: Path, monkeypatch) -> Iterator[tuple[TestClient, dict[str, str], list[str]]]:
    monkeypatch.setenv("PPLTRADES_OFFICE_WALLET", "1")
    joined: dict[str, str] = {}
    requests: list[str] = []

    def mojang(request: httpx.Request) -> httpx.Response:
        sid = request.url.params["serverId"]
        user = request.url.params["username"]
        requests.append(sid)
        if joined.get(sid) == user:
            return httpx.Response(200, json={"id": UUID, "name": user})
        return httpx.Response(204)

    settings = Settings(
        secret=SECRET,
        db_path=str(tmp_path / "auth.db"),
        mojang_has_joined_url="https://mojang.test/hasJoined",
    )
    app = create_app(settings, http_transport=httpx.MockTransport(mojang))
    with TestClient(app) as client:
        yield client, joined, requests


def test_v2_exact_interoperability_vector() -> None:
    assert derive_session_server_id(SERVER_ID, CLIENT_NONCE) == SESSION_SERVER_ID


def test_legacy_token_wire_format_is_unchanged() -> None:
    assert issue_token(SECRET, UUID, "Steve", 2**31) == OLD_TOKEN
    identity = verify_token(SECRET, OLD_TOKEN, now=2**31 - 1)
    assert identity is not None and identity.uuid == UUID
    assert verify_token(SECRET, OLD_TOKEN, now=2**31 - 1, scope=FINANCIAL_SCOPE) is None


def test_challenge_advertises_v2_without_changing_legacy_server_id(auth_session) -> None:
    client, _, _ = auth_session
    response = client.get("/v1/auth/challenge")
    assert response.status_code == 200
    challenge = response.json()
    assert challenge["authVersion"] == 2
    sid = challenge["serverId"]
    assert len(sid) == 40 and all(c in "0123456789abcdef" for c in sid)


def test_v2_verify_uses_exact_derived_proof_and_one_shot_challenge(
    auth_session, monkeypatch: pytest.MonkeyPatch,
) -> None:
    client, joined, requests = auth_session
    monkeypatch.setattr("app.auth.secrets.token_hex", lambda n: SERVER_ID)
    challenge = client.get("/v1/auth/challenge").json()
    assert challenge["serverId"] == SERVER_ID
    joined[SESSION_SERVER_ID] = "Steve"
    body = {"username": "Steve", "serverId": SERVER_ID, "clientNonce": CLIENT_NONCE}
    response = client.post("/v1/auth/verify", json=body)
    assert response.status_code == 200, response.text
    assert requests == [SESSION_SERVER_ID]
    data = response.json()
    assert data["uuid"] == UUID and data["name"] == "Steve"
    identity = verify_token(SECRET, data["token"])
    assert identity is not None and identity.uuid == UUID
    assert identity.exp == data["expiresAt"]

    assert client.post("/v1/auth/verify", json=body).status_code == 401
    # Neither another nonce nor dropping the nonce can reuse a consumed challenge.
    assert client.post("/v1/auth/verify", json={**body, "clientNonce": "f" * 64}).status_code == 401
    assert client.post("/v1/auth/verify", json={
        "username": "Steve", "serverId": SERVER_ID,
    }).status_code == 401
    assert requests == [SESSION_SERVER_ID]


def test_v2_does_not_trust_raw_or_client_supplied_proof(auth_session) -> None:
    client, joined, requests = auth_session
    sid = client.get("/v1/auth/challenge").json()["serverId"]
    # A legacy session for the raw challenge must not satisfy a v2 request.
    joined[sid] = "Steve"
    response = client.post("/v1/auth/verify", json={
        "username": "Steve", "serverId": sid, "clientNonce": CLIENT_NONCE,
        "proof": sid,
    })
    assert response.status_code == 401
    assert requests == [derive_session_server_id(sid, CLIENT_NONCE)]
    # Failed v2 consumes the challenge too, and never retries legacy hasJoined.
    assert client.post("/v1/auth/verify", json={
        "username": "Steve", "serverId": sid,
    }).status_code == 401
    assert len(requests) == 1


def test_v2_requires_an_issued_challenge_not_just_a_joined_proof(auth_session) -> None:
    client, joined, requests = auth_session
    joined[SESSION_SERVER_ID] = "Steve"
    for sid in (SERVER_ID, SESSION_SERVER_ID):
        response = client.post("/v1/auth/verify", json={
            "username": "Steve", "serverId": sid, "clientNonce": CLIENT_NONCE,
        })
        assert response.status_code == 401
    assert requests == []


@pytest.mark.parametrize("nonce", [
    None, "", "a" * 63, "a" * 65, "A" * 64, "g" * 64, "a" * 64 + "\n", 123,
])
def test_invalid_present_nonce_never_downgrades_to_legacy(auth_session, nonce) -> None:
    client, joined, requests = auth_session
    sid = client.get("/v1/auth/challenge").json()["serverId"]
    joined[sid] = "Steve"
    response = client.post("/v1/auth/verify", json={
        "username": "Steve", "serverId": sid, "clientNonce": nonce,
    })
    assert response.status_code == 400
    assert requests == []


def test_legacy_no_nonce_remains_supported_on_v2_backend(auth_session) -> None:
    client, joined, requests = auth_session
    sid = client.get("/v1/auth/challenge").json()["serverId"]
    joined[sid] = "Steve"
    body = {"username": "Steve", "serverId": sid}
    response = client.post("/v1/auth/verify", json=body)
    assert response.status_code == 200, response.text
    assert response.json()["uuid"] == UUID
    headers = {"Authorization": f"Bearer {response.json()['token']}"}
    assert client.get("/v2/observation-window", headers=headers).status_code == 200
    assert client.get("/v1/exchange/account", headers=headers).status_code == 401
    assert requests == [sid]
    assert client.post("/v1/auth/verify", json=body).status_code == 401
    assert requests == [sid]


def test_financial_scope_requires_distinct_one_shot_v2_mojang_proof(auth_session):
    client, joined, requests = auth_session
    regular = "/v1/auth"
    finance = "/v1/auth/financial"
    challenge = client.get(finance + "/challenge")
    assert challenge.headers["cache-control"] == "no-store"
    assert challenge.json()["authVersion"] == 2
    financial_sid = challenge.json()["serverId"]
    regular_sid = client.get(regular + "/challenge").json()["serverId"]
    bodies = [
        {"username": "Steve", "serverId": sid, "clientNonce": CLIENT_NONCE}
        for sid in (regular_sid, financial_sid)
    ]
    proofs = [derive_session_server_id(body["serverId"], CLIENT_NONCE) for body in bodies]
    joined.update(dict.fromkeys(proofs, "Steve"))
    joined[financial_sid] = "Steve"  # A raw legacy join is not sufficient.
    for endpoint, body in ((regular, bodies[1]), (finance, bodies[0])):
        assert client.post(endpoint + "/verify", json=body).status_code == 401
    assert client.post(finance + "/verify", json={
        "username": "Steve", "serverId": financial_sid,
    }).status_code == 400
    assert requests == []

    standard_response = client.post(regular + "/verify", json=bodies[0])
    assert standard_response.status_code == 200
    standard = standard_response.json()
    assert standard["expiresIn"] == 86400 and "scope" not in standard
    standard_headers = {"Authorization": f"Bearer {standard['token']}", "X-Exchange-Account": UUID}
    financial_response = client.post(finance + "/verify", json=bodies[1], headers=standard_headers)
    assert financial_response.status_code == 200
    assert financial_response.headers["cache-control"] == "no-store"
    financial = financial_response.json()
    assert financial["scope"] == FINANCIAL_SCOPE and financial["expiresIn"] == 600
    assert 595 <= financial["expiresAt"] - int(time.time()) <= 600
    token = financial["token"]
    assert verify_token(SECRET, token) is None
    assert verify_token(SECRET, standard["token"], scope=FINANCIAL_SCOPE) is None
    assert verify_token(SECRET, token, financial["expiresAt"] - 1, scope=FINANCIAL_SCOPE).uuid == UUID
    assert verify_token(SECRET, token, financial["expiresAt"], scope=FINANCIAL_SCOPE) is None
    assert client.post(finance + "/verify", json=bodies[1]).status_code == 401
    assert requests == proofs

    financial_headers = {**standard_headers, "Authorization": f"Bearer {token}"}
    for path in ("/v1/exchange/account", "/v1/exchange/wallet"):
        assert client.get(path, headers=standard_headers).status_code == 401
        assert client.get(path, headers=financial_headers).json()["uuid"] == UUID
    for path, body in (
        ("/v1/exchange/orders", {
            "clientOrderId": "regular-bearer", "symbol": "YLW", "side": "buy", "type": "limit",
            "quantity": 1, "price": 100,
        }),
        ("/v1/exchange/wallet/withdrawals", {"requestId": "a" * 32, "diamonds": 1}),
    ):
        assert client.post(path, headers=standard_headers, json=body).status_code == 401
    assert client.get("/v2/observation-window", headers=standard_headers).status_code == 200
    assert client.get("/v2/observation-window", headers=financial_headers).status_code == 401


@pytest.mark.parametrize("field,value", [
    ("serverId", "a" * 40 + "\n"),
    ("serverId", "A" * 40),
    ("username", "Steve\n"),
])
def test_verify_requires_exact_challenge_and_username_format(auth_session, field, value) -> None:
    client, _, requests = auth_session
    body = {"username": "Steve", "serverId": SERVER_ID, "clientNonce": CLIENT_NONCE}
    response = client.post("/v1/auth/verify", json={**body, field: value})
    assert response.status_code == 401
    assert requests == []


def test_expired_challenges_cannot_be_consumed(monkeypatch: pytest.MonkeyPatch) -> None:
    now = 100.0
    monkeypatch.setattr("app.auth.time.monotonic", lambda: now)
    store = ChallengeStore(ttl_seconds=120)
    sid = store.create()
    now = 220.0
    assert store.consume(sid) is False
    assert store.consume(sid) is False
