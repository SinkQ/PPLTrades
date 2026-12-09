"""Exercise the delivery contract and public projections through the local FastAPI app."""

import sqlite3
import time

import pytest

from app.config import Settings
from app.db import Database
from app.observations import RETRY_SECONDS
from tests.test_api import SECRET, make_client
from tests.test_observation_pipeline import NICK, lots, scan_at, tick_clock, timed
from tests.test_shop import BUYER, OTHER, SELLER, barrel, client, send, shop, token  # noqa: F401

DIMENSION = "minecraft:overworld"
CLOCK = "ab" * 16


def terms(price=10):
    return ["Незеритовый слиток", f"1 шт - {price} алм", "", NICK]


def sign(price=10, *, withdrawn=False, x=10):
    return dict(x=x, y=64, z=-5, item="netherite_ingot", maxStack=64, withdrawn=withdrawn,
                signs=[] if withdrawn else [terms(price)])


def window(client, reporter=SELLER):
    response = client.get("/v2/observation-window", headers=token(reporter, NICK))
    assert response.status_code == 200 and response.json()["ackVersion"] == 1, response.text
    return response.json()["window"]


def capture(row, lease, serial, *, ms=0, age=0, clock=CLOCK):
    return dict(row, observationId="v3-" + lease[:8] + f"{serial:032x}" + lease[8:],
                captureClock=clock, captureMs=ms, ageMs=age)


def post(client, *rows, stream="reports", uuid=SELLER, version=2, name=NICK):
    payload = {"modVersion": "test", "server": "pepeland.net", stream: rows}
    if stream == "scans":
        payload.update(dimension=DIMENSION, world="abc")
        stream = "sign-scans"
    return client.post(f"/v{version}/{stream}", headers=token(uuid, name), json=payload)


def acknowledgements(response, **expected):
    assert response.status_code == 200, response.text
    data = response.json()
    assert data["ackVersion"] == 1
    assert {row["observationId"]: (row["outcome"], row.get("reason")) for row in data["outcomes"]} == {
        k: (v, None) if isinstance(v, str) else v for k, v in expected.items()
    }
    assert len(data["outcomes"]) == len(expected)
    return data


@pytest.mark.parametrize("skew", [301, -7 * 86400, 30 * 86400])
def test_freshness_uses_relative_age_not_client_wall_clock(client, monkeypatch, skew):
    now = tick_clock(monkeypatch)[0]
    lease = window(client)
    # The server does not consume any client wall time; the Java test checks that
    # the encoder derives age from the monotonic capture even with such a clock.
    raw = capture(dict(barrel(64, sign=terms()), observedAtMs=(now + skew) * 1000), lease, 1, ms=125)
    scan = capture(dict(sign(x=11), observedAtMs=(now + skew) * 1000), lease, 2, ms=126)
    acknowledgements(post(client, raw), **{raw["observationId"]: "processed"})
    acknowledged = acknowledgements(post(client, scan, stream="scans"), **{scan["observationId"]: "processed"})
    assert acknowledged["accepted"] == 1
    listings = lots(client)
    assert listings["listings"][0]["count"] == 64
    assert listings["signListings"][0]["stockUnknown"]
    with client.app.state.db._lock:
        conn = client.app.state.db._conn
        assert conn.execute("SELECT ts FROM reports").fetchone()[0] == now
        assert conn.execute("SELECT MIN(expires_at),MAX(expires_at) FROM report_receipts").fetchone()[:] == (now + RETRY_SECONDS,) * 2


