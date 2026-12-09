import json
import sqlite3
from collections.abc import Iterator
from pathlib import Path

import pytest

from app.db import Database
from app.matching import EMPTY_ITEM
from app.shop import (
    COMPETITION_SECONDS,
    MAX_COMPETITION_TARGETS,
    MAX_OBSERVATION_AGE,
    MAX_UNDERCUTS_PER_BARREL,
    ShopStore,
)

NOW = 2_000_000_000
DIMENSION = "minecraft:overworld"


@pytest.fixture
def store(tmp_path: Path) -> Iterator[ShopStore]:
    db = Database(str(tmp_path / "competition.db"))
    try:
        yield ShopStore(db)
    finally:
        db.close()


def seed_barrels(
    store: ShopStore, xs: range | list[int], *, last_seen: int = NOW, price: float = 10,
    owner: str | None = None,
) -> None:
    store.db._tx(lambda conn: conn.executemany(
        "INSERT INTO shop_barrels (world, dimension, x, y, z, owner_uuid, owner_name, item, "
        "count, price_per_item, signs_json, created_at, last_seen) "
        "VALUES ('', ?, ?, 64, 0, ?, 'Rival', 'netherite_ingot', 10, ?, '[]', ?, ?)",
        [(DIMENSION, x, owner or f"seller-{x}", price, last_seen, last_seen) for x in xs],
    ))


def report(
    x: int = -1, *, ts: int = NOW, price: float | None = 5, item: str = "netherite_ingot",
    count: int = 10, observed_at: int | None = None, uuid: str = "observer", name: str = "Observer",
) -> dict:
    return {
        "world": "", "dimension": DIMENSION, "x": x, "y": 64, "z": 0,
        "uuid": uuid, "name": name, "item": item, "variant": "", "count": count, "max_stack": 64,
        "price_per_item": price, "signs_json": json.dumps([["Netherite", "", "", "Rival"]]),
        "ts": ts, "observed_at": ts if observed_at is None else observed_at,
        "observation_id": f"{x}-{ts}-{price}-{item}",
    }


def query(store: ShopStore, sql: str, args: tuple = ()) -> list[sqlite3.Row]:
    with store.db._lock:
        return store.db._conn.execute(sql, args).fetchall()


def observe_bounded(store: ShopStore, row: dict, budget: int = 100_000) -> int:
    """Abort regressions rather than letting an accidentally unbounded stress test run."""
    steps = 0

    def progress() -> bool:
        nonlocal steps
        steps += 100
        return steps > budget

    with store.db._lock:
        store.db._conn.set_progress_handler(progress, 100)
    try:
        result = store.observe([row])
    finally:
        with store.db._lock:
            store.db._conn.set_progress_handler(None, 0)
    assert steps <= budget
    return result


def test_fanout_is_capped_and_existing_links_survive_candidate_window_changes(store: ShopStore) -> None:
    seed_barrels(store, range(3 * MAX_COMPETITION_TARGETS))
    assert observe_bounded(store, report()) == MAX_COMPETITION_TARGETS
    original = {r["x"] for r in query(store, "SELECT x FROM shop_undercuts")}
    assert len(original) == MAX_COMPETITION_TARGETS

    # Put every unlinked barrel ahead of the old targets in the recency index.
    with store.db._lock:
        store.db._conn.execute(
            "UPDATE shop_barrels SET last_seen=? WHERE x NOT IN (SELECT x FROM shop_undercuts)",
            (NOW + 1,),
        )
    assert observe_bounded(store, report(ts=NOW + 1)) == 0
    assert {r["x"] for r in query(store, "SELECT x FROM shop_undercuts")} == original
    assert {r["last_seen"] for r in query(store, "SELECT last_seen FROM shop_undercuts")} == {NOW + 1}
    assert observe_bounded(store, report(ts=NOW + 2, price=4)) == MAX_COMPETITION_TARGETS
    assert query(store, "SELECT COUNT(*) FROM shop_events")[0][0] == 2 * MAX_COMPETITION_TARGETS
    assert {r["first_seen"] for r in query(store, "SELECT first_seen FROM shop_undercuts")} == {NOW}

    assert observe_bounded(store, report(ts=NOW + 3, item=EMPTY_ITEM, count=0, price=None)) == 0
    assert query(store, "SELECT COUNT(*) FROM shop_undercuts")[0][0] == 0


def test_each_owner_barrel_has_bounded_competitors_without_live_link_eviction(store: ShopStore) -> None:
    seed_barrels(store, [0])
    for i in range(2 * MAX_UNDERCUTS_PER_BARREL):
        created = store.observe([report(x=1000 + i)])
        assert created == (1 if i < MAX_UNDERCUTS_PER_BARREL else 0)
    assert query(store, "SELECT COUNT(*) FROM shop_undercuts")[0][0] == MAX_UNDERCUTS_PER_BARREL
    assert query(store, "SELECT COUNT(*) FROM shop_events")[0][0] == MAX_UNDERCUTS_PER_BARREL

    # Refreshes and real price drops still work when the target is full.
    assert store.observe([report(x=1000, ts=NOW + 1)]) == 0
    assert store.observe([report(x=1000, ts=NOW + 2, price=4)]) == 1
    assert query(store, "SELECT first_seen FROM shop_undercuts WHERE cx=1000")[0][0] == NOW
    # Ending one period admits one new competitor, without displacing another live link.
    assert store.observe([report(x=1000, ts=NOW + 3, price=12)]) == 0
    assert store.observe([report(x=9999, ts=NOW + 4)]) == 1
    assert query(store, "SELECT COUNT(*) FROM shop_undercuts")[0][0] == MAX_UNDERCUTS_PER_BARREL


