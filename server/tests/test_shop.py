from collections.abc import Iterator
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.shop import EMPTY_GRACE_SECONDS, ShopStore, sign_identifies_owner
from tests.test_api import MOJANG_URL, SECRET, mojang_handler, token

SELLER = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
BUYER = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
OTHER = "cccccccccccccccccccccccccccccccc"
SIGN = ["Незерит", "1 шт - 9 алм", "", "Seller_1"]


@pytest.fixture
def client(tmp_path: Path) -> Iterator[TestClient]:
    settings = Settings(secret=SECRET, db_path=str(tmp_path / "t.db"), mojang_has_joined_url=MOJANG_URL,
                        prices_cache_seconds=0, duplicate_window_seconds=600)
    app = create_app(settings, http_transport=httpx.MockTransport(mojang_handler({})))
    with TestClient(app) as c:
        yield c


def barrel(count: int | None, *, payment: int | None = None, sign: list[str] | None = None,
           phase: str = "open", x: int = 10, age: int = 0, item: str = "netherite_ingot") -> dict:
    r: dict = {"dimension": "minecraft:overworld", "x": x, "y": 64, "z": -5,
               "signs": [sign or SIGN], "phase": phase, "age": age}
    if count is None:
        r["empty"] = True
    else:
        r.update({"item": item, "count": count, "maxStack": 64, "distinctItems": 1,
                  "candidates": [{"item": item, "count": count, "maxStack": 64}],
                  "slots": [{"slot": 0, "item": item, "count": min(count, 64)}]})
    if payment is not None:
        r["payment"] = payment
    return r


def send(client: TestClient, uuid: str, name: str, *reports: dict) -> dict:
    resp = client.post("/v1/reports", headers=token(uuid, name),
                       json={"modVersion": "1.0.7", "server": "mc.pepeland.net", "reports": list(reports)})
    assert resp.status_code == 200, resp.text
    return resp.json()


def shop(client: TestClient, uuid: str = SELLER, name: str = "Seller_1") -> dict:
    resp = client.get("/v1/shop", headers=token(uuid, name))
    assert resp.status_code == 200, resp.text
    return resp.json()


def events(client: TestClient, **params) -> list[dict]:
    resp = client.get("/v1/shop/events", headers=token(SELLER, "Seller_1"), params=params)
    assert resp.status_code == 200, resp.text
    return resp.json()["events"]


def test_seller_must_be_named_in_an_unambiguous_owner_field() -> None:
    assert sign_identifies_owner([["", "", "", "seller_1"]], "Seller_1")
    assert sign_identifies_owner([["Продавец: Seller_1!"]], "Seller_1")
    assert not sign_identifies_owner([["Seller_12"]], "Seller_1")
    assert not sign_identifies_owner([["xSeller_1"]], "Seller_1")
    sign = ["Голова Seller_1", "1 шт - 1 алм", "", "ActualSeller"]
    assert not sign_identifies_owner([sign], "Seller_1")
    assert sign_identifies_owner([sign], "ActualSeller")
    assert not sign_identifies_owner([sign, ["Продавец: OtherSeller", "Owner: Seller_1"]], "Seller_1")
    assert not sign_identifies_owner([sign, ["Другой товар", "1 алм", "", "OtherSeller"]], "ActualSeller")


def test_owner_claims_barrel_and_sees_preview(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=0))
    data = shop(client)
    assert len(data["barrels"]) == 1
    b = data["barrels"][0]
    assert (b["item"], b["count"], b["payment"], b["price"]) == ("netherite_ingot", 10, 0, 9.0)
    assert b["slots"] == [{"slot": 0, "item": "netherite_ingot", "count": 10}]
    assert b["soldOut"] is False
    # Other players see nothing of it.
    assert shop(client, BUYER, "Buyer")["barrels"] == []


def test_barrel_without_reporter_name_is_not_claimed(client: TestClient) -> None:
    send(client, BUYER, "Buyer", barrel(10))
    assert shop(client)["barrels"] == []
    assert shop(client, BUYER, "Buyer")["barrels"] == []


def test_buyer_purchase_creates_sale_with_exact_revenue(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=0))
    send(client, BUYER, "Buyer", barrel(10, payment=0), barrel(7, payment=27, phase="close"))
    [sale] = events(client)
    assert (sale["kind"], sale["quantity"], sale["revenue"], sale["estimated"]) == ("sale", 3, 27.0, False)
    assert sale["remaining"] == 7
    assert sale["delivered"] is False
    data = shop(client)
    assert data["barrels"][0]["count"] == 7
    assert data["totals"]["day"] == {"quantity": 3, "revenue": 27.0, "sales": 1, "buyers": 1,
                                     "anonymousSales": 0}
    assert data["barrels"][0]["sales"]["week"]["revenue"] == 27.0
    assert data["unread"] == 1


