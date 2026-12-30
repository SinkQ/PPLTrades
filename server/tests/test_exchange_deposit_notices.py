import time

import httpx
import pytest
from fastapi.testclient import TestClient

from app.auth import issue_token
from app.exchange import ExchangeConfig
from app.main import create_app
from test_site_login_mc import SECRET, UUID, make_settings

PATH = "/v1/exchange/wallet/deposit-notices"
BODY = {"requestId": "a" * 32, "diamonds": 12345}


@pytest.fixture
def office_client(tmp_path, monkeypatch):
    monkeypatch.setenv("PPLTRADES_OFFICE_WALLET", "1")
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE", raising=False)
    settings = make_settings(tmp_path, exchange=ExchangeConfig(enabled=False))
    with TestClient(create_app(settings)) as client:
        yield client


def mod_auth(uuid=UUID, nickname="ServerNick", scope="financial"):
    return {
        "Authorization": "Bearer " + issue_token(
            SECRET, uuid, nickname, int(time.time()) + 600, scope=scope,
        ),
        "X-Exchange-Account": uuid,
    }


def rows(client, sql, args=()):
    return client.app.state.db._tx(lambda conn: [tuple(row) for row in conn.execute(sql, args)])


def test_notice_is_idempotent_durable_and_does_not_change_balances(office_client):
    headers = mod_auth()
    expected = {"requestId": BODY["requestId"], "diamonds": BODY["diamonds"], "ok": True}

    response = office_client.post(PATH, headers=headers, json=BODY)
    assert response.status_code == 200, response.text
    assert response.headers["cache-control"] == "no-store"
    assert response.json() == expected
    assert office_client.post(PATH, headers=headers, json=BODY).json() == expected
    mismatch = office_client.post(PATH, headers=headers, json={**BODY, "diamonds": 3})
    assert mismatch.status_code == 409
    rate_limited = office_client.post(
        PATH, headers=headers, json={"requestId": "b" * 32, "diamonds": 5},
    )
    assert rate_limited.status_code == 429

    assert rows(
        office_client,
        "SELECT uuid,request_id,nickname,diamonds FROM ex_office_deposit_notices",
    ) == [(UUID, BODY["requestId"], "ServerNick", BODY["diamonds"])]
    assert rows(office_client, "SELECT account,asset,available,reserved FROM ex_balances") == []


def test_notice_uses_server_identity_and_retry_survives_restart(office_client, tmp_path):
    headers = mod_auth()
    # Client-provided UUID and nickname are forbidden by the shared strict model.
    invalid = office_client.post(PATH, headers=headers, json={**BODY, "uuid": "f" * 32})
    assert invalid.status_code == 400

    settings = office_client.app.state.settings
    assert office_client.post(PATH, headers=headers, json=BODY).status_code == 200
    with TestClient(create_app(settings)) as restarted:
        duplicate = restarted.post(PATH, headers=headers, json=BODY)
        assert duplicate.status_code == 200
        assert duplicate.json() == {"requestId": BODY["requestId"], "diamonds": 12345, "ok": True}
        assert rows(restarted, "SELECT COUNT(*) FROM ex_office_deposit_notices") == [(1,)]


def test_notice_requires_financial_identity(office_client):
    assert office_client.post(PATH, headers=mod_auth(scope="standard"), json=BODY).status_code == 401
    headers = mod_auth()
    headers["X-Exchange-Account"] = "b" * 32
    assert office_client.post(PATH, headers=headers, json=BODY).status_code == 409
    assert office_client.post(PATH, headers={**mod_auth(), "Origin": "https://example.test"},
                              json=BODY).status_code == 401
