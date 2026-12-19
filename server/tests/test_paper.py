import time
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient

from app.config import SITE_LOGIN_LOCAL_ORIGIN as LOCAL, Settings
from app.main import create_app
from app.paper import Action, PaperStore

PATH = "/v1/site-paper"


@pytest.fixture
def settings(tmp_path, monkeypatch):
    monkeypatch.setenv("PPLTRADES_LOCAL_SITE", "1")
    return Settings(secret="paper-local-tests-secret-0123456789", db_path=str(tmp_path / "demo.sqlite3"),
                    trust_proxy_headers=False, retention_days=0)


@pytest.fixture
def client(settings):
    with browser(create_app(settings)) as client:
        yield client


def browser(app, base_url=LOCAL, peer="127.0.0.1"):
    return TestClient(app, base_url=base_url, client=(peer, 50000))


def submit(client, action, **fields):
    return client.post(PATH, headers={"Origin": LOCAL}, json={"action": action, **fields})


def step(client, action, **fields):
    response = submit(client, action, **fields)
    assert response.status_code == 200, response.text
    return response.json()


def set_exchange_last(client, symbol, price):
    now = int(time.time())
    client.app.state.db._tx(
        lambda conn: conn.execute(
            "UPDATE ex_instruments SET last_price=?,last_trade_at=? WHERE symbol=?",
            (price, now, symbol),
        ),
        immediate=True,
    )


def test_short_pnl_and_take_profit(client):
    initial = client.get(PATH)
    assert initial.headers["Cache-Control"] == "no-store"
    assert initial.json()["prices"][-1] == initial.json()["mark"] == 100
    assert "HttpOnly" in initial.headers["Set-Cookie"]
    assert "SameSite=strict" in initial.headers["Set-Cookie"]
    opened = step(client, "open", side="short", quantity=10, leverage=5, stopLoss=110, takeProfit=90)
    assert (opened["balance"], opened["equity"]) == (9800, 10000)
    assert (opened["position"]["margin"], opened["position"]["liquidation"]) == (200, 120)
    assert step(client, "tick", price=95)["position"]["pnl"] == 50
    closed = step(client, "tick", price=90)
    assert closed["position"] is None
    assert closed["balance"] == closed["equity"] == 10100
    assert closed["events"][0]["kind"] == "take_profit"
    assert closed["events"][0]["pnl"] == 100


def test_symbol_paper_is_per_ticker_and_uses_server_last(client):
    set_exchange_last(client, "YLW", 100)
    set_exchange_last(client, "RED", 200)

    yellow = client.get(PATH, params={"symbol": "YLW"})
    assert yellow.status_code == 200
    assert (yellow.json()["mark"], yellow.json()["balance"]) == (100, 64_000)
    red = client.get(PATH, params={"symbol": "RED"})
    assert (red.json()["mark"], red.json()["balance"]) == (200, 64_000)

    opened = client.post(
        PATH, params={"symbol": "RED"}, headers={"Origin": LOCAL},
        json={"action": "open", "side": "long", "quantity": 10, "leverage": 5, "stopLoss": 190},
    )
    assert opened.status_code == 200, opened.text
    assert opened.json()["position"]["entry"] == 200
    assert opened.json()["balance"] == 63_600
    assert client.get(PATH, params={"symbol": "YLW"}).json() == yellow.json()

    set_exchange_last(client, "RED", 190)
    moved = client.get(PATH, params={"symbol": "RED"}).json()
    assert moved["mark"] == 190 and moved["ticks"] == 2
    assert moved["position"] is None and moved["balance"] == 63_900
    assert moved["events"][0]["kind"] == "stop_loss"

    rejected = client.post(
        PATH, params={"symbol": "RED"}, headers={"Origin": LOCAL},
        json={"action": "tick", "price": 150},
    )
    assert rejected.status_code == 422
    assert client.get(PATH, params={"symbol": "RED"}).json() == moved
    reset = client.post(PATH, params={"symbol": "RED"}, headers={"Origin": LOCAL}, json={"action": "reset"}).json()
    assert (reset["mark"], reset["balance"]) == (190, 64_000)
    assert client.get(PATH).json()["balance"] == 10_000
    assert client.get(PATH, params={"symbol": "ZZZ"}).status_code == 404
    assert client.get(PATH, params={"symbol": "ylw"}).status_code == 400


