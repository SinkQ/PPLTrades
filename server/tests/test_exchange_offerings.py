"""Primary campaigns use the real matcher/ledger, not a second payment path."""

from concurrent.futures import ThreadPoolExecutor
from threading import Barrier

import pytest
from fastapi import HTTPException

from app.db import Database
from app.exchange import (
    DIA, FEES, CompanyOwnerIn, CustodyIn, ExchangeConfig, ExchangeStore, InstrumentCreateIn,
    InstrumentParams, OfferingDraftIn, OfferingIn, OfferingLegIn, OrderIn, PrimaryOrderIn, SharesIn, _balance,
)
from app.portfolio import PortfolioStore
from app.vault import LineIn, VaultStore

A, B = "a" * 32, "b" * 32
OWNERS = dict(zip(("YLW", "RED", "BLU", "GRN"), (c * 32 for c in "cdef")))
EXTRA = "1" * 32


def tx(store, action):
    return store.db._tx(action, immediate=True)


def balance(store, uuid, asset=DIA):
    return tx(store, lambda conn: _balance(conn, uuid, asset))


def conserved(store):
    result = tx(store, store.conservation)
    assert result["ok"], result["problems"]


@pytest.fixture
def engine(tmp_path, monkeypatch):
    clock = [1_800_000_000]
    monkeypatch.setattr("app.exchange.time.time", lambda: clock[0])
    db = Database(str(tmp_path / "offerings.sqlite3"), ())
    PortfolioStore(db)
    VaultStore(db)
    cfg = ExchangeConfig(enabled=True, spot_pilot=True,
                         allowed_uuids=frozenset({A, B, EXTRA, *OWNERS.values()}))
    store = ExchangeStore(db, cfg)
    for symbol, owner in OWNERS.items():
        store.admin_company(CompanyOwnerIn(symbol=symbol, ownerUuid=owner))
        store.admin_shares(SharesIn(uuid=owner, symbol=symbol, kind="issue", quantity=50, reference=symbol.lower()))
    for uuid in (A, B):
        def credit(conn):
            conn.execute(
                "INSERT INTO vault_members "
                "(uuid,nickname,deposit_box,pickup_box,deposit_box_key,pickup_box_key) VALUES (?,?,?,?,?,?)",
                (uuid, "Player", f"d-{uuid}", f"p-{uuid}", f"d-{uuid}", f"p-{uuid}"),
            )
            VaultStore._create_operation(
                conn, uuid, "funding", [LineIn(assetId="diamond", quantity=1000)], "deposit", "admin",
            )
        tx(store, credit)
        store.admin_custody(CustodyIn(account=uuid, kind="deposit", diamonds=1000, reference="funding"))
    return store, clock


def schedule(store, clock, *, quantity=10, cap=6, symbols=None, reference="campaign"):
    return store.admin_offering(OfferingIn(
        startsAt=clock[0] + 60, reference=reference,
        legs=[OfferingLegIn(symbol=symbol, price=100, quantity=quantity, perPlayerLimit=cap)
              for symbol in (symbols or OWNERS)],
    ))["sales"]


def buy(store, sale, uuid=A, quantity=2, key="purchase"):
    return tx(store, lambda conn: store.primary_buy(
        conn, uuid, sale["id"], PrimaryOrderIn(quantity=quantity, clientOrderId=key),
    ))


def ordinary(store, uuid=A, symbol="YLW", side="buy", quantity=1, key="ordinary"):
    return tx(store, lambda conn: store.place_order(
        conn, uuid, OrderIn(symbol=symbol, side=side, type="limit", price=100,
                           quantity=quantity, clientOrderId=key),
    ))