def test_mixed_results_lost_response_and_retry(tmp_path, monkeypatch):
    now = tick_clock(monkeypatch)
    settings = Settings(secret=SECRET, db_path=str(tmp_path / "mixed.db"), trading_worlds=("abc",),
                        prices_cache_seconds=0)
    with make_client(settings, {}) as c:
        lease = window(c)
        foreign = window(c, OTHER)
        first = capture(barrel(64, sign=terms()), lease, 1, ms=100)
        closed = capture(barrel(30, sign=terms(), phase="close"), lease, 2, ms=200)
        rejected = capture(dict(barrel(10, x=11), world="def"), lease, 3, ms=300)
        retry = capture(barrel(20, x=12), foreign, 4, ms=400)
        malformed = capture(barrel(10, x=13), lease, 5, ms=500)
        del malformed["captureClock"]
        # Lose the first response after the server commits; later retry only a subset.
        first_response = post(c, first)
        assert first_response.status_code == 200
        now[0] += 1
        data = acknowledgements(post(c, dict(first, ageMs=0), closed, rejected, retry, malformed), **{
            first["observationId"]: "duplicate", closed["observationId"]: "processed",
            rejected["observationId"]: ("rejected", "world_not_allowed"),
            retry["observationId"]: ("retry", "unrecognized_delivery_window"),
            malformed["observationId"]: ("rejected", "missing_capture"),
        })
        assert data["accepted"] == 0  # close updated stock without making a price sample
        assert lots(c)["listings"][0]["count"] == 30
        with c.app.state.db._lock:
            assert c.app.state.db._conn.execute("SELECT COUNT(*) FROM report_receipts").fetchone()[0] == 2
        # Same submitted ID is valid when retried against the proper account.
        acknowledgements(post(c, retry, uuid=OTHER), **{retry["observationId"]: "processed"})
        good_scan = capture(sign(), lease, 20, ms=600)
        bad_scan = capture(sign(x=25), foreign, 21, ms=601)
        data = acknowledgements(post(c, good_scan, bad_scan, stream="scans"), **{
            good_scan["observationId"]: "processed", bad_scan["observationId"]: ("retry", "unrecognized_delivery_window"),
        })
        assert data["accepted"] == 1
        data = acknowledgements(post(c, good_scan, stream="scans"), **{good_scan["observationId"]: "duplicate"})
        assert data["accepted"] == data["changed"] == 0


def test_receipt_and_public_change_rollback_together(client):
    lease = window(client)
    row = capture(barrel(64), lease, 1)
    db = client.app.state.db
    with db._lock:
        db._conn.execute("CREATE TRIGGER fail_insert BEFORE INSERT ON reports BEGIN SELECT RAISE(ABORT,'test'); END")
    with pytest.raises(sqlite3.IntegrityError, match="test"):
        post(client, row)
    with db._lock:
        for table in ("report_receipts", "shop_barrels", "public_offers", "public_capture_clocks", "reports"):
            assert db._conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0] == 0
        db._conn.execute("DROP TRIGGER fail_insert")
    acknowledgements(post(client, row), **{row["observationId"]: "processed"})


def test_expired_v3_window_cannot_be_renewed_by_age_or_clock_rollback(tmp_path, monkeypatch):
    now = tick_clock(monkeypatch)
    start = now[0]
    settings = Settings(secret=SECRET, db_path=str(tmp_path / "expiration.db"))
    with make_client(settings, {}) as c:
        lease = window(c)
        row = capture(barrel(64), lease, 1)
        scan = capture(sign(x=11), lease, 2)
        unseen = capture(barrel(64, x=12), lease, 3)
        acknowledgements(post(c, row), **{row["observationId"]: "processed"})
        acknowledgements(post(c, scan, stream="scans"), **{scan["observationId"]: "processed"})
        now[0] += RETRY_SECONDS
        c.app.state.shop.purge(now[0])
    now[0] = start + 1
    with make_client(settings, {}) as c:
        expired = ("rejected", "delivery_window_expired")
        acknowledgements(post(c, dict(row, ageMs=0), unseen), **{row["observationId"]: expired, unseen["observationId"]: expired})
        acknowledgements(post(c, scan, stream="scans"), **{scan["observationId"]: expired})
        with c.app.state.db._lock:
            conn = c.app.state.db._conn
            assert conn.execute("SELECT COUNT(*) FROM report_receipts").fetchone()[0] == 0
            assert conn.execute("SELECT COUNT(*) FROM reports").fetchone()[0] == 1
            assert conn.execute("SELECT COUNT(*) FROM sign_scans").fetchone()[0] == 1


