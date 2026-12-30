"""HTTP tests for /v1/exchange/* and /v1/admin/exchange/*."""

import time
from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi.testclient import TestClient

from app import config
from app.auth import issue_token
from app.config import Settings
from app.exchange import ExchangeConfig
from app.main import create_app
from test_exchange_engine import credit_vault

SECRET = "exchange-api-test-secret-0123456789"
ADMIN = {"X-Admin-Token": "exchange-admin"}
ALICE = "0123456789abcdef0123456789abcdef"
BOB = "fedcba9876543210fedcba9876543210"
SITE = {"Origin": config.SITE_LOGIN_ORIGIN, "Sec-Fetch-Site": "same-origin"}


def bearer(uuid, name="Steve", *, scope="financial"):
    return {"Authorization": "Bearer " + issue_token(
        SECRET, uuid, name, int(time.time()) + 600, scope=scope,
    )}


def make_client(tmp_path, **cfg):
    exchange = ExchangeConfig(**{"enabled": True, "margin_enabled": True, "allowed_uuids": frozenset({"*"}), **cfg})
    settings = Settings(secret=SECRET, admin_token=ADMIN["X-Admin-Token"],
                        db_path=str(tmp_path / "api.sqlite3"), exchange=exchange)
    return TestClient(create_app(settings), base_url="https://ppltrades.pages.dev")


@pytest.fixture
def client(tmp_path):
    with make_client(tmp_path) as c:
        yield c


def admin(client, path, body):
    response = client.post("/v1/admin/exchange" + path, headers=ADMIN, json=body)
    assert response.status_code == 200, response.text
    return response.json()


def fund(client, uuid, diamonds, reference):
    credit_vault(client.app.state.db, uuid, diamonds, "fund-" + reference)
    return admin(client, "/custody", {"account": uuid, "kind": "deposit", "diamonds": diamonds, "reference": reference})


def place(client, uuid, cid, side, qty, price=None, **extra):
    body = {"clientOrderId": cid, "symbol": "YLW", "side": side, "type": "limit" if price else "market",
            "quantity": qty, **({"price": price} if price else {}), **extra}
    return client.post("/v1/exchange/orders", headers=bearer(uuid), json=body)


def test_office_independent_of_trading(tmp_path, monkeypatch):
    path = "/v1/exchange/wallet"
    headers = {**bearer(ALICE), "X-Exchange-Account": ALICE}
    with make_client(tmp_path, enabled=False, margin_enabled=False) as c:
        assert c.get(path, headers=headers).status_code == 404
    monkeypatch.setenv("PPLTRADES_OFFICE_WALLET", "1")
    monkeypatch.setenv("PPLTRADES_MOH_DEPOSIT", "Follow bank instructions")
    with make_client(tmp_path, enabled=False, margin_enabled=False) as c:
        operator = TestClient(c.app, base_url=config.SITE_LOGIN_LOCAL_ORIGIN, client=("127.0.0.1", 50000),
                              headers={"Origin": config.SITE_LOGIN_LOCAL_ORIGIN})
        assert c.get("/v1/admin/vault", headers=ADMIN).status_code == 404
        assert c.get("/v1/admin/exchange", headers=ADMIN).status_code == 404
        fund(operator, ALICE, 12, "initial")
        cfg = c.get("/v1/config").json()
        assert cfg["officeWallet"] and cfg["mohBank"]["deposit"] and not cfg["mohBank"]["withdraw"]
        assert c.get(path).status_code == 401
        assert c.get(path, headers={**headers, "X-Exchange-Account": BOB}).status_code == 409
        assert c.get(path, headers=headers).json()["diamonds"]["available"] == 1200
        withdrawal_headers = {**bearer(ALICE), "X-Exchange-Account": ALICE}
        body = {"requestId": "a" * 32, "diamonds": 7}
        def send(**patch):
            return c.post(path + "/withdrawals", json={**body, **patch}, headers=withdrawal_headers)
        assert send(diamonds=13).status_code == 409
        assert send(uuid=BOB).status_code in (400, 422)
        assert send(diamonds=0).status_code in (400, 422)
        result = send()
        assert result.status_code == 200, result.text
        assert result.json()["status"] == "reserved"
        assert send().json() == result.json()
        assert send(diamonds=6).status_code == 409
        assert send(requestId="b" * 32, diamonds=1).status_code == 409
        account = c.get(path, headers=headers).json()
        assert account["withdrawal"] == result.json() and account["diamonds"]["available"] == 500
        assert c.app.state.db._tx(lambda conn: tuple(conn.execute(
            "SELECT available,reserved FROM vault_balances WHERE uuid=? AND asset_id='diamond'", (ALICE,)
        ).fetchone())) == (0, 7)
        operation = f"/v1/admin/vault/withdrawals/{result.json()['id']}"
        for action, expected in (("ready", "ready"), ("complete", "completed")):
            assert operator.post(f"{operation}/{action}", headers=ADMIN, json={}).status_code == 200
            assert c.get(path, headers=headers).json()["withdrawal"]["status"] == expected
        assert send().json()["status"] == "completed"
        assert c.get(path, headers=headers).json()["diamonds"]["available"] == 500
        second = send(requestId="b" * 32, diamonds=2).json()
        history = c.get(path, headers=headers).json()
        assert history["withdrawal"] == second == history["withdrawals"][0]
        assert [row["status"] for row in history["withdrawals"]] == ["reserved", "completed"]
        other = c.get(path, headers={**bearer(BOB), "X-Exchange-Account": BOB}).json()
        assert other["withdrawals"] == [] and other["withdrawal"] is None
        assert operator.post(f"/v1/admin/vault/withdrawals/{second['id']}/cancel", headers=ADMIN, json={}).status_code == 200
        assert c.get(path, headers=headers).json()["withdrawals"][0]["status"] == "cancelled"


