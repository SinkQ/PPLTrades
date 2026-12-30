import time
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from app import config
from app.auth import issue_token
from app.config import Settings
from app.main import create_app

LOCAL = config.SITE_LOGIN_LOCAL_ORIGIN
SITE = {"Origin": LOCAL, "Sec-Fetch-Site": "same-origin"}
SECRET = "local-vault-test-secret-0123456789"
ADMIN = {"X-Admin-Token": "local-vault-admin"}
ACCOUNT = "0123456789abcdef0123456789abcdef"
OTHER = "fedcba9876543210fedcba9876543210"
OPERATOR = "/v1/admin/vault"
VAULT = "/v1/vault"
SPOT = VAULT + "/exchange"


@pytest.fixture
def settings(tmp_path, monkeypatch):
    monkeypatch.setenv("PPLTRADES_LOCAL_SITE", "1")
    return Settings(secret=SECRET, admin_token=ADMIN["X-Admin-Token"],
                    db_path=str(tmp_path / "vault.sqlite3"), trust_proxy_headers=False,
                    retention_days=0)


def browser(settings, base_url=LOCAL, peer="127.0.0.1"):
    return TestClient(create_app(settings), base_url=base_url, client=(peer, 50000))


@pytest.fixture
def client(settings):
    with browser(settings) as client:
        yield client


def login(client, name="Steve", uuid=ACCOUNT):
    response = client.post("/v1/site-login/start", headers=SITE, json={"nickname": name})
    assert response.status_code == 200, response.text
    auth = {"Authorization": "Bearer " + issue_token(
        SECRET, uuid, name, int(time.time()) + 600, scope="financial",
    )}
    assert client.post("/v1/site-login/approve", headers=auth,
                       json={"code": response.json()["code"]}).status_code == 200
    assert client.post("/v1/site-login/status", headers=SITE, json={}).json()["status"] == "authenticated"


def admin_post(client, path, body):
    return client.post(OPERATOR + path, headers={**ADMIN, **SITE}, json=body)


def bind(client, nickname="Steve", deposit="IN-01", pickup="OUT-01"):
    return admin_post(client, "/members", {"nickname": nickname, "depositBox": deposit, "pickupBox": pickup})


def book(client, path, reference, lines, uuid=ACCOUNT):
    return admin_post(client, path, {
        "uuid": uuid, "reference": reference,
        "lines": [{"assetId": asset, "quantity": quantity} for asset, quantity in lines],
    })


def operation(response):
    assert response.is_success, response.text
    assert response.headers["cache-control"] == "no-store"
    return response.json()["operation"]


def snapshot(client):
    response = client.get(VAULT)
    assert response.status_code == 200, response.text
    assert response.headers["cache-control"] == "no-store"
    return response.json()


def balances(client):
    return {r["assetId"]: (r["available"], r["reserved"]) for r in snapshot(client)["balances"]}


def spot(client):
    response = client.get(SPOT)
    assert response.status_code == 200, response.text
    assert response.headers["cache-control"] == "no-store"
    return response.json()


def limit_order(client, side, price, quantity, request_id=None, headers=SITE):
    return client.post(SPOT + "/orders", headers=headers, json={
        "requestId": request_id or str(uuid4()), "side": side, "priceDiamonds": price, "quantity": quantity,
    })


def spot_order(response):
    assert response.is_success, response.text
    assert response.headers["cache-control"] == "no-store"
    return response.json()["order"]


def cancel_order(client, order_id):
    return client.post(f"{SPOT}/orders/{order_id}/cancel", headers=SITE, json={})


def enroll_and_credit(client, nickname, uuid, lines, suffix):
    login(client, nickname, uuid)
    assert bind(client, nickname, f"IN-{suffix}", f"OUT-{suffix}").is_success
    operation(book(client, "/deposits", "initial", lines, uuid))