def test_symbol_mark_changes_run_take_profit_and_limit_fills(client):
    set_exchange_last(client, "YLW", 100)
    assert client.get(PATH, params={"symbol": "YLW"}).status_code == 200

    opened = client.post(
        PATH, params={"symbol": "YLW"}, headers={"Origin": LOCAL},
        json={"action": "open", "side": "long", "quantity": 10, "leverage": 5, "takeProfit": 100},
    )
    assert opened.status_code == 422  # target must be above the current mark
    opened = client.post(
        PATH, params={"symbol": "YLW"}, headers={"Origin": LOCAL},
        json={"action": "open", "side": "long", "quantity": 10, "leverage": 5, "takeProfit": 110},
    )
    assert opened.status_code == 200, opened.text
    set_exchange_last(client, "YLW", 110)
    target = client.get(PATH, params={"symbol": "YLW"}).json()
    assert target["mark"] == 110 and target["position"] is None
    assert target["events"][0]["kind"] == "take_profit"

    pending = client.post(
        PATH, params={"symbol": "YLW"}, headers={"Origin": LOCAL},
        json={"action": "open", "side": "long", "quantity": 10, "leverage": 5, "limitPrice": 100},
    )
    assert pending.status_code == 200 and pending.json()["orders"]
    set_exchange_last(client, "YLW", 99)
    filled = client.get(PATH, params={"symbol": "YLW"}).json()
    assert filled["mark"] == 99 and filled["orders"] == []
    assert filled["position"]["entry"] == 99


def test_symbol_paper_requires_exchange_last(client):
    assert client.get(PATH, params={"symbol": "YLW"}).status_code == 409


@pytest.mark.parametrize(("side", "price", "stop"), [("long", 70, 90), ("short", 140, 110)])
def test_price_gap_liquidates_without_taking_free_collateral(client, side, price, stop):
    client.get(PATH).raise_for_status()
    step(client, "open", side=side, quantity=10, leverage=5, stopLoss=stop)
    closed = step(client, "tick", price=price)
    assert closed["position"] is None
    assert closed["balance"] == closed["equity"] == 9800
    assert (closed["events"][0]["kind"], closed["events"][0]["pnl"]) == ("liquidated", -200)


def test_limit_reserve_fill_cancel_and_manual_close(client):
    client.get(PATH).raise_for_status()
    orders = step(client, "open", side="long", quantity=10, leverage=2, limitPrice=90)
    assert orders["position"] is None
    assert orders["balance"] == 9550 and orders["equity"] == 10000
    old_id = orders["orders"][0]["id"]
    assert step(client, "tick", price=91)["orders"]
    cancelled = step(client, "cancel", orderId=old_id)
    assert cancelled["orders"] == []
    assert cancelled["balance"] == 10000
    assert cancelled["events"][0]["kind"] == "cancelled"
    step(client, "reset")
    step(client, "open", side="long", quantity=10, leverage=2, limitPrice=90)
    assert submit(client, "cancel", orderId=old_id).status_code == 404
    filled = step(client, "tick", price=88)
    assert filled["orders"] == []
    assert filled["balance"] == 9560
    assert filled["position"]["entry"] == 88
    step(client, "tick", price=108)
    closed = step(client, "close")
    assert closed["balance"] == 10200
    assert closed["events"][0]["kind"] == "closed"


def test_short_limit_can_reject_when_a_gap_increases_margin(client):
    client.get(PATH).raise_for_status()
    pending = step(client, "open", side="short", quantity=400, leverage=5, limitPrice=110)
    assert pending["balance"] == 1200
    rejected = step(client, "tick", price=130)
    assert rejected["balance"] == 10000
    assert rejected["position"] is None and rejected["orders"] == []
    assert rejected["events"][0]["kind"] == "rejected"


