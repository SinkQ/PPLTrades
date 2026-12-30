import time
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.db import Database
from app.shop import (
    COMPETITION_SECONDS,
    CLOCK_RETENTION_SECONDS,
    INGESTION_RETENTION_SECONDS,
    LEGACY_RETRY_DRIFT_SECONDS,
    MAX_OBSERVATION_AGE,
    ShopStore,
)
from tests.test_api import make_client, token
from tests.test_shop import (
    BUYER,
    COMPETITOR_SIGN,
    OTHER,
    SELLER,
    barrel,
    client,
    events,
    send,
    shop,
)


def observation(count: int | None, key: str, **kwargs) -> dict:
    return {**barrel(count, **kwargs), "observationId": key}


def set_clock(monkeypatch: pytest.MonkeyPatch) -> list[int]:
    now = [int(time.time())]
    monkeypatch.setattr(time, "time", lambda: now[0])
    return now


@pytest.mark.parametrize("with_ids", [False, True])
@pytest.mark.parametrize("drift", [0, 1, -1])
def test_retry_does_not_repeat_same_second_sale(
    client: TestClient, monkeypatch: pytest.MonkeyPatch, with_ids: bool, drift: int,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", barrel(10, payment=0))
    opened = barrel(10, payment=0)
    closed = barrel(7, payment=27, phase="close")
    if with_ids:
        opened["observationId"] = "df20a55e-58cf-4bb1-9af0-260109ba849b"
        closed["observationId"] = "76593b3526724decb8702069476bf2fd"
    send(client, BUYER, "Buyer", opened, closed)
    now[0] += 60
    # Ordinary reserialization recomputes age. Integer rounding/transit may move derived time.
    send(client, BUYER, "Buyer", dict(opened, age=60 - drift), dict(closed, age=60 - drift))
    [sale] = events(client)
    assert (sale["quantity"], sale["revenue"]) == (3, 27.0)
    assert shop(client)["barrels"][0]["count"] == 7


def test_stable_ids_survive_large_retry_age_drift_and_store_reopen(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", observation(10, "claim"))
    opened = observation(10, "open")
    closed = observation(7, "close", phase="close")
    send(client, BUYER, "Buyer", opened, closed)
    now[0] += 60
    # The receipt clock drifts much further than the fallback heuristic allows.
    with make_client(client.app.state.settings, {}) as restarted:
        send(restarted, BUYER, "Buyer", dict(opened, age=1), dict(closed, age=1))
        assert len(events(restarted)) == 1
    assert len(events(client)) == 1
    assert shop(client)["barrels"][0]["count"] == 7


def test_public_insert_failure_rolls_back_shop_events_and_replay_ledger(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    send(client, SELLER, "Seller_1", observation(10, "claim"))
    opened = observation(10, "open")
    closed = observation(7, "close", phase="close")
    db = client.app.state.db
    insert = db.insert_reports

    def fail_insert(*args, **kwargs):
        raise RuntimeError("injected insert failure")

    monkeypatch.setattr(db, "insert_reports", fail_insert)
    with pytest.raises(RuntimeError, match="injected insert failure"):
        send(client, BUYER, "Buyer", opened, closed)
    assert events(client) == []
    assert shop(client)["barrels"][0]["count"] == 10
    with db._lock:
        assert db._conn.execute("SELECT COUNT(*) FROM shop_ingestions WHERE reporter_uuid=?", (BUYER,)).fetchone()[0] == 0
    monkeypatch.setattr(db, "insert_reports", insert)
    send(client, BUYER, "Buyer", opened, closed)
    assert [s["quantity"] for s in events(client)] == [3]


def test_distinct_ids_allow_identical_legitimate_states_and_same_second_visits(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", observation(10, "claim"))
    for visit in range(2):
        send(client, SELLER, "Seller_1", observation(10, f"restock-{visit}"))
        send(client, BUYER, "Buyer", observation(10, f"open-{visit}"),
             observation(7, f"close-{visit}", phase="close"))
    assert [s["quantity"] for s in events(client)] == [3, 3]
    assert shop(client)["totals"]["day"]["quantity"] == 6


def test_observation_ids_are_scoped_to_reporter(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", observation(10, "shared-id"))
    send(client, BUYER, "Buyer", observation(8, "shared-id", phase="close"))
    send(client, OTHER, "Other", observation(7, "shared-id", phase="close"))
    assert shop(client)["totals"]["day"]["quantity"] == 3


@pytest.mark.parametrize("bad_id", ["", "a" * 65, "bad id", "тест", "bad/id"])
def test_observation_id_validation(client: TestClient, bad_id: str) -> None:
    response = client.post(
        "/v1/reports", headers=token(SELLER, "Seller_1"),
        json={"modVersion": "1", "server": "mc.pepeland.net", "reports": [observation(10, bad_id)]},
    )
    assert response.status_code == 400


def test_legacy_same_state_after_retry_margin_is_not_suppressed(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, BUYER, "Buyer", barrel(10), barrel(7, phase="close"))
    now[0] += LEGACY_RETRY_DRIFT_SECONDS + 1
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, BUYER, "Buyer", barrel(10), barrel(7, phase="close"))
    assert len(events(client)) == 2


def test_older_queue_preserves_historical_public_ingestion_without_claiming_live_stock(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = set_clock(monkeypatch)
    result = send(client, SELLER, "Seller_1", observation(10, "old", age=MAX_OBSERVATION_AGE + 1))
    assert result["accepted"] == 1
    assert shop(client)["barrels"] == []
    with client.app.state.db._lock:
        stored = client.app.state.db._conn.execute("SELECT ts FROM reports").fetchone()
    assert stored["ts"] == now[0] - MAX_OBSERVATION_AGE - 1


@pytest.mark.parametrize("tracked_rival", [False, True])
def test_stale_competitor_does_not_reopen_undercut_or_rewind_public_listing(
    client: TestClient, monkeypatch: pytest.MonkeyPatch, tracked_rival: bool,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", observation(10, "seller"))
    reporter = "Rival" if tracked_rival else "Observer"
    send(client, OTHER, reporter, observation(20, "cheap", x=30, sign=COMPETITOR_SIGN))
    now[0] += 100
    high = ["Незерит", "1 шт - 12 алм", "", "Rival"]
    send(client, OTHER, reporter, observation(20, "expensive", x=30, sign=high))
    now[0] += 1
    send(client, OTHER, reporter, observation(20, "late", x=30, sign=COMPETITOR_SIGN, age=50))
    assert len(events(client)) == 1
    data = shop(client)
    assert data["barrels"][0]["competition"]["cheaper"] == 0
    with client.app.state.db._lock:
        assert client.app.state.db._conn.execute("SELECT COUNT(*) FROM shop_undercuts").fetchone()[0] == 0


def test_stale_soldout_cannot_clear_current_competition(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", observation(10, "seller"))
    send(client, OTHER, "Rival", observation(20, "cheap", x=30, sign=COMPETITOR_SIGN))
    now[0] += 100
    send(client, OTHER, "Rival", observation(20, "refresh", x=30, sign=COMPETITOR_SIGN))
    send(client, OTHER, "Rival", observation(None, "old-empty", x=30, sign=COMPETITOR_SIGN, age=50))
    assert shop(client)["barrels"][0]["competition"]["cheaper"] == 1
    with client.app.state.db._lock:
        assert client.app.state.db._conn.execute("SELECT COUNT(*) FROM shop_undercuts").fetchone()[0] == 1


def test_out_of_order_stock_does_not_create_sales_or_rewind_owner_state(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", observation(10, "owner"))
    now[0] += 100
    send(client, BUYER, "Buyer", observation(8, "current"))
    send(client, OTHER, "Other", observation(2, "stale", age=50))
    assert [e["quantity"] for e in events(client)] == [2]
    assert shop(client)["barrels"][0]["count"] == 8


def test_competitor_priced_product_switch_starts_fresh_period(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", observation(10, "owner"))
    send(client, OTHER, "Rival", observation(20, "rival-a", x=30, sign=COMPETITOR_SIGN))
    original_since = shop(client)["barrels"][0]["competition"]["undercutSince"]
    now[0] += 10
    send(client, OTHER, "Rival", observation(20, "rival-b", x=30, item="gold_ingot",
                                           sign=["Золото", "1 шт - 7 алм", "", "Rival"]))
    assert shop(client)["barrels"][0]["competition"]["undercutSince"] is None
    now[0] += 10
    send(client, OTHER, "Rival", observation(20, "rival-a2", x=30, sign=COMPETITOR_SIGN))
    assert len(events(client)) == 2
    assert shop(client)["barrels"][0]["competition"]["undercutSince"] > original_since


def test_owner_product_switch_unlinks_previous_sales_and_competitors(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", observation(10, "owner"))
    send(client, BUYER, "Buyer", observation(7, "sale", phase="close"))
    send(client, OTHER, "Rival", observation(20, "rival", x=30, sign=COMPETITOR_SIGN))
    send(client, SELLER, "Seller_1", observation(2, "elytra", item="elytra",
                                               sign=["Элитры", "1 шт - 40 алм", "", "Seller_1"]))
    data = shop(client)
    assert data["totals"]["day"]["quantity"] == 3
    assert data["history"][0]["barrel"] == -1
    assert data["barrels"][0]["sales"]["month"]["quantity"] == 0
    with client.app.state.db._lock:
        assert client.app.state.db._conn.execute("SELECT COUNT(*) FROM shop_undercuts").fetchone()[0] == 0
    # Switching back in the same second must not reattach the earlier generation's sales.
    send(client, SELLER, "Seller_1", observation(10, "netherite-again"))
    assert shop(client)["history"][0]["barrel"] == -1
    send(client, BUYER, "Buyer", observation(9, "new-sale", phase="close"))
    data = shop(client)
    assert [h["barrel"] for h in data["history"]] == [-1, 0]
    assert data["barrels"][0]["sales"]["month"]["quantity"] == 1


def test_new_product_resets_since_without_deleting_global_history(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", observation(10, "owner"))
    send(client, BUYER, "Buyer", observation(7, "sale"))
    old_since = shop(client)["barrels"][0]["since"]
    now[0] += 3600
    send(client, SELLER, "Seller_1", observation(2, "new-product", item="elytra",
                                               sign=["Элитры", "1 шт - 40 алм", "", "Seller_1"]))
    data = shop(client)
    assert data["barrels"][0]["since"] == old_since + 3600
    assert len(data["history"]) == 1


def test_only_owner_can_release_a_claim_for_transfer(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", observation(10, "claim"))
    send(client, OTHER, "Other", observation(2, "attempt",
                                           sign=["Незерит", "1 шт - 7 алм", "", "Other"]))
    assert shop(client)["barrels"][0]["count"] == 10
    assert shop(client, OTHER, "Other")["barrels"] == []
    body = {"world": "", "dimension": "minecraft:overworld", "x": 10, "y": 64, "z": -5}
    response = client.post("/v1/shop/barrels/remove", headers=token(SELLER, "Seller_1"), json=body)
    assert response.json() == {"removed": True}
    send(client, OTHER, "Other", observation(2, "new-owner",
                                           sign=["Незерит", "1 шт - 7 алм", "", "Other"]))
    assert shop(client)["barrels"] == []
    assert len(shop(client, OTHER, "Other")["barrels"]) == 1


def test_conflicting_seller_fields_do_not_claim_foreign_barrel(client: TestClient) -> None:
    report = observation(10, "conflict")
    report["signs"].append(["Seller: Other"])
    send(client, OTHER, "Other", report)
    assert shop(client, OTHER, "Other")["barrels"] == []


def test_new_seller_needs_an_independent_open_and_keeps_history_separate(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", observation(10, "claim", payment=0),
         observation(5, "unrelated-own", x=11))
    send(client, BUYER, "Buyer", observation(10, "old-open", payment=0),
         observation(7, "old-sale", payment=27, phase="close"))
    old_history = events(client)
    assert [event["kind"] for event in old_history] == ["sale"]
    [old_barrel, unrelated] = shop(client)["barrels"]
    assert (old_barrel["x"], old_barrel["count"], old_barrel["payment"]) == (10, 7, 27)

    new_sign = ["Морковь", "1 стак - 6 алм", "", "Other"]

    def replacement(count, key, **kwargs):
        return observation(count, key, item="carrot", sign=new_sign, **kwargs)

    # Even repeatedly opening a different product under one's own name cannot take over.
    send(client, OTHER, "Other", replacement(16, "forged"), replacement(16, "forged-again"))
    assert shop(client, OTHER, "Other")["barrels"] == []
    assert shop(client)["barrels"] == [old_barrel, unrelated]

    # A close from a different account is not proof of the new offer.
    send(client, BUYER, "Buyer", replacement(14, "close-only", phase="close"))
    send(client, OTHER, "Other", replacement(16, "still-not-confirmed"))
    assert shop(client, OTHER, "Other")["barrels"] == []

    # Even the previous UUID must not copy stock under a sign naming someone else.
    send(client, SELLER, "Seller_1", replacement(20, "witness", payment=42))
    assert shop(client)["barrels"] == [old_barrel, unrelated]
    assert shop(client, OTHER, "Other")["barrels"] == []
    fresh = replacement(16, "confirmed")
    fresh.pop("slots")
    send(client, OTHER, "Other", fresh)

    assert shop(client)["barrels"] == [unrelated]
    new_shop = shop(client, OTHER, "Other")
    [new_barrel] = new_shop["barrels"]
    assert (new_barrel["item"], new_barrel["count"], new_barrel["payment"], new_barrel["slots"]) == (
        "carrot", 16, None, None,
    )
    assert events(client) == old_history
    assert shop(client)["history"][0]["barrel"] == -1
    assert new_shop["history"] == []
    def new_events():
        return client.get("/v1/shop/events", headers=token(OTHER, "Other")).json()["events"]

    assert new_events() == []

    send(client, BUYER, "Buyer", replacement(16, "new-open", payment=0),
         replacement(14, "new-sale", payment=12, phase="close"))
    assert events(client) == old_history
    [sale] = new_events()
    assert (sale["kind"], sale["quantity"], sale["revenue"]) == ("sale", 2, 12.0)


def test_current_owner_refresh_invalidates_replacement_witness(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = set_clock(monkeypatch)
    send(client, SELLER, "Seller_1", observation(10, "claim"))
    new_stock = observation(16, "seen-by-buyer", item="carrot",
                            sign=["Морковь", "1 стак - 6 алм", "", "Other"])
    now[0] += 1
    send(client, BUYER, "Buyer", new_stock)
    now[0] += 1
    send(client, SELLER, "Seller_1", observation(11, "confirmed-original"))
    send(client, OTHER, "Other", dict(new_stock, observationId="attempt-after-refresh"))
    assert shop(client, OTHER, "Other")["barrels"] == []
    assert shop(client)["barrels"][0]["count"] == 11

    send(client, BUYER, "Buyer", dict(new_stock, observationId="seen-again"))
    send(client, OTHER, "Other", dict(new_stock, observationId="claim-after-new-witness"))
    assert shop(client)["barrels"] == []
    assert shop(client, OTHER, "Other")["barrels"][0]["count"] == 16


def test_purge_expires_events_links_and_bounded_ingestion_metadata(client: TestClient) -> None:
    now = int(time.time())
    send(client, SELLER, "Seller_1", observation(10, "owner"))
    send(client, BUYER, "Buyer", observation(7, "sale", phase="close"))
    send(client, OTHER, "Rival", observation(20, "rival", x=30, sign=COMPETITOR_SIGN))
    db = client.app.state.db
    store = client.app.state.shop
    with db._lock:
        db._conn.execute("UPDATE shop_events SET ts=?", (now - 365 * 86400,))
    # by default sale history is kept for the whole season: nothing is deleted by age
    assert store.purge(now) == 0
    with db._lock:
        assert db._conn.execute("SELECT COUNT(*) FROM shop_events").fetchone()[0] == 2
    store.event_retention_seconds = 90 * 86400  # SHOP_EVENT_RETENTION_DAYS=90
    with db._lock:
        db._conn.execute("UPDATE shop_undercuts SET last_seen=?", (now - COMPETITION_SECONDS - 1,))
        db._conn.execute("UPDATE shop_ingestions SET received_at=?", (now - INGESTION_RETENTION_SECONDS - 1,))
        db._conn.execute("UPDATE shop_observation_clock SET received_at=?", (now - CLOCK_RETENTION_SECONDS - 1,))
    assert client.app.state.shop.purge(now) == 2
    with db._lock:
        for table in ("shop_events", "shop_undercuts", "shop_ingestions", "shop_observation_clock"):
            assert db._conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0] == 0
    # A retry cannot re-enter once its deduplication metadata expires: it is too old to ingest.
    send(client, BUYER, "Buyer", observation(10, "sale", age=MAX_OBSERVATION_AGE + 1))
    assert shop(client)["barrels"][0]["count"] == 7


def test_additive_schema_migration_preserves_existing_shop_data(tmp_path: Path) -> None:
    path = str(tmp_path / "old-shop.db")
    db = Database(path)
    ShopStore(db)
    # Simulate the PR schema, which lacked only these additive columns/tables.
    with db._lock:
        db._conn.execute(
            "INSERT INTO shop_barrels (world, dimension, x, y, z, owner_uuid, owner_name, item, count, "
            "signs_json, created_at, last_seen) VALUES ('', 'minecraft:overworld', 1, 64, 1, ?, "
            "'Seller_1', 'netherite_ingot', 10, '[]', 100, 100)", (SELLER,),
        )
        db._conn.execute(
            "INSERT INTO shop_undercuts (world, dimension, x, y, z, cdimension, cx, cy, cz, price, first_seen) "
            "VALUES ('', 'minecraft:overworld', 1, 64, 1, 'minecraft:overworld', 2, 64, 1, 7, 100)",
        )
        db._conn.execute("ALTER TABLE shop_barrels DROP COLUMN history_after")
        db._conn.execute("ALTER TABLE shop_undercuts DROP COLUMN last_seen")
        db._conn.execute("DROP TABLE shop_ingestions")
        db._conn.execute("DROP TABLE shop_observation_clock")
    db.close()
    migrated = Database(path)
    try:
        ShopStore(migrated)
        with migrated._lock:
            b = migrated._conn.execute("SELECT count, history_after FROM shop_barrels").fetchone()
            u = migrated._conn.execute("SELECT first_seen, last_seen FROM shop_undercuts").fetchone()
        assert tuple(b) == (10, 0)
        assert tuple(u) == (100, 100)
    finally:
        migrated.close()