def test_vault_api_exists_only_on_its_configured_loopback_origin(settings, monkeypatch):
    with browser(settings, peer="192.0.2.10") as remote:
        assert remote.get(VAULT, headers=SITE).status_code == 404
        assert remote.get(OPERATOR, headers=ADMIN).status_code == 404
    with browser(settings, base_url="http://localhost:8788") as alias:
        assert alias.get(OPERATOR, headers=ADMIN).status_code == 404
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE")
    with browser(settings) as disabled:
        assert disabled.get(VAULT).status_code == 404
        assert disabled.get(OPERATOR, headers=ADMIN).status_code == 404


def test_vault_needs_website_auth_admin_token_and_browser_origin(client):
    assert client.get(VAULT).status_code == 401
    login(client)
    assert client.get(OPERATOR).status_code == 401
    assert client.post(OPERATOR + "/members", headers=SITE, json={
        "nickname": "Steve", "depositBox": "IN-01", "pickupBox": "OUT-01",
    }).status_code == 401
    for origin in (None, "null", config.SITE_LOGIN_ORIGIN, "http://127.0.0.1:9999"):
        headers = ADMIN if origin is None else {**ADMIN, "Origin": origin}
        response = client.post(OPERATOR + "/members", headers=headers, json={
            "nickname": "Steve", "depositBox": "IN-01", "pickupBox": "OUT-01",
        })
        assert response.status_code == 403, response.text
        assert response.headers["cache-control"] == "no-store"
    assert client.post(OPERATOR + "/members", headers={**ADMIN, **SITE}, data={"nickname": "Steve"}).status_code == 415
    assert client.post(OPERATOR + "/members", headers={**ADMIN, **SITE, "Sec-Fetch-Site": "same-site"},
                       json={"nickname": "Steve", "depositBox": "IN-01", "pickupBox": "OUT-01"}).status_code == 403


def test_pickup_point_is_shared_and_not_a_member_box(settings, monkeypatch):
    monkeypatch.setenv("PPLTRADES_VAULT_POINT", "  X: 123 · Y: 64 · Z: -456  ")
    with browser(settings) as client:
        login(client)
        initial = snapshot(client)
        assert initial["pickupPoint"] == "X: 123 · Y: 64 · Z: -456"
        assert initial["membership"] is None
        assert bind(client).is_success
        assert snapshot(client)["pickupPoint"] == initial["pickupPoint"]


def test_verified_membership_has_unique_boxes_no_import_of_manual_portfolio(client, settings):
    assert bind(client).status_code == 404
    login(client)
    assert client.put("/v1/portfolio/positions/diamond", headers=SITE, json={"quantity": "500"}).status_code == 200
    assert snapshot(client)["membership"] is None
    assert not snapshot(client)["balances"]
    membership = bind(client, nickname="sTEVE").json()["member"]
    assert membership == {"uuid": ACCOUNT, "nickname": "Steve", "depositBox": "IN-01", "pickupBox": "OUT-01"}
    assert snapshot(client)["membership"] == membership
    assert not snapshot(client)["balances"]
    with browser(settings) as other:
        login(other, "Alex", OTHER)
        assert bind(other, "Alex", "in-01", "OUT-02").status_code == 409
        assert bind(other, "Alex", "IN-02", "out-01").status_code == 409
        assert bind(other, "Alex", "IN-02", "OUT-02").is_success
        assert snapshot(other)["membership"]["uuid"] == OTHER