def test_legacy_endpoint_failure_is_not_an_ack_and_old_ids_can_retry(client, monkeypatch):
    now = tick_clock(monkeypatch)[0]
    good = dict(barrel(64), observationId=timed(now * 1000, 1))
    skewed = dict(barrel(64, x=11), observationId=timed((now + 301) * 1000, 2))
    response = post(client, good, skewed, version=1)
    assert response.status_code == 409 and response.json()["reason"] == "legacy_clock_ahead"
    assert not lots(client)["listings"]  # legacy failure rolls back the entire batch
    assert scan_at(client, obs_id=skewed["observationId"]).status_code == 409
    assert post(client, good, version=1).json()["accepted"] == 1
    acknowledgements(post(client, good, skewed), **{
        good["observationId"]: "duplicate", skewed["observationId"]: ("retry", "legacy_clock_ahead"),
    })
    new = capture(barrel(63), window(client), 1)
    assert post(client, new, version=1).status_code == 426  # unsafe downgrade disallowed


def test_migration_import_backfill_and_count_are_one_restart_safe_transaction(tmp_path, monkeypatch):
    path = str(tmp_path / "interrupted.db")
    start = int(time.time())
    good = timed(start * 1000, 1)
    old = timed((start - RETRY_SECONDS) * 1000, 2)
    with sqlite3.connect(path) as conn:
        conn.executescript("""
            CREATE TABLE shop_ingestions (reporter_uuid TEXT, token TEXT, received_at INTEGER, observed_at INTEGER);
            CREATE TABLE report_receipts (reporter_uuid TEXT, observation_id TEXT, expires_at INTEGER,
                                          PRIMARY KEY (reporter_uuid, observation_id)) WITHOUT ROWID;
            CREATE TABLE observation_meta (key TEXT PRIMARY KEY, value INTEGER) WITHOUT ROWID;
        """)
        conn.executemany("INSERT INTO observation_meta VALUES (?,?)", [("pruned_at", start), ("legacy_count", 990)])
        conn.executemany("INSERT INTO shop_ingestions VALUES (?,?,?,?)", [
            (SELLER, f"id:{oid}", start, start) for oid in (good, old, "opaque-from-shop")
        ])
        conn.executemany("INSERT INTO report_receipts VALUES (?,?,NULL)", [(SELLER, good), (SELLER, "scan:" + good)])
    original = Database._migrate_observations

    def interrupted(conn):
        original(conn)
        raise RuntimeError("crash before commit")

    with monkeypatch.context() as patch:
        patch.setattr(Database, "_migrate_observations", staticmethod(interrupted))
        with pytest.raises(RuntimeError, match="crash before commit"):
            Database(path)
    with sqlite3.connect(path) as conn:
        assert conn.execute("SELECT COUNT(*) FROM shop_ingestions").fetchone()[0] == 3
        assert conn.execute("SELECT COUNT(*) FROM report_receipts WHERE expires_at IS NOT NULL").fetchone()[0] == 0
        assert conn.execute("SELECT value FROM observation_meta WHERE key='legacy_count'").fetchone()[0] == 990
    for _ in range(2):
        db = Database(path)
        try:
            with db._lock:
                rows = dict(db._conn.execute("SELECT observation_id,expires_at FROM report_receipts"))
                opaque = rows.pop("opaque-from-shop")
                assert rows == {good: start + RETRY_SECONDS, "scan:" + good: start + RETRY_SECONDS}
                # Opaque receipts get a receipt-time window at the first committed migration.
                assert start + RETRY_SECONDS <= opaque <= int(time.time()) + RETRY_SECONDS
                assert db._conn.execute("SELECT 1 FROM observation_meta WHERE key='legacy_count'").fetchone() is None
                assert db._conn.execute("SELECT COUNT(*) FROM shop_ingestions").fetchone()[0] == 0
        finally:
            db.close()


