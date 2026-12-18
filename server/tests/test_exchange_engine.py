"""Engine-level tests for the real-diamond share exchange (no HTTP)."""

import random
import time

import pytest
from fastapi import HTTPException

from app.db import Database
from app.portfolio import PortfolioStore
from app.vault import LineIn, VaultStore
from app.exchange import (
    BPS, DIA, FEES, INSURANCE, POOL, UNITS, CustodyIn, ExchangeConfig, ExchangeStore, ForceLiquidateIn,
    InstrumentParams, LendingIn, OrderIn, SharesIn, _balance, fee, reserve_for_buy,
)

A = "a" * 32
B = "b" * 32
C = "c" * 32
L = "d" * 32  # lender


def make(tmp_path, **overrides):
    cfg = ExchangeConfig(enabled=True, margin_enabled=True, allowed_uuids=frozenset({"*"}), **overrides)
    db = Database(str(tmp_path / "ex.sqlite3"), ())
    PortfolioStore(db)
    VaultStore(db)
    return db, ExchangeStore(db, cfg)


def tx(store, fn):
    return store.db._tx(fn, immediate=True)


_ref = [0]


def ref():
    _ref[0] += 1
    return f"r{_ref[0]}"


def credit_vault(db, uuid, diamonds, reference):
    def credit(conn):
        conn.execute(
            "INSERT OR IGNORE INTO vault_members "
            "(uuid,nickname,deposit_box,pickup_box,deposit_box_key,pickup_box_key) VALUES (?,?,?,?,?,?)",
            (uuid, "Player", f"d-{uuid}", f"p-{uuid}", f"d-{uuid}", f"p-{uuid}"),
        )
        VaultStore._create_operation(
            conn, uuid, reference, [LineIn(assetId="diamond", quantity=diamonds)], "deposit", "admin",
        )

    db._tx(credit, immediate=True)


def deposit(store, account, dia):
    source = C if account.startswith("@") else account
    credit_vault(store.db, source, dia, ref())
    store.admin_custody(CustodyIn(account=account, kind="deposit", diamonds=dia, reference=ref(), vaultUuid=source))


def issue(store, uuid, symbol, qty):
    store.admin_shares(SharesIn(uuid=uuid, symbol=symbol, kind="issue", quantity=qty, reference=ref()))


_cid = [0]


def order(store, uuid, side, qty, price=None, symbol="YLW", margin=False, kind=None, slip=None):
    _cid[0] += 1
    body = OrderIn(clientOrderId=f"c{_cid[0]}", symbol=symbol, side=side, type=kind or ("limit" if price else "market"),
                   quantity=qty, price=price, margin=margin, maxSlippageBps=slip)
    return tx(store, lambda conn: store.place_order(conn, uuid, body))


def bal(store, account, asset=DIA):
    return tx(store, lambda conn: _balance(conn, account, asset))


def account(store, uuid):
    return tx(store, lambda conn: store.account(conn, uuid))


def check(store):
    result = tx(store, store.conservation)
    assert result["ok"], result["problems"]
    return result


def set_symbol(store, symbol="YLW", **params):
    store.admin_update_instrument(symbol, InstrumentParams(**params))


def test_seeded_instruments_and_idempotent_migration(tmp_path):
    db, store = make(tmp_path)
    ExchangeStore(db, store.cfg)  # second init is a no-op
    symbols = [i["symbol"] for i in tx(store, store.instruments)]
    assert symbols == ["YLW", "RED", "BLU", "GRN"]
    shares = {i["symbol"]: i["authorizedShares"] for i in tx(store, store.instruments)}
    assert shares == {"YLW": 50_000, "RED": 40_000, "BLU": 80_000, "GRN": 60_000}


