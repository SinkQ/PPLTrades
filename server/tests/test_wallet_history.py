import time

from fastapi.testclient import TestClient

from app import config
from app.auth import issue_token
from app.config import Settings
from app.exchange import ExchangeConfig
from app.main import create_app
from test_exchange_engine import credit_vault

SECRET = "wallet-history-test-secret-0123456789"
ADMIN = {"X-Admin-Token": "wallet-history-admin"}
ALICE = "0123456789abcdef0123456789abcdef"
BOB = "fedcba9876543210fedcba9876543210"


def bearer(uuid, *, scope="financial"):
    return {"Authorization": "Bearer " + issue_token(
                SECRET, uuid, "Steve", int(time.time()) + 600, scope=scope,
            ),
            "X-Exchange-Account": uuid}


def test_wallet_history_uses_one_net_journal_movement_per_event(tmp_path, monkeypatch):
    monkeypatch.setenv("PPLTRADES_OFFICE_WALLET", "1")
    settings = Settings(
        secret=SECRET,
        admin_token=ADMIN["X-Admin-Token"],
        db_path=str(tmp_path / "wallet.sqlite3"),
        exchange=ExchangeConfig(enabled=True, allowed_uuids=frozenset({"*"})),
    )
    with TestClient(create_app(settings), base_url="https://ppltrades.pages.dev") as client:
        operator = TestClient(
            client.app, base_url=config.SITE_LOGIN_LOCAL_ORIGIN, client=("127.0.0.1", 50000),
            headers={"Origin": config.SITE_LOGIN_LOCAL_ORIGIN},
        )
        credit_vault(client.app.state.db, ALICE, 100, "wallet-fund")
        deposit = operator.post("/v1/admin/exchange/custody", headers=ADMIN, json={
            "account": ALICE, "kind": "deposit", "diamonds": 100, "reference": "wallet-deposit",
        })
        assert deposit.status_code == 200, deposit.text
        issue = operator.post("/v1/admin/exchange/shares", headers=ADMIN, json={
            "uuid": BOB, "symbol": "YLW", "kind": "issue", "quantity": 20, "reference": "wallet-shares",
        })
        assert issue.status_code == 200, issue.text
        sell = client.post("/v1/exchange/orders", headers=bearer(BOB), json={
            "clientOrderId": "wallet-sell", "symbol": "YLW", "side": "sell",
            "type": "limit", "quantity": 5, "price": 1000,
        })
        assert sell.status_code == 200, sell.text
        buy = client.post("/v1/exchange/orders", headers=bearer(ALICE), json={
            "clientOrderId": "wallet-buy", "symbol": "YLW", "side": "buy",
            "type": "limit", "quantity": 5, "price": 1000,
        })
        assert buy.status_code == 200, buy.text
        withdrawal = client.post("/v1/exchange/wallet/withdrawals",
                                 headers=bearer(ALICE), json={
            "requestId": "a" * 32, "diamonds": 3,
        })
        assert withdrawal.status_code == 200, withdrawal.text

        response = client.get("/v1/exchange/wallet", headers=bearer(ALICE))
        assert response.status_code == 200, response.text
        body = response.json()
        movements = body["history"]
        kinds = [movement["kind"] for movement in movements]
        assert "deposit" in kinds and "trade" in kinds and "withdraw" in kinds
        assert len({movement["id"] for movement in movements}) == len(movements)

        conn = client.app.state.db._tx
        journal_deltas = conn(lambda db: {
            row["id"]: sum(line["available_delta"] + line["reserved_delta"] for line in db.execute(
                "SELECT available_delta,reserved_delta FROM ex_journal_lines "
                "WHERE journal_id=? AND account=? AND asset='DIA'", (row["id"], ALICE),
            ))
            for row in db.execute("SELECT id FROM ex_journal")
        })
        assert {movement["id"]: movement["delta"] for movement in movements} == {
            journal_id: delta for journal_id, delta in journal_deltas.items() if delta
        }

        trade = next(movement for movement in movements if movement["kind"] == "trade")
        trade_fee = conn(lambda db: db.execute(
            "SELECT buyer_fee FROM ex_trades WHERE id=(SELECT trade_id FROM ex_journal WHERE id=?)",
            (trade["id"],),
        ).fetchone()["buyer_fee"])
        assert trade["fee"] == trade_fee > 0
        assert sum(movement["delta"] for movement in movements) == sum(journal_deltas.values())

        mismatched = client.get("/v1/exchange/wallet", headers={**bearer(ALICE), "X-Exchange-Account": BOB})
        assert mismatched.status_code == 409
        other = client.get("/v1/exchange/wallet", headers=bearer(BOB))
        assert other.status_code == 200
        assert all(movement["kind"] != "deposit" for movement in other.json()["history"])
