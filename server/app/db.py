"""SQLite storage. One shared connection guarded by a lock (single worker)."""

from __future__ import annotations

import json
import os
import sqlite3
import threading
from typing import Any, Callable

from .market import MarketRow, is_hidden_market_item
from .matching import EMPTY_ITEM, SOLD_OUT_VARIANT, resolve_offer
from .parser import parse_actual_offer, shulker_size
from .stats import PriceRow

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
    map_preview TEXT NULL DEFAULT NULL
);
CREATE INDEX IF NOT EXISTS idx_reports_ts ON reports(ts);
CREATE INDEX IF NOT EXISTS idx_reports_uuid_ts ON reports(uuid, ts);
CREATE INDEX IF NOT EXISTS idx_reports_item ON reports(item);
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
        if "ip" in columns:
            # IP addresses are not stored anymore (rate limits by IP live only in memory)
            self._conn.execute("ALTER TABLE reports DROP COLUMN ip")
            self._conn.execute("VACUUM")  # physically remove the old values from the file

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
            except BaseException:
                self._conn.execute("ROLLBACK")
                raise
            self._conn.execute("COMMIT")
            return result

    # --- reports -------------------------------------------------------------

    def insert_reports(
        self, rows: list[dict[str, Any]], duplicate_window: int, *,
        connection: sqlite3.Connection | None = None,
    ) -> tuple[int, int, int]:
        """Insert rows unless duplicate. Returns (accepted, duplicates, unparsed).

        ``connection`` is an already locked transaction owned by the caller, allowing shop
        ingestion and public observations to commit together. Otherwise this method owns the tx.
        """

        def run(conn: sqlite3.Connection) -> tuple[int, int, int]:
            accepted = duplicates = unparsed = 0
            for r in rows:
                duplicate_row = conn.execute(
                    "SELECT id FROM reports WHERE uuid=? AND ts>=? AND dimension=? AND world=? AND x=? "
                    "AND y=? AND z=? AND item=? AND variant=? AND signs_json=? "
                    "ORDER BY ts DESC, id DESC LIMIT 1",
                    (r["uuid"], r["ts"] - duplicate_window, r["dimension"], r.get("world", ""), r["x"], r["y"],
                     r["z"], r["item"], r.get("variant", ""), r["signs_json"]),
                ).fetchone()
                # ...and only while the barrel is still in that state: stocked -> empty -> stocked again
                # within the window must be recorded, otherwise the barrel would stay "empty"
                dup = duplicate_row is not None
                if dup:
                    last = conn.execute(
                        "SELECT item, variant, signs_json FROM reports WHERE dimension=? AND world=? AND x=? "
                        "AND y=? AND z=? AND uuid NOT IN (SELECT uuid FROM bans) "
                        "ORDER BY ts DESC, id DESC LIMIT 1",
                        (r["dimension"], r.get("world", ""), r["x"], r["y"], r["z"]),
                    ).fetchone()
                    dup = last is None or tuple(last) == (r["item"], r.get("variant", ""), r["signs_json"])
                if dup:
                    duplicates += 1
                    # Do not count a preview-only refresh as a new observation, but
                    # retain it on the exact same observation if the old client
                    # report had no preview. Current-state listing selection still
                    # decides whether that observation is current.
                    if r.get("map_preview") is not None:
                        conn.execute(
                            "UPDATE reports SET map_preview=? WHERE id=? AND map_preview IS NULL",
                            (r["map_preview"], duplicate_row["id"]),
                        )
                    continue
                conn.execute(
                    "INSERT INTO reports (ts, uuid, name, server, world, dimension, x, y, z, item, "
                    "variant, candidates_json, count, max_stack, distinct_items, signs_json, price_per_item, "
                    "parse_error, mod_version, map_preview) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (r["ts"], r["uuid"], r["name"], r["server"], r.get("world", ""), r["dimension"],
                     r["x"], r["y"], r["z"], r["item"], r.get("variant", ""), r.get("candidates_json", ""),
                     r["count"],
                     r["max_stack"], r["distinct_items"], r["signs_json"], r["price_per_item"],
                     r["parse_error"], r["mod_version"], r.get("map_preview")),
                )
                accepted += 1
                if r["price_per_item"] is None:
                    unparsed += 1
            return accepted, duplicates, unparsed

        return run(connection) if connection is not None else self._tx(run)

    # stats key: "enchanted_book@sharpness=1" for items with a variant, else the item id
    _KEY_SQL = "CASE WHEN variant='' THEN item ELSE item || '@' || variant END"
    # Keep hidden observations as barrel state changes, but do not expose their prices.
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

    def price_rows_since(self, since: int) -> list[PriceRow]:
        """All observations (also unparsed ones: they define a barrel's current state too)."""
        where, params = self._world_filter()
        with self._lock:
            cur = self._conn.execute(
                f"SELECT ts, uuid, {self._PLACE_SQL}, x, y, z, {self._KEY_SQL}, {self._PUBLIC_PRICE_SQL}, signs_json "
                f"FROM reports WHERE ts>=? AND uuid NOT IN (SELECT uuid FROM bans){where} "
                "ORDER BY ts, id",  # stats sort stably by ts: same-second reports keep insert order
                (since, *params),
            )
            return [PriceRow(*row) for row in cur.fetchall()]

    def price_rows_for_key(self, item: str, variant: str, since: int) -> list[PriceRow]:
        """All observations at barrels that sold this key since `since` (any item: needed for
        current_state, which drops a listing once the barrel sells something else)."""
        where, params = self._world_filter()
        with self._lock:
            cur = self._conn.execute(
                f"SELECT ts, uuid, {self._PLACE_SQL}, x, y, z, {self._KEY_SQL}, {self._PUBLIC_PRICE_SQL}, signs_json "
                f"FROM reports WHERE ts>=? AND uuid NOT IN (SELECT uuid FROM bans){where} "
                "AND (dimension, world, x, y, z) IN (SELECT dimension, world, x, y, z FROM reports "
                "WHERE item=? AND variant=? AND ts>=?) ORDER BY ts, id",
                (since, *params, item, variant, since),
            )
            return [PriceRow(*row) for row in cur.fetchall()]

    def market_rows_since(self, since: int, item: str | None = None, variant: str = "") -> list[MarketRow]:
        """All observations since `since` with counts and signs (market statistics). With `item`, only
        barrels that sold this item/variant since then (all their observations: the state matters)."""
        where, params = self._world_filter()
        sql = (f"SELECT ts, uuid, {self._PLACE_SQL}, x, y, z, {self._KEY_SQL}, item, variant, {self._PUBLIC_PRICE_SQL}, "
               f"count, signs_json FROM reports WHERE ts>=? AND uuid NOT IN (SELECT uuid FROM bans){where}")
        args: list[Any] = [since, *params]
        if item is not None:
            sql += (" AND (dimension, world, x, y, z) IN (SELECT dimension, world, x, y, z FROM reports "
                    "WHERE item=? AND variant=? AND ts>=?)")
            args += [item, variant, since]
        with self._lock:
            cur = self._conn.execute(sql + " ORDER BY ts, id", args)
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
        where, params = self._world_filter("r")
        args: list[Any] = [since, item, variant, since, *params, since]
        # Only the public current-lots view uses sign-only data, not seller competition.
        scan_sql = (
            "AND NOT EXISTS (SELECT 1 FROM sign_scans s WHERE s.dimension=r.dimension AND s.world=r.world "
            "AND s.x=r.x AND s.y=r.y AND s.z=r.z AND s.ts>r.ts AND s.signs_json<>r.signs_json "
            "AND s.uuid NOT IN (SELECT uuid FROM bans)) "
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
                "(SELECT COUNT(DISTINCT uuid) FROM reports s WHERE s.dimension=r.dimension AND "
                "s.world=r.world AND s.x=r.x AND s.y=r.y AND s.z=r.z AND s.item=r.item AND s.variant=r.variant "
                "AND s.signs_json=r.signs_json AND s.ts>=? AND s.uuid NOT IN (SELECT uuid FROM bans)) "
                "FROM reports r "
                f"WHERE r.item=? AND r.variant=? AND r.ts>=? AND r.price_per_item IS NOT NULL{where} "
                "AND r.id = (SELECT id FROM reports t WHERE t.dimension=r.dimension AND t.world=r.world "
                "AND t.x=r.x AND t.y=r.y AND t.z=r.z AND t.ts>=? AND t.uuid NOT IN (SELECT uuid FROM bans) "
                "ORDER BY t.ts DESC, t.id DESC LIMIT 1) "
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
                # confirmed by the most distinct accounts wins; on a tie, the earliest one.
                for row in page_rows[:30]:
                    if row["item"] != "filled_map":
                        continue
                    best = self._conn.execute(
                        "SELECT map_preview, COUNT(DISTINCT uuid) AS n, MIN(id) AS first FROM reports "
                        "WHERE dimension=? AND world=? AND x=? AND y=? AND z=? AND item=? AND variant=? "
                        "AND signs_json=? AND ts>=? AND map_preview IS NOT NULL "
                        "AND uuid NOT IN (SELECT uuid FROM bans) "
                        "GROUP BY map_preview ORDER BY n DESC, first ASC LIMIT 1",
                        (row["dimension"], row["world"], row["x"], row["y"], row["z"], row["item"],
                         row["variant"], row["signs_json"], since),
                    ).fetchone()
                    if best is not None:
                        previews[row["id"]] = best["map_preview"]

        listings = []
        for row in page_rows:
            (report_id, dimension, x, y, z, price, count, max_stack, signs_json, ts, world,
             candidates_json, stored_item, stored_variant, reporters) = row
            signs = json.loads(signs_json)
            listing = {
                "dimension": dimension, "x": x, "y": y, "z": z, "price": price, "count": count,
                "maxStack": max_stack, "signs": signs, "lastSeen": ts, "reporters": reporters,
            }
            if world:
                listing["world"] = world
            if stored_item == "filled_map" and report_id in previews:
                listing["mapPreview"] = previews[report_id]

            # Only use slot metadata from the candidate matching the exact stored product. Older
            # reports may have no candidate data; their normalized price remains available, while
            # an explicit "slot" offer cannot be represented as a trustworthy purchase pack.
            slot_size = None
            if candidates_json:
                try:
                    candidates = json.loads(candidates_json)
                except (TypeError, ValueError):
                    candidates = []
                matching = [
                    candidate for candidate in candidates
                    if isinstance(candidate, dict)
                    and candidate.get("item") == stored_item
                    and candidate.get("variant", "") == stored_variant
                ] if isinstance(candidates, list) else []
                if len(matching) == 1:
                    candidate_slot = matching[0].get("slotSize")
                    if type(candidate_slot) is int:
                        slot_size = candidate_slot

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
        sql += " ORDER BY ts DESC, id DESC LIMIT ?"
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
        return self._tx(lambda c: c.execute("DELETE FROM reports WHERE uuid=?", (uuid,)).rowcount)

    def purge_older_than(self, ts: int) -> int:
        return self._tx(lambda c: c.execute("DELETE FROM reports WHERE ts<?", (ts,)).rowcount)

    def reparse_all(self) -> dict[str, int]:
        def run(conn: sqlite3.Connection) -> dict[str, int]:
            total = parsed = changed = 0
            rows = conn.execute(
                "SELECT id, signs_json, item, variant, count, max_stack, candidates_json, "
                "price_per_item, parse_error FROM reports"
            ).fetchall()
            for row in rows:
                total += 1
                if row["item"] == EMPTY_ITEM:
                    continue  # an empty barrel has no product or price, whatever its sign says
                signs = json.loads(row["signs_json"])
                candidates = json.loads(row["candidates_json"]) if row["candidates_json"] else []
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
                        "max_stack=? WHERE id=?",
                        (price, error, item, variant, count, max_stack, row["id"]),
                    )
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