def test_delayed_sign_and_barrel_lose_to_shared_deduplicated_capture(client, monkeypatch):
    tick_clock(monkeypatch)
    lease = window(client)
    opened = capture(dict(barrel(64, sign=terms()), world="abc"), lease, 1, ms=100, age=850)
    repeated = capture(dict(barrel(64, sign=terms()), world="abc"), lease, 2, ms=900, age=50)
    late_scan = capture(sign(15), lease, 3, ms=500, age=0)  # age estimate drifts, but same clock
    late_barrel = capture(dict(barrel(17, sign=terms(15)), world="abc"), lease, 4, ms=500, age=0)
    assert post(client, opened).json()["accepted"] == 1
    assert post(client, repeated).json()["duplicates"] == 1
    data = acknowledgements(post(client, late_scan, stream="scans"), **{late_scan["observationId"]: "processed"})
    assert data["accepted"] == data["changed"] == 0
    assert post(client, late_barrel).json()["accepted"] == 0
    result = lots(client)
    assert "signListings" not in result and result["listings"][0]["count"] == 64
    newer_scan = capture(sign(15), lease, 5, ms=950)
    assert post(client, newer_scan, stream="scans").json()["changed"] == 1
    assert post(client, capture(dict(barrel(17, sign=terms(10)), world="abc"), lease, 6, ms=925)).json()["accepted"] == 0
    result = lots(client)
    assert result["listings"] == [] and result["signListings"][0]["price"] == 15
    assert shop(client)["barrels"][0]["price"] == 10
    with client.app.state.db._lock:
        conn = client.app.state.db._conn
        assert conn.execute("SELECT COUNT(*) FROM reports").fetchone()[0] == 1
        assert conn.execute("SELECT capture_ms FROM public_offers").fetchone()[0] == 950


def test_delayed_timed_legacy_scan_loses_to_same_second_deduplicated_barrel(client, monkeypatch):
    ts = tick_clock(monkeypatch)[0] * 1000
    send(client, SELLER, NICK, dict(barrel(64, sign=terms()), observationId=timed(ts + 100, 1)))
    assert send(client, SELLER, NICK, dict(barrel(64, sign=terms()), observationId=timed(ts + 900, 2)))["duplicates"] == 1
    assert scan_at(client, price=15, obs_id=timed(ts + 500, 3)).json()["accepted"] == 0
    assert lots(client)["listings"][0]["price"] == 10


def test_withdrawal_and_identical_restoration_across_restart_keep_stock_unknown(tmp_path, monkeypatch):
    now = tick_clock(monkeypatch)
    settings = Settings(secret=SECRET, db_path=str(tmp_path / "generation.db"), trading_worlds=("abc",),
                        prices_cache_seconds=60)
    with make_client(settings, {}) as c:
        lease = window(c)
        initial = capture(dict(barrel(64, sign=terms()), world="abc"), lease, 1, ms=100)
        assert post(c, initial).json()["accepted"] == 1
        assert lots(c)["listings"][0]["count"] == 64
        assert c.get("/v1/stats").json()["stock"]["netherite_ingot"] == 64
        assert "netherite_ingot" in c.get("/v1/prices").json()["items"]
        assert post(c, capture(sign(withdrawn=True), lease, 2, ms=200), stream="scans").json()["accepted"] == 1
        assert not lots(c)["listings"] and "signListings" not in lots(c)
        # Aggregates stay on their TTL; ingestion only drops per-key entries.
        assert "netherite_ingot" in c.get("/v1/prices").json()["items"]
    now[0] += 1
    with make_client(settings, {}) as c:
        restored = capture(sign(), lease, 3, ms=300)
        assert post(c, restored, stream="scans").json()["accepted"] == 1
        result = lots(c)
        assert result["listings"] == [] and result["signListings"][0]["stockUnknown"]
        assert c.get("/v1/analysis?key=netherite_ingot").json()["stock"] == 0
        assert c.get("/v1/stats").json()["stock"] == {}
        assert "netherite_ingot" not in c.get("/v1/prices").json()["items"]
        # A retry and an actually older inventory capture cannot re-establish stock.
        acknowledgements(post(c, initial), **{initial["observationId"]: "duplicate"})
        delayed = capture(dict(barrel(64, sign=terms()), world="abc"), lease, 4, ms=250)
        assert post(c, delayed).json()["accepted"] == 0
        assert not lots(c)["listings"]
        fresh = capture(dict(barrel(12, sign=terms()), world="abc"), lease, 5, ms=350)
        assert post(c, fresh).json()["accepted"] == 1
        result = lots(c)
        assert "signListings" not in result and result["listings"][0]["count"] == 12
    with make_client(settings, {}) as c:  # fresh aggregate cache
        assert c.get("/v1/stats").json()["stock"]["netherite_ingot"] == 12


