import hashlib
import sqlite3
import time
from contextlib import closing
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from app import config, main, ratelimit
from app.api_keys import MAX_ACTIVE_KEYS
from app.auth import issue_token
from app.exchange import ExchangeConfig, UNITS
from test_exchange_engine import credit_vault
from test_site_login_mc import SESSION, UUID, make_settings
from tests.test_api import SECRET, token
from tests.test_shop import BUYER, OTHER, SELLER, barrel, send, shop

SITE = "/v1/site-api-keys"
SHOP = "/v1/api/shop"
WALLET = "/v1/api/wallet"
ORIGIN = config.SITE_LOGIN_ORIGIN
SCOPES = ["shop:read", "events:read", "events:ack", "barrels:remove",
          "wallet:read", "wallet:withdraw", "wallet:deposit"]
BODY = {"name": "integration", "scopes": ["shop:read"], "days": 1}
WITHDRAWAL = {"requestId": "a" * 32, "diamonds": 3}


@pytest.fixture
def application(tmp_path, monkeypatch):
    def create(*, wallet=False):
        monkeypatch.setenv("PPLTRADES_OFFICE_WALLET", "1" if wallet else "0")
        return main.create_app(make_settings(
            tmp_path, secret=SECRET, exchange=ExchangeConfig(enabled=True, allowed_uuids=frozenset({"*"})),
        ))

    return create


def website(app, uuid=UUID, nickname="Steve", origin=ORIGIN):
    session = app.state.site_logins.create_verified_session(uuid, nickname, None, None)
    return {
        "Origin": origin, "Sec-Fetch-Site": "same-origin", "X-Exchange-Account": uuid,
        "Cookie": f"{SESSION}={session}",
    }


def bearer(secret):
    return {"Authorization": f"Bearer {secret}"}


def check(response, status=200):
    assert response.status_code == status, response.text
    assert response.headers["cache-control"] == "no-store"
    return response.json()


def create_key(client, site, **fields):
    return check(client.post(SITE, headers=site, json={**BODY, **fields}))


def test_key_lifecycle_uses_site_session_and_never_lists_secret(application, monkeypatch):
    app = application()
    with TestClient(app, base_url=ORIGIN) as client:
        site = website(app)
        other = website(app, OTHER, "Other")
        check(client.get(SITE), 401)
        check(client.get(SITE, headers={**site, "X-Exchange-Account": OTHER}), 409)
        check(client.post(SITE, headers={**site, "Sec-Fetch-Site": "same-site"}, json=BODY), 403)
        check(client.post(SITE, headers={**site, "Origin": config.SITE_LOGIN_MIRROR_ORIGIN}, json=BODY), 403)
        check(client.post(SITE, headers=site, data=BODY), 415)
        check(client.post(SITE, headers={**site, "Content-Type": "application/json"},
                          content='{"days":1,"days":2}'), 400)
        assert check(client.get(SITE, headers=site)) == {"keys": [], "scopes": SCOPES[:4]}

        issued = create_key(client, site, name=" integration ")
        key, secret = issued["key"], issued["token"]
        assert set(issued) == {"key", "token"}
        assert key == {"id": key["id"], "name": "integration", "scopes": ["shop:read"],
                       "createdAt": key["createdAt"], "expiresAt": key["createdAt"] + 86400,
                       "lastUsedAt": None, "revokedAt": None}
        assert isinstance(key["id"], str) and isinstance(key["createdAt"], int)
        stored = app.state.db._tx(lambda conn: conn.execute("SELECT * FROM player_api_keys").fetchone())
        assert stored["token_hash"] == hashlib.sha256(secret.encode("ascii")).digest()
        assert secret not in repr(dict(stored))
        assert secret not in client.get(SITE, headers=site).text
        assert check(client.get(SITE, headers=other))["keys"] == []
        check(client.post(SITE + "/revoke", headers=other, json={"id": key["id"]}), 404)

        check(client.get(SHOP, headers=bearer(secret)))
        listed, = check(client.get(SITE, headers=site))["keys"]
        assert listed["lastUsedAt"] >= key["createdAt"]
        assert check(client.post(SITE + "/revoke", headers=site, json={"id": key["id"]})) == {"revoked": True}
        assert check(client.post(SITE + "/revoke", headers=site, json={"id": key["id"]})) == {"revoked": True}
        assert check(client.get(SITE, headers=site))["keys"][0]["revokedAt"] >= listed["lastUsedAt"]
        check(client.get(SHOP, headers=bearer(secret)), 401)

        expiring = create_key(client, site)
        with monkeypatch.context() as clock:
            clock.setattr(time, "time", lambda: expiring["key"]["expiresAt"])
            check(client.get(SHOP, headers=bearer(expiring["token"])), 401)