def test_public_market_data_is_cacheable_and_seeded(client):
    response = client.get("/v1/exchange/instruments")
    assert response.status_code == 200
    assert response.headers["cache-control"] == "public, max-age=10"
    assert [i["symbol"] for i in response.json()["instruments"]] == ["YLW", "RED", "BLU", "GRN"]
    market = client.get("/v1/exchange/market", params={"symbol": "YLW"})
    assert market.headers["cache-control"] == "public, max-age=2"
    assert market.headers["vary"] == "Authorization, Cookie"
    assert market.json()["account"] is None and market.json()["unitsPerDiamond"] == 100
    candles = client.get("/v1/exchange/candles", params={"symbol": "YLW", "interval": "1m"})
    assert candles.status_code == 200 and candles.json()["candles"] == []
    assert client.get("/v1/exchange/market", params={"symbol": "../x"}).status_code == 400
    assert client.get("/v1/exchange/market", params={"symbol": "ZZZ"}).status_code == 404


def test_trade_flow_with_bearer_and_combined_market_endpoint(client):
    fund(client, ALICE, 100, "a1")
    admin(client, "/shares", {"uuid": BOB, "symbol": "YLW", "kind": "issue", "quantity": 50, "reference": "s1"})
    sell = place(client, BOB, "b1", "sell", 10, 500)
    assert sell.status_code == 200, sell.text
    assert sell.headers["cache-control"] == "no-store"
    buy = place(client, ALICE, "a1", "buy", 4, 500)
    assert buy.json()["order"]["status"] == "filled"
    again = place(client, ALICE, "a1", "buy", 4, 500)
    assert again.json()["duplicate"] is True
    market = client.get("/v1/exchange/market", params={"symbol": "YLW"}, headers=bearer(ALICE))
    assert market.headers["cache-control"] == "no-store"
    body = market.json()
    assert body["account"]["uuid"] == ALICE
    assert body["account"]["holdings"] == [{"symbol": "YLW", "available": 4, "reserved": 0}]
    history = client.get("/v1/exchange/history", headers=bearer(ALICE)).json()
    assert {e["kind"] for e in history["entries"]} >= {"deposit", "trade"}
    orders = client.get("/v1/exchange/orders", headers=bearer(ALICE)).json()["orders"]
    assert orders[0]["status"] == "filled"
    cancel = client.post(f"/v1/exchange/orders/{sell.json()['order']['id']}/cancel",
                         headers=bearer(BOB), json={})
    assert cancel.json()["order"]["status"] == "cancelled"
    dash = client.get("/v1/admin/exchange", headers=ADMIN).json()
    assert dash["conservation"]["ok"], dash["conservation"]


