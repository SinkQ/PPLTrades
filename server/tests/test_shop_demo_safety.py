import sqlite3
import sys

import pytest

from app import shop_demo
from app.db import Database


UUID = "a" * 32


def _run_demo(monkeypatch: pytest.MonkeyPatch, *args: str) -> None:
    monkeypatch.setattr(sys, "argv", ["app.shop_demo", *args])
    shop_demo.main()


def test_default_database_ignores_production_db_path(monkeypatch: pytest.MonkeyPatch, tmp_path) -> None:
    production_db = tmp_path / "production.db"
    with sqlite3.connect(production_db) as conn:
        conn.execute("CREATE TABLE production_data (value TEXT NOT NULL)")
        conn.execute("INSERT INTO production_data VALUES ('preserve me')")

    demo_db = tmp_path / "demo.db"
    monkeypatch.setenv("DB_PATH", str(production_db))
    monkeypatch.setattr(shop_demo, "DEFAULT_DEMO_DB_PATH", demo_db)

    _run_demo(monkeypatch, "seed", "--nick", "Demo", "--uuid", UUID)

    assert demo_db.exists()
    with sqlite3.connect(production_db) as conn:
        assert conn.execute("SELECT value FROM production_data").fetchall() == [("preserve me",)]
        assert conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall() == [
            ("production_data",)
        ]
    with sqlite3.connect(demo_db) as conn:
        assert conn.execute(
            f"SELECT marker FROM {shop_demo.DEMO_DB_MARKER_TABLE} WHERE id=1"
        ).fetchone() == (shop_demo.DEMO_DB_MARKER,)


def test_explicit_existing_unmarked_database_is_rejected_unchanged(
    monkeypatch: pytest.MonkeyPatch, tmp_path
) -> None:
    database = tmp_path / "not-a-demo.db"
    with sqlite3.connect(database) as conn:
        conn.execute("CREATE TABLE keep (value TEXT NOT NULL)")
        conn.execute("INSERT INTO keep VALUES ('do not delete')")

    with pytest.raises(SystemExit, match="existing unmarked database"):
        _run_demo(monkeypatch, "seed", "--nick", "Demo", "--uuid", UUID, "--db", str(database))

    with sqlite3.connect(database) as conn:
        assert conn.execute("SELECT value FROM keep").fetchall() == [("do not delete",)]
        assert conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall() == [("keep",)]


def test_seed_reset_keeps_reports_outside_demo_world(monkeypatch: pytest.MonkeyPatch, tmp_path) -> None:
    demo_db = tmp_path / "demo.db"
    args = ("seed", "--nick", "Demo", "--uuid", UUID, "--db", str(demo_db))
    _run_demo(monkeypatch, *args)

    db = Database(str(demo_db))
    with db._lock:
        before = {
            table: db._conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
            for table in ("shop_events", "shop_barrels", "shop_undercuts")
        }
        assert before["shop_events"] > 0
        db._conn.execute(
            "CREATE TRIGGER fail_demo_barrel_reset BEFORE DELETE ON shop_barrels "
            "BEGIN SELECT RAISE(ABORT, 'test reset failure'); END"
        )
    with pytest.raises(sqlite3.IntegrityError, match="test reset failure"):
        shop_demo._reset_demo_data(db)
    with db._lock:
        after = {
            table: db._conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
            for table in ("shop_events", "shop_barrels", "shop_undercuts")
        }
        assert after == before
        db._conn.execute("DROP TRIGGER fail_demo_barrel_reset")
    db.close()

    with sqlite3.connect(demo_db) as conn:
        statement = (
            "INSERT INTO reports (ts, uuid, name, server, dimension, x, y, z, item, variant, world, "
            "candidates_json, count, max_stack, distinct_items, signs_json, price_per_item, parse_error, "
            "mod_version) VALUES (1, ?, 'Other', 'server', 'minecraft:overworld', 0, 64, 0, "
            "'diamond', '', ?, '', 1, 64, 1, '[]', 1, NULL, ?)"
        )
        conn.execute(statement, ("b" * 32, "live", "test"))
        conn.execute(statement, ("c" * 32, "demo", "real"))

    _run_demo(monkeypatch, *args)

    with sqlite3.connect(demo_db) as conn:
        assert conn.execute("SELECT COUNT(*) FROM reports WHERE world='live'").fetchone() == (1,)
        assert conn.execute(
            "SELECT COUNT(*) FROM reports WHERE world='demo' AND mod_version='real'"
        ).fetchone() == (1,)
        assert conn.execute("SELECT COUNT(*) FROM reports WHERE world='demo'").fetchone()[0] > 0
