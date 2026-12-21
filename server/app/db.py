"""SQLite storage. One shared connection guarded by a lock (single worker)."""

from __future__ import annotations

import json
import math
import os
import sqlite3
import threading
import time
from typing import Any, Callable

from .market import MarketRow, is_hidden_market_item, seller_of
from .matching import EMPTY_ITEM, SOLD_OUT_VARIANT, resolve_offer, resolve_shulker_map_set
from .observations import RETRY_SECONDS, advance_public, capture_ms, place_of, reserve_order
from .parser import has_rental_sign, is_rental, normalize, parse_actual_offer, parse_price, shulker_size
from .stats import PriceRow

# Sink_Q's authenticated Minecraft identity. Never trust a nickname or a seller sign.
MAP_REVIEWER_UUID = "6724d020ffd14c0696664a11424bc9a9"

SCHEMA = """
CREATE TABLE IF NOT EXISTS reports (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts INTEGER NOT NULL,
    uuid TEXT NOT NULL,
    name TEXT NOT NULL,
    server TEXT NOT NULL,
    dimension TEXT NOT NULL,
    x INTEGER NOT NULL,
    y INTEGER NOT NULL,
    z INTEGER NOT NULL,
    item TEXT NOT NULL,
    variant TEXT NOT NULL DEFAULT '',
    world TEXT NOT NULL DEFAULT '',
    candidates_json TEXT NOT NULL DEFAULT '',
    count INTEGER NOT NULL,
    max_stack INTEGER NOT NULL,
    distinct_items INTEGER NOT NULL,
    signs_json TEXT NOT NULL,
    price_per_item REAL NULL,
    parse_error TEXT NULL,
    mod_version TEXT NOT NULL,
    map_preview TEXT NULL DEFAULT NULL,
    map_set_kind TEXT NULL,
    map_set_count INTEGER NULL,
    map_set_epoch INTEGER NULL,
    slot_size INTEGER NULL,
    phase TEXT NOT NULL DEFAULT 'legacy',
    payment INTEGER NULL,
    observation_order INTEGER NOT NULL DEFAULT 0,
    capture_ms INTEGER NULL,
    verified_close INTEGER NOT NULL DEFAULT 0,
    generation INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_reports_ts ON reports(ts);
CREATE INDEX IF NOT EXISTS idx_reports_uuid_ts ON reports(uuid, ts);
CREATE TABLE IF NOT EXISTS approved_map_previews (
    report_id INTEGER PRIMARY KEY REFERENCES reports(id) ON DELETE CASCADE,
    map_preview TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS sign_scans (
    world TEXT NOT NULL,
    dimension TEXT NOT NULL,
    x INTEGER NOT NULL,
    y INTEGER NOT NULL,
    z INTEGER NOT NULL,
    item TEXT NOT NULL,
    variant TEXT NOT NULL DEFAULT '',
    max_stack INTEGER NOT NULL,
    signs_json TEXT NOT NULL,
    price_per_item REAL NOT NULL,
    ts INTEGER NOT NULL,
    uuid TEXT NOT NULL,
    observation_order INTEGER NOT NULL DEFAULT 0,
    capture_ms INTEGER NULL,
    generation INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (dimension, world, x, y, z)
);
CREATE INDEX IF NOT EXISTS idx_sign_scans_key ON sign_scans(item, variant, ts);
CREATE INDEX IF NOT EXISTS idx_sign_scans_ts ON sign_scans(ts);
-- Keep exact acknowledgments for durable outbox retries (including history-only and duplicate reports).
CREATE TABLE IF NOT EXISTS report_receipts (
    reporter_uuid TEXT NOT NULL,
    observation_id TEXT NOT NULL,
    expires_at INTEGER NULL,
    opened_place TEXT NULL,
    opened_payment INTEGER NULL,
    opened_capture_ms INTEGER NULL,
    PRIMARY KEY (reporter_uuid, observation_id)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS observation_meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID;
INSERT OR IGNORE INTO observation_meta VALUES ('order',0),('pruned_at',0);
CREATE TABLE IF NOT EXISTS public_offers (
    dimension TEXT NOT NULL, world TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
    ts INTEGER NOT NULL, observation_order INTEGER NOT NULL, uuid TEXT NOT NULL, capture_ms INTEGER,
    capture_scope TEXT, estimated_ms INTEGER NOT NULL, generation INTEGER NOT NULL,
    item TEXT NOT NULL, variant TEXT NOT NULL, signs_json TEXT NOT NULL, price_per_item REAL,
    PRIMARY KEY (dimension, world, x, y, z)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_public_offers_ts ON public_offers(ts);
CREATE TABLE IF NOT EXISTS public_capture_clocks (
    dimension TEXT NOT NULL, world TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
    uuid TEXT NOT NULL, scope TEXT NOT NULL, ts INTEGER NOT NULL, capture_ms INTEGER NOT NULL,
    PRIMARY KEY (dimension,world,x,y,z,uuid,scope)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_public_capture_clocks_ts ON public_capture_clocks(ts);
-- Only sign changes that start a generation are needed in price history. Never a price sample.
CREATE TABLE IF NOT EXISTS sign_boundaries (
    dimension TEXT NOT NULL, world TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
    ts INTEGER NOT NULL, observation_order INTEGER NOT NULL, uuid TEXT NOT NULL, generation INTEGER NOT NULL,
    PRIMARY KEY (dimension,world,x,y,z,observation_order)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_sign_boundaries_ts ON sign_boundaries(ts);
CREATE INDEX IF NOT EXISTS idx_sign_boundaries_place ON sign_boundaries(dimension,world,x,y,z,ts);
CREATE TABLE IF NOT EXISTS bans (
    uuid TEXT PRIMARY KEY,
    reason TEXT NOT NULL,
    ts INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS comments (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    item_key TEXT NOT NULL,
    uuid TEXT NOT NULL,
    nickname TEXT NOT NULL,
    text TEXT NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_comments_key_id ON comments(item_key, id DESC);
CREATE TABLE IF NOT EXISTS comment_reports (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    comment_id INTEGER NOT NULL REFERENCES comments(id) ON DELETE CASCADE,
    reporter_fingerprint TEXT NOT NULL,
    reason TEXT NOT NULL CHECK (reason IN ('prohibited_words', 'harassment', 'spam', 'other')),
    created_at INTEGER NOT NULL,
    UNIQUE(comment_id, reporter_fingerprint)
);
CREATE INDEX IF NOT EXISTS idx_comment_reports_created_id
    ON comment_reports(created_at DESC, id DESC);
CREATE TABLE IF NOT EXISTS site_login_pairings (
    secret_hash TEXT PRIMARY KEY,
    browser_id TEXT NOT NULL,
    code_hash TEXT NOT NULL UNIQUE,
    nickname TEXT NOT NULL,
    origin TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('pending', 'approved', 'consumed', 'cancelled')),
    approved_uuid TEXT,
    approved_nickname TEXT
);
CREATE INDEX IF NOT EXISTS idx_site_pairings_expiry ON site_login_pairings(expires_at);
CREATE INDEX IF NOT EXISTS idx_site_pairings_browser ON site_login_pairings(browser_id);
CREATE TABLE IF NOT EXISTS site_login_sessions (
    secret_hash TEXT PRIMARY KEY,
    pairing_hash TEXT NOT NULL,
    browser_id TEXT NOT NULL,
    uuid TEXT NOT NULL,
    nickname TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    revoked_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_site_sessions_expiry ON site_login_sessions(expires_at);
CREATE INDEX IF NOT EXISTS idx_site_sessions_browser ON site_login_sessions(browser_id);
CREATE INDEX IF NOT EXISTS idx_site_sessions_pairing ON site_login_sessions(pairing_hash);
CREATE INDEX IF NOT EXISTS idx_site_sessions_uuid ON site_login_sessions(uuid);
CREATE TABLE IF NOT EXISTS portfolio_assets (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    name_en TEXT,
    kind TEXT NOT NULL,
    market_key TEXT,
    price_diamonds TEXT,
    active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0, 1))
);
CREATE TABLE IF NOT EXISTS portfolio_positions (
    uuid TEXT NOT NULL,
    asset_id TEXT NOT NULL REFERENCES portfolio_assets(id),
    quantity TEXT NOT NULL,
    PRIMARY KEY (uuid, asset_id)
);
-- Seed only missing assets: restarting must not overwrite the administrator's catalogue.
INSERT INTO portfolio_assets (id, name, name_en, kind, price_diamonds)
    VALUES ('diamond', 'Алмаз', 'Diamond', 'currency', '1')
    ON CONFLICT(id) DO NOTHING;
INSERT INTO portfolio_assets (id, name, name_en, kind, market_key)
    VALUES ('netherite_ingot', 'Незеритовый слиток', 'Netherite Ingot', 'item', 'netherite_ingot')
    ON CONFLICT(id) DO NOTHING;
"""