def test_spot_trade_settles_fees_and_conserves(tmp_path):
    _, store = make(tmp_path)
    deposit(store, A, 1000)
    issue(store, B, "YLW", 100)
    sell = order(store, B, "sell", 10, 500)  # 5 diamonds/share
    assert sell["order"]["status"] == "open"
    buy = order(store, A, "buy", 4, 600)
    assert buy["order"]["status"] == "filled" and buy["trades"][0]["price"] == 500
    notional = 4 * 500
    taker_fee = -(-notional * 20 // BPS)
    maker_fee = -(-notional * 10 // BPS)
    assert bal(store, A) == (1000 * UNITS - notional - taker_fee, 0)
    assert bal(store, A, "YLW") == (4, 0)
    assert bal(store, B) == (notional - maker_fee, 0)
    assert bal(store, B, "YLW") == (90, 6)
    assert bal(store, FEES) == (taker_fee + maker_fee, 0)
    check(store)


def test_price_time_priority_and_self_trade_prevention(tmp_path):
    _, store = make(tmp_path)
    for u in (A, B, C):
        deposit(store, u, 10_000)
        issue(store, u, "YLW", 100)
    first = order(store, B, "sell", 5, 500)["order"]["id"]
    second = order(store, C, "sell", 5, 500)["order"]["id"]
    better = order(store, C, "sell", 5, 490)["order"]["id"]
    own = order(store, A, "sell", 5, 480)["order"]["id"]
    result = order(store, A, "buy", 12, 500)
    prices = [t["price"] for t in result["trades"]]
    assert prices == [490, 500, 500]  # own 480 ask expired (self-trade prevention), not traded
    orders = tx(store, lambda conn: {r["id"]: (r["status"], r["remaining"], r["cancel_reason"]) for r in
                                    conn.execute("SELECT * FROM ex_orders")})
    assert orders[own] == ("cancelled", 5, "self_trade")
    assert orders[better][0] == "filled" and orders[first][0] == "filled"
    assert orders[second] == ("open", 3, None)
    check(store)


def test_market_order_price_protection_cancels_remainder(tmp_path):
    _, store = make(tmp_path)
    deposit(store, A, 10_000)
    issue(store, B, "YLW", 100)
    order(store, B, "sell", 5, 1000)
    order(store, B, "sell", 5, 1100)  # 10% above best: outside a 5% band
    result = order(store, A, "buy", 10, slip=500)
    assert [t["price"] for t in result["trades"]] == [1000]
    assert result["order"]["status"] == "cancelled" and result["order"]["remaining"] == 5
    assert bal(store, A)[1] == 0
    check(store)


def test_validation_tick_lot_band_and_balance(tmp_path):
    _, store = make(tmp_path)
    deposit(store, A, 100)
    set_symbol(store, tickSize=5, lotSize=10, refPrice=1000)
    for kwargs in ({"qty": 10, "price": 1001}, {"qty": 5, "price": 1000}, {"qty": 10, "price": 2000}):
        with pytest.raises(HTTPException):
            order(store, A, "buy", kwargs["qty"], kwargs["price"])
    with pytest.raises(HTTPException) as exc:
        order(store, A, "buy", 20, 1000)  # 200 diamonds > 100
    assert "insufficient" in exc.value.detail
    check(store)


def test_client_order_id_idempotency(tmp_path):
    _, store = make(tmp_path)
    deposit(store, A, 100)
    body = OrderIn(clientOrderId="same", symbol="YLW", side="buy", type="limit", quantity=1, price=100)
    first = tx(store, lambda conn: store.place_order(conn, A, body))
    again = tx(store, lambda conn: store.place_order(conn, A, body))
    assert again["duplicate"] and again["order"]["id"] == first["order"]["id"]
    other = OrderIn(clientOrderId="same", symbol="YLW", side="buy", type="limit", quantity=2, price=100)
    with pytest.raises(HTTPException):
        tx(store, lambda conn: store.place_order(conn, A, other))
    assert bal(store, A)[1] == 100 + 1 + 2  # notional + ceil fee + 2-unit slack


def setup_market(store, price=1000):
    """B and C make a two-sided market so the mark becomes fresh at ``price``."""
    set_symbol(store, priceBandBps=9000, cbMoveBps=9000)  # gap tests: no circuit breaker
    for u in (B, C):
        deposit(store, u, 100_000)
        issue(store, u, "YLW", 1000)
    order(store, B, "buy", 100, price - 10)
    order(store, C, "sell", 100, price + 10)
    order(store, B, "buy", 1, price)
    order(store, C, "sell", 1, price)
    store.risk_tick()


def lend(store, uuid, asset, amount):
    return tx(store, lambda conn: store.lending(conn, uuid, LendingIn(asset=asset, action="supply", amount=amount)))


def test_margin_long_borrows_within_initial_margin(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    deposit(store, L, 10_000)
    lend(store, L, DIA, 10_000 * UNITS)
    deposit(store, A, 100)  # 10 000 units of own money
    with pytest.raises(HTTPException) as exc:
        order(store, A, "buy", 25, 1010, margin=True)  # 25 250 notional > 2x
    assert "margin" in exc.value.detail
    result = order(store, A, "buy", 19, 1010, margin=True)
    assert result["order"]["status"] == "filled"
    acc = account(store, A)
    assert acc["loans"][0]["asset"] == DIA and acc["loans"][0]["principal"] > 0
    assert acc["positions"][0]["symbol"] == "YLW" and acc["positions"][0]["liquidationPrice"] < 1000
    assert acc["diamonds"]["available"] == 0  # idle cash nets against the loan
    check(store)


def test_quote_only_mark_does_not_authorize_credit(tmp_path):
    _, store = make(tmp_path)
    deposit(store, L, 1000)
    lend(store, L, DIA, 1000 * UNITS)
    deposit(store, A, 100)
    deposit(store, B, 1000)
    issue(store, C, "YLW", 100)
    order(store, B, "buy", 20, 990)
    order(store, C, "sell", 20, 1010)
    store.risk_tick()
    with pytest.raises(HTTPException, match="trade-backed"):
        order(store, A, "buy", 19, 1010, margin=True)
    assert account(store, A)["loans"] == []
    check(store)


def test_disabling_margin_cancels_borrowed_resting_orders(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    deposit(store, L, 1000)
    lend(store, L, DIA, 1000 * UNITS)
    deposit(store, A, 100)
    result = order(store, A, "buy", 19, 990, margin=True)
    assert result["order"]["status"] == "open" and account(store, A)["loans"]
    store.admin_margin(False)
    assert account(store, A)["openOrders"] == []
    assert account(store, A)["loans"] == []
    check(store)


def test_pilot_releases_orders_after_participant_is_removed(tmp_path):
    db, store = make(tmp_path)
    deposit(store, A, 100)
    order(store, A, "buy", 1, 1000)
    pilot = ExchangeStore(db, ExchangeConfig(enabled=True, spot_pilot=True, allowed_uuids=frozenset({B})))
    assert account(pilot, A)["openOrders"] == []
    assert bal(pilot, A) == (100 * UNITS, 0)
    check(pilot)


def test_margin_disabled_by_env_and_allowlist(tmp_path):
    db = Database(str(tmp_path / "x.sqlite3"), ())
    PortfolioStore(db)
    VaultStore(db)
    store = ExchangeStore(db, ExchangeConfig(enabled=True, margin_enabled=False, allowed_uuids=frozenset({A, B, C, L})))
    setup_market(store)
    deposit(store, L, 1000)
    lend(store, L, DIA, 1000 * UNITS)
    deposit(store, A, 100)
    with pytest.raises(HTTPException) as exc:
        order(store, A, "buy", 15, 1010, margin=True)
    assert "disabled" in exc.value.detail
    stranger = "e" * 32
    deposit(store, stranger, 100)
    with pytest.raises(HTTPException) as exc:
        order(store, stranger, "buy", 1, 1000)
    assert exc.value.status_code == 403
    closed = ExchangeStore(db, ExchangeConfig(enabled=True, allowed_uuids=frozenset()))
    with pytest.raises(HTTPException):
        tx(closed, lambda conn: closed.place_order(conn, A, OrderIn(
            clientOrderId="x1", symbol="YLW", side="buy", type="limit", quantity=1, price=1000)))


def test_exchange_disabled_is_read_only_and_frozen(tmp_path):
    db, store = make(tmp_path)
    deposit(store, A, 100)
    resting = order(store, A, "buy", 1, 1000)["order"]["id"]
    off = ExchangeStore(db, ExchangeConfig(enabled=False))
    with pytest.raises(HTTPException) as exc:
        tx(off, lambda conn: off.place_order(conn, A, OrderIn(
            clientOrderId="z", symbol="YLW", side="buy", type="limit", quantity=1, price=1000)))
    assert exc.value.status_code == 503
    with pytest.raises(HTTPException):
        tx(off, lambda conn: off.cancel(conn, A, resting))
    with pytest.raises(HTTPException) as exc:
        tx(off, lambda conn: off.repay(conn, A))
    assert exc.value.status_code == 503
    assert off.risk_tick()["enabled"] is False
    assert tx(off, lambda conn: off.account(conn, A))["openOrders"][0]["id"] == resting


def test_short_requires_lent_shares_and_covers(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    deposit(store, A, 100)
    with pytest.raises(HTTPException) as exc:
        order(store, A, "sell", 5, 990, margin=True)
    assert "pool" in exc.value.detail  # no naked shorts
    issue(store, L, "YLW", 100)
    lend(store, L, "YLW", 100)
    result = order(store, A, "sell", 5, 990, margin=True)
    assert result["order"]["status"] == "filled"
    acc = account(store, A)
    assert {"asset": "YLW", "principal": 5, "interestDue": 0} in acc["loans"]
    assert acc["positions"][0]["net"] == -5 and acc["positions"][0]["liquidationPrice"] > 1000
    cover = order(store, A, "buy", 5, 1010)
    assert cover["order"]["status"] == "filled"
    assert account(store, A)["loans"] == []  # bought shares auto-repaid the share loan
    check(store)


def test_long_liquidated_early_on_price_drop(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    deposit(store, L, 10_000)
    lend(store, L, DIA, 10_000 * UNITS)
    deposit(store, A, 100)
    order(store, A, "buy", 19, 1010, margin=True)
    # Price falls: deep bids appear at 700, asks pulled, last trade at 700.
    tx(store, lambda conn: store.cancel_all(conn, C, None))
    tx(store, lambda conn: store.cancel_all(conn, B, None))
    order(store, B, "buy", 200, 650)
    order(store, C, "sell", 1, 650)
    store.risk_tick()
    acc = account(store, A)
    sold = 19 - (acc["positions"][0]["held"] if acc["positions"] else 0)
    assert sold > 0
    assert acc["margin"]["liabilities"] == 0 or acc["margin"]["marginLevelBps"] >= store.cfg.maintenance_margin_bps
    assert bal(store, INSURANCE)[0] > 0  # liquidation fee
    check(store)


def test_price_gap_bankruptcy_covered_by_insurance_then_bad_debt(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    deposit(store, L, 10_000)
    lend(store, L, DIA, 10_000 * UNITS)
    deposit(store, A, 100)
    order(store, A, "buy", 19, 1010, margin=True)
    tx(store, lambda conn: store.cancel_all(conn, B, None))
    tx(store, lambda conn: store.cancel_all(conn, C, None))
    # Gap: the only bid is at 100 (90% lower). Mark becomes 100 via last trade.
    order(store, B, "buy", 1000, 150)
    order(store, C, "sell", 1, 150)
    store.risk_tick()
    state = tx(store, lambda conn: {
        "bad": conn.execute("SELECT COUNT(*) FROM ex_bad_debt").fetchone()[0],
        "margin_disabled": store.margin_auto_disabled(conn),
    })
    acc = account(store, A)
    assert acc["loans"] == [] and acc["holdings"] == []
    assert state["bad"] >= 1 and state["margin_disabled"]
    assert bal(store, A) == (0, 0)  # never negative
    with pytest.raises(HTTPException, match="impaired pool"):
        lend(store, B, DIA, 100)
    check(store)


def test_insurance_absorbs_shortfall_without_bad_debt(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    deposit(store, L, 10_000)
    lend(store, L, DIA, 10_000 * UNITS)
    deposit(store, INSURANCE, 100_000)
    deposit(store, A, 100)
    order(store, A, "buy", 19, 1010, margin=True)
    tx(store, lambda conn: store.cancel_all(conn, B, None))
    tx(store, lambda conn: store.cancel_all(conn, C, None))
    order(store, B, "buy", 1000, 150)
    order(store, C, "sell", 1, 150)
    store.risk_tick()
    assert tx(store, lambda conn: conn.execute("SELECT COUNT(*) FROM ex_bad_debt").fetchone()[0]) == 0
    assert account(store, A)["loans"] == []
    assert tx(store, lambda conn: store.margin_auto_disabled(conn)) is None
    check(store)


def test_bankrupt_short_bought_back_by_insurance(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    issue(store, L, "YLW", 100)
    lend(store, L, "YLW", 100)
    deposit(store, INSURANCE, 100_000)
    deposit(store, A, 60)
    order(store, A, "sell", 10, 990, margin=True)
    tx(store, lambda conn: store.cancel_all(conn, B, None))
    tx(store, lambda conn: store.cancel_all(conn, C, None))
    set_symbol(store, priceBandBps=9000)
    order(store, C, "sell", 50, 1800)  # price spikes to 1800
    order(store, B, "buy", 1, 1800)
    tx(store, lambda conn: conn.execute("UPDATE ex_instruments SET status='active',halted_until=NULL"))
    set_symbol(store, cbMoveBps=9000)
    store.risk_tick()
    store.risk_tick()
    acc = account(store, A)
    assert not [l for l in acc["loans"] if l["asset"] == "YLW"]
    kinds = tx(store, lambda conn: {r[0] for r in conn.execute("SELECT kind FROM ex_risk_events")})
    assert kinds & {"liquidation", "insurance_cover"}
    assert bal(store, A)[0] >= 0
    check(store)


def test_circuit_breaker_halts_and_auto_reopens(tmp_path):
    _, store = make(tmp_path)
    deposit(store, A, 100_000)
    issue(store, B, "YLW", 100)
    set_symbol(store, priceBandBps=9000, cbMoveBps=2000, cbCooldownSeconds=10)
    order(store, B, "sell", 1, 1000)
    order(store, B, "sell", 2, 1500)
    order(store, B, "sell", 2, 1600)
    result = order(store, A, "buy", 5, 1600)
    assert len(result["trades"]) == 2
    assert result["order"]["status"] == "cancelled"
    inst = tx(store, lambda conn: store._instrument(conn, "YLW"))
    assert inst["status"] == "halted" and inst["halt_reason"] == "circuit_breaker"
    with pytest.raises(HTTPException):
        order(store, A, "buy", 1, 1500)
    tx(store, lambda conn: conn.execute("UPDATE ex_instruments SET halted_until=? WHERE symbol='YLW'",
                                        (int(time.time()) - 1,)))
    store.risk_tick()
    assert tx(store, lambda conn: store._instrument(conn, "YLW"))["status"] == "active"


def test_interest_accrues_and_is_paid_to_lenders(tmp_path):
    _, store = make(tmp_path, dia_borrow_rate_bps_day=100)
    setup_market(store)
    deposit(store, L, 10_000)
    lend(store, L, DIA, 10_000 * UNITS)
    deposit(store, A, 100)
    order(store, A, "buy", 19, 1010, margin=True)
    principal = account(store, A)["loans"][0]["principal"]
    tx(store, lambda conn: conn.execute("UPDATE ex_loans SET accrued_at=accrued_at-86400"))
    store.risk_tick()
    due = account(store, A)["loans"][0]["interestDue"]
    assert due == principal * 100 // BPS
    deposit(store, A, 10)  # cash nets: pays interest first
    store.risk_tick()
    assert bal(store, L)[0] > 0 and bal(store, INSURANCE)[0] > 0
    check(store)


def test_principal_repayment_checkpoints_interest_before_next_tick(tmp_path):
    _, store = make(tmp_path, dia_borrow_rate_bps_day=1000)
    setup_market(store)
    deposit(store, L, 10_000)
    lend(store, L, DIA, 10_000 * UNITS)
    deposit(store, A, 100)
    order(store, A, "buy", 19, 1010, margin=True)
    tx(store, lambda conn: conn.execute("UPDATE ex_loans SET accrued_at=accrued_at-290"))
    deposit(store, A, 100)
    assert account(store, A)["loans"] == []
    assert bal(store, "@lendint:DIA")[0] >= 3
    check(store)


def test_fee_update_releases_old_reservations(tmp_path):
    _, store = make(tmp_path)
    deposit(store, A, 100)
    order(store, A, "buy", 3, 1000)
    set_symbol(store, makerFeeBps=100, takerFeeBps=200)
    assert account(store, A)["openOrders"] == []
    assert bal(store, A) == (100 * UNITS, 0)
    check(store)


def test_lending_withdraw_limited_to_idle_liquidity(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    deposit(store, L, 100)
    lend(store, L, DIA, 100 * UNITS)
    deposit(store, A, 100)
    order(store, A, "buy", 15, 1010, margin=True)
    result = tx(store, lambda conn: store.lending(conn, L, LendingIn(asset=DIA, action="withdraw")))
    pool_idle = bal(store, POOL(DIA))[0]
    assert pool_idle == 0 and result["supplied"] > 0
    check(store)


def test_delisting_does_not_lock_lent_shares(tmp_path):
    _, store = make(tmp_path)
    issue(store, L, "YLW", 100)
    lend(store, L, "YLW", 100)
    store.admin_status("YLW", "delist", None)
    tx(store, lambda conn: store.lending(conn, L, LendingIn(asset="YLW", action="withdraw")))
    assert bal(store, L, "YLW") == (100, 0)
    check(store)


def test_internal_price_band_does_not_round_outward(tmp_path):
    _, store = make(tmp_path)
    deposit(store, A, 1000)
    deposit(store, B, 1000)
    issue(store, A, "YLW", 10)
    issue(store, B, "YLW", 10)
    set_symbol(store, tickSize=100, priceBandBps=9000)
    order(store, B, "buy", 1, 900)
    order(store, B, "sell", 1, 1100)

    def close(conn, side):
        inst = store._instrument(conn, "YLW")
        inst["mark_price"] = 1000
        return store._internal_order(conn, A, inst, side, 1, 500, int(time.time()), liquidation=True)

    assert tx(store, lambda conn: close(conn, "buy"))["trades"] == []
    assert tx(store, lambda conn: close(conn, "sell"))["trades"] == []
    check(store)


def test_admin_force_liquidate_and_withdraw_margin_check(tmp_path):
    _, store = make(tmp_path)
    setup_market(store)
    deposit(store, L, 10_000)
    lend(store, L, DIA, 10_000 * UNITS)
    deposit(store, A, 100)
    order(store, A, "buy", 10, 1010, margin=True)
    store.admin_liquidate(A, ForceLiquidateIn())
    acc = account(store, A)
    assert acc["loans"] == [] and acc["holdings"] == []
    check(store)


@pytest.mark.parametrize("seed", [1234, 7, 2026])
def test_random_sequences_conserve_and_never_go_negative(tmp_path, seed):
    rng = random.Random(seed)
    _, store = make(tmp_path)
    players = [f"{i:x}" * 32 for i in range(1, 7)]
    players = [p[:32] for p in players]
    deposit(store, INSURANCE, 1000)
    for p in players:
        deposit(store, p, rng.randint(50, 500))
        issue(store, p, rng.choice(["YLW", "RED"]), rng.randint(10, 200))
    issue(store, L, "YLW", 500)
    lend(store, L, "YLW", 400)
    deposit(store, L, 5000)
    lend(store, L, DIA, 4000 * UNITS)
    for symbol in ("YLW", "RED"):
        set_symbol(store, symbol, priceBandBps=9000, cbMoveBps=9000)
    for step in range(400):
        p = rng.choice(players)
        action = rng.random()
        try:
            if action < 0.6:
                order(store, p, rng.choice(["buy", "sell"]), rng.randint(1, 20), rng.randint(500, 1500),
                      symbol=rng.choice(["YLW", "RED"]), margin=rng.random() < 0.4)
            elif action < 0.7:
                order(store, p, rng.choice(["buy", "sell"]), rng.randint(1, 20), symbol=rng.choice(["YLW", "RED"]),
                      margin=rng.random() < 0.3)
            elif action < 0.85:
                tx(store, lambda conn: store.cancel_all(conn, p, None))
            elif action < 0.9:
                tx(store, lambda conn: conn.execute("UPDATE ex_loans SET accrued_at=accrued_at-3600"))
            else:
                tx(store, lambda conn: conn.execute(
                    "UPDATE ex_instruments SET status='active',halted_until=NULL WHERE status='halted'"))
        except HTTPException:
            pass
        if step % 10 == 0:
            store.risk_tick()
            check(store)
    store.risk_tick()
    check(store)
    trades = tx(store, lambda conn: conn.execute("SELECT COUNT(*) FROM ex_trades").fetchone()[0])
    assert trades > 20


def test_reservation_never_underflows_for_any_fill_split():
    rng = random.Random(5)
    for _ in range(5000):
        limit = rng.randint(1, 5000)
        taker, liq = rng.randint(0, 500), rng.choice([0, 100, 500])
        cap = taker + liq
        remaining = rng.randint(1, 200)
        reserve = reserve_for_buy(remaining, limit, cap)
        while remaining:
            q = rng.randint(1, remaining)
            p = rng.randint(1, limit)
            cost = q * p + fee(q * p, rng.randint(0, taker)) + fee(q * p, liq)
            keep = reserve_for_buy(remaining - q, limit, cap) if remaining - q else 0
            assert reserve - cost - keep >= 0
            reserve, remaining = keep, remaining - q


def test_small_orders_still_pay_a_fee(tmp_path):
    _, store = make(tmp_path)
    deposit(store, A, 10)
    issue(store, B, "YLW", 5)
    order(store, B, "sell", 1, 100)
    order(store, A, "buy", 1, 100)
    assert bal(store, FEES)[0] == 2  # 1 unit maker + 1 unit taker (rounded up)
    check(store)