def test_owner_freshness_uses_receipt_time_not_queued_observation_time(store: ShopStore) -> None:
    cutoff = NOW - COMPETITION_SECONDS
    seed_barrels(store, [0], last_seen=cutoff)
    seed_barrels(store, [1], last_seen=cutoff - 1)
    assert store.observe([report(observed_at=NOW - MAX_OBSERVATION_AGE)]) == 1
    assert [r["x"] for r in query(store, "SELECT x FROM shop_undercuts")] == [0]
    # Once the remaining owner also expires, refreshing the rival clears its link, not an alert.
    assert store.observe([report(ts=NOW + 1)]) == 0
    assert query(store, "SELECT COUNT(*) FROM shop_undercuts")[0][0] == 0


def test_expired_links_free_capacity_and_restart_the_period(store: ShopStore) -> None:
    seed_barrels(store, [0])
    for i in range(MAX_UNDERCUTS_PER_BARREL):
        store.observe([report(x=1000 + i)])
    with store.db._lock:
        store.db._conn.execute("UPDATE shop_undercuts SET last_seen=?", (NOW - COMPETITION_SECONDS - 1,))
    assert store.observe([report(x=1000, ts=NOW + 1)]) == 1
    rows = query(store, "SELECT cx, first_seen, last_seen FROM shop_undercuts")
    assert [tuple(r) for r in rows] == [(1000, NOW + 1, NOW + 1)]
    assert store.observe([report(x=9999, ts=NOW + 2)]) == 1


@pytest.mark.parametrize("excluded_by", ["price", "owner"])
def test_indexed_candidate_window_precedes_residual_exclusions(
    store: ShopStore, excluded_by: str,
) -> None:
    # Neither stale rows nor a huge same-owner/non-undercut prefix may be scanned to find
    # a qualifying target beyond the fixed recency window.
    seed_barrels(store, range(20_000, 30_000), last_seen=NOW - COMPETITION_SECONDS - 1)
    seed_barrels(store, [40_000], last_seen=NOW - 1)
    row = report()
    if excluded_by == "owner":
        seed_barrels(store, [-1], price=5, owner="rival")
        seed_barrels(store, range(10_000), owner="rival")
        row = report(uuid="rival", name="Rival")
    else:
        seed_barrels(store, range(10_000), price=1)
    traced = []
    with store.db._lock:
        store.db._conn.set_trace_callback(traced.append)
    try:
        assert observe_bounded(store, row, budget=30_000) == 0
    finally:
        with store.db._lock:
            store.db._conn.set_trace_callback(None)
    candidate_sql = next(s for s in traced if "INDEXED BY idx_shop_barrels_competition" in s)
    plan = " ".join(r[3] for r in query(store, "EXPLAIN QUERY PLAN " + candidate_sql))
    assert "SEARCH shop_barrels USING INDEX idx_shop_barrels_competition" in plan
    assert "last_seen>?" in plan
    assert "TEMP B-TREE" not in plan
    assert query(store, "SELECT COUNT(*) FROM shop_undercuts")[0][0] == 0


@pytest.mark.parametrize("owner_update", [False, True])
def test_legacy_oversized_target_is_cleaned_incrementally_without_new_links(
    store: ShopStore, owner_update: bool,
) -> None:
    seed_barrels(store, [0], owner="rival")
    store.db._tx(lambda conn: conn.executemany(
        "INSERT INTO shop_undercuts (world, dimension, x, y, z, cdimension, cx, cy, cz, "
        "price, first_seen, last_seen) VALUES ('', ?, 0, 64, 0, ?, ?, 64, 0, 5, ?, ?)",
        [(DIMENSION, DIMENSION, x, NOW, NOW) for x in range(1000, 11_000)],
    ))
    row = report(x=0, uuid="rival", name="Rival", price=10) if owner_update else report(x=20_000)
    assert observe_bounded(store, row, budget=30_000) == 0
    assert query(store, "SELECT COUNT(*) FROM shop_undercuts")[0][0] == 9999
    assert query(store, "SELECT COUNT(*) FROM shop_events")[0][0] == 0


@pytest.mark.parametrize("sold_out", [False, True])
def test_legacy_oversized_reverse_links_have_bounded_cleanup(
    store: ShopStore, sold_out: bool,
) -> None:
    seed_barrels(store, range(10_000))
    store.db._tx(lambda conn: conn.executemany(
        "INSERT INTO shop_undercuts (world, dimension, x, y, z, cdimension, cx, cy, cz, "
        "price, first_seen, last_seen) VALUES ('', ?, ?, 64, 0, ?, -1, 64, 0, 5, ?, ?)",
        [(DIMENSION, x, DIMENSION, NOW, NOW) for x in range(10_000)],
    ))
    row = report(item=EMPTY_ITEM, count=0, price=None) if sold_out else report(item="gold_ingot")
    assert observe_bounded(store, row, budget=30_000) == 0
    assert query(store, "SELECT COUNT(*) FROM shop_undercuts")[0][0] == 10_000 - MAX_COMPETITION_TARGETS - 1
    assert query(store, "SELECT COUNT(*) FROM shop_events")[0][0] == 0
