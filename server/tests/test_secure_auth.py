from collections.abc import Iterator
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.auth import ChallengeStore, derive_session_server_id, verify_token
from app.config import Settings
from app.main import create_app

SECRET = "test-secret-0123456789"
UUID = "0123456789abcdef0123456789abcdef"
SERVER_ID = "0123456789abcdef0123456789abcdef01234567"
CLIENT_NONCE = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
# SHA-256 of the ASCII string ppltrades-auth-v2:<SERVER_ID>:<CLIENT_NONCE>,
# truncated to the first 40 lowercase hex characters (not signed Minecraft SHA-1).
SESSION_SERVER_ID = "9adc201261739e42e1bee1e8eb5d91ec5d7de7c3"


@pytest.fixture
def auth_session(tmp_path: Path) -> Iterator[tuple[TestClient, dict[str, str], list[str]]]:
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
    assert requests == [sid]
    assert client.post("/v1/auth/verify", json=body).status_code == 401
    assert requests == [sid]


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