def test_possible_underpayment_is_optional_sale_metadata_in_unread_and_history(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=4))
    send(client, BUYER, "Buyer", barrel(10, payment=4), barrel(7, payment=22, phase="close"))
    [sale] = events(client, unread=True)
    amounts = {"expected": 27, "actual": 18, "difference": 9}
    assert (sale["kind"], sale["quantity"], sale["revenue"], sale["estimated"]) == ("sale", 3, 18, False)
    assert sale["underpayment"] == amounts
    data = shop(client)
    assert data["history"][0]["underpayment"] == amounts
    assert data["totals"]["day"]["revenue"] == 18  # the warning is not counted as revenue or another sale
    assert shop(client, BUYER, "Buyer")["history"] == []

    client.post("/v1/shop/events/ack", headers=token(SELLER, "Seller_1"), json={"upTo": sale["id"]})
    assert events(client, unread=True) == []
    assert events(client)[0]["underpayment"] == amounts


@pytest.mark.parametrize(
    ("before", "after"),
    [
        (barrel(10, payment=None), barrel(7, payment=9)),
        (barrel(10, payment=4), barrel(7, payment=None)),
        (barrel(10, payment=4), barrel(7, payment=4)),
        (barrel(10, payment=4), barrel(7, payment=0)),
        (barrel(10, payment=4), barrel(7, payment=31)),
        (barrel(10, payment=4), barrel(7, payment=40)),
        (barrel(10, payment=4), barrel(7, payment=9, sign=["Незерит", "1 шт - 8 алм", "", "Seller_1"])),
        (barrel(10, payment=4), barrel(None, payment=9)),
        (barrel(10, payment=4, sign=["Незерит", "2 шт - 9 алм", "", "Seller_1"]),
         barrel(7, payment=9, sign=["Незерит", "2 шт - 9 алм", "", "Seller_1"])),
        (barrel(10, payment=4, sign=["Незерит", "1 шт - 9 алм, 2 шт - 16 алм", "", "Seller_1"]),
         barrel(7, payment=9, sign=["Незерит", "1 шт - 9 алм, 2 шт - 16 алм", "", "Seller_1"])),
    ],
    ids=["unknown-before", "unknown-after", "unchanged-payment", "withdrawal", "exact", "overpaid",
         "new-price", "unknown-product-when-empty", "partial-pack", "ambiguous-offer"],
)
def test_existing_sales_do_not_warn_on_unreliable_or_sufficient_payment(
    client: TestClient, before: dict, after: dict,
) -> None:
    send(client, SELLER, "Seller_1", before)
    send(client, BUYER, "Buyer", after)
    [sale] = [e for e in events(client) if e["kind"] == "sale"]
    assert "underpayment" not in sale
    assert "underpayment" not in shop(client)["history"][0]


def test_retained_payment_is_not_a_known_baseline_for_possible_underpayment(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=4))
    send(client, BUYER, "Buyer", barrel(10))
    assert shop(client)["barrels"][0]["payment"] == 4  # retained for display, not measured on latest report
    send(client, BUYER, "Buyer", barrel(7, payment=9, phase="close"))
    [sale] = events(client)
    assert sale["estimated"] and "underpayment" not in sale


def test_underpayment_migration_preserves_existing_sales(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=4))
    send(client, BUYER, "Buyer", barrel(7, payment=31))
    previous = events(client)

    db = client.app.state.db
    with db._lock:
        db._conn.execute("ALTER TABLE shop_events DROP COLUMN expected_payment")
    ShopStore(db)
    assert events(client) == previous

    send(client, BUYER, "Buyer", barrel(5, payment=40))
    latest, old = events(client)
    assert latest["underpayment"] == {"expected": 18, "actual": 9, "difference": 9}
    assert [old] == previous


def test_remaining_is_per_sale_and_unknown_for_legacy_events(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(20))
    send(client, BUYER, "Buyer", barrel(14))
    db = client.app.state.db
    with db._lock:
        db._conn.execute("ALTER TABLE shop_events DROP COLUMN remaining")
    ShopStore(db)
    send(client, BUYER, "Buyer", barrel(8))
    send(client, BUYER, "Buyer", barrel(5))
    latest, earlier, legacy = events(client)
    assert latest["remaining"] == 5 and earlier["remaining"] == 8
    assert "remaining" not in legacy