def test_multi_asset_ledger_credit_reserve_ready_and_owner_receipt(client, settings):
    login(client)
    assert bind(client).is_success
    lines = [("diamond", 20), ("netherite_ingot", 5)]
    deposited = operation(book(client, "/deposits", "book-001", lines))
    assert deposited["status"] == "credited"
    assert operation(book(client, "/deposits", "BOOK-001", list(reversed(lines))))["id"] == deposited["id"]
    assert book(client, "/deposits", "book-001", [("diamond", 21)]).status_code == 409
    assert book(client, "/withdrawals", "book-001", [("diamond", 20)]).status_code == 409
    assert balances(client) == {"diamond": (20, 0), "netherite_ingot": (5, 0)}
    assert snapshot(client)["summary"] == {"totalDiamonds": "20", "unpricedCount": 1}
    assert book(client, "/withdrawals", "book-002", [("diamond", 1), ("netherite_ingot", 6)]).status_code == 409
    assert balances(client) == {"diamond": (20, 0), "netherite_ingot": (5, 0)}
    request = operation(book(client, "/withdrawals", "book-002", [("diamond", 8), ("netherite_ingot", 3)]))
    operation_id = request["id"]
    admin_path = f"/withdrawals/{operation_id}"
    receive = f"{VAULT}/withdrawals/{operation_id}/received"
    assert request["status"] == "reserved"
    assert balances(client) == {"diamond": (12, 8), "netherite_ingot": (2, 3)}
    assert client.post(receive, headers=SITE, json={}).status_code == 409
    assert operation(admin_post(client, admin_path + "/ready", {}))["status"] == "ready"
    assert bind(client, pickup="OUT-02").status_code == 409
    assert snapshot(client)["membership"]["pickupBox"] == "OUT-01"
    assert admin_post(client, admin_path + "/cancel", {}).status_code == 409
    with browser(settings) as other:
        login(other, "Alex", OTHER)
        assert client.get(VAULT).json()["operations"]
        assert not snapshot(other)["operations"]
        assert other.post(receive, headers=SITE, json={}).status_code == 404
    result = operation(client.post(receive, headers=SITE, json={}))
    assert result["status"] == "completed"
    assert [(event["status"], event["actor"]) for event in result["events"]] == [
        ("reserved", "admin"), ("ready", "admin"), ("completed", "player"),
    ]
    assert operation(client.post(receive, headers=SITE, json={})) == result
    assert operation(admin_post(client, admin_path + "/complete", {})) == result
    assert balances(client) == {"diamond": (12, 0), "netherite_ingot": (2, 0)}
    assert bind(client, pickup="OUT-02").is_success


def test_cancel_returns_reserve_only_once_and_virtual_assets_are_not_accepted(client):
    login(client)
    assert bind(client).is_success
    stock = client.put("/v1/admin/portfolio/assets/vault-share", headers=ADMIN,
                       json={"name": "Virtual share", "kind": "stock", "priceDiamonds": "12.5"})
    assert stock.is_success
    assert book(client, "/deposits", "virtual", [("vault-share", 1)]).status_code in (400, 404, 409)
    assert book(client, "/deposits", "invalid", [("diamond", True)]).status_code == 400
    assert book(client, "/deposits", "invalid", [("diamond", 1), ("diamond", 2)]).status_code == 400
    assert operation(book(client, "/deposits", "cash", [("diamond", 9)]))["status"] == "credited"
    pending = operation(book(client, "/withdrawals", "out", [("diamond", 7)]))
    path = f"/withdrawals/{pending['id']}/cancel"
    assert operation(admin_post(client, path, {}))["status"] == "cancelled"
    assert operation(admin_post(client, path, {}))["status"] == "cancelled"
    assert balances(client) == {"diamond": (9, 0)}


def test_two_operator_connections_cannot_reserve_the_same_resources(client, settings):
    login(client)
    assert bind(client).is_success
    operation(book(client, "/deposits", "cash", [("diamond", 10)]))
    gate = Barrier(2)

    def reserve(operator, ref):
        gate.wait(timeout=5)
        return book(operator, "/withdrawals", ref, [("diamond", 7)])

    with browser(settings) as first, browser(settings) as second, ThreadPoolExecutor(max_workers=2) as pool:
        a = pool.submit(reserve, first, "out-1")
        b = pool.submit(reserve, second, "out-2")
        results = [a.result(timeout=10), b.result(timeout=10)]
    assert sum(r.is_success for r in results) == 1
    assert any(r.status_code == 409 for r in results)
    assert balances(client) == {"diamond": (3, 7)}
    assert len([row for row in snapshot(client)["operations"] if row["kind"] == "withdrawal"]) == 1