def test_credentials_are_not_interchangeable_and_no_store_applies_with_root_path(application):
    app = application()
    prefix = "/v1/exchange/prefix"
    with TestClient(app, base_url=ORIGIN, root_path=prefix) as client:
        site = website(app)
        check(client.post(prefix + SITE, headers={"Cookie": site["Cookie"], "X-Exchange-Account": UUID},
                          json=BODY), 403)
        api = bearer(create_key(client, site)["token"])
        check(client.get(prefix + SHOP, headers=api))
        check(client.get(SHOP, headers=site), 401)
        check(client.get(SHOP, headers={**site, **api}), 401)
        check(client.get(SHOP, headers=[*api.items(), *api.items()]), 401)
        check(client.get(SHOP, headers=token(UUID)), 401)
        financial = issue_token(SECRET, UUID, "Steve", int(time.time()) + 600, scope="financial")
        check(client.get(SHOP, headers=bearer(financial)), 401)
        check(client.get(SHOP, headers=bearer("admin")), 401)
        check(client.get(SHOP, params={"token": api["Authorization"]}), 401)
        check(client.get(SITE, headers={**site, **api}), 401)
        check(client.get(SITE, headers={**site, **token(UUID)}), 401)
        assert client.get("/v1/shop", headers=api).status_code == 401
        assert client.get("/v1/exchange/account", headers=api).status_code == 401
        assert client.get("/v1/prices").status_code == 200
        assert client.get("/v1/listings", params={"key": "diamond"}).status_code == 200
        check(client.get(WALLET, headers=api), 404)
        check(client.post(SITE, headers=site, json={**BODY, "scopes": ["wallet:read"]}), 404)
        check(client.post(SHOP + "/events/ack", headers=api, data={"upTo": 1}), 415)
        check(client.post(SITE, headers={**site, "Content-Type": "application/json"},
                          content=b" " * (config.MAX_BODY_BYTES + 1)), 413)


def test_scopes_and_active_key_limit(application, monkeypatch):
    tick = [time.time()]
    monkeypatch.setattr(ratelimit, "time", SimpleNamespace(time=lambda: tick[0]))
    app = application()
    with TestClient(app, base_url=ORIGIN) as client:
        site = website(app)
        for field in ({"days": 0}, {"days": 366}, {"scopes": []}, {"scopes": ["admin"]},
                      {"confirmWithdrawal": "true"}, {"name": "   "}, {"uuid": OTHER}):
            check(client.post(SITE, headers=site, json={**BODY, **field}), 400)
        keys = [create_key(client, site) for _ in range(5)]
        check(client.post(SITE, headers=site, json=BODY), 429)
        # Move only the limiter's clock; do not expire site sessions or keys.
        tick[0] += 61
        keys.extend(create_key(client, site) for _ in range(MAX_ACTIVE_KEYS - 5))
        tick[0] += 61
        check(client.post(SITE, headers=site, json=BODY), 409)
        check(client.post(SITE + "/revoke", headers=site, json={"id": keys[0]["key"]["id"]}))
        create_key(client, site, days=365)


def test_shop_keys_exclude_linked_friends_and_cannot_mutate_their_data(application):
    app = application()
    with TestClient(app, base_url=ORIGIN) as client:
        own = website(app, SELLER, "Seller_1")
        friend = website(app, OTHER, "Other")
        auth = bearer(create_key(client, own, scopes=SCOPES[:4])["token"])
        friend_auth = bearer(create_key(client, friend, scopes=["events:read"])["token"])
        restricted = bearer(create_key(client, own)["token"])
        check(client.get(SHOP + "/events", headers=restricted), 403)
        check(client.get(SHOP, headers=friend_auth), 403)
        check(client.get(SHOP, headers={**auth, "X-Exchange-Account": OTHER}), 409)

        for uuid, nickname, target in [(SELLER, "Seller_1", "Other"), (OTHER, "Other", "Seller_1")]:
            client.post("/v1/shop/friends/add", headers=token(uuid, nickname),
                        json={"name": target}).raise_for_status()
        other_sign = ["Незерит", "1 шт - 9 алм", "", "Other"]
        send(client, SELLER, "Seller_1", barrel(10, payment=0))
        send(client, OTHER, "Other", barrel(10, x=20, sign=other_sign, payment=0))
        send(client, BUYER, "Buyer", barrel(10, payment=0), barrel(7, payment=27, phase="close"),
             barrel(10, x=20, sign=other_sign, payment=0),
             barrel(7, x=20, sign=other_sign, payment=27, phase="close"))
        assert {b["x"] for b in shop(client)["barrels"]} == {10, 20}
        assert [b["x"] for b in check(client.get(SHOP, headers=auth, params={"uuid": OTHER}))["barrels"]] == [10]
        assert [e["x"] for e in check(client.get(SHOP + "/events", headers=auth))["events"]] == [10]
        assert check(client.post(SHOP + "/events/ack", headers=auth, json={"upTo": 2**63 - 1})) == {"acked": 1}
        assert check(client.get(SHOP + "/events", headers=friend_auth))["unread"] == 1
        place = {"dimension": "minecraft:overworld", "x": 20, "y": 64, "z": -5}
        assert check(client.post(SHOP + "/barrels/remove", headers=auth, json=place)) == {"removed": False}
        assert check(client.post(SHOP + "/barrels/remove", headers=auth, json={**place, "x": 10})) == {"removed": True}