def test_revenue_is_estimated_from_sign_without_payment(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, BUYER, "Buyer", barrel(8))
    [sale] = events(client)
    assert (sale["quantity"], sale["revenue"], sale["estimated"]) == (2, 18.0, True)


def test_sold_out_raises_alert_and_keeps_product(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(4, payment=0))
    send(client, BUYER, "Buyer", barrel(4, payment=0), barrel(None, payment=36, phase="close"))
    kinds = [(e["kind"], e["quantity"], e["revenue"]) for e in events(client, unread=True)]
    assert kinds == [("sale", 4, 36.0), ("sold_out", 0, None)]
    assert events(client, unread=True)[0]["remaining"] == 0
    b = shop(client)["barrels"][0]
    assert (b["item"], b["count"], b["soldOut"]) == ("netherite_ingot", 0, True)
    # Seeing it empty again is not a second alert.
    send(client, OTHER, "Other", barrel(None, payment=36))
    assert len(events(client)) == 2


def test_empty_claim_expires_once_without_losing_sales(client: TestClient, monkeypatch) -> None:
    now = 1_800_000_000
    monkeypatch.setattr("app.shop.time.time", lambda: now)
    store = client.app.state.shop
    send(client, SELLER, "Seller_1", barrel(4, payment=0))
    send(client, BUYER, "Buyer", barrel(4, payment=0), barrel(None, payment=36, phase="close"))
    store.purge(now + EMPTY_GRACE_SECONDS)
    assert shop(client)["barrels"][0]["payment"] == 36
    now += EMPTY_GRACE_SECONDS
    send(client, SELLER, "Seller_1", barrel(None, payment=0))
    start = now
    now += EMPTY_GRACE_SECONDS - 1
    send(client, OTHER, "Other", barrel(None, payment=0))
    store.purge(now)
    assert shop(client)["barrels"][0]["slots"] == []
    now = start + EMPTY_GRACE_SECONDS
    store.purge(now)
    assert shop(client)["barrels"] == []
    assert [e["kind"] for e in events(client, unread=True)] == ["sale", "sold_out"]
    assert shop(client)["history"][0]["barrel"] == -1
    send(client, SELLER, "Seller_1", barrel(None, payment=0))
    assert shop(client)["barrels"] == []
    send(client, OTHER, "Other", barrel(8, payment=0, sign=[*SIGN[:3], "Other"]))
    assert shop(client, OTHER, "Other")["barrels"][0]["count"] == 8
    assert shop(client, OTHER, "Other")["history"] == []


def test_legacy_empty_claims_expire_only_with_confirmed_empty_slots(client: TestClient) -> None:
    for x in (10, 11, 12):
        send(client, SELLER, "Seller_1", barrel(4, payment=0, x=x))
    db = client.app.state.db
    with db._lock:
        db._conn.execute("DROP INDEX idx_shop_empty_since")
        db._conn.execute("ALTER TABLE shop_barrels DROP COLUMN empty_since")
        db._conn.execute("UPDATE shop_barrels SET count=0, slots_json='[]', last_seen=100 WHERE x IN (10,11)")
        db._conn.execute("UPDATE shop_barrels SET payment=9 WHERE x=11")
        db._conn.execute("UPDATE shop_barrels SET count=0, last_seen=100 WHERE x=12")
    ShopStore(db).purge(100 + EMPTY_GRACE_SECONDS)
    assert [b["x"] for b in shop(client)["barrels"]] == [11, 12]


def test_restock_or_unknown_payment_cancels_expiry(client: TestClient) -> None:
    for x in (10, 11, 12):
        send(client, SELLER, "Seller_1", barrel(4, payment=0, x=x), barrel(None, payment=0, x=x))
    send(client, SELLER, "Seller_1", barrel(7, payment=0), barrel(None, x=11), barrel(None, payment=9, x=12))
    client.app.state.shop.purge(shop(client)["generatedAt"] + 2 * EMPTY_GRACE_SECONDS)
    assert [(b["x"], b["count"]) for b in shop(client)["barrels"]] == [(10, 7), (11, 0), (12, 0)]