def test_operator_and_player_cannot_settle_the_same_ready_withdrawal_twice(client, settings):
    login(client)
    assert bind(client).is_success
    operation(book(client, "/deposits", "cash", [("diamond", 10)]))
    pending = operation(book(client, "/withdrawals", "out", [("diamond", 7)]))
    operation_id = pending["id"]
    path = f"/withdrawals/{operation_id}"
    operation(admin_post(client, path + "/ready", {}))
    gate = Barrier(2)

    def settle(send):
        gate.wait(timeout=5)
        return operation(send())

    with browser(settings) as operator, ThreadPoolExecutor(max_workers=2) as pool:
        a = pool.submit(settle, lambda: admin_post(operator, path + "/complete", {}))
        b = pool.submit(settle, lambda: client.post(VAULT + path + "/received", headers=SITE, json={}))
        one, two = a.result(timeout=10), b.result(timeout=10)
    assert one == two
    assert [event["status"] for event in one["events"]] == ["reserved", "ready", "completed"]
    assert balances(client) == {"diamond": (3, 0)}


def test_archived_physical_asset_can_still_be_withdrawn(client):
    login(client)
    assert bind(client).is_success
    url = "/v1/admin/portfolio/assets/vault-token"
    asset = {"name": "Physical token", "kind": "item", "priceDiamonds": "2.5"}
    assert client.put(url, headers=ADMIN, json=asset).is_success
    deposit = operation(book(client, "/deposits", "deposit", [("vault-token", 4)]))
    assert client.put(url, headers=ADMIN, json={**asset, "active": False}).is_success
    assert operation(book(client, "/deposits", "deposit", [("vault-token", 4)])) == deposit
    assert book(client, "/deposits", "new", [("vault-token", 1)]).status_code in (400, 404, 409)
    assert operation(book(client, "/withdrawals", "pickup", [("vault-token", 4)]))["status"] == "reserved"
    assert balances(client) == {"vault-token": (0, 4)}


def test_operator_can_return_physical_resources_after_a_website_ban(client):
    login(client)
    assert bind(client).is_success
    operation(book(client, "/deposits", "before-ban", [("diamond", 3)]))
    assert client.post("/v1/admin/bans", headers=ADMIN, json={"uuid": ACCOUNT}).status_code == 200
    assert client.get(VAULT).status_code == 401
    assert book(client, "/deposits", "new", [("diamond", 1)]).status_code == 403
    pending = operation(book(client, "/withdrawals", "return", [("diamond", 3)]))
    path = f"/withdrawals/{pending['id']}"
    operation(admin_post(client, path + "/ready", {}))
    assert operation(admin_post(client, path + "/complete", {}))["status"] == "completed"
    assert client.get(OPERATOR, headers=ADMIN, params={"uuid": ACCOUNT}).json()["balances"] == []


def web_withdrawal(client, request_id, lines, **extra):
    return client.post(VAULT + "/withdrawals", headers=SITE, json={
        "requestId": request_id, "lines": [{"assetId": asset, "quantity": n} for asset, n in lines],
        **extra,
    })


def test_withdrawal_is_requested_online_for_the_signed_in_member(client, settings):
    rid = str(uuid4())
    lines = [("diamond", 4), ("netherite_ingot", 2)]
    assert web_withdrawal(client, rid, lines).status_code == 401
    login(client)
    assert web_withdrawal(client, rid, lines).status_code == 404
    assert bind(client).is_success
    operation(book(client, "/deposits", "initial", [("diamond", 10), ("netherite_ingot", 5)]))
    assert web_withdrawal(client, rid, lines, uuid=OTHER).status_code == 400
    payload = {"requestId": rid, "lines": [{"assetId": "diamond", "quantity": 4}]}
    assert client.post(VAULT + "/withdrawals", json=payload).status_code == 403
    assert client.post(VAULT + "/withdrawals", headers={"Origin": "https://other.test"}, json=payload).status_code == 403
    assert web_withdrawal(client, rid, [("diamond", 4), ("netherite_ingot", 6)]).status_code == 409
    assert balances(client) == {"diamond": (10, 0), "netherite_ingot": (5, 0)}

    request = operation(web_withdrawal(client, rid, lines))
    assert request["uuid"] == ACCOUNT and request["status"] == "reserved"
    assert request["reference"] == "web-" + rid.replace("-", "")
    assert [(event["status"], event["actor"]) for event in request["events"]] == [("reserved", "player")]
    assert operation(web_withdrawal(client, rid, list(reversed(lines)))) == request
    assert web_withdrawal(client, rid, [("diamond", 3)]).status_code == 409
    assert book(client, "/deposits", request["reference"], lines).status_code == 400
    assert balances(client) == {"diamond": (6, 4), "netherite_ingot": (3, 2)}
    assert client.get(OPERATOR, headers=ADMIN).json()["operations"][0] == request
    with browser(settings) as other:
        login(other, "Alex", OTHER)
        assert bind(other, "Alex", "IN-02", "OUT-02").is_success
        assert web_withdrawal(other, rid, lines).status_code == 409
        assert snapshot(other)["operations"] == []
    path = f"/withdrawals/{request['id']}"
    operation(admin_post(client, path + "/ready", {}))
    result = operation(client.post(VAULT + path + "/received", headers=SITE, json={}))
    assert result["status"] == "completed"
    assert operation(web_withdrawal(client, rid, lines)) == result
    assert balances(client) == {"diamond": (6, 0), "netherite_ingot": (3, 0)}