def test_common_window_hidden_reserves_and_public_contract(engine):
    store, clock = engine
    sales = schedule(store, clock)
    assert len({sale["campaignId"] for sale in sales}) == 1
    assert {sale["startsAt"] for sale in sales} == {clock[0] + 60}
    assert {sale["endsAt"] for sale in sales} == {clock[0] + 3660}
    for sale in sales:
        assert sale["status"] == "scheduled" and sale["enabled"] is False
        assert "ownerUuid" not in sale and "proceeds" not in sale
        assert balance(store, OWNERS[sale["symbol"]], sale["symbol"]) == (40, 10)
        market = tx(store, lambda conn: store.market(conn, sale["symbol"]))
        assert market["book"]["asks"] == [] and market["ticker"]["bestAsk"] is None
        assert market["primarySale"] == sale
        with pytest.raises(HTTPException, match="primary"):
            ordinary(store, symbol=sale["symbol"])
    with pytest.raises(HTTPException, match="not active"):
        buy(store, sales[0])
    conserved(store)


def test_last_share_at_start_and_cutoff_at_end(engine):
    store, clock = engine
    sales = schedule(store, clock, quantity=1, cap=1)
    clock[0] = sales[0]["startsAt"]
    start = Barrier(2, timeout=5)

    def attempt(uuid):
        start.wait()
        try:
            buy(store, sales[0], uuid, 1, "lastshare")
        except HTTPException as error:
            assert error.status_code == 409
            return False
        return True

    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sum(pool.map(attempt, (A, B))) == 1
    assert sum(balance(store, uuid, sales[0]["symbol"])[0] for uuid in (A, B)) == 1
    conserved(store)
    clock[0] = sales[1]["endsAt"]
    with pytest.raises(HTTPException, match="not active"):
        buy(store, sales[1], A, 1, "afterend")
    conserved(store)


def test_exact_quote_real_fees_issuer_proceeds_and_replay(engine):
    store, clock = engine
    sale = schedule(store, clock)[0]
    clock[0] = sale["startsAt"]
    quote = tx(store, lambda conn: store.primary_quote(conn, A, sale["id"], 3))
    assert quote == {"quantity": 3, "price": 100, "fee": 1, "total": 301}
    result = buy(store, sale, quantity=3)
    assert result["order"]["status"] == "filled"
    assert result["order"]["reserved"] == 0 and result["order"]["feesPaid"] == 1
    assert balance(store, A) == (100_000 - 301, 0)
    assert balance(store, A, sale["symbol"]) == (3, 0)
    assert balance(store, OWNERS[sale["symbol"]]) == (299, 0)
    assert balance(store, FEES) == (2, 0)
    issuer = tx(store, lambda conn: store.company_dashboard(conn, OWNERS[sale["symbol"]]))
    assert issuer["companies"][0]["launches"][0]["proceeds"] == 299
    replay = buy(store, sale, quantity=3)
    assert replay == {**result, "duplicate": True}
    assert balance(store, A) == (99_699, 0)
    with pytest.raises(HTTPException, match="different order"):
        buy(store, sale, quantity=2)
    with pytest.raises(HTTPException, match="primary endpoint"):
        ordinary(store, symbol=sale["symbol"], quantity=3, key="purchase")
    history = tx(store, lambda conn: store.history(conn, A, None, 100))
    assert {entry["kind"] for entry in history["entries"]} >= {"primary_order", "trade"}
    conserved(store)


def test_quote_total_is_the_entire_required_balance_without_resting_order_slack(engine):
    store, clock = engine
    sale = store.admin_offering(OfferingIn(startsAt=clock[0] + 60, legs=[
        OfferingLegIn(symbol="YLW", price=99_800, quantity=10),
    ]))["sales"][0]
    clock[0] = sale["startsAt"]
    quote = tx(store, lambda conn: store.primary_quote(conn, A, sale["id"], 1))
    assert quote["total"] == balance(store, A)[0] == 100_000
    buy(store, sale, quantity=1)
    assert balance(store, A) == (0, 0)
    conserved(store)