def test_strict_json_and_validation(client):
    raw = client.post("/v1/exchange/orders",
                      headers={**bearer(ALICE), "Content-Type": "application/json"},
                      content=b'{"clientOrderId":"x","clientOrderId":"y"}')
    assert raw.status_code == 400 and raw.json()["error"] == "invalid JSON object"
    extra = place(client, ALICE, "e1", "buy", 1, 500, hack=True)
    assert extra.status_code == 400
    as_string = client.post("/v1/exchange/orders", headers=bearer(ALICE), json={
        "clientOrderId": "s", "symbol": "YLW", "side": "buy", "type": "limit", "quantity": "1", "price": 500})
    assert as_string.status_code == 400
    floaty = client.post("/v1/exchange/orders", headers=bearer(ALICE), json={
        "clientOrderId": "f", "symbol": "YLW", "side": "buy", "type": "limit", "quantity": 1, "price": 5.5})
    assert floaty.status_code == 400


def test_auth_required_and_site_cookie_csrf(client):
    assert client.get("/v1/exchange/account").status_code == 401
    assert client.post("/v1/exchange/orders", json={}).status_code == 403  # no credential, no origin
    assert client.post("/v1/exchange/orders", headers=SITE, json={}).status_code in (400, 401)
    bad = client.get("/v1/exchange/account", headers={"Authorization": "Bearer nope"})
    assert bad.status_code == 401
    # A browser cookie without a same-site origin cannot write.
    client.cookies.set("__Host-ppltrades_site", "whatever")
    cross = client.post("/v1/exchange/orders/cancel-all", headers={"Origin": "https://evil.example"}, json={})
    assert cross.status_code == 403
    missing = client.post("/v1/exchange/orders/cancel-all", json={})
    assert missing.status_code == 403
    same = client.post("/v1/exchange/orders/cancel-all", headers=SITE, json={})
    assert same.status_code == 401  # passes CSRF, but the cookie is not a live session
    client.cookies.clear()


def test_site_session_and_mod_share_one_account(tmp_path):
    with make_client(tmp_path) as client:
        start = client.post("/v1/site-login/start", headers=SITE, json={"nickname": "Steve"})
        assert start.status_code == 200, start.text
        assert client.post("/v1/site-login/approve", headers=bearer(ALICE),
                           json={"code": start.json()["code"]}).status_code == 200
        assert client.post("/v1/site-login/status", headers=SITE, json={}).json()["status"] == "authenticated"
        fund(client, ALICE, 7, "a1")
        site = client.get("/v1/exchange/account", headers=SITE).json()
        client.cookies.clear()
        mod = client.get("/v1/exchange/account", headers=bearer(ALICE)).json()
        assert site["diamonds"] == mod["diamonds"] and site["diamonds"]["withdrawableDiamonds"] == 7


def test_kill_switch_and_allowlist(tmp_path):
    with make_client(tmp_path, enabled=False) as client:
        fund(client, ALICE, 10, "a1")
        assert place(client, ALICE, "x", "buy", 1, 500).status_code == 503
        assert client.get("/v1/exchange/account", headers=bearer(ALICE)).status_code == 200
    with make_client(tmp_path, allowed_uuids=frozenset({BOB})) as client:
        assert place(client, ALICE, "y", "buy", 1, 500).status_code == 403