def test_stop_loss_and_validation_are_atomic(client):
    assert submit(client, "tick", price=10).status_code == 409
    initial = client.get(PATH).json()
    for fields, status in (
        ({"leverage": True}, 400), ({"leverage": 4}, 400), ({"stopLoss": 101}, 422), ({"takeProfit": 99}, 422),
    ):
        order = {"side": "long", "quantity": 10, "leverage": 5} | fields
        assert submit(client, "open", **order).status_code == status
    assert submit(client, "reset", price=100).status_code == 422
    assert submit(client, "open", side="long", quantity=1000, leverage=5).status_code == 409
    assert client.get(PATH).json() == initial
    step(client, "open", side="long", quantity=10, leverage=5, stopLoss=90)
    assert submit(client, "open", side="short", quantity=10, leverage=1).status_code == 409
    state = step(client, "tick", price=89)
    assert state["balance"] == 9890
    assert state["events"][0]["kind"] == "stop_loss"


def test_isolated_sessions_and_local_preview_only(client, settings, monkeypatch):
    client.get(PATH).raise_for_status()
    step(client, "tick", price=112)
    with browser(client.app) as other:
        assert other.get(PATH).json()["mark"] == 100
    for url, peer in [(LOCAL, "198.51.100.1"), ("http://localhost:8788", "127.0.0.1")]:
        with browser(client.app, url, peer) as other:
            assert other.get(PATH).status_code == 404
    for headers in ({}, {"Origin": "https://example.com"}, {"Origin": LOCAL, "Sec-Fetch-Site": "cross-site"}):
        denied = client.post(PATH, headers=headers, json={"action": "reset"})
        assert denied.status_code == 403
        assert denied.headers["Cache-Control"] == "no-store"
    assert client.post(PATH, headers={"Origin": LOCAL}, data={"action": "reset"}).status_code == 415
    assert client.get(PATH).json()["mark"] == 112
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE")
    with browser(create_app(settings)) as production:
        assert production.get(PATH).status_code == 404


def test_synthetic_chart_depth_and_tape_follow_the_mark(client):
    initial = client.get(PATH).json()
    candles = initial["candles"]
    assert len(candles) == 96
    assert initial["prices"] == [bar["close"] for bar in candles]
    assert initial["mark"] == candles[-1]["close"]
    assert all(1 <= b["low"] <= min(b["open"], b["close"])
               <= max(b["open"], b["close"]) <= b["high"] and b["volume"] > 0 for b in candles)
    assert all(a["close"] == b["open"] for a, b in zip(candles, candles[1:]))
    assert any(b["high"] > max(b["open"], b["close"]) for b in candles)
    for side, direction in (("bids", -1), ("asks", 1)):
        levels = initial["depth"][side]
        assert [row["price"] for row in levels] == [initial["mark"] + direction * i for i in range(1, 9)]
        assert all(row["quantity"] > 0 for row in levels)

    moved = step(client, "tick", price=93)
    assert moved["candles"][:-1] == candles[1:]
    last = moved["candles"][-1]
    assert (last["open"], last["high"], last["low"], last["close"]) == (100, 100, 93, 93)
    assert moved["tape"][0] == {"price": 93, "quantity": last["volume"], "side": "sell"}
    assert len(moved["tape"]) == 12
    assert moved["events"] == [] and moved["equity"] == 10_000
    assert client.get(PATH).json() == moved
    edge = step(client, "tick", price=1)
    assert edge["depth"]["bids"] == [] and edge["depth"]["asks"][0]["price"] == 2
    assert step(client, "reset") == initial


def test_simultaneous_opens_reserve_margin_once():
    store = PaperStore()
    token, _ = store.snapshot(None)
    start = Barrier(2, timeout=5)

    def open_position(side):
        body = Action(action="open", side=side, quantity=10, leverage=5)
        start.wait()
        try:
            store.snapshot(token, body)
        except HTTPException as error:
            return error.status_code
        return 200

    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sorted(pool.map(open_position, ("long", "short"))) == [200, 409]
    snapshot = store.snapshot(token)[1]
    assert snapshot["balance"] == 9800 and snapshot["equity"] == 10000
    assert len(snapshot["events"]) == 1