def test_return_to_same_terms_after_stock_close_requires_new_price_witness(client, monkeypatch):
    tick_clock(monkeypatch)
    lease = window(client)
    other = window(client, OTHER)
    assert post(client, capture(barrel(64, sign=terms()), other, 1), uuid=OTHER).json()["accepted"] == 1
    rows = [capture(barrel(64, sign=terms(price), phase=phase), lease, i + 1, ms=i)
            for i, (price, phase) in enumerate([(10, "open"), (15, "open"), (10, "close"), (10, "open")])]
    response = post(client, *rows[:3])
    assert response.json()["accepted"] == 2
    assert lots(client)["listings"][0]["reporters"] == 0
    assert "netherite_ingot" not in client.get("/v1/prices").json()["items"]
    assert post(client, rows[3]).json()["accepted"] == 1
    entry = lots(client)["listings"][0]
    assert (entry["price"], entry["count"], entry["reporters"]) == (10, 64, 1)
    assert client.get("/v1/prices").json()["items"]["netherite_ingot"]["week"]["median"] == 10
    with client.app.state.db._lock:
        generations = [r[0] for r in client.app.state.db._conn.execute("SELECT generation FROM reports ORDER BY id")]
        assert len(set(generations)) == 3 and generations[-1] == generations[-2]


def test_other_reporter_does_not_erase_comparable_freshness_or_advance_on_retry(client, monkeypatch):
    now = tick_clock(monkeypatch)
    lease = window(client)
    last = capture(dict(barrel(64, sign=terms()), world="abc"), lease, 1, ms=900)
    assert post(client, last).json()["accepted"] == 1
    now[0] += 1
    other = capture(sign(), window(client, OTHER), 2)
    assert post(client, other, uuid=OTHER, stream="scans").json()["accepted"] == 1
    now[0] += 1
    older = capture(sign(15), lease, 3, ms=500)
    assert post(client, older, stream="scans").json()["changed"] == 0
    acknowledgements(post(client, last), **{last["observationId"]: "duplicate"})
    assert lots(client)["listings"][0]["price"] == 10
    with client.app.state.db._lock:
        assert client.app.state.db._conn.execute("SELECT uuid FROM public_offers").fetchone()[0] == OTHER


def test_linked_open_close_keeps_evidence_across_delivery_windows(client, monkeypatch):
    now = tick_clock(monkeypatch)
    opened = capture(barrel(4, sign=terms()), window(client, BUYER), 1, ms=100)
    assert post(client, opened, uuid=BUYER, name="Buyer").json()["accepted"] == 1
    now[0] += 1
    open_ref = "draft-" + f"{1:032x}" + "-" + "0" * 24
    close = capture(dict(barrel(None, sign=terms(), phase="close"), openObservationId=open_ref),
                    window(client, BUYER), 2, ms=900)
    assert post(client, close, uuid=BUYER, name="Buyer").status_code == 200
    with client.app.state.db._lock:
        assert client.app.state.db._conn.execute("SELECT verified_close FROM reports WHERE phase='close'").fetchone()[0] == 1


def test_upgrade_preserves_deduplicated_legacy_ordering_evidence(tmp_path, monkeypatch):
    now = tick_clock(monkeypatch)[0] * 1000
    path = str(tmp_path / "old-offers.db")
    settings = Settings(secret=SECRET, db_path=path, prices_cache_seconds=0)
    with make_client(settings, {}) as c:
        assert send(c, SELLER, NICK, dict(barrel(64, sign=terms()), observationId=timed(now + 100, 1)))["accepted"] == 1
        assert send(c, SELLER, NICK, dict(barrel(64, sign=terms()), observationId=timed(now + 900, 2)))["duplicates"] == 1
    with sqlite3.connect(path) as old:
        # Reproduce the old durable shape: the private clock had the deduped capture,
        # but public storage still consisted of price/stock rows and sign scans only.
        old.executescript("""DROP TABLE public_offers; DROP TABLE public_capture_clocks; DROP TABLE sign_boundaries;
            ALTER TABLE reports DROP COLUMN generation; ALTER TABLE sign_scans DROP COLUMN generation;
            DELETE FROM observation_meta WHERE key='offers_migrated';""")
    with make_client(settings, {}) as c:
        assert scan_at(c, price=15, obs_id=timed(now + 500, 3)).json()["changed"] == 0
        assert lots(c)["listings"][0]["count"] == 64