def test_cumulative_caps_sold_out_does_not_release_secondary(engine):
    store, clock = engine
    sale = schedule(store, clock, quantity=10, cap=6)[0]
    clock[0] = sale["startsAt"]
    buy(store, sale, quantity=4, key="first")
    with pytest.raises(HTTPException, match="per-player"):
        buy(store, sale, quantity=3, key="over-cap")
    buy(store, sale, quantity=2, key="cap")
    buy(store, sale, uuid=B, quantity=4, key="sold-out")
    current = tx(store, lambda conn: store.market(conn, sale["symbol"]))["primarySale"]
    assert current["sold"] == 10 and current["status"] == "open" and current["phase"] == "sold_out"
    assert current["enabled"] is False
    with pytest.raises(HTTPException, match="primary"):
        ordinary(store, symbol=sale["symbol"], side="sell")
    clock[0] = sale["endsAt"]
    assert tx(store, lambda conn: store.market(conn, sale["symbol"]))["primarySale"] is None
    assert ordinary(store, symbol=sale["symbol"], side="sell")["order"]["status"] == "open"
    conserved(store)


def test_expiry_releases_unsold_inventory_and_replay_cannot_reopen(engine):
    store, clock = engine
    sale = schedule(store, clock)[0]
    clock[0] = sale["startsAt"]
    original = buy(store, sale, quantity=2)
    store.admin_status(sale["symbol"], "halt", "operator")
    clock[0] = sale["endsAt"]
    store.risk_tick()
    assert balance(store, OWNERS[sale["symbol"]], sale["symbol"]) == (48, 0)
    public = tx(store, store.public_offerings)["sales"][0]
    assert public["status"] == "closed"
    assert tx(store, lambda conn: store.market(conn, sale["symbol"]))["instrument"]["status"] == "halted"
    assert buy(store, sale, quantity=2) == {**original, "duplicate": True}
    with pytest.raises(HTTPException, match="not active"):
        buy(store, sale, key="after-expiry")
    clock[0] = sale["startsAt"] + 1
    with pytest.raises(HTTPException, match="not active"):
        buy(store, sale, key="clock-rollback")
    conserved(store)


def test_generic_cancellation_and_financial_edits_cannot_break_reserves(engine):
    store, clock = engine
    sale = schedule(store, clock)[0]
    maker_id = tx(store, lambda conn: store._sale(conn, sale["id"])["maker_order_id"])
    owner = OWNERS[sale["symbol"]]
    for action in (lambda: store.admin_cancel_order(maker_id),
                   lambda: tx(store, lambda conn: store.cancel(conn, owner, maker_id)),
                   lambda: store.admin_update_instrument(sale["symbol"], InstrumentParams(makerFeeBps=5)),
                   lambda: store.admin_status(sale["symbol"], "delist", "operator"),
                   lambda: store.admin_company(CompanyOwnerIn(symbol=sale["symbol"], ownerUuid=EXTRA))):
        with pytest.raises(HTTPException):
            action()
    assert tx(store, lambda conn: store.cancel_all(conn, owner, None)) == 0
    assert store.admin_cancel_all(owner)["cancelled"] == 0
    assert balance(store, owner, sale["symbol"]) == (40, 10)
    conserved(store)


def test_campaign_cancel_is_common_idempotent_and_preserves_announced_freeze(engine):
    store, clock = engine
    sales = schedule(store, clock)
    cancelled = store.admin_cancel_offering(sales[-1]["campaignId"])
    assert len(cancelled["sales"]) == 4
    assert all(sale["status"] == "cancelled" for sale in cancelled["sales"])
    assert store.admin_cancel_offering(sales[0]["campaignId"]) == cancelled
    for symbol, owner in OWNERS.items():
        assert balance(store, owner, symbol) == (50, 0)
        with pytest.raises(HTTPException, match="primary"):
            ordinary(store, symbol=symbol)
    conserved(store)


