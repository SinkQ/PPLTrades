import time
from concurrent.futures import ThreadPoolExecutor
from threading import Event

from app import main, stats
from app.main import KeyedCache
from tests.test_shop import BUYER, OTHER, SELLER, barrel, client, events, send, shop, token  # noqa: F401


NICK = "Seller_1"


def lots(client, key="netherite_ingot", **params):
    reply = client.get("/v1/listings", params={"key": key, **params})
    assert reply.status_code == 200, reply.text
    return reply.json()


def tick_clock(monkeypatch):
    now = [int(time.time())]
    monkeypatch.setattr(time, "time", lambda: now[0])
    return now


def test_close_stock_restock_and_pack_terms_inside_duplicate_window(client, monkeypatch):
    tick_clock(monkeypatch)
    sign = ["Редстоун блоки", "2 слота - 1 алм", "", NICK]

    def observe(count, slot, oid, phase="open"):
        report = barrel(count, item="redstone_block", sign=sign, phase=phase)
        report["observationId"] = oid
        report["candidates"][0]["slotSize"] = slot
        return report

    def stock():
        [entry] = lots(client, "redstone_block")["listings"]
        return entry["count"], entry["packSize"], entry["price"]

    send(client, SELLER, NICK, observe(64, 8, "first"))
    assert stock() == (64, 16, 1 / 16)
    close = send(client, BUYER, "Buyer", observe(24, 8, "partial", "close"))
    assert close["accepted"] == 0  # stock-only, not an independent price sample
    assert stock() == (24, 16, 1 / 16)
    assert shop(client)["barrels"][0]["count"] == 24
    assert send(client, SELLER, NICK, observe(64, 8, "restock"))["accepted"] == 1
    assert stock() == (64, 16, 1 / 16)
    send(client, SELLER, NICK, observe(64, 4, "pack-edit", "close"))
    assert stock() == (64, 8, 1 / 8)
    assert send(client, SELLER, NICK, observe(64, 4, "exact-duplicate"))["accepted"] == 1
    assert send(client, SELLER, NICK, observe(64, 4, "repeat"))["duplicates"] == 1


def test_opaque_receipt_survives_replay_cleanup_within_window_then_expires(client, monkeypatch):
    from app.observations import RETRY_SECONDS

    now = tick_clock(monkeypatch)
    received = now[0]
    original = dict(barrel(10), observationId="original")
    send(client, SELLER, NICK, original)
    now[0] += 1
    send(client, SELLER, NICK, dict(barrel(3, phase="close"), observationId="changed"))
    assert lots(client)["listings"][0]["count"] == 3
    now[0] += 6 * 86400
    client.app.state.shop.purge(now[0])
    new = dict(barrel(2), observationId="new")
    send(client, SELLER, NICK, new)
    # Simulate the receipt having been lost by the client and a rounded/unreliable retry age.
    assert send(client, SELLER, NICK, original)["duplicates"] == 1
    assert lots(client)["listings"][0]["count"] == 2
    db = client.app.state.db
    with db._lock:
        assert db._conn.execute("SELECT expires_at FROM report_receipts WHERE observation_id='original'"
                                ).fetchone()[0] == received + RETRY_SECONDS
    # Opaque receipts from released clients are forgotten after the window (by receipt time).
    client.app.state.shop.purge(received + RETRY_SECONDS)
    with db._lock:
        remaining = {r[0] for r in db._conn.execute("SELECT observation_id FROM report_receipts")}
        assert remaining == {"changed", "new"}  # "changed" was received a second later
        assert db._conn.execute("SELECT COUNT(*) FROM report_receipts WHERE expires_at IS NULL").fetchone()[0] == 0


def test_sign_reconciliation_withdrawal_and_delayed_delivery(client, monkeypatch):
    now = tick_clock(monkeypatch)
    send(client, SELLER, NICK, barrel(10))
    raw_sign = ["Незеритовый слиток", "1 шт - 12 алм", "", NICK]

    def scan(**change):
        row = dict(x=10, y=64, z=-5, item="netherite_ingot", maxStack=64, signs=[raw_sign], **change)
        if row.get("withdrawn"):
            row["signs"] = []
        payload = dict(modVersion="test", server="pepeland.net", dimension="minecraft:overworld", scans=[row])
        response = client.post("/v1/sign-scans", headers=token(SELLER, NICK), json=payload)
        assert response.status_code == 200, response.text

    now[0] += 30
    scan(observationId="scan-new")
    mixed = lots(client)
    assert client.get("/v1/analysis?key=netherite_ingot").json()["stock"] == 0
    assert client.get("/v1/stats").json()["stock"] == {}  # no stock inferred from the new sign
    assert mixed["listings"] == []
    assert [row["price"] for row in mixed["signListings"]] == [12.0]
    now[0] += 30
    scan(withdrawn=True, observationId="scan-withdrawal")
    assert lots(client)["listings"] == [] and "signListings" not in lots(client)
    scan(observationId="scan-new")  # delayed duplicate, including a different receipt time
    scan(observationId="unseen-delayed", age=45)  # arrived later, but actually observed earlier
    assert lots(client)["listings"] == [] and "signListings" not in lots(client)
    now[0] += 1
    send(client, SELLER, NICK, barrel(8, sign=raw_sign))
    assert [r["count"] for r in lots(client)["listings"]] == [8]