def test_owner_actions_are_not_sales(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=50))
    # The owner takes items back and collects diamonds.
    send(client, SELLER, "Seller_1", barrel(10, payment=50), barrel(5, payment=0, phase="close"))
    assert events(client) == []
    # Restock is not a sale either; a later purchase compares with the restocked state.
    send(client, SELLER, "Seller_1", barrel(64, payment=0, phase="close"))
    send(client, BUYER, "Buyer", barrel(60, payment=36))
    [sale] = events(client)
    assert (sale["quantity"], sale["revenue"]) == (4, 36.0)


def test_unseen_purchase_detected_by_next_observer(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=0))
    # Someone without the mod bought; another mod user opens the barrel later.
    send(client, OTHER, "Other", barrel(6, payment=36))
    [sale] = events(client)
    assert sale["since"] is not None and sale["since"] <= sale["ts"]
    assert sale["quantity"] == 4


def test_stale_queued_report_is_ignored(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=0))
    send(client, BUYER, "Buyer", barrel(2, age=7200))
    assert events(client) == []
    assert shop(client)["barrels"][0]["count"] == 10


def test_ack_marks_events_delivered(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=0))
    send(client, BUYER, "Buyer", barrel(9, payment=9))
    send(client, BUYER, "Buyer", barrel(8, payment=18, phase="close"))
    unread = events(client, unread=True)
    assert len(unread) == 2
    resp = client.post("/v1/shop/events/ack", headers=token(SELLER, "Seller_1"), json={"upTo": unread[0]["id"]})
    assert resp.json() == {"acked": 1}
    assert [e["id"] for e in events(client, unread=True)] == [unread[1]["id"]]
    # Someone else cannot acknowledge the seller's events.
    client.post("/v1/shop/events/ack", headers=token(BUYER, "Buyer"), json={"upTo": 10**9})
    assert len(events(client, unread=True)) == 1


def test_third_party_sign_change_cannot_drop_or_take_the_claim(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, OTHER, "Other", barrel(3, sign=["Незерит", "1 шт - 9 алм", "", "Other"]))
    assert shop(client)["barrels"][0]["count"] == 10
    assert events(client) == []
    assert shop(client, OTHER, "Other")["barrels"] == []


def test_other_named_player_cannot_take_over(client: TestClient) -> None:
    both = ["Незерит 1 шт - 9 алм", "", "Seller_1", "Other"]
    send(client, OTHER, "Other", barrel(10, sign=both))
    assert shop(client, OTHER, "Other")["barrels"] == []
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, OTHER, "Other", barrel(7, sign=both))
    assert [b["count"] for b in shop(client)["barrels"]] == [10]
    assert shop(client, OTHER, "Other")["barrels"] == []
    assert events(client) == []