def test_schedule_validates_all_legs_before_reserving_and_references_are_exact(engine):
    store, clock = engine
    bad = OfferingIn(startsAt=clock[0] + 60, legs=[
        OfferingLegIn(symbol="YLW", price=100, quantity=10),
        OfferingLegIn(symbol="RED", price=100, quantity=51),
    ])
    with pytest.raises(HTTPException, match="insufficient"):
        store.admin_offering(bad)
    assert balance(store, OWNERS["YLW"], "YLW") == (50, 0)
    assert tx(store, lambda conn: conn.execute("SELECT COUNT(*) FROM ex_offerings").fetchone()[0]) == 0
    sales = schedule(store, clock)
    assert schedule(store, clock) == sales
    with pytest.raises(HTTPException, match="reference"):
        schedule(store, clock, quantity=11)
    with pytest.raises(HTTPException, match="outstanding"):
        schedule(store, clock, reference="another")
    conserved(store)


def test_empty_book_owner_binding_and_owner_only_drafts(engine):
    store, clock = engine
    order = ordinary(store, symbol="YLW")
    with pytest.raises(HTTPException, match="empty"):
        schedule(store, clock)
    tx(store, lambda conn: store.cancel(conn, A, order["order"]["id"]))
    draft = OfferingDraftIn(price=100, quantity=20, perPlayerLimit=5)
    with pytest.raises(HTTPException, match="owner"):
        tx(store, lambda conn: store.save_company_draft(conn, A, "YLW", draft))
    result = tx(store, lambda conn: store.save_company_draft(conn, OWNERS["YLW"], "YLW", draft))
    assert result["draft"] == draft.model_dump()
    assert balance(store, OWNERS["YLW"], "YLW") == (50, 0)  # a draft is not issuance or reservation
    with pytest.raises(HTTPException, match="distinct"):
        store.admin_company(CompanyOwnerIn(symbol="RED", ownerUuid=OWNERS["YLW"]))
    schedule(store, clock)
    assert store.admin_company(CompanyOwnerIn(symbol="YLW", ownerUuid=OWNERS["YLW"]))["company"]["symbol"] == "YLW"
    conserved(store)


def test_registered_extra_symbols_are_eligible_but_unregistered_extras_are_not(engine):
    store, _ = engine
    store.admin_create_instrument(InstrumentCreateIn(
        symbol="NEW", name="New company", nameEn="New company", authorizedShares=100,
    ))
    assert "NEW" not in {row["symbol"] for row in tx(store, store.instruments)}
    with pytest.raises(HTTPException, match="pilot"):
        ordinary(store, symbol="NEW")
    store.admin_company(CompanyOwnerIn(symbol="NEW", ownerUuid=EXTRA))
    assert {row["symbol"] for row in tx(store, store.instruments)} == {*OWNERS, "NEW"}
    assert ordinary(store, symbol="NEW")["order"]["status"] == "open"
    conserved(store)


def test_restart_preserves_managed_makers_and_disabled_tick_releases(engine):
    store, clock = engine
    sale = schedule(store, clock)[0]
    restarted = ExchangeStore(store.db, store.cfg)
    assert balance(restarted, OWNERS[sale["symbol"]], sale["symbol"]) == (40, 10)
    disabled = ExchangeStore(store.db, ExchangeConfig(
        enabled=False, spot_pilot=True, allowed_uuids=store.cfg.allowed_uuids,
    ))
    clock[0] = sale["endsAt"]
    disabled.risk_tick()
    assert balance(disabled, OWNERS[sale["symbol"]], sale["symbol"]) == (50, 0)
    assert tx(disabled, disabled.public_offerings)["sales"][0]["status"] == "closed"
    conserved(disabled)


def test_issuer_ban_cancels_the_whole_campaign_without_exposing_other_makers(engine):
    store, clock = engine
    sales = schedule(store, clock)
    store.db.add_ban(OWNERS["RED"], "operator", clock[0])
    store.risk_tick()
    assert all(sale["status"] == "cancelled" for sale in tx(store, store.public_offerings)["sales"])
    for symbol, owner in OWNERS.items():
        assert balance(store, owner, symbol) == (50, 0)
    conserved(store)