def test_wallet_key_needs_confirmation_and_shares_financial_idempotency(application, monkeypatch):
    app = application(wallet=True)
    with TestClient(app, base_url=ORIGIN) as client:
        site = website(app)
        assert check(client.get(SITE, headers=site))["scopes"] == SCOPES
        check(client.post(SITE, headers=site, json={**BODY, "scopes": ["wallet:withdraw"]}), 400)
        issued = create_key(client, site, scopes=SCOPES[4:], confirmWithdrawal=True)
        auth = bearer(issued["token"])
        readonly = bearer(create_key(client, site, scopes=["wallet:read"])["token"])
        check(client.post(WALLET + "/withdrawals", headers=readonly, json=WITHDRAWAL), 403)
        check(client.post(WALLET + "/withdrawals", headers=auth, json={**WITHDRAWAL, "uuid": OTHER}), 400)
        check(client.get(WALLET, headers={**auth, "X-Exchange-Account": OTHER}), 409)
        assert check(client.get(WALLET, headers=auth))["uuid"] == UUID
        credit_vault(app.state.db, UUID, 10, "wallet-fund")
        local = config.SITE_LOGIN_LOCAL_ORIGIN
        operator = TestClient(app, base_url=local, client=("127.0.0.1", 50000))
        operator.post("/v1/admin/exchange/custody", headers={"X-Admin-Token": "admin", "Origin": local},
                      json={"account": UUID, "kind": "deposit", "diamonds": 10,
                            "reference": "wallet-deposit"}).raise_for_status()

        # At the first financial mutation, an independent connection can still
        # see the pre-auth timestamp and cannot commit a competing revocation.
        withdraw = app.state.exchange.office_withdraw
        last_used = check(client.get(SITE, headers=site))["keys"]
        expected = next(k["lastUsedAt"] for k in last_used if k["id"] == issued["key"]["id"])

        def verify_atomic(conn, uuid, body):
            assert conn.in_transaction
            with closing(sqlite3.connect(app.state.settings.db_path, timeout=0)) as competitor:
                row = competitor.execute("SELECT last_used_at FROM player_api_keys WHERE id=?",
                                         (issued["key"]["id"],)).fetchone()
                assert row == (expected,)
                with pytest.raises(sqlite3.OperationalError, match="locked"):
                    competitor.execute("BEGIN IMMEDIATE")
            return withdraw(conn, uuid, body)

        with monkeypatch.context() as probe:
            probe.setattr(app.state.exchange, "office_withdraw", verify_atomic)
            probe.setattr(time, "time", lambda: expected + 1)
            first = check(client.post(WALLET + "/withdrawals", headers=auth, json=WITHDRAWAL))
        assert first == check(client.post(WALLET + "/withdrawals", headers=auth, json=WITHDRAWAL))
        assert first == check(client.post("/v1/site-wallet/withdrawals", headers=site, json=WITHDRAWAL))
        check(client.post(WALLET + "/withdrawals", headers=auth, json={**WITHDRAWAL, "diamonds": 4}), 409)
        assert check(client.get(WALLET, headers=auth))["diamonds"]["available"] == 7 * UNITS

        assert check(client.post(WALLET + "/deposit-notices", headers=auth, json=WITHDRAWAL)) == {
            **WITHDRAWAL, "ok": True,
        }
        assert check(client.post("/v1/site-wallet/deposit-notices", headers=site, json=WITHDRAWAL)) == {
            **WITHDRAWAL, "ok": True,
        }
        check(client.post(WALLET + "/deposit-notices", headers=auth,
                          json={**WITHDRAWAL, "requestId": "b" * 32}), 429)
        assert app.state.db._tx(lambda conn: tuple(conn.execute(
            "SELECT uuid,nickname FROM ex_office_deposit_notices"
        ).fetchone())) == (UUID, "Steve")
        assert check(client.get(WALLET, headers=auth))["diamonds"]["available"] == 7 * UNITS
        check(client.post(SITE + "/revoke", headers=site, json={"id": issued["key"]["id"]}))
        check(client.post(WALLET + "/withdrawals", headers=auth, json=WITHDRAWAL), 401)


def test_banned_key_owner_cannot_use_key(application):
    app = application()
    with TestClient(app, base_url=ORIGIN) as client:
        site = website(app)
        auth = bearer(create_key(client, site)["token"])
        client.post("/v1/admin/bans", headers={"X-Admin-Token": "admin"}, json={"uuid": UUID}).raise_for_status()
        check(client.get(SHOP, headers=auth), 403)
        check(client.get(SITE, headers=site), 401)