def test_admin_requires_token_and_instrument_crud(client):
    assert client.get("/v1/admin/exchange").status_code == 401
    assert client.post("/v1/admin/exchange/custody", json={}).status_code in (400, 401)
    created = admin(client, "/instruments", {"symbol": "PNK", "name": "Розовый автомат", "nameEn": "Pink Vending",
                                             "authorizedShares": 1000, "refPrice": 300})
    assert created["instrument"]["refPrice"] == 300
    symbols = [i["symbol"] for i in client.get("/v1/exchange/instruments").json()["instruments"]]
    assert "PNK" in symbols
    halted = admin(client, "/instruments/PNK/halt", {"reason": "test halt"})
    assert halted["instrument"]["status"] == "halted"
    assert admin(client, "/instruments/PNK/resume", {})["instrument"]["status"] == "active"
    updated = admin(client, "/instruments/PNK", {"takerFeeBps": 30})
    assert updated["instrument"]["takerFeeBps"] == 30
    assert admin(client, "/instruments/PNK/delist", {})["instrument"]["status"] == "delisted"
    bad = client.post("/v1/admin/exchange/shares", headers=ADMIN, json={
        "uuid": ALICE, "symbol": "YLW", "kind": "issue", "quantity": 50_001, "reference": "too-many"})
    assert bad.status_code == 409
    dup = fund(client, ALICE, 5, "d")
    assert admin(client, "/custody", {"account": ALICE, "kind": "deposit", "diamonds": 5, "reference": "d"})[
        "duplicate"] is True and dup["duplicate"] is False
    conflict = client.post("/v1/admin/exchange/custody", headers=ADMIN, json={
        "account": ALICE, "kind": "deposit", "diamonds": 6, "reference": "d"})
    assert conflict.status_code == 409
    over = client.post("/v1/admin/exchange/custody", headers=ADMIN, json={
        "account": ALICE, "kind": "withdraw", "diamonds": 6, "reference": "w"})
    assert over.status_code == 409
    credit_vault(client.app.state.db, BOB, 3, "fund-ins")
    assert admin(client, "/custody", {"account": "@insurance", "vaultUuid": BOB, "kind": "deposit", "diamonds": 3,
                                      "reference": "ins"})["duplicate"] is False
    assert admin(client, "/risk/run", {})["enabled"] is True


def test_custody_atomically_moves_only_available_vault_diamonds(client):
    db = client.app.state.db
    credit_vault(db, ALICE, 10, "physical-deposit")

    def balances():
        return db._tx(lambda conn: (
            conn.execute("SELECT available,reserved FROM vault_balances WHERE uuid=? AND asset_id='diamond'",
                         (ALICE,)).fetchone()[:],
            conn.execute("SELECT count(*) FROM vault_exchange_transfers").fetchone()[0],
        ))

    body = {"account": ALICE, "kind": "deposit", "diamonds": 11, "reference": "from-vault"}
    assert client.post("/v1/admin/exchange/custody", headers=ADMIN, json=body).status_code == 409
    assert balances() == ((10, 0), 0)
    assert client.get("/v1/exchange/account", headers=bearer(ALICE)).json()["diamonds"]["available"] == 0
    body["diamonds"] = 6
    assert not admin(client, "/custody", body)["duplicate"]
    assert admin(client, "/custody", body)["duplicate"]
    assert balances() == ((4, 0), 1)
    assert client.get("/v1/exchange/account", headers=bearer(ALICE)).json()["diamonds"]["available"] == 600
    admin(client, "/custody", {**body, "kind": "withdraw", "reference": "to-vault"})
    assert balances() == ((10, 0), 2)
    assert client.get("/v1/exchange/account", headers=bearer(ALICE)).json()["diamonds"]["available"] == 0


def test_interleaved_orders_never_overspend(client):
    fund(client, ALICE, 10, "a1")  # 1000 units: exactly one 1x1000 order + fee would not fit twice

    def attempt(i):
        return place(client, ALICE, f"p{i}", "buy", 1, 900).status_code

    with ThreadPoolExecutor(max_workers=8) as pool:
        codes = list(pool.map(attempt, range(8)))
    assert codes.count(200) == 1 and codes.count(409) == 7
    account = client.get("/v1/exchange/account", headers=bearer(ALICE)).json()
    assert account["diamonds"]["available"] + account["diamonds"]["reserved"] == 1000
    assert client.get("/v1/admin/exchange", headers=ADMIN).json()["conservation"]["ok"]