def test_remove_stops_tracking(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    body = {"world": "", "dimension": "minecraft:overworld", "x": 10, "y": 64, "z": -5}
    assert client.post("/v1/shop/barrels/remove", headers=token(BUYER, "Buyer"), json=body).json() == {"removed": False}
    assert client.post("/v1/shop/barrels/remove", headers=token(SELLER, "Seller_1"), json=body).json() == {"removed": True}
    assert shop(client)["barrels"] == []


def test_close_reports_do_not_add_price_observations(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    result = send(client, BUYER, "Buyer", barrel(5, phase="close"))
    assert result["accepted"] == 0 and result["duplicates"] == 0


def test_events_response_carries_optional_seller_state(client: TestClient) -> None:
    empty = client.get("/v1/shop/events", headers=token(SELLER, "Seller_1"), params={"unread": True}).json()
    # Old mods read only "events"; the new optional fields tell newer mods whether to keep polling.
    assert empty == {"events": [], "tracked": 0, "unread": 0}
    send(client, SELLER, "Seller_1", barrel(10, payment=0))
    send(client, BUYER, "Buyer", barrel(7, payment=27, phase="close"))
    data = client.get("/v1/shop/events", headers=token(SELLER, "Seller_1"), params={"unread": True}).json()
    assert [e["kind"] for e in data["events"]] == ["sale"]
    assert (data["tracked"], data["unread"]) == (1, 1)
    client.post("/v1/shop/events/ack", headers=token(SELLER, "Seller_1"), json={"upTo": data["events"][0]["id"]})
    data = client.get("/v1/shop/events", headers=token(SELLER, "Seller_1")).json()
    assert len(data["events"]) == 1 and (data["tracked"], data["unread"]) == (1, 0)


def test_reports_response_carries_reporter_shop_state(client: TestClient) -> None:
    buyer = send(client, BUYER, "Buyer", barrel(10))
    assert {k: buyer[k] for k in ("accepted", "duplicates", "unparsed", "ignored")} == {
        "accepted": 1, "duplicates": 0, "unparsed": 0, "ignored": 0}
    assert buyer["shop"] == {"tracked": 0, "unread": 0}
    # The owner's own report claims the barrel: the response already counts it.
    assert send(client, SELLER, "Seller_1", barrel(10, payment=0, x=11))["shop"] == {"tracked": 1, "unread": 0}
    send(client, BUYER, "Buyer", barrel(10, payment=0, x=11), barrel(8, payment=18, phase="close", x=11))
    # Another report by the seller (even of someone else's barrel) tells them about the unread sale.
    other = send(client, SELLER, "Seller_1", barrel(5, x=40, sign=["Незерит", "1 шт - 9 алм", "", "Other"]))
    assert other["shop"] == {"tracked": 1, "unread": 1}
    assert set(other) == {"accepted", "duplicates", "unparsed", "ignored", "shop"}


def test_shop_requires_token(client: TestClient) -> None:
    assert client.get("/v1/shop").status_code == 401
    assert client.get("/v1/shop/events").status_code == 401


COMPETITOR_SIGN = ["Незерит", "1 шт - 7 алм", "", "Rival"]


def test_cheaper_competitor_creates_undercut_once(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10, payment=0))
    send(client, OTHER, "Rival", barrel(20, x=30, sign=COMPETITOR_SIGN))
    [undercut] = events(client)
    assert undercut["kind"] == "undercut"
    assert (undercut["price"], undercut["myPrice"]) == (7.0, 9.0)
    assert undercut["competitor"] == {"x": 30, "y": 64, "z": -5}
    # Seen again at the same price: no repeated alert.
    send(client, BUYER, "Buyer", barrel(19, x=30, sign=COMPETITOR_SIGN))
    assert len(events(client)) == 1
    # Drops even lower: alert again.
    send(client, OTHER, "Rival", barrel(19, x=30, sign=["Незерит", "1 шт - 5 алм", "", "Rival"]))
    assert [e["price"] for e in events(client)] == [5.0, 7.0]


def test_more_expensive_competitor_is_not_an_undercut(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, OTHER, "Rival", barrel(20, x=30, sign=["Незерит", "1 шт - 12 алм", "", "Rival"]))
    assert events(client) == []


def test_own_barrels_do_not_compete(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, SELLER, "Seller_1", barrel(10, x=11, sign=["Незерит", "1 шт - 7 алм", "", "Seller_1"]))
    assert events(client) == []
    comp = shop(client)["barrels"][0]["competition"]
    assert comp["offers"] == 0


def test_competition_summary_ranks_my_offer(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, OTHER, "Rival", barrel(20, x=30, sign=COMPETITOR_SIGN))
    send(client, OTHER, "Rival", barrel(20, x=31, sign=["Незерит", "1 шт - 12 алм", "", "Rival"]))
    comp = shop(client)["barrels"][0]["competition"]
    assert (comp["offers"], comp["cheaper"], comp["rank"]) == (2, 1, 2)
    assert comp["cheapest"]["price"] == 7.0 and comp["cheapest"]["x"] == 30
    assert comp["median"] == 9.5
    assert comp["undercutSince"] is not None
    # The owner lowers the price below the rival: no longer undercut.
    send(client, SELLER, "Seller_1", barrel(10, sign=["Незерит", "1 шт - 6 алм", "", "Seller_1"]))
    comp = shop(client)["barrels"][0]["competition"]
    assert (comp["cheaper"], comp["rank"], comp["undercutSince"]) == (0, 1, None)


def test_buyers_are_counted_anonymously(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(20, payment=0))
    send(client, BUYER, "Buyer", barrel(20, payment=0), barrel(18, payment=18, phase="close"))
    send(client, BUYER, "Buyer", barrel(18, payment=18), barrel(17, payment=27, phase="close"))
    send(client, OTHER, "Other", barrel(17, payment=27), barrel(15, payment=45, phase="close"))
    # A purchase noticed later by an observer has no known buyer.
    send(client, OTHER, "Other", barrel(12, payment=72))
    data = shop(client)
    day = data["totals"]["day"]
    assert (day["sales"], day["quantity"], day["buyers"], day["anonymousSales"]) == (4, 8, 2, 1)
    assert [h["buyer"] for h in data["history"]] == [1, 1, 2, None]
    assert all(h["barrel"] == 0 for h in data["history"])
    assert "Buyer" not in str(data) and BUYER not in str(data)