def test_unrecognized_nonempty_sign_does_not_withdraw_unchanged_map_offer(client, monkeypatch):
    now = tick_clock(monkeypatch)
    map_sign = ["Портрет", "", "1 шт - 9 алм", NICK]
    send(client, SELLER, NICK, barrel(10, item="filled_map", sign=map_sign))
    assert lots(client, "filled_map")["listings"][0]["price"] == 9

    def scan(signs, observation_id):
        response = client.post("/v1/sign-scans", headers=token(OTHER, "AnotherBuyer"), json={
            "modVersion": "test", "server": "pepeland.net", "dimension": "minecraft:overworld",
            "scans": [{
                "x": 10, "y": 64, "z": -5, "signs": signs, "withdrawn": True,
                "observationId": observation_id,
            }],
        })
        assert response.status_code == 200, response.text

    now[0] += 30
    scan([map_sign], "unknown-same-sign")
    [current] = lots(client, "filled_map")["listings"]
    assert (current["count"], current["price"]) == (10, 9)

    scan([["Новый рисунок", "", "1 шт - 9 алм", NICK]], "unknown-changed-sign")
    assert lots(client, "filled_map")["listings"] == []

    now[0] += 1
    send(client, SELLER, NICK, barrel(10, item="filled_map", sign=map_sign))
    scan([], "empty-sign-withdrawal")
    assert lots(client, "filled_map")["listings"] == []
    assert shop(client)["barrels"][0]["count"] == 10  # sign scans cannot touch private stock


def test_payment_gap_and_paid_same_second_sellout(client, monkeypatch):
    now = tick_clock(monkeypatch)
    send(client, SELLER, NICK, barrel(10, payment=0))
    now[0] += 10
    send(client, BUYER, "Buyer", barrel(8))
    now[0] += 10
    send(client, OTHER, "AnotherBuyer", barrel(6, phase="close", payment=36))
    assert shop(client)["totals"]["day"]["revenue"] == 36
    assert [(r["quantity"], r["revenue"], r["estimated"]) for r in events(client)] == [(2, 18, True)] * 2

    # The same-second legacy reports are still treated as a glitch; a paid close is not.
    send(client, BUYER, "Buyer", barrel(4, x=11), barrel(None, x=11))
    send(client, BUYER, "Buyer", barrel(4, x=12, payment=0), barrel(None, x=12, payment=36, phase="close"))
    now[0] += 1
    send(client, SELLER, NICK, barrel(4, x=12))  # quick exact restock is still a valid sale
    stats_response = client.get("/v1/stats").json()
    assert stats_response["revenue"]["week"]["total"] == 72  # 4 partial + 4 sold out


def test_exact_history_limits_are_explicit_and_sampled_series_is_intact(client, monkeypatch):
    now = tick_clock(monkeypatch)
    for i in range(6):
        send(client, SELLER, NICK, barrel(12, x=100 + i))
        now[0] += 1
    route = "/v1/history?key=netherite_ingot&range=day"
    exact = client.get(route + "&resolution=updates").json()["points"]
    sampled = client.get(route).json()
    assert len(exact) >= 6 and sampled["points"][-1]["n"] == 6
    monkeypatch.setattr(stats, "MAX_UPDATE_POINTS", 3)
    rejected = client.get(route + "&resolution=updates")
    assert rejected.status_code == 422 and "sampled" in rejected.json()["error"]
    assert client.get(route).json() == sampled
    monkeypatch.setattr(main, "MAX_UPDATE_ROWS", 3)
    monkeypatch.setattr(stats, "MAX_UPDATE_ROWS", 3)
    assert client.get(route + "&resolution=updates").status_code == 422