def _slot_size(candidates_json: str, item: str, variant: str) -> int | None:
    if candidates_json:
        try:
            candidates = json.loads(candidates_json)
        except (TypeError, ValueError):
            return None
        if isinstance(candidates, list):
            matching = [c.get("slotSize") for c in candidates if isinstance(c, dict)
                        and c.get("item") == item and c.get("variant", "") == variant]
            if len(matching) == 1 and type(matching[0]) is int:
                return matching[0]
    return None


class Database:
    def __init__(self, path: str, trading_worlds: tuple[str, ...] = ()) -> None:
        # Public statistics only use these worlds (plus legacy rows without a world id).
        # Empty = all worlds.
        self.trading_worlds = tuple(trading_worlds)
        directory = os.path.dirname(os.path.abspath(path))
        os.makedirs(directory, exist_ok=True)
        self._conn = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
        self._conn.row_factory = sqlite3.Row
        self._lock = threading.Lock()
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL")
            self._conn.execute("PRAGMA synchronous=NORMAL")
            self._conn.execute("PRAGMA foreign_keys=ON")
            self._conn.executescript(SCHEMA)
            self._migrate()

        try:
            self._tx(self._migrate_observations, immediate=True)
            with self._lock:
                self._conn.execute("CREATE INDEX IF NOT EXISTS idx_reports_item_variant_ts ON reports(item, variant, ts)")
                self._conn.execute("DROP INDEX IF EXISTS idx_reports_place_ts")
                self._conn.execute("DROP INDEX IF EXISTS idx_reports_item")
        except BaseException:
            self._conn.close()
            raise

    def _migrate(self) -> None:
        if "reporter_nickname" not in {row["name"] for row in self._conn.execute("PRAGMA table_info(comment_reports)")}:
            self._conn.execute("ALTER TABLE comment_reports ADD COLUMN reporter_nickname TEXT")
        """Columns added after the first release (CREATE TABLE IF NOT EXISTS doesn't add them)."""
        columns = {row[1] for row in self._conn.execute("PRAGMA table_info(reports)")}
        if "variant" not in columns:
            # enchanted_book -> "sharpness=1", potions -> "strong_swiftness"; '' = no variant
            self._conn.execute("ALTER TABLE reports ADD COLUMN variant TEXT NOT NULL DEFAULT ''")
        if "candidates_json" not in columns:
            # every distinct item of the barrel, so the product choice can be re-run on reparse
            self._conn.execute("ALTER TABLE reports ADD COLUMN candidates_json TEXT NOT NULL DEFAULT ''")
        if "world" not in columns:
            # PepeLand worlds all look like minecraft:overworld; the client sends the hashed seed instead.
            # '' = reports from mod versions before world detection (collected in the trading zone).
            self._conn.execute("ALTER TABLE reports ADD COLUMN world TEXT NOT NULL DEFAULT ''")
        if "map_preview" not in columns:
            self._conn.execute("ALTER TABLE reports ADD COLUMN map_preview TEXT NULL DEFAULT NULL")
        for field, declaration in (("map_set_kind", "TEXT"), ("map_set_count", "INTEGER"),
                                   ("map_set_epoch", "INTEGER")):
            if field not in columns:
                self._conn.execute(f"ALTER TABLE reports ADD COLUMN {field} {declaration}")
        self._conn.execute("CREATE INDEX IF NOT EXISTS idx_reports_map_set_epoch ON reports(map_set_epoch, ts) "
                           "WHERE map_set_epoch IS NOT NULL")
        if "slot_size" not in columns:
            self._conn.execute("ALTER TABLE reports ADD COLUMN slot_size INTEGER NULL")
        if "phase" not in columns:
            self._conn.execute("ALTER TABLE reports ADD COLUMN phase TEXT NOT NULL DEFAULT 'legacy'")
        if "payment" not in columns:
            self._conn.execute("ALTER TABLE reports ADD COLUMN payment INTEGER NULL")
        if "ip" in columns:
            # IP addresses are not stored anymore (rate limits by IP live only in memory)
            self._conn.execute("ALTER TABLE reports DROP COLUMN ip")
            self._conn.execute("VACUUM")  # physically remove the old values from the file

    @staticmethod
    def _migrate_observations(conn: sqlite3.Connection) -> None:
        additions = {
            "reports": (("observation_order", "INTEGER NOT NULL DEFAULT 0"), ("capture_ms", "INTEGER"),
                        ("verified_close", "INTEGER NOT NULL DEFAULT 0"), ("generation", "INTEGER NOT NULL DEFAULT 0")),
            "sign_scans": (("observation_order", "INTEGER NOT NULL DEFAULT 0"), ("capture_ms", "INTEGER"),
                           ("generation", "INTEGER NOT NULL DEFAULT 0")),
            "report_receipts": (("expires_at", "INTEGER"), ("opened_place", "TEXT"), ("opened_payment", "INTEGER"),
                                ("opened_capture_ms", "INTEGER")),
        }
        for table, fields in additions.items():
            columns = {row[1] for row in conn.execute(f"PRAGMA table_info({table})")}
            for field, declaration in fields:
                if field not in columns:
                    conn.execute(f"ALTER TABLE {table} ADD COLUMN {field} {declaration}")
        if not conn.execute("SELECT 1 FROM observation_meta WHERE key='delivery_migrated'").fetchone():
            if conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='shop_ingestions'").fetchone():
                conn.execute("INSERT OR IGNORE INTO report_receipts(reporter_uuid,observation_id) "
                             "SELECT reporter_uuid,substr(token,4) FROM shop_ingestions WHERE token GLOB 'id:*'")
                # Consume the old source in the very same transaction: it must never reimport pruned receipts.
                conn.execute("DELETE FROM shop_ingestions WHERE token GLOB 'id:*'")
            conn.create_function("legacy_capture_ms", 1, capture_ms, deterministic=True)
            conn.execute("UPDATE report_receipts SET expires_at=legacy_capture_ms("
                         "CASE WHEN observation_id GLOB 'scan:*' THEN substr(observation_id,6) ELSE observation_id END"
                         ")/1000+? WHERE expires_at IS NULL AND (observation_id GLOB 'v2-*' OR observation_id GLOB 'scan:v2-*')",
                         (RETRY_SECONDS,))
            conn.execute("DELETE FROM report_receipts WHERE expires_at<=(SELECT value FROM observation_meta WHERE key='pruned_at')")
            conn.execute("INSERT INTO observation_meta VALUES ('delivery_migrated',1)")
        if not conn.execute("SELECT 1 FROM observation_meta WHERE key='opaque_expiry_migrated'").fetchone():
            # Opaque (untimed) receipts have no capture time; their dedupe window starts now.
            conn.execute("UPDATE report_receipts SET expires_at=? WHERE expires_at IS NULL",
                         (int(time.time()) + RETRY_SECONDS,))
            conn.execute("DELETE FROM observation_meta WHERE key='legacy_count'")
            conn.execute("INSERT INTO observation_meta VALUES ('opaque_expiry_migrated',1)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_receipts_expiry ON report_receipts(expires_at) WHERE expires_at IS NOT NULL")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_receipts_open ON report_receipts(reporter_uuid,opened_place) "
                     "WHERE opened_place IS NOT NULL")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_reports_place_order ON reports"
                     "(dimension, world, x, y, z, ts, observation_order, id)")
        if not conn.execute("SELECT 1 FROM observation_meta WHERE key='offers_migrated'").fetchone():
            # Negative generations cannot collide with new receipt order. Reconstruct the surviving
            # inventory history; an old latest sign is conservatively its own generation (zero).
            conn.execute("""WITH previous AS (
                SELECT id, dimension,world,x,y,z,ts,observation_order,
                       CASE WHEN (item IS LAG(item) OVER w AND variant IS LAG(variant) OVER w
                              AND signs_json IS LAG(signs_json) OVER w
                              AND price_per_item IS LAG(price_per_item) OVER w) THEN 0 ELSE 1 END AS boundary
                FROM reports WINDOW w AS (PARTITION BY dimension,world,x,y,z ORDER BY ts,observation_order,id)
            ), grouped AS (
                SELECT *, SUM(boundary) OVER (PARTITION BY dimension,world,x,y,z ORDER BY ts,observation_order,id) AS grp
                FROM previous
            ), generations AS MATERIALIZED (
                SELECT id, -FIRST_VALUE(id) OVER (PARTITION BY dimension,world,x,y,z,grp ORDER BY ts,observation_order,id) AS g
                FROM grouped
            ) UPDATE reports SET generation=generations.g FROM generations WHERE reports.id=generations.id""")
            conn.execute("INSERT OR IGNORE INTO sign_boundaries SELECT dimension,world,x,y,z,ts,observation_order,uuid,0 "
                         "FROM sign_scans")
            clocks = {row[1] for row in conn.execute("PRAGMA table_info(shop_observation_clock)")}
            if {"reporter_uuid", "capture_ms", "observation_order"} <= clocks:
                # On old builds this clock also captured deduplicated opens. Import only
                # ordering evidence corroborated by public inventory, not seller state/terms.
                conn.execute("""INSERT OR IGNORE INTO public_capture_clocks
                    SELECT c.dimension,c.world,c.x,c.y,c.z,c.reporter_uuid,'',c.observed_at,c.capture_ms
                    FROM shop_observation_clock c WHERE c.capture_ms IS NOT NULL AND EXISTS (
                        SELECT 1 FROM reports r WHERE r.dimension=c.dimension AND r.world=c.world
                        AND r.x=c.x AND r.y=c.y AND r.z=c.z AND r.ts=c.observed_at
                        AND r.uuid=c.reporter_uuid AND r.observation_order<=c.observation_order
                        AND r.uuid NOT IN (SELECT uuid FROM bans))""")
            conn.execute("INSERT INTO observation_meta VALUES ('offers_migrated',1)")
        Database._install_market_feed(conn)

    @staticmethod
    def _install_market_feed(conn: sqlite3.Connection) -> None:
        # Queue positions in the source transaction, including moderation and reparsing.
        # Only the public projection gets a cursor; never publish raw report IDs or private positions.
        conn.execute("""CREATE TABLE IF NOT EXISTS market_dirty (
            dimension TEXT, world TEXT, x INTEGER, y INTEGER, z INTEGER,
            UNIQUE(dimension,world,x,y,z))""")
        conn.execute("""CREATE TABLE IF NOT EXISTS market_feed (
            seq INTEGER PRIMARY KEY AUTOINCREMENT, dimension TEXT, world TEXT,
            x INTEGER, y INTEGER, z INTEGER, seen INTEGER, payload TEXT,
            UNIQUE(dimension,world,x,y,z))""")
        conn.execute("CREATE INDEX IF NOT EXISTS market_seen ON market_feed(seen)")
        for table in ("reports", "sign_scans", "bans"):
            for event, ref in (("insert", "NEW"), ("delete", "OLD"), ("update", "NEW")):
                if table == "bans":
                    if event == "update":
                        continue
                    source = (f"SELECT dimension,world,x,y,z FROM reports WHERE uuid={ref}.uuid UNION "
                              f"SELECT dimension,world,x,y,z FROM sign_scans WHERE uuid={ref}.uuid")
                else:
                    source = f"VALUES({ref}.dimension,{ref}.world,{ref}.x,{ref}.y,{ref}.z)"
                conn.execute(f"""CREATE TRIGGER IF NOT EXISTS feed_{table}_{event} AFTER {event} ON {table}
                    BEGIN INSERT INTO market_dirty {source} ON CONFLICT DO NOTHING; END""")
        if not conn.execute("SELECT 1 FROM observation_meta WHERE key='feed_seeded'").fetchone():
            conn.execute("INSERT OR IGNORE INTO market_dirty SELECT dimension,world,x,y,z FROM reports "
                         "WHERE ts>=?", (int(time.time()) - 7 * 86400,))
            conn.execute("INSERT INTO observation_meta VALUES ('feed_seeded',1)")

    def market_changes(self, since: int, after: int, limit: int) -> dict:
        def run(conn: sqlite3.Connection) -> dict:
            # Bound work per request, including the first sync of an existing database.
            batch = 500
            conn.execute("INSERT OR IGNORE INTO market_dirty SELECT dimension,world,x,y,z FROM market_feed "
                         "WHERE seen<? LIMIT ?", (since, batch))
            dirty = conn.execute("SELECT * FROM market_dirty ORDER BY rowid LIMIT ?", (batch,)).fetchall()
            where, worlds = self._world_filter("r")
            for position in dirty:
                place = tuple(position)
                row = conn.execute(
                    "SELECT item,variant,price_per_item,count,signs_json,ts,generation,observation_order "
                    "FROM reports r WHERE (dimension,world,x,y,z)=(?,?,?,?,?) AND ts>=? "
                    f"AND uuid NOT IN (SELECT uuid FROM bans){where} "
                    "ORDER BY ts DESC, observation_order DESC, id DESC LIMIT 1", (*place, since, *worlds)
                ).fetchone()
                payload = None
                if (row and row["price_per_item"] is not None
                        and not is_hidden_market_item(row["item"], row["variant"])
                        and not has_rental_sign(json.loads(row["signs_json"]))
                        and not conn.execute(
                            "SELECT 1 FROM sign_scans WHERE (dimension,world,x,y,z)=(?,?,?,?,?) "
                            "AND (ts,observation_order)>(?,?) AND generation<>? "
                            "AND uuid NOT IN (SELECT uuid FROM bans)",
                            (*place, row["ts"], row["observation_order"], row["generation"])).fetchone()):
                    payload = json.dumps({
                        "item": row["item"], "variant": row["variant"], "price": row["price_per_item"],
                        "count": row["count"], "seller": seller_of(row["signs_json"]), "lastSeen": row["ts"],
                    })
                old = conn.execute("SELECT payload FROM market_feed WHERE (dimension,world,x,y,z)=(?,?,?,?,?)",
                                   place).fetchone()
                if payload != (old["payload"] if old else None):
                    conn.execute("INSERT OR REPLACE INTO market_feed(dimension,world,x,y,z,seen,payload) "
                                 "VALUES(?,?,?,?,?,?,?)", (*place, row["ts"] if payload else None, payload))
                conn.execute("DELETE FROM market_dirty WHERE (dimension,world,x,y,z)=(?,?,?,?,?)", place)
            # Never serve stale positions awaiting moderation or expiry. Stop rather
            # than skipping them: an unchanged projection keeps its old sequence.
            rows = conn.execute(
                "SELECT f.*, EXISTS(SELECT 1 FROM market_dirty d WHERE "
                "(d.dimension,d.world,d.x,d.y,d.z)=(f.dimension,f.world,f.x,f.y,f.z)) AS pending "
                "FROM market_feed f WHERE seq>? ORDER BY seq LIMIT ?", (after, limit + 1)
            ).fetchall()
            changes = []
            for r in rows[:limit]:
                if r["pending"] or (r["seen"] is not None and r["seen"] < since):
                    break
                change = {k: r[k] for k in ("dimension", "world", "x", "y", "z")}
                change["op"] = "upsert" if r["payload"] else "remove"
                if r["payload"]:
                    change.update(json.loads(r["payload"]))
                changes.append(change)
            return {"changes": changes, "nextCursor": rows[len(changes) - 1]["seq"] if changes else after,
                    "hasMore": len(rows) > len(changes) or len(dirty) == batch}

        return self._tx(run, immediate=True)

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def snapshot(self, dest_path: str) -> None:
        """Consistent copy of the whole database (SQLite online backup), safe while running."""
        dest = sqlite3.connect(dest_path)
        try:
            with self._lock:
                self._conn.backup(dest)
        finally:
            dest.close()

    def _tx(self, fn: Callable[[sqlite3.Connection], Any], *, immediate: bool = False) -> Any:
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE" if immediate else "BEGIN")
            try:
                result = fn(self._conn)
                self._conn.execute("COMMIT")
                return result
            except BaseException:
                if self._conn.in_transaction:
                    self._conn.execute("ROLLBACK")
                raise

    # --- reports -------------------------------------------------------------

    def insert_reports(
        self, rows: list[dict[str, Any]], duplicate_window: int, *,
        connection: sqlite3.Connection | None = None,
        changed_keys: set[tuple[str, str]] | None = None,
    ) -> tuple[int, int, int]:
        """Insert rows unless duplicate. Returns (accepted, duplicates, unparsed).

        ``connection`` is an already locked transaction owned by the caller, allowing shop
        ingestion and public observations to commit together. Otherwise this method owns the tx.
        """

        def run(conn: sqlite3.Connection) -> tuple[int, int, int]:
            accepted = duplicates = unparsed = 0
            for received in rows:
                r = dict(received)
                if r.get("observation_order") is None:
                    r["observation_order"] = reserve_order(conn)
                order = r["observation_order"]
                place = place_of(r)
                generation = r["generation"] if "generation" in r else advance_public(conn, r)
                if generation is None:
                    continue
                variant = r.get("variant", "")
                slot_size = _slot_size(r.get("candidates_json", ""), r["item"], variant)
                map_kind, map_count = r.get("map_set_kind"), r.get("map_set_count")
                if map_kind is not None:
                    slot_size = 1  # Slots have been checked to contain one container each.
                state = (r["item"], variant, r["signs_json"], r["count"], r["max_stack"],
                         r["price_per_item"], r["parse_error"], slot_size, generation, map_kind, map_count)
                last = conn.execute(
                    "SELECT item, variant, signs_json, count, max_stack, price_per_item, parse_error, "
                    "slot_size, generation, map_set_kind, map_set_count, map_set_epoch "
                    "FROM reports WHERE dimension=? AND world=? AND x=? AND y=? AND z=? AND ts<=? "
                    "AND uuid NOT IN (SELECT uuid FROM bans) ORDER BY ts DESC, observation_order DESC, id DESC LIMIT 1",
                    (*place, r["ts"]),
                ).fetchone()
                same_state = last is not None and tuple(last)[:-1] == state
                # Set votes belong to a continuous inventory state, not just a sign
                # generation. In particular A -> B -> A never resurrects A's old votes.
                epoch = None if map_kind is None else (last["map_set_epoch"] if same_state else order)
                # A stock-only close is not an earlier price witness for a later open.
                sample = r.get("phase") != "close" or r["item"] == EMPTY_ITEM
                duplicate_row = conn.execute(
                    "SELECT id, map_preview, observation_order FROM reports WHERE uuid=? AND ts BETWEEN ? AND ? "
                    "AND dimension=? AND world=? AND x=? AND y=? AND z=? AND item=? AND variant=? "
                    "AND signs_json=? AND count=? AND max_stack=? AND price_per_item IS ? AND parse_error IS ? "
                    "AND slot_size IS ? AND generation=? AND map_set_kind IS ? AND map_set_count IS ? "
                    "AND map_set_epoch IS ? AND (NOT ? OR phase<>'close' OR item='air') "
                    "ORDER BY ts DESC, observation_order DESC, id DESC LIMIT 1",
                    (r["uuid"], r["ts"] - duplicate_window, r["ts"], *place, *state, epoch, sample),
                ).fetchone() if same_state else None
                dup = duplicate_row is not None
                if (dup and epoch is None and r["item"] == "filled_map" and sample
                        and r["uuid"] == MAP_REVIEWER_UUID and r.get("map_preview") is not None
                        and duplicate_row["map_preview"] != r["map_preview"]):
                    # Preserve the order of reviews even within the deduplication window.
                    dup = False
                if dup and epoch is not None and r.get("map_preview") is not None:
                    # Preserve the order of changed covers rather than retroactively
                    # changing a vote. A matching image before a conflicting one is
                    # not a duplicate of the reporter's new corroboration.
                    dup = duplicate_row["map_preview"] == r["map_preview"] and conn.execute(
                        "SELECT 1 FROM reports WHERE map_set_epoch=? AND observation_order>? "
                        "AND phase<>'close' AND map_preview<>? AND uuid NOT IN (SELECT uuid FROM bans) LIMIT 1",
                        (epoch, duplicate_row["observation_order"], r["map_preview"]),
                    ).fetchone() is None
                # A stock-only close does not increment the API's historic price-report counters.
                if dup:
                    duplicates += int(sample)
                    # Do not count a preview-only refresh as a new observation, but
                    # retain it on the exact same observation if the old client
                    # report had no preview. Current-state listing selection still
                    # decides whether that observation is current.
                    if epoch is None and r.get("map_preview") is not None:
                        updated = conn.execute(
                            "UPDATE reports SET map_preview=? WHERE id=? AND map_preview IS NULL",
                            (r["map_preview"], duplicate_row["id"]),
                        ).rowcount
                        if updated and changed_keys is not None:
                            changed_keys.add((r["item"], variant))
                    continue
                if changed_keys is not None:
                    self.add_listing_keys(conn, place, changed_keys)
                    changed_keys.add((r["item"], variant))
                    if epoch is not None:
                        changed_keys.add(("filled_map", ""))
                conn.execute(
                    "INSERT INTO reports (ts, uuid, name, server, world, dimension, x, y, z, item, "
                    "variant, candidates_json, count, max_stack, distinct_items, signs_json, price_per_item, "
                    "parse_error, mod_version, map_preview, slot_size, phase, payment, observation_order,capture_ms,verified_close,generation, "
                    "map_set_kind, map_set_count, map_set_epoch) "
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (r["ts"], r["uuid"], r["name"], r["server"], r.get("world", ""), r["dimension"],
                     r["x"], r["y"], r["z"], r["item"], r.get("variant", ""), r.get("candidates_json", ""),
                     r["count"],
                     r["max_stack"], r["distinct_items"], r["signs_json"], r["price_per_item"],
                     r["parse_error"], r["mod_version"], r.get("map_preview"), slot_size,
                     r.get("phase", "legacy"), r.get("payment"), order, r.get("capture_ms"),
                     int(r.get("verified_close", False)), generation, map_kind, map_count, epoch),
                )
                accepted += int(sample)
                if r["price_per_item"] is None:
                    unparsed += int(sample)
            return accepted, duplicates, unparsed

        return run(connection) if connection is not None else self._tx(run)

    @staticmethod
    def add_listing_keys(conn: sqlite3.Connection, place: tuple, keys: set[tuple[str, str]]) -> None:
        """The stock key and sign key displaced by the next observation at this place."""
        where = " WHERE dimension=? AND world=? AND x=? AND y=? AND z=?"
        stocked = conn.execute("SELECT item,variant,map_set_epoch FROM reports" + where +
                               " AND uuid NOT IN (SELECT uuid FROM bans) ORDER BY ts DESC,observation_order DESC,id DESC LIMIT 1",
                               place).fetchone()
        sign = conn.execute("SELECT item,variant FROM sign_scans" + where, place).fetchone()
        for previous in (stocked, sign):
            if previous is not None:
                keys.add((previous[0], previous[1]))
        if stocked is not None and stocked["map_set_epoch"] is not None:
            keys.add(("filled_map", ""))

    # stats key: "enchanted_book@sharpness=1" for items with a variant, else the item id
    _KEY_SQL = "CASE WHEN variant='' THEN item ELSE item || '@' || variant END"
    # Keep hidden observations as barrel state changes, but do not expose their prices.
    _PRICE_WITNESS_SQL = "phase<>'close'"
    _HIDDEN_MARKET_SQL = ("((item='bundle' AND variant<>'map_art') OR item GLOB '*_bundle' "
                          "OR item='shulker_box' OR item GLOB '*_shulker_box')")
    _PUBLIC_PRICE_SQL = f"CASE WHEN {_HIDDEN_MARKET_SQL} THEN NULL ELSE price_per_item END"
    # A barrel is identified by world + dimension + position: all PepeLand worlds are "minecraft:overworld",
    # so the same coordinates in two worlds are two different barrels.
    _PLACE_SQL = "dimension || '#' || world"

    def _world_filter(self, alias: str = "") -> tuple[str, list[str]]:
        """SQL condition limiting rows to the trading worlds (legacy rows without a world id included)."""
        if not self.trading_worlds:
            return "", []
        col = f"{alias}.world" if alias else "world"
        marks = ",".join("?" * len(self.trading_worlds))
        return f" AND ({col} IN ({marks}) OR {col}='')", list(self.trading_worlds)

    def _price_rows(self, since: int, key: tuple[str, str] | None = None,
                    max_rows: int | None = None) -> list[PriceRow]:
        where, params = self._world_filter()
        places = (" AND (dimension,world,x,y,z) IN (SELECT dimension,world,x,y,z FROM reports "
                  "WHERE item=? AND variant=? AND ts>=?)") if key is not None else ""
        args = (since, *params, *((*key, since) if key is not None else ()))
        sql = (
            f"SELECT ts, uuid, {self._PLACE_SQL}, x,y,z, {self._KEY_SQL}, {self._PUBLIC_PRICE_SQL}, "
            f"signs_json, {self._PRICE_WITNESS_SQL}, price_per_item, generation, observation_order, id "
            f"FROM reports WHERE ts>=? AND uuid NOT IN (SELECT uuid FROM bans){where}{places} "
            "UNION ALL "
            f"SELECT ts,uuid,{self._PLACE_SQL},x,y,z,'',NULL,'',0,NULL,generation,observation_order,0 "
            f"FROM sign_boundaries WHERE ts>=? AND uuid NOT IN (SELECT uuid FROM bans){where}{places}"
        )
        with self._lock:
            if max_rows is None:
                rows = self._conn.execute(sql + " ORDER BY ts, observation_order, id", (*args, *args)).fetchall()
            else:
                rows = self._conn.execute(sql + " LIMIT ?", (*args, *args, max_rows)).fetchall()
        if max_rows is not None and len(rows) < max_rows:
            rows.sort(key=lambda r: (r[0], r[-2], r[-1]))
        return [PriceRow(*row[:-2]) for row in rows]

    def price_rows_since(self, since: int) -> list[PriceRow]:
        return self._price_rows(since)

    def price_rows_for_key(self, item: str, variant: str, since: int, *, max_rows: int | None = None) -> list[PriceRow]:
        return self._price_rows(since, (item, variant), max_rows)

    def market_rows_since(self, since: int, item: str | None = None, variant: str = "") -> list[MarketRow]:
        """All observations since `since` with counts and signs (market statistics). With `item`, only
        barrels that sold this item/variant since then (all their observations: the state matters)."""
        where, params = self._world_filter()
        sql = (f"SELECT ts, uuid, {self._PLACE_SQL}, x, y, z, {self._KEY_SQL}, item, variant, {self._PUBLIC_PRICE_SQL}, "
               f"count, signs_json, phase, payment, observation_order, verified_close, generation FROM reports WHERE ts>=? AND uuid NOT IN (SELECT uuid FROM bans){where}")
        args: list[Any] = [since, *params]
        if item is not None:
            sql += (" AND (dimension, world, x, y, z) IN (SELECT dimension, world, x, y, z FROM reports "
                    "WHERE item=? AND variant=? AND ts>=?)")
            args += [item, variant, since]
        with self._lock:
            cur = self._conn.execute(sql + " ORDER BY ts, observation_order, id", args)
            return [MarketRow(*row) for row in cur.fetchall()]

    def worlds(self, since: int) -> list[dict]:
        """Reports per world id (to find the trading world's id)."""
        with self._lock:
            cur = self._conn.execute(
                "SELECT world, COUNT(*), COUNT(DISTINCT dimension||x||':'||y||':'||z), COUNT(DISTINCT uuid), "
                "MAX(ts) FROM reports WHERE ts>=? GROUP BY world ORDER BY 2 DESC",
                (since,),
            )
            return [{"world": w, "reports": n, "barrels": b, "reporters": u, "lastReportAt": last,
                     "trading": (not self.trading_worlds) or w in self.trading_worlds or w == ""}
                    for w, n, b, u, last in cur.fetchall()]

    def latest_listings(
        self,
        item: str,
        variant: str,
        since: int,
        limit: int,
        after: tuple[float, str, str, int, int, int] | None = None,
        include_map_previews: bool = False,
        *,
        supersede_with_sign_scans: bool = False,
        place_scope: tuple[str, str] | None = None,
        include_map_sets: bool = False,
    ) -> tuple[list[dict], tuple[float, str, str, int, int, int] | None]:
        """Barrels whose CURRENT state (latest observation at the position, any item) sells this key.

        `reporters` counts distinct accounts that saw exactly this state (same item and sign text).

        Keyset pagination uses price and the unique barrel identity as its ordering key. Each
        request reads current state independently rather than holding a snapshot across pages:
        changes between requests may move a listing across the cursor boundary, so callers that
        need a refreshed view should restart from the first page.
        """
        if is_hidden_market_item(item, variant):
            return [], None
        include_map_sets = include_map_sets and (item, variant) == ("filled_map", "")
        where, params = self._world_filter("r")
        scope_sql = " AND r.world=? AND r.dimension=?" if place_scope is not None else ""
        args: list[Any] = [since, item, variant, since, *params, *(place_scope or ()), since]
        product_sql = "(r.item=? AND r.variant=?)"
        supporters_sql = ""
        if include_map_sets:
            set_votes = (
                " FROM reports s WHERE s.map_set_epoch=r.map_set_epoch "
                "AND s.phase<>'close' AND s.ts>=? AND s.uuid NOT IN (SELECT uuid FROM bans)"
            )
            # Keep all map offers in one price-ordered query; filter uncorroborated
            # sets *before* pagination so a page never has holes or duplicate barrels.
            product_sql = (
                f"({product_sql} OR (r.map_set_epoch IS NOT NULL AND "
                f"(SELECT COUNT(DISTINCT uuid)>=2 OR MAX(uuid=?) {set_votes})))"
            )
            supporters_sql = f"CASE WHEN r.map_set_epoch IS NOT NULL THEN (SELECT COUNT(DISTINCT uuid){set_votes}) ELSE "
            args = [since, since, item, variant, MAP_REVIEWER_UUID, since, since, *params, *(place_scope or ()), since]
        # Only the public current-lots view uses sign-only data, not seller competition.
        # A newer sign scan that starts another offer generation hides the stale stocked state.
        scan_sql = (
            "AND NOT EXISTS (SELECT 1 FROM sign_scans s WHERE s.dimension=r.dimension AND s.world=r.world "
            "AND s.x=r.x AND s.y=r.y AND s.z=r.z AND (s.ts,s.observation_order)>(r.ts,r.observation_order) "
            "AND s.generation<>r.generation AND s.uuid NOT IN (SELECT uuid FROM bans)) "
            if supersede_with_sign_scans else ""
        )
        after_sql = ""
        if after is not None:
            after_sql = (
                "AND (r.price_per_item, r.dimension, r.world, r.x, r.y, r.z) "
                "> (?, ?, ?, ?, ?, ?) "
            )
            args.extend(after)
        args.append(limit + 1)
        with self._lock:
            cur = self._conn.execute(
                "SELECT r.id, r.dimension, r.x, r.y, r.z, r.price_per_item, r.count, r.max_stack, "
                "r.signs_json, r.ts, r.world, r.candidates_json, r.item, r.variant, "
                f"{supporters_sql}(SELECT COUNT(DISTINCT uuid) FROM reports s WHERE s.dimension=r.dimension AND "
                "s.world=r.world AND s.x=r.x AND s.y=r.y AND s.z=r.z AND s.item=r.item AND s.variant=r.variant "
                "AND s.signs_json=r.signs_json AND s.price_per_item=r.price_per_item "
                "AND s.generation=r.generation AND s.phase<>'close' AND s.ts>=? AND s.uuid NOT IN (SELECT uuid FROM bans))"
                + (" END" if include_map_sets else "") + ", r.map_set_kind, r.map_set_count, r.map_set_epoch, r.observation_order "
                "FROM reports r "
                f"WHERE {product_sql} AND r.ts>=? AND r.price_per_item IS NOT NULL{where}{scope_sql} "
                "AND r.id = (SELECT id FROM reports t WHERE t.dimension=r.dimension AND t.world=r.world "
                "AND t.x=r.x AND t.y=r.y AND t.z=r.z AND t.ts>=? AND t.uuid NOT IN (SELECT uuid FROM bans) "
                "ORDER BY t.ts DESC, t.observation_order DESC, t.id DESC LIMIT 1) "
                f"{scan_sql}{after_sql}"
                "ORDER BY r.price_per_item, r.dimension, r.world, r.x, r.y, r.z LIMIT ?",
                args,
            )
            rows = cur.fetchall()

            has_more = len(rows) > limit
            page_rows = rows[:limit]
            previews: dict[int, str] = {}
            if include_map_previews and page_rows:
                # Inline PNGs are intentionally fetched separately and only for the returned
                # page (at most 30 through the public endpoint), never for the look-ahead row.
                #
                # Which picture to show: the latest report alone is not trusted, otherwise any
                # account could post a "fresh" report of someone else's barrel with its own image.
                # Among reports of the barrel's CURRENT state (same item and sign text) the preview
                # needs two accounts, explicit approval, or a verified reviewer observation.
                for row in page_rows[:30]:
                    if include_map_sets and row["map_set_epoch"] is not None:
                        cover = self._map_set_cover(row["map_set_epoch"], row["observation_order"], since)
                        if cover is not None:
                            previews[row["id"]] = cover
                        continue
                    if row["item"] != "filled_map":
                        continue
                    best = self._conn.execute(
                        "WITH votes AS MATERIALIZED (SELECT id, uuid, map_preview, observation_order, "
                        "(uuid=? AND phase<>'close') AS reviewed FROM reports "
                        "WHERE dimension=? AND world=? AND x=? AND y=? AND z=? AND item=? AND variant=? "
                        "AND signs_json=? AND generation=(SELECT generation FROM reports WHERE id=?) AND ts>=? AND map_preview IS NOT NULL "
                        "AND uuid NOT IN (SELECT uuid FROM bans)) "
                        "SELECT map_preview, COUNT(DISTINCT uuid) AS n, MIN(id) AS first FROM votes "
                        "WHERE observation_order >= COALESCE((SELECT MAX(observation_order) FROM votes WHERE reviewed), 0) "
                        "GROUP BY map_preview HAVING MAX(reviewed) OR COUNT(DISTINCT uuid) >= 2 OR MAX(EXISTS ("
                        "SELECT 1 FROM approved_map_previews a WHERE a.report_id=votes.id "
                        "AND a.map_preview=votes.map_preview)) ORDER BY n DESC, first ASC LIMIT 1",
                        (MAP_REVIEWER_UUID, row["dimension"], row["world"], row["x"], row["y"], row["z"], row["item"],
                         row["variant"], row["signs_json"], row["id"], since),
                    ).fetchone()
                    if best is not None:
                        previews[row["id"]] = best["map_preview"]

        listings = []
        for row in page_rows:
            (report_id, dimension, x, y, z, price, count, max_stack, signs_json, ts, world,
             candidates_json, stored_item, stored_variant, reporters, map_kind, map_count, epoch, _) = row
            signs = json.loads(signs_json)
            if has_rental_sign(signs):  # Old price rows may predate the rental parser.
                continue
            listing = {
                "dimension": dimension, "x": x, "y": y, "z": z, "price": price, "count": count,
                "maxStack": max_stack, "signs": signs, "lastSeen": ts, "reporters": reporters,
            }
            if world:
                listing["world"] = world
            map_set = include_map_sets and epoch is not None
            if map_set:
                listing["mapSet"] = {"kind": map_kind, "count": map_count}
            if report_id in previews:
                listing["mapPreview"] = previews[report_id]

            # Only use slot metadata from the candidate matching the exact stored product. Older
            # reports may have no candidate data; their normalized price remains available, while
            # an explicit "slot" offer cannot be represented as a trustworthy purchase pack.
            slot_size = 1 if epoch is not None and map_set else _slot_size(candidates_json, stored_item, stored_variant)
            terms = parse_actual_offer(signs, max_stack, slot_size, expected_price=price,
                                       shulker=shulker_size(stored_item, max_stack))
            if terms is not None:
                listing.update({
                    "packSize": terms.pack_size,
                    "packPrice": terms.pack_price,
                    "signIndex": terms.sign_index,
                })
            listings.append(listing)
        next_after = None
        if has_more and page_rows:
            last = page_rows[-1]
            next_after = (last["price_per_item"], last["dimension"], last["world"],
                          last["x"], last["y"], last["z"])
        return listings, next_after

    def _map_set_cover(self, epoch: int, order: int, since: int) -> str | None:
        # A conflicting image starts new evidence; neither old pictures nor one
        # account's repetitions can put an uncorroborated changed image on the market.
        cover = self._conn.execute(
            """WITH pictures AS MATERIALIZED (
                SELECT uuid, map_preview, observation_order FROM reports
                WHERE map_set_epoch=? AND observation_order<=? AND ts>=? AND phase<>'close'
                AND map_preview IS NOT NULL AND uuid NOT IN (SELECT uuid FROM bans)
            ), latest AS (
                SELECT map_preview FROM pictures ORDER BY observation_order DESC LIMIT 1
            )
            SELECT map_preview FROM pictures WHERE observation_order > COALESCE((
                SELECT MAX(observation_order) FROM pictures WHERE map_preview<>(SELECT map_preview FROM latest)
            ), 0)
            GROUP BY map_preview HAVING COUNT(DISTINCT uuid)>=2 OR MAX(uuid=?)""",
            (epoch, order, since, MAP_REVIEWER_UUID),
        ).fetchone()
        return cover["map_preview"] if cover is not None else None

    def barrel_price_history(
        self, item: str, variant: str, seller: str, dimension: str, world: str,
        x: int, y: int, z: int, since: int,
    ) -> list[dict[str, int | float]]:
        """Public price changes for one barrel, product and sign-named seller.

        Reporter identity, signs, payment and seller names stay server-side. A change
        of product, owner, rental terms, close, or unreadable price breaks the series.
        """
        if is_hidden_market_item(item, variant):
            return []
        where, params = self._world_filter("r")
        with self._lock:
            rows = self._conn.execute(
                "SELECT r.ts, r.item, r.variant, r.signs_json, r.price_per_item, r.phase "
                "FROM reports r WHERE r.dimension=? AND r.world=? AND r.x=? AND r.y=? AND r.z=? "
                f"AND r.ts>=? AND r.uuid NOT IN (SELECT uuid FROM bans){where} "
                "ORDER BY r.ts, r.observation_order, r.id",
                (dimension, world, x, y, z, since, *params),
            ).fetchall()

        points: list[dict[str, int | float]] = []
        previous: float | None = None
        wanted_seller = seller.casefold()
        for row in rows:
            try:
                signs = json.loads(row["signs_json"])
            except (TypeError, ValueError):
                previous = None
                continue
            if (
                row["item"] != item or row["variant"] != variant
                or (seller_of(row["signs_json"]) or "").casefold() != wanted_seller
                or row["phase"] == "close"
            ):
                previous = None
                continue
            if not isinstance(signs, list):
                previous = None
                continue
            if any(
                is_rental(normalize(" ".join(str(line) for line in sign)))
                for sign in signs if isinstance(sign, list)
            ):
                previous = None
                continue
            price = row["price_per_item"]
            if (isinstance(price, bool) or not isinstance(price, (int, float))
                    or not math.isfinite(price) or price <= 0):
                previous = None
                continue
            value = float(price)
            if previous != value:
                points.append({"t": row["ts"], "price": value})
            previous = value
        return points

    def overview(self, since: int) -> dict:
        where, params = self._world_filter()
        with self._lock:
            reports, listings, reporters, last = self._conn.execute(
                f"SELECT COUNT(*), COUNT(DISTINCT {self._PLACE_SQL}||':'||x||':'||y||':'||z), "
                "COUNT(DISTINCT uuid), MAX(ts) FROM reports WHERE ts>=? "
                f"AND item NOT IN ('filled_map','bundle') AND NOT {self._HIDDEN_MARKET_SQL} "
                f"AND uuid NOT IN (SELECT uuid FROM bans){where}",
                (since, *params),
            ).fetchone()
            return {"reports": reports, "listings": listings, "reporters": reporters, "lastReportAt": last}

    def list_reports(self, uuid: str | None, item: str | None, limit: int) -> list[dict]:
        sql = "SELECT * FROM reports WHERE 1=1"
        params: list[Any] = []
        if uuid:
            sql += " AND uuid=?"
            params.append(uuid)
        if item:
            sql += " AND item=?"
            params.append(item)
        sql += " ORDER BY ts DESC, observation_order DESC, id DESC LIMIT ?"
        params.append(limit)
        with self._lock:
            rows = self._conn.execute(sql, params).fetchall()
        result = []
        for row in rows:
            d = dict(row)
            d["signs"] = json.loads(d.pop("signs_json"))
            result.append(d)
        return result

    def delete_reports_of(self, uuid: str) -> int:
        def delete(conn):
            conn.execute("DELETE FROM public_capture_clocks WHERE uuid=?", (uuid,))
            conn.execute("DELETE FROM public_offers WHERE uuid=?", (uuid,))
            return conn.execute("DELETE FROM reports WHERE uuid=?", (uuid,)).rowcount
        return self._tx(delete)

    def purge_public_capture_clocks(self, cutoff: int) -> None:
        self._tx(lambda c: c.execute("DELETE FROM public_capture_clocks WHERE ts<?", (cutoff,)))

    def purge_older_than(self, ts: int) -> int:
        def purge(conn):
            conn.execute("DELETE FROM public_offers WHERE ts<?", (ts,))
            conn.execute("DELETE FROM sign_boundaries WHERE ts<?", (ts,))
            return conn.execute("DELETE FROM reports WHERE ts<?", (ts,)).rowcount
        return self._tx(purge)

    def reparse_all(self) -> dict[str, int]:
        def run(conn: sqlite3.Connection) -> dict[str, int]:
            total = parsed = changed = 0
            rows = conn.execute(
                "SELECT id, signs_json, item, variant, count, max_stack, candidates_json, "
                "price_per_item, parse_error, map_set_kind FROM reports"
            ).fetchall()
            for row in rows:
                total += 1
                if row["item"] == EMPTY_ITEM:
                    continue  # an empty barrel has no product or price, whatever its sign says
                signs = json.loads(row["signs_json"])
                candidates = json.loads(row["candidates_json"]) if row["candidates_json"] else []
                if row["map_set_kind"] == "shulker":
                    item, variant, count, max_stack, price, error = resolve_shulker_map_set(signs, row["count"])
                else:
                    item, variant, count, max_stack, price, error = resolve_offer(
                        candidates, signs, {"item": row["item"], "variant": row["variant"],
                                            "count": row["count"], "maxStack": row["max_stack"]},
                    )
                if price is not None:
                    parsed += 1
                if (price, error, item, variant, count, max_stack) != (
                        row["price_per_item"], row["parse_error"], row["item"], row["variant"],
                        row["count"], row["max_stack"]):
                    changed += 1
                    conn.execute(
                        "UPDATE reports SET price_per_item=?, parse_error=?, item=?, variant=?, count=?, "
                        "max_stack=?, slot_size=? WHERE id=?",
                        (price, error, item, variant, count, max_stack,
                         1 if row["map_set_kind"] is not None else _slot_size(row["candidates_json"], item, variant),
                         row["id"]),
                    )
            # Keep the scan as a generation barrier: deleting it would expose old stock.
            scans = conn.execute(
                "SELECT rowid, signs_json, item, max_stack FROM sign_scans WHERE price_per_item>0"
            ).fetchall()
            for scan in scans:
                signs = json.loads(scan["signs_json"])
                if not has_rental_sign(signs):
                    continue
                price, _ = parse_price(signs, scan["max_stack"],
                                       shulker=shulker_size(scan["item"], scan["max_stack"]))
                conn.execute("UPDATE sign_scans SET price_per_item=? WHERE rowid=?", (price or 0, scan["rowid"]))
            return {"total": total, "parsed": parsed, "unparsed": total - parsed,
                    "changed": changed}

        return self._tx(run)

    def unparsed(self, limit: int) -> list[dict]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT signs_json, COUNT(*) AS cnt, MAX(ts) AS last_ts, MAX(item) AS item, "
                "MAX(parse_error) AS parse_error FROM reports WHERE price_per_item IS NULL "
                f"AND variant<>'{SOLD_OUT_VARIANT}' "  # sold out / empty: the sign itself may be fine
                "GROUP BY signs_json ORDER BY cnt DESC, last_ts DESC LIMIT ?",
                (limit,),
            ).fetchall()
        return [
            {"signs": json.loads(r["signs_json"]), "count": r["cnt"], "lastTs": r["last_ts"],
             "item": r["item"], "error": r["parse_error"]}
            for r in rows
        ]

    # --- comments ------------------------------------------------------------

    def create_comment(
        self, key: str, uuid: str, nickname: str, text: str, created_at: int
    ) -> dict | None:
        def run(conn: sqlite3.Connection) -> dict | None:
            if conn.execute("SELECT 1 FROM bans WHERE uuid=?", (uuid,)).fetchone() is not None:
                return None
            return self._insert_comment(conn, key, uuid, nickname, text, created_at)

        # Acquire the write lock before checking the ban so a ban cannot commit between
        # this check and the insert.
        return self._tx(run, immediate=True)

    @staticmethod
    def _insert_comment(
        conn: sqlite3.Connection, key: str, uuid: str, nickname: str, text: str, created_at: int,
    ) -> dict:
        cursor = conn.execute(
            "INSERT INTO comments (item_key, uuid, nickname, text, created_at) "
            "VALUES (?, ?, ?, ?, ?)",
            (key, uuid, nickname, text, created_at),
        )
        return {
            "id": cursor.lastrowid,
            "uuid": uuid,
            "nickname": nickname,
            "text": text,
            "createdAt": created_at,
        }

    def list_comments(self, key: str, before: int | None, limit: int) -> list[dict]:
        sql = "SELECT id, uuid, nickname, text, created_at FROM comments WHERE item_key=?"
        params: list[Any] = [key]
        if before is not None:
            sql += " AND id<?"
            params.append(before)
        sql += " ORDER BY id DESC LIMIT ?"
        params.append(limit)
        with self._lock:
            rows = self._conn.execute(sql, params).fetchall()
        return [
            {
                "id": row["id"],
                "uuid": row["uuid"],
                "nickname": row["nickname"],
                "text": row["text"],
                "createdAt": row["created_at"],
            }
            for row in rows
        ]

    def delete_comment(self, comment_id: int) -> bool:
        return self._tx(
            lambda conn: conn.execute("DELETE FROM comments WHERE id=?", (comment_id,)).rowcount > 0
        )

    def create_comment_report(
        self, comment_id: int, reporter_fingerprint: str, reason: str, created_at: int,
        *, reporter_nickname: str | None = None,
    ) -> bool:
        """Persist one report per comment and reporter; return False for a missing comment."""
        def run(conn: sqlite3.Connection) -> bool:
            if conn.execute("SELECT 1 FROM comments WHERE id=?", (comment_id,)).fetchone() is None:
                return False
            conn.execute(
                "INSERT INTO comment_reports "
                "(comment_id, reporter_fingerprint, reason, created_at, reporter_nickname) VALUES (?, ?, ?, ?, ?) "
                "ON CONFLICT(comment_id, reporter_fingerprint) DO NOTHING",
                (comment_id, reporter_fingerprint, reason, created_at, reporter_nickname),
            )
            return True

        return self._tx(run)

    def list_comment_reports(self, limit: int) -> list[dict]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT cr.id, cr.comment_id, cr.created_at AS reported_at, cr.reason, cr.reporter_nickname, "
                "c.item_key, c.uuid, c.nickname, c.text, c.created_at AS comment_created_at "
                "FROM comment_reports cr JOIN comments c ON c.id=cr.comment_id "
                "ORDER BY cr.created_at DESC, cr.id DESC LIMIT ?",
                (limit,),
            ).fetchall()
        return [
            {
                "id": row["id"],
                "commentId": row["comment_id"],
                "reportedAt": row["reported_at"],
                "reason": row["reason"],
                "reporterNickname": row["reporter_nickname"],
                "comment": {
                    "id": row["comment_id"],
                    "key": row["item_key"],
                    "uuid": row["uuid"],
                    "nickname": row["nickname"],
                    "text": row["text"],
                    "createdAt": row["comment_created_at"],
                },
            }
            for row in rows
        ]

    def delete_comment_report(self, report_id: int) -> bool:
        return self._tx(
            lambda conn: conn.execute(
                "DELETE FROM comment_reports WHERE id=?", (report_id,)
            ).rowcount > 0
        )

    # --- bans ----------------------------------------------------------------

    def is_banned(self, uuid: str) -> bool:
        with self._lock:
            return self._conn.execute(
                "SELECT 1 FROM bans WHERE uuid=?", (uuid,)
            ).fetchone() is not None

    def add_ban(self, uuid: str, reason: str, ts: int) -> None:
        def run(conn: sqlite3.Connection) -> None:
            conn.execute(
                "INSERT INTO bans (uuid, reason, ts) VALUES (?,?,?) "
                "ON CONFLICT(uuid) DO UPDATE SET reason=excluded.reason, ts=excluded.ts",
                (uuid, reason, ts),
            )
            # Revocation survives unbanning; an approved but unconsumed code cannot
            # resurrect a banned account's browser session.
            conn.execute(
                "UPDATE site_login_sessions SET revoked_at=? WHERE uuid=? AND revoked_at IS NULL",
                (ts, uuid),
            )
            conn.execute(
                "UPDATE site_login_pairings SET state='cancelled' WHERE approved_uuid=?",
                (uuid,),
            )

        self._tx(run, immediate=True)

    def remove_ban(self, uuid: str) -> bool:
        return self._tx(lambda c: c.execute("DELETE FROM bans WHERE uuid=?", (uuid,)).rowcount) > 0

    def list_bans(self) -> list[dict]:
        with self._lock:
            rows = self._conn.execute("SELECT uuid, reason, ts FROM bans ORDER BY ts DESC").fetchall()
        return [dict(r) for r in rows]