def test_closed_spot_pilot_two_players_and_separate_origin(tmp_path):
    origin = "https://pilot.example"
    site = {"Origin": origin, "Sec-Fetch-Site": "same-origin"}
    cfg = ExchangeConfig(enabled=True, spot_pilot=True, pilot_origin=origin, allowed_uuids=frozenset({ALICE, BOB}))
    settings = Settings(secret=SECRET, admin_token=ADMIN["X-Admin-Token"],
                        db_path=str(tmp_path / "pilot.sqlite3"), exchange=cfg)
    app = create_app(settings)
    with TestClient(app, base_url=origin) as browser:
        operator = TestClient(app, base_url=config.SITE_LOGIN_LOCAL_ORIGIN, client=("127.0.0.1", 50000),
                              headers={"Origin": config.SITE_LOGIN_LOCAL_ORIGIN})
        assert browser.get("/v1/admin/exchange", headers=ADMIN).status_code == 404
        assert browser.get("/v1/admin/vault", headers=ADMIN).status_code == 404
        page = browser.get("/v1/exchange/pilot")
        assert page.status_code == 200 and 'Биржа автоматов' in page.text
        assert "frame-ancestors 'none'" in page.headers["Content-Security-Policy"]
        assert page.headers["Cache-Control"] == "no-store"
        assert browser.get("/v1/exchange/pilot.js").status_code == 200
        assert browser.get("/v1/exchange/pilot.css").status_code == 200
        assert browser.get("/v1/exchange/instruments").json()["spotPilot"] is True
        assert browser.post("/v1/site-login/start", headers={**site, "Origin": ""}, json={"nickname": "Steve"}).status_code == 403
        start = browser.post("/v1/site-login/start", headers=site, json={"nickname": "Steve"})
        assert start.status_code == 200
        assert start.json()["spotPilot"] is True
        assert browser.post("/v1/site-login/approve", headers=bearer(ALICE),
                            json={"code": start.json()["code"]}).status_code == 200
        assert browser.post("/v1/site-login/status", headers=site, json={}).json()["status"] == "authenticated"
        navigation = {"Sec-Fetch-Site": "none"}
        assert browser.get("/v1/exchange/pilot", headers=navigation).status_code == 200
        assert browser.get("/v1/exchange/account", headers=navigation).status_code == 403
        added = operator.post("/v1/admin/vault/members", headers=ADMIN, json={
            "nickname": "Steve", "depositBox": "deposit-test", "pickupBox": "pickup-test"})
        assert added.status_code == 200 and added.json()["member"]["uuid"] == ALICE
        credited = operator.post("/v1/admin/vault/deposits", headers=ADMIN, json={
            "uuid": ALICE, "reference": "physically-received", "lines": [{"assetId": "diamond", "quantity": 100}]})
        assert credited.status_code == 200
        admin(operator, "/custody", {"account": ALICE, "kind": "deposit", "diamonds": 100, "reference": "pilot-in"})
        admin(operator, "/shares", {"uuid": BOB, "symbol": "YLW", "kind": "issue",
                                   "quantity": 10, "reference": "pilot-shares"})
        maker = place(browser, BOB, "maker", "sell", 3, 500)
        assert maker.status_code == 200
        url = "/v1/exchange/orders"
        order = {"clientOrderId": "pilot-first-buy", "symbol": "YLW", "side": "buy", "type": "market",
                 "quantity": 2, "maxSlippageBps": 100}
        assert browser.post(url, headers={**site, "X-Exchange-Account": BOB}, json=order).status_code == 409
        assert browser.post(url, headers={**site, "X-Exchange-Account": ALICE, "Origin": "https://other.example"},
                            json=order).status_code == 403
        assert browser.post(url, headers=site, json=order).status_code == 409
        account_headers = {**site, "X-Exchange-Account": ALICE}
        preview_route = "/v1/exchange/preview"
        preview_body = {key: value for key, value in order.items() if key != "clientOrderId"}
        wrong_account = browser.post(preview_route, headers={**site, "X-Exchange-Account": BOB}, json=preview_body)
        assert wrong_account.status_code == 409
        partial_response = browser.post(preview_route, headers=account_headers, json={**preview_body, "quantity": 5})
        assert partial_response.status_code == 200 and partial_response.headers["Cache-Control"] == "no-store"
        partial = partial_response.json()
        assert partial["executable"] and partial["remainingAction"] == "cancel"
        assert (partial["filledQuantity"], partial["remainingQuantity"], partial["estimatedFee"]) == (3, 2, 3)
        assert partial["reserveAsset"] == "DIA" and partial["reserveRequired"] > partial["estimatedTotal"]
        resting = browser.post(preview_route, headers=account_headers, json={
            "symbol": "YLW", "side": "buy", "type": "limit", "quantity": 2, "price": 490,
        }).json()
        assert resting["executable"] and resting["filledQuantity"] == 0 and resting["remainingAction"] == "rest"
        own = browser.post(preview_route, headers=bearer(BOB), json=preview_body).json()
        assert not own["executable"] and own["blockReason"] == "no_liquidity"
        assert browser.get(url, headers=account_headers).json()["orders"] == []
        assert browser.get("/v1/exchange/account", headers=account_headers).json()["diamonds"]["reserved"] == 0
        preview = browser.post(preview_route, headers=account_headers, json=preview_body).json()
        assert browser.post(url, headers=account_headers, json={**order, "margin": True}).status_code == 409
        assert browser.post("/v1/exchange/lending", headers=account_headers,
                            json={"asset": "DIA", "action": "supply"}).status_code == 409
        assert place(browser, "e" * 32, "outsider", "buy", 1, 500).status_code == 403
        filled = browser.post(url, headers=account_headers, json=order)
        assert filled.status_code == 200, filled.text
        receipt = filled.json()["order"]
        assert receipt["status"] == "filled"
        assert receipt["filledNotional"] == preview["estimatedNotional"]
        assert receipt["feesPaid"] == preview["estimatedFee"]
        assert receipt["averagePrice"] == preview["averagePrice"]
        market = browser.get("/v1/exchange/market?symbol=YLW", headers=site).json()
        assert market["account"]["holdings"] == [{"symbol": "YLW", "available": 2, "reserved": 0}]
        assert market["account"]["diamonds"]["withdrawableDiamonds"] == 89
        candles = browser.get("/v1/exchange/candles?symbol=YLW&interval=1d", headers=site).json()["candles"]
        assert len(candles) == 1
        assert {k: candles[0][k] for k in ("o", "h", "l", "c", "v")} == {
            "o": 500, "h": 500, "l": 500, "c": 500, "v": 2,
        }
        maker_id = maker.json()["order"]["id"]
        cancelled = browser.post(f"{url}/{maker_id}/cancel",
                         headers=bearer(BOB), json={})
        assert cancelled.json()["order"]["status"] == "cancelled"
        assert browser.get("/v1/exchange/account", headers=bearer(BOB)).json()["holdings"] == [
            {"symbol": "YLW", "available": 8, "reserved": 0},
        ]
        assert admin(operator, "/custody", {"account": ALICE, "kind": "withdraw", "diamonds": 89,
                                           "reference": "pilot-out"})["duplicate"] is False
        withdrawal = operator.post("/v1/admin/vault/withdrawals", headers=ADMIN, json={
            "uuid": ALICE, "reference": "physical-payout", "lines": [{"assetId": "diamond", "quantity": 89}]})
        assert withdrawal.status_code == 200
        operation = withdrawal.json()["operation"]
        assert operation["status"] == "reserved"
        for action, expected in (("ready", "ready"), ("complete", "completed")):
            response = operator.post(f"/v1/admin/vault/withdrawals/{operation['id']}/{action}", headers=ADMIN, json={})
            assert response.json()["operation"]["status"] == expected
        assert not admin(operator, "/margin", {"enabled": True})["marginActive"]
        assert operator.get("/v1/admin/exchange", headers=ADMIN).json()["conservation"]["ok"]
        operator.close()