def test_identical_cache_misses_coalesce_and_clear_is_generation_safe(monkeypatch):
    real_future = main.Future
    waiting = Event()

    class ObservedFuture(real_future):
        def result(self, *args, **kwargs):
            waiting.set()
            return super().result(*args, **kwargs)

    monkeypatch.setattr(main, "Future", ObservedFuture)
    cache = KeyedCache()
    started, release = Event(), Event()

    def first():
        started.set()
        assert release.wait(5)
        return {"generation": 1}

    def unexpected():
        raise AssertionError("This loader should not be called")

    with ThreadPoolExecutor(max_workers=3) as pool:
        old = pool.submit(cache.get_or_compute, ("a",), 60, first)
        try:
            assert started.wait(5)
            waiting_a = pool.submit(cache.get_or_compute, ("a",), 60, unexpected)
            assert waiting.wait(5)
            independently = pool.submit(cache.get_or_compute, ("b",), 60, lambda: {"key": "b"})
            assert independently.result(5) == {"key": "b"}
            cache.clear()
            updated = pool.submit(cache.get_or_compute, ("a",), 60, lambda: {"generation": 2})
            assert updated.result(5) == {"generation": 2}
        finally:
            release.set()
        assert old.result(5) is waiting_a.result(5)
    assert cache.get_or_compute(("a",), 60, unexpected) == {"generation": 2}


def test_reopening_same_terms_after_withdrawal_refreshes_live_stock(client, monkeypatch):
    now = tick_clock(monkeypatch)
    send(client, SELLER, NICK, barrel(10))
    now[0] += 1
    r = client.post("/v1/sign-scans", headers=token(SELLER, NICK), json={
        "modVersion": "test", "server": "pepeland.net", "dimension": "minecraft:overworld",
        "scans": [{"x": 10, "y": 64, "z": -5, "signs": [], "withdrawn": True}],
    })
    assert r.status_code == 200 and lots(client)["listings"] == []
    now[0] += 1
    assert send(client, SELLER, NICK, dict(barrel(10), observationId="reopened"))["accepted"] == 1
    assert lots(client)["listings"][0]["count"] == 10


def test_stock_updates_invalidate_cached_listing_pages(tmp_path):
    from app.config import Settings
    from tests.test_api import SECRET, make_client

    settings = Settings(secret=SECRET, db_path=str(tmp_path / "cached.db"), prices_cache_seconds=60)
    with make_client(settings, {}) as cached:
        send(cached, SELLER, NICK, barrel(10))
        assert lots(cached)["listings"][0]["count"] == 10
        send(cached, SELLER, NICK, dict(barrel(4, phase="close"), observationId="after-cached"))
        assert lots(cached)["listings"][0]["count"] == 4


def test_reports_and_scans_leave_aggregate_caches_on_their_ttl(tmp_path):
    from app.config import Settings
    from tests.test_api import SECRET, make_client

    settings = Settings(secret=SECRET, db_path=str(tmp_path / "aggregates.db"), prices_cache_seconds=60)
    with make_client(settings, {}) as cached:
        send(cached, SELLER, NICK, barrel(10))
        prices = cached.get("/v1/prices").json()
        overview = cached.get("/v1/overview")
        stats_before = cached.get("/v1/stats").json()
        calls = []
        original = cached.app.state.db.price_rows_since

        def spy(*args, **kwargs):
            calls.append(args)
            return original(*args, **kwargs)

        cached.app.state.db.price_rows_since = spy
        send(cached, SELLER, NICK, dict(barrel(64, x=11, sign=["Незеритовый слиток", "1 шт - 30 алм", "", NICK]),
                                        observationId="second"))
        r = cached.post("/v1/sign-scans", headers=token(SELLER, NICK), json={
            "modVersion": "test", "server": "pepeland.net", "dimension": "minecraft:overworld",
            "scans": [{"x": 12, "y": 64, "z": -5, "item": "netherite_ingot", "maxStack": 64,
                       "signs": [["Незеритовый слиток", "1 шт - 40 алм", "", NICK]]}],
        })
        assert r.status_code == 200 and r.json()["changed"] == 1
        assert cached.get("/v1/prices").json() == prices
        if overview.status_code == 200:
            assert cached.get("/v1/overview").json() == overview.json()
        assert cached.get("/v1/stats").json() == stats_before
        assert calls == []  # no aggregate recomputation was triggered by ingestion
        # Per-key listings still reflect the new barrel immediately.
        assert len(lots(cached)["listings"]) == 2