def test_concurrent_online_submissions_cannot_reserve_more_than_available(client, settings):
    login(client)
    assert bind(client).is_success
    operation(book(client, "/deposits", "cash", [("diamond", 10)]))
    gate = Barrier(2)

    def reserve(other):
        gate.wait(timeout=5)
        return web_withdrawal(other, str(uuid4()), [("diamond", 7)])

    with browser(settings) as second, ThreadPoolExecutor(max_workers=2) as pool:
        second.cookies.update(client.cookies)
        first_call = pool.submit(reserve, client)
        second_call = pool.submit(reserve, second)
        results = [first_call.result(timeout=10), second_call.result(timeout=10)]
    assert sum(r.is_success for r in results) == 1
    assert any(r.status_code == 409 for r in results)
    assert balances(client) == {"diamond": (3, 7)}


def test_spot_needs_session_and_valid_own_limit_orders(client, settings, monkeypatch):
    assert client.get(SPOT).status_code == 401
    assert limit_order(client, "buy", 2, 1).status_code == 401
    login(client)
    assert limit_order(client, "buy", 2, 1, headers={"Origin": "https://other.test"}).status_code == 403
    assert limit_order(client, "buy", 1.5, 1).status_code == 400
    assert limit_order(client, "short", 2, 1).status_code == 400
    assert limit_order(client, "buy", 999_999_999_999, 2).status_code == 400
    assert not spot(client)["orders"]
    with browser(settings, peer="192.0.2.10") as remote:
        assert remote.get(SPOT).status_code == 404
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE")
    with browser(settings) as disabled:
        assert disabled.get(SPOT).status_code == 404


def test_spot_partial_fill_at_resting_price_and_shared_vault_reserves(client, settings):
    enroll_and_credit(client, "Steve", ACCOUNT, [("diamond", 100)], "BUY")
    with browser(settings) as seller:
        enroll_and_credit(seller, "Alex", OTHER, [("netherite_ingot", 10)], "SELL")
        resting = spot_order(limit_order(seller, "sell", 8, 3))
        assert balances(seller) == {"netherite_ingot": (7, 3)}
        assert client.get(SPOT).json()["book"]["asks"] == [{"priceDiamonds": 8, "quantity": 3}]
        assert cancel_order(client, resting["id"]).status_code == 404

        rid = str(uuid4())
        order = spot_order(limit_order(client, "buy", 10, 5, rid))
        assert order["remaining"] == 2 and order["status"] == "open"
        assert spot_order(limit_order(client, "buy", 10, 5, rid)) == order
        assert limit_order(client, "buy", 11, 5, rid).status_code == 409
        assert balances(client) == {"diamond": (56, 20), "netherite_ingot": (3, 0)}
        assert balances(seller) == {"diamond": (24, 0), "netherite_ingot": (7, 0)}
        assert spot(seller)["orders"][0]["status"] == "filled"
        results = spot(client)
        assert results["book"]["bids"] == [{"priceDiamonds": 10, "quantity": 2}]
        assert [(t["priceDiamonds"], t["quantity"]) for t in results["trades"]] == [(8, 3)]
        assert "uuid" not in results["trades"][0]
        assert web_withdrawal(client, str(uuid4()), [("diamond", 57)]).status_code == 409

        assert limit_order(client, "sell", 9, 1).status_code == 409  # no self-trades
        assert balances(client) == {"diamond": (56, 20), "netherite_ingot": (3, 0)}
        assert spot_order(cancel_order(client, order["id"]))["status"] == "cancelled"
        assert spot_order(cancel_order(client, order["id"]))["status"] == "cancelled"
        assert balances(client) == {"diamond": (76, 0), "netherite_ingot": (3, 0)}