def test_pilot_fails_closed_and_assets_are_off_by_default(client):
    assert client.get("/v1/exchange/pilot").status_code == 404
    with pytest.raises(ValueError):
        ExchangeConfig(spot_pilot=True, allowed_uuids=frozenset({"*"}))
    with pytest.raises(ValueError):
        ExchangeConfig(spot_pilot=True, margin_enabled=True)
    with pytest.raises(ValueError):
        ExchangeConfig(spot_pilot=True, pilot_origin="http://pilot.example")


def test_public_spot_requires_independent_opt_in(monkeypatch):
    monkeypatch.setenv("EXCHANGE_PUBLIC_SPOT", "true")
    monkeypatch.setenv("EXCHANGE_SPOT_PILOT", "true")
    monkeypatch.setenv("EXCHANGE_PILOT_ORIGIN", "https://trade.example")
    monkeypatch.setenv("EXCHANGE_ALLOWED_UUIDS", "")
    with pytest.raises(ValueError):
        ExchangeConfig.from_env()
    monkeypatch.setenv("EXCHANGE_ALLOWED_UUIDS", "*")
    cfg = ExchangeConfig.from_env()
    assert cfg.allowed(ALICE) and cfg.allowed(BOB) and not cfg.enabled
    monkeypatch.setenv("EXCHANGE_MARGIN_ENABLED", "true")
    with pytest.raises(ValueError):
        ExchangeConfig.from_env()