def timed(when_ms, serial):
    return f"v2-{when_ms:013d}-{serial:032x}"


def scan_at(client, *, price=12, obs_id=None, age=0, withdrawn=False):
    sign = ["Незеритовый слиток", f"1 шт - {price} алм", "", NICK]
    row = {"x": 10, "y": 64, "z": -5, "item": "netherite_ingot", "maxStack": 64,
           "signs": [] if withdrawn else [sign], "withdrawn": withdrawn, "age": age}
    if obs_id is not None:
        row["observationId"] = obs_id
    return client.post("/v1/sign-scans", headers=token(SELLER, NICK), json={
        "modVersion": "test", "server": "pepeland.net", "dimension": "minecraft:overworld", "scans": [row],
    })


def test_equal_second_sign_stock_and_withdrawal_use_shared_ingestion_order(client, monkeypatch):
    tick_clock(monkeypatch)
    send(client, SELLER, NICK, barrel(10))  # deliberately use legacy wire format
    assert scan_at(client).status_code == 200
    result = lots(client)
    assert result["listings"] == [] and [r["price"] for r in result["signListings"]] == [12.0]
    assert client.get("/v1/analysis?key=netherite_ingot").json()["stock"] == 0
    assert scan_at(client, withdrawn=True).status_code == 200
    assert "signListings" not in lots(client)
    # A real reopen with the original terms in the same second is not a duplicate.
    send(client, SELLER, NICK, dict(barrel(10), observationId="after-withdrawal"))
    assert [r["count"] for r in lots(client)["listings"]] == [10]
    scan_at(client, price=14, age=1)
    assert [r["count"] for r in lots(client)["listings"]] == [10]


def test_delayed_timed_records_same_second_do_not_reverse_newer_capture(client, monkeypatch):
    now = tick_clock(monkeypatch)[0] * 1000
    send(client, SELLER, NICK, dict(barrel(10), observationId=timed(now + 100, 1)))
    scan_at(client, obs_id=timed(now + 700, 2), withdrawn=True)
    send(client, SELLER, NICK, dict(barrel(8), observationId=timed(now + 300, 3)))
    scan_at(client, obs_id=timed(now + 400, 4), price=20)
    assert lots(client)["listings"] == [] and "signListings" not in lots(client)
    assert send(client, SELLER, NICK, dict(barrel(8), observationId=timed(now + 900, 5)))["accepted"] == 1
    assert [r["count"] for r in lots(client)["listings"]] == [8]


def test_linked_fast_sellout_without_payment_requires_same_nonowner_visit(client, monkeypatch):
    now = tick_clock(monkeypatch)[0] * 1000
    # Same-second real buyer opening/closing and exact restock.
    good = timed(now + 1, 1)
    send(client, BUYER, "Buyer", dict(barrel(4, x=21), observationId=good))
    send(client, BUYER, "Buyer", dict(barrel(None, x=21, phase="close"), observationId=timed(now + 2, 2), openObservationId=good))
    send(client, SELLER, NICK, dict(barrel(4, x=21), observationId=timed(now + 3, 3)))
    # No matched open, or an owner emptying her own barrel. Both remain conservative.
    send(client, BUYER, "Buyer", dict(barrel(4, x=22), observationId=timed(now + 1, 4)),
         dict(barrel(None, x=22, phase="close"), observationId=timed(now + 2, 5), openObservationId=good))
    own = timed(now + 1, 6)
    send(client, SELLER, NICK, dict(barrel(4, x=23), observationId=own),
         dict(barrel(None, x=23, phase="close"), observationId=timed(now + 2, 7), openObservationId=own))
    body = client.get("/v1/stats").json()
    assert body["revenue"]["week"]["total"] == 36


def test_expired_timed_receipts_reject_refreshed_age_even_after_clock_rollback(client, monkeypatch):
    from app.observations import RETRY_SECONDS

    now = tick_clock(monkeypatch)
    start = now[0]
    report_id = timed(start * 1000, 1)
    scan_id = timed(start * 1000, 2)
    row = dict(barrel(10), observationId=report_id)
    send(client, SELLER, NICK, row)
    scan_at(client, obs_id=scan_id)
    assert send(client, SELLER, NICK, row)["duplicates"] == 1
    now[0] += RETRY_SECONDS
    client.app.state.shop.purge(now[0])
    db = client.app.state.db
    with db._lock:
        assert db._conn.execute("SELECT count(*) FROM report_receipts WHERE expires_at IS NOT NULL").fetchone()[0] == 0
    for _ in range(2):
        resp = client.post("/v1/reports", headers=token(SELLER, NICK), json={
            "modVersion": "test", "server": "pepeland.net", "reports": [dict(row, age=0)],
        })
        assert resp.status_code == 409 and resp.json()["reason"] == "delivery_window_expired"
        assert scan_at(client, obs_id=scan_id).status_code == 409
        now[0] = start + 1  # previously pruned ids stay expired even after a backwards clock step
    with db._lock:
        assert db._conn.execute("SELECT count(*) FROM reports").fetchone()[0] == 1
        assert db._conn.execute("SELECT count(*) FROM report_receipts").fetchone()[0] == 0