def test_spot_two_buyers_cannot_fill_the_same_inventory(client, settings):
    enroll_and_credit(client, "Steve", ACCOUNT, [("diamond", 100)], "A")
    with browser(settings) as seller, browser(settings) as second:
        enroll_and_credit(seller, "Alex", OTHER, [("netherite_ingot", 5)], "B")
        enroll_and_credit(second, "Charlie", "c" * 32, [("diamond", 100)], "C")
        ask = spot_order(limit_order(seller, "sell", 8, 5))
        gate = Barrier(2)

        def buy(buyer):
            gate.wait(timeout=5)
            return spot_order(limit_order(buyer, "buy", 10, 5))

        with ThreadPoolExecutor(max_workers=2) as pool:
            first, other = pool.submit(buy, client), pool.submit(buy, second)
            orders = [first.result(timeout=10), other.result(timeout=10)]
        assert sorted(row["remaining"] for row in orders) == [0, 5]
        assert balances(seller) == {"diamond": (40, 0)}
        assert sum(balances(buyer).get("netherite_ingot", (0, 0))[0] for buyer in (client, second)) == 5
        assert sum(t["quantity"] for t in spot(client)["trades"]) == 5
        assert spot(seller)["orders"][0]["id"] == ask["id"]


def test_spot_matches_best_price_then_oldest_order(client, settings):
    enroll_and_credit(client, "Steve", ACCOUNT, [("diamond", 100)], "A")
    with browser(settings) as seller:
        enroll_and_credit(seller, "Alex", OTHER, [("netherite_ingot", 10)], "B")
        first = spot_order(limit_order(seller, "sell", 10, 2))
        cheaper = spot_order(limit_order(seller, "sell", 9, 1))
        newest = spot_order(limit_order(seller, "sell", 10, 2))
        assert spot_order(limit_order(client, "buy", 11, 3))["status"] == "filled"
        by_id = {r["id"]: r for r in spot(seller)["orders"]}
        assert by_id[first["id"]]["status"] == by_id[cheaper["id"]]["status"] == "filled"
        assert by_id[newest["id"]]["remaining"] == 2
        assert balances(client) == {"diamond": (71, 0), "netherite_ingot": (3, 0)}
        spot_order(limit_order(client, "buy", 7, 1))
        assert spot_order(limit_order(seller, "sell", 6, 1))["status"] == "filled"
        assert balances(client) == {"diamond": (64, 0), "netherite_ingot": (4, 0)}
        assert balances(seller)["diamond"] == (36, 0)


def test_physical_withdrawal_and_sell_order_cannot_share_ingots(client):
    enroll_and_credit(client, "Steve", ACCOUNT, [("netherite_ingot", 10)], "A")
    payout = operation(web_withdrawal(client, str(uuid4()), [("netherite_ingot", 4)]))
    assert limit_order(client, "sell", 5, 7).status_code == 409
    order = spot_order(limit_order(client, "sell", 5, 6))
    assert balances(client) == {"netherite_ingot": (0, 10)}
    spot_order(cancel_order(client, order["id"]))
    assert balances(client) == {"netherite_ingot": (6, 4)}
    operation(admin_post(client, f"/withdrawals/{payout['id']}/ready", {}))
    operation(client.post(f"{VAULT}/withdrawals/{payout['id']}/received", headers=SITE, json={}))
    assert balances(client) == {"netherite_ingot": (6, 0)}