def test_released_client_uuid_ids_are_never_refused_for_receipt_bookkeeping(client, monkeypatch):
    import uuid

    from app.observations import RETRY_SECONDS

    now = tick_clock(monkeypatch)
    start = now[0]
    ids = [str(uuid.uuid4()) for _ in range(30)]
    for i, oid in enumerate(ids):
        now[0] = start + i
        result = client.post("/v1/reports", headers=token(SELLER, NICK), json={
            "modVersion": "1.0.7", "server": "pepeland.net", "reports": [dict(barrel(10 + i), observationId=oid)],
        })
        assert result.status_code == 200, result.text
    assert send(client, SELLER, NICK, dict(barrel(10), observationId=ids[0]))["duplicates"] == 1
    # Even a clock rollback cannot make an opaque ID look expired or ahead.
    now[0] = start - 3600
    result = client.post("/v1/reports", headers=token(SELLER, NICK), json={
        "modVersion": "1.0.7", "server": "pepeland.net", "reports": [dict(barrel(5), observationId=str(uuid.uuid4()))],
    })
    assert result.status_code == 200, result.text
    db = client.app.state.db
    with db._lock:
        assert db._conn.execute("SELECT COUNT(*) FROM report_receipts WHERE expires_at IS NULL").fetchone()[0] == 0
        assert db._conn.execute("SELECT expires_at FROM report_receipts WHERE observation_id=?",
                                (ids[-1],)).fetchone()[0] == start + 29 + RETRY_SECONDS
        assert db._conn.execute("SELECT 1 FROM observation_meta WHERE key='legacy_count'").fetchone() is None
    client.app.state.shop.purge(start + 15 + RETRY_SECONDS)
    with db._lock:
        assert db._conn.execute("SELECT COUNT(*) FROM report_receipts WHERE observation_id IN (%s)" % ",".join("?" * 30),
                                ids).fetchone()[0] == 14


def test_pre_retention_database_expires_opaque_and_backfills_timed_receipts(tmp_path):
    import sqlite3

    from app.db import Database
    from app.observations import RETRY_SECONDS, prune_receipts

    path = str(tmp_path / "pre-retention.sqlite3")
    old = sqlite3.connect(path)
    old.execute("CREATE TABLE report_receipts (reporter_uuid TEXT, observation_id TEXT, "
                "PRIMARY KEY (reporter_uuid, observation_id)) WITHOUT ROWID")
    captured = int(time.time()) * 1000
    scan = "scan:" + timed(captured, 1)
    old.executemany("INSERT INTO report_receipts VALUES (?,?)", [(SELLER, "opaque"), (SELLER, scan)])
    old.commit()
    old.close()
    db = Database(path)
    migrated = int(time.time())
    try:
        expires = captured // 1000 + RETRY_SECONDS
        with db._lock:
            assert db._conn.execute("SELECT expires_at FROM report_receipts WHERE observation_id=?", (scan,)).fetchone()[0] == expires
            opaque_expiry = db._conn.execute("SELECT expires_at FROM report_receipts WHERE observation_id='opaque'").fetchone()[0]
            assert expires <= opaque_expiry <= migrated + RETRY_SECONDS
            assert db._conn.execute("SELECT 1 FROM observation_meta WHERE key='legacy_count'").fetchone() is None
        db._tx(lambda conn: prune_receipts(conn, opaque_expiry - 1), immediate=True)
        with db._lock:
            assert {r[0] for r in db._conn.execute("SELECT observation_id FROM report_receipts")} <= {"opaque", scan}
            assert db._conn.execute("SELECT 1 FROM report_receipts WHERE observation_id='opaque'").fetchone()
        db._tx(lambda conn: prune_receipts(conn, opaque_expiry), immediate=True)
        with db._lock:
            assert db._conn.execute("SELECT COUNT(*) FROM report_receipts").fetchone()[0] == 0
    finally:
        db.close()
