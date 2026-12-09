"""Seller dashboard: a player's own trade barrels, inferred purchases and notifications.

The first matching account claims a barrel using its sign's seller line. This is a client-reported
claim, not independent proof of Minecraft ownership. A fresh observation from another account only
updates the dashboard when the sign still identifies the same seller:

* less of the same product than before, seen by someone else -> an inferred purchase (``sale`` event);
* nothing left -> also a ``sold_out`` event, so the owner knows to restock;
* the owner's own observations (restocking, collecting diamonds) only move the baseline.

Revenue uses the observed increase of diamonds when both observations carry the payment count, otherwise
an estimate from the parsed sign price (``estimated``). Neither is proof of a transaction: concurrent
visitors, unobserved restocks and withdrawals can affect these deltas. Purchases made while nobody with the mod looked at the
barrel are only noticed on the next observation, so an event carries ``since`` (previous observation) and
``ts`` (when the change was seen). Events stay unread until the owner's mod acknowledges them, within
the event-count and 90-day retention limits.

Competition: priced observations of another barrel with the same product are compared with fresh owners'
prices within bounded candidate/link limits. A cheaper offer creates an ``undercut`` event once per
competitor (again only if it drops further). ``shop_undercuts`` remembers since when that competitor has
been cheaper, so the dashboard can compare the sales rate before and after being undercut.

Buyers stay anonymous: a purchase seen by the buyer's own mod (open -> close) stores only a keyed hash of the
buyer, and the API returns per-response sequence numbers, which are enough for unique/returning buyer counts.

Wire compatibility: reports may include observationId (1-64 ASCII letters, digits, "_" or "-").
Generate it once per observation, not per attempt. It is scoped to the authenticated reporter and
retained for a little over two hours, longer than the one-hour live comparison horizon. Legacy
reports use a five-second fingerprint tolerance for rounded-age retry drift; without stable ids,
rapid identical real states and replays cannot always be distinguished. Older queued observations
can still contribute historical public prices, but do not claim/update live shop stock.
"""

from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import time
from typing import Any, Literal

from .db import Database
from .market import NICK_RE
from .matching import EMPTY_ITEM, SOLD_OUT_VARIANT, UNRESOLVED_VARIANT

SCHEMA = """
CREATE TABLE IF NOT EXISTS shop_barrels (
    world TEXT NOT NULL,
    dimension TEXT NOT NULL,
    x INTEGER NOT NULL,
    y INTEGER NOT NULL,
    z INTEGER NOT NULL,
    owner_uuid TEXT NOT NULL,
    owner_name TEXT NOT NULL,
    item TEXT NOT NULL,
    variant TEXT NOT NULL DEFAULT '',
    count INTEGER NOT NULL,
    max_stack INTEGER NOT NULL DEFAULT 64,
    payment INTEGER NULL,
    price_per_item REAL NULL,
    signs_json TEXT NOT NULL,
    slots_json TEXT NULL,
    created_at INTEGER NOT NULL,
    last_seen INTEGER NOT NULL,
    history_after INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (world, dimension, x, y, z)
);
CREATE INDEX IF NOT EXISTS idx_shop_barrels_owner ON shop_barrels(owner_uuid);
CREATE INDEX IF NOT EXISTS idx_shop_barrels_competition
    ON shop_barrels(world, item, variant, last_seen DESC) WHERE count>0 AND price_per_item>0;
CREATE TABLE IF NOT EXISTS shop_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    owner_uuid TEXT NOT NULL,
    ts INTEGER NOT NULL,
    since INTEGER NULL,
    kind TEXT NOT NULL CHECK (kind IN ('sale', 'sold_out', 'undercut')),
    world TEXT NOT NULL,
    dimension TEXT NOT NULL,
    x INTEGER NOT NULL,
    y INTEGER NOT NULL,
    z INTEGER NOT NULL,
    item TEXT NOT NULL,
    variant TEXT NOT NULL DEFAULT '',
    quantity INTEGER NOT NULL DEFAULT 0,
    revenue REAL NULL,
    estimated INTEGER NOT NULL DEFAULT 0 CHECK (estimated IN (0, 1)),
    delivered INTEGER NOT NULL DEFAULT 0 CHECK (delivered IN (0, 1)),
    -- keyed hash of the buyer (never returned), only for purchases seen by the buyer's own mod
    buyer TEXT NULL,
    -- undercut: the competitor's price per item, the owner's price and where the competitor is
    price REAL NULL,
    my_price REAL NULL,
    cx INTEGER NULL,
    cy INTEGER NULL,
    cz INTEGER NULL
);
CREATE INDEX IF NOT EXISTS idx_shop_events_owner_id ON shop_events(owner_uuid, id);
CREATE INDEX IF NOT EXISTS idx_shop_events_owner_ts ON shop_events(owner_uuid, ts);
-- Unread events are few (acked within seconds by the mod); this keeps the per-report unread count tiny.
CREATE INDEX IF NOT EXISTS idx_shop_events_owner_unread ON shop_events(owner_uuid) WHERE delivered=0;
CREATE TABLE IF NOT EXISTS shop_undercuts (
    world TEXT NOT NULL,
    dimension TEXT NOT NULL,
    x INTEGER NOT NULL,
    y INTEGER NOT NULL,
    z INTEGER NOT NULL,
    cdimension TEXT NOT NULL,
    cx INTEGER NOT NULL,
    cy INTEGER NOT NULL,
    cz INTEGER NOT NULL,
    price REAL NOT NULL,
    first_seen INTEGER NOT NULL,
    last_seen INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (world, dimension, x, y, z, cdimension, cx, cy, cz)
);
CREATE INDEX IF NOT EXISTS idx_shop_undercuts_competitor ON shop_undercuts(world, cdimension, cx, cy, cz);
CREATE TABLE IF NOT EXISTS shop_ingestions (
    reporter_uuid TEXT NOT NULL,
    token TEXT NOT NULL,
    observed_at INTEGER NOT NULL,
    received_at INTEGER NOT NULL,
    PRIMARY KEY (reporter_uuid, token, observed_at)
);
CREATE INDEX IF NOT EXISTS idx_shop_ingestions_received ON shop_ingestions(received_at);
CREATE UNIQUE INDEX IF NOT EXISTS idx_shop_ingestions_id
    ON shop_ingestions(reporter_uuid, token) WHERE token GLOB 'id:*';
CREATE TABLE IF NOT EXISTS shop_observation_clock (
    world TEXT NOT NULL,
    dimension TEXT NOT NULL,
    x INTEGER NOT NULL,
    y INTEGER NOT NULL,
    z INTEGER NOT NULL,
    observed_at INTEGER NOT NULL,
    received_at INTEGER NOT NULL,
    PRIMARY KEY (world, dimension, x, y, z)
);
CREATE INDEX IF NOT EXISTS idx_shop_clock_received ON shop_observation_clock(received_at);
"""

MAX_BARRELS_PER_OWNER = 200
# Old queued observations do not rewind current state. A later fresh comparison may infer a net
# change, but cannot recover unobserved purchases/restocks individually.
MAX_OBSERVATION_AGE = 3600
# Stable client ids give exact replay protection. Older clients provide only a rounded age:
# conservatively suppress indistinguishable states within this small retry/clock-rounding margin.
LEGACY_RETRY_DRIFT_SECONDS = 5
INGESTION_RETENTION_SECONDS = 2 * MAX_OBSERVATION_AGE + LEGACY_RETRY_DRIFT_SECONDS
WINDOWS = {"day": 86400, "week": 7 * 86400, "month": 30 * 86400}
HISTORY_SECONDS = 30 * 86400
MAX_HISTORY_ROWS = 5000
# Listings seen within this period count as current competitors.
COMPETITION_SECONDS = 7 * 86400
# Best-effort notification coverage, not an exhaustive product-wide join. Existing links take
# priority over new candidates; both sides of the graph are capped, without evicting live links
# just to admit a new competitor (which would allow notification churn).
MAX_COMPETITION_TARGETS = 64
MAX_UNDERCUTS_PER_BARREL = 32
CLOCK_RETENTION_SECONDS = COMPETITION_SECONDS
# Prices are floats per item: ignore differences below this relative tolerance.
PRICE_EPSILON = 1e-6
_OWNER_LINE = re.compile(r"(?:продавец|владелец|seller|owner)\s*:\s*([A-Za-z0-9_]{3,16})[.!]?", re.IGNORECASE)


def sign_identifies_owner(signs: list[list[str]], name: str) -> bool:
    """Prefer a unique explicit seller field, otherwise a unique trailing nickname."""
    explicit = set()
    trailing = set()
    for sign in signs:
        lines = [(i, line.strip()) for i, line in enumerate(sign) if line.strip()]
        for _, line in lines:
            if match := _OWNER_LINE.fullmatch(line):
                explicit.add(match[1].casefold())
        if lines and (lines[-1][0] >= 2 or len(lines) > 1):
            for _, line in reversed(lines):
                if not NICK_RE.fullmatch(line):
                    break
                trailing.add(line.casefold())
    return bool(name) and (explicit or trailing) == {name.casefold()}


def _key(item: str, variant: str) -> str:
    return f"{item}@{variant}" if variant else item


def _sold_out(item: str, variant: str) -> bool:
    return item == EMPTY_ITEM or variant == SOLD_OUT_VARIANT


def _revenue(sold: int, price: float | None, old_payment: int | None, new_payment: int | None,
             ) -> tuple[float | None, bool]:
    if old_payment is not None and new_payment is not None and new_payment > old_payment:
        return float(new_payment - old_payment), False
    if price is not None and price > 0:
        return round(sold * price, 2), True
    return None, False


class ShopStore:
    def __init__(self, db: Database, *, event_retention_days: int = 0, max_events_per_owner: int = 0) -> None:
        """event_retention_days / max_events_per_owner: 0 keeps sale history forever / uncapped."""
        self.db = db
        self.event_retention_seconds = event_retention_days * 86400
        self.max_events_per_owner = max_events_per_owner
        with db._lock:
            db._conn.executescript(SCHEMA)
            columns = {r[1] for r in db._conn.execute("PRAGMA table_info(shop_barrels)")}
            if "history_after" not in columns:
                db._conn.execute("ALTER TABLE shop_barrels ADD COLUMN history_after INTEGER NOT NULL DEFAULT 0")
            columns = {r[1] for r in db._conn.execute("PRAGMA table_info(shop_undercuts)")}
            if "last_seen" not in columns:
                db._conn.execute("ALTER TABLE shop_undercuts ADD COLUMN last_seen INTEGER NOT NULL DEFAULT 0")
                db._conn.execute("UPDATE shop_undercuts SET last_seen=first_seen")

    # --- ingest -----------------------------------------------------------------

    def observe(self, rows: list[dict[str, Any]]) -> int:
        """Compare report rows (already resolved, in arrival order) with the owners' barrels.

        Returns the number of new events."""

        def run(conn: sqlite3.Connection) -> int:
            created, _, _ = self._process(conn, rows)
            return created

        return self.db._tx(run, immediate=True)

    def ingest(self, rows: list[dict[str, Any]], duplicate_window: int) -> tuple[int, int, int]:
        """Atomically ingest public and private states; a retry cannot commit only one side."""
        def run(conn: sqlite3.Connection) -> tuple[int, int, int]:
            _, public_rows, replayed = self._process(conn, rows)
            accepted, duplicates, unparsed = self.db.insert_reports(public_rows, duplicate_window, connection=conn)
            return accepted, duplicates + replayed, unparsed

        return self.db._tx(run, immediate=True)

    def _process(self, conn: sqlite3.Connection, rows: list[dict[str, Any]]) -> tuple[int, list[dict], int]:
        created = 0
        public_rows = []
        replayed = 0
        for row in rows:
            status = self._admit(conn, row)
            if status == "accepted":
                created += self._observe_one(conn, row)
                created += self._competition(conn, row)
            # Preserve historical price ingestion for older clients/queues, but never let a
            # known stale state or replay replace a fresher listing. Public observations do not
            # confer authority to mutate private ownership.
            public = row.get("phase", "open") == "open" or row["item"] == EMPTY_ITEM
            if status == "duplicate" and public:
                replayed += 1
            if status in {"accepted", "old", "untrusted", "legacy_duplicate"} and public:
                # Without an id, a rapid real restock can be indistinguishable from a retry.
                # Keep the existing public state-aware deduplication semantics in that case.
                public_rows.append(dict(row, ts=row.get("observed_at", row["ts"])))
        return created, public_rows, replayed

    @staticmethod
    def _admit(
        conn: sqlite3.Connection, r: dict[str, Any],
    ) -> Literal["accepted", "duplicate", "legacy_duplicate", "stale", "old", "untrusted"]:
        """One shared replay/order/ownership gate for both stock and competition processing."""
        ts = r.get("observed_at", r["ts"])
        if ts > r["ts"]:
            return "stale"
        observation_id = r.get("observation_id")
        if observation_id is not None:
            token = "id:" + observation_id
            seen = conn.execute(
                "SELECT 1 FROM shop_ingestions WHERE reporter_uuid=? AND token=? LIMIT 1",
                (r["uuid"], token),
            ).fetchone()
        else:
            # Do not fingerprint the receipt time, derived age or keyed buyer hash. A retry can
            # change these without changing the observation; a mod upgrade can change its version.
            content = {k: v for k, v in r.items()
                       if k not in {"ts", "observed_at", "observation_id", "buyer", "mod_version"}}
            token = "legacy:" + hashlib.sha256(
                json.dumps(content, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode(),
            ).hexdigest()
            seen = conn.execute(
                "SELECT 1 FROM shop_ingestions WHERE reporter_uuid=? AND token=? "
                "AND observed_at BETWEEN ? AND ? LIMIT 1",
                (r["uuid"], token, ts - LEGACY_RETRY_DRIFT_SECONDS, ts + LEGACY_RETRY_DRIFT_SECONDS),
            ).fetchone()
        if seen is not None and observation_id is not None:
            return "duplicate"
        place = (r.get("world", ""), r["dimension"], r["x"], r["y"], r["z"])
        clock = conn.execute(
            "SELECT observed_at FROM shop_observation_clock "
            "WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", place,
        ).fetchone()
        prev = conn.execute(
            "SELECT owner_uuid, owner_name, last_seen FROM shop_barrels "
            "WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", place,
        ).fetchone()
        if ((clock is not None and ts < clock["observed_at"])
                or (prev is not None and ts < prev["last_seen"])):
            return "stale"
        if seen is not None:
            return "legacy_duplicate"
        if r["ts"] - ts > MAX_OBSERVATION_AGE:
            return "old"
        conn.execute(
            "INSERT INTO shop_ingestions (reporter_uuid, token, observed_at, received_at) VALUES (?,?,?,?)",
            (r["uuid"], token, ts, r["ts"]),
        )
        if prev is not None:
            if prev["owner_uuid"] != r["uuid"] and not sign_identifies_owner(
                json.loads(r["signs_json"]), prev["owner_name"],
            ):
                # Crowd observations do not authorize deleting/transferring another owner's claim.
                # Only the authenticated owner's remove endpoint relinquishes it.
                return "untrusted"
        conn.execute(
            "INSERT INTO shop_observation_clock (world, dimension, x, y, z, observed_at, received_at) "
            "VALUES (?,?,?,?,?,?,?) ON CONFLICT(world, dimension, x, y, z) DO UPDATE SET "
            "observed_at=excluded.observed_at, received_at=excluded.received_at",
            (*place, ts, r["ts"]),
        )
        return "accepted"

    def _observe_one(self, conn: sqlite3.Connection, r: dict[str, Any]) -> int:
        place = (r.get("world", ""), r["dimension"], r["x"], r["y"], r["z"])
        signs = json.loads(r["signs_json"])
        ts = r.get("observed_at", r["ts"])
        if r["variant"] == UNRESOLVED_VARIANT:
            return 0  # the product is unknown: nothing to compare
        prev = conn.execute(
            "SELECT * FROM shop_barrels WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", place,
        ).fetchone()
        reporter_owns_sign = sign_identifies_owner(signs, r["name"])

        if prev is None:
            if not reporter_owns_sign:
                return 0  # nobody tracks this barrel
            owned = conn.execute(
                "SELECT COUNT(*) FROM shop_barrels WHERE owner_uuid=?", (r["uuid"],),
            ).fetchone()[0]
            if owned >= MAX_BARRELS_PER_OWNER:
                return 0
            self._store(conn, place, r, signs, ts, created_at=ts)
            return 0

        if prev["owner_uuid"] == r["uuid"]:
            # The owner restocks, collects diamonds or changes the signs: just a new baseline.
            self._store(conn, place, r, signs, ts, created_at=prev["created_at"], owner_name=r["name"])
            return 0

        events = 0
        same_product = (r["item"], r["variant"]) == (prev["item"], prev["variant"])
        sold_out_now = _sold_out(r["item"], r["variant"])
        was_stocked = not _sold_out(prev["item"], prev["variant"]) and prev["count"] > 0
        sold = 0
        if was_stocked and sold_out_now:
            sold = prev["count"]
        elif was_stocked and same_product and r["count"] < prev["count"]:
            sold = prev["count"] - r["count"]
        if sold > 0:
            price = prev["price_per_item"] if prev["price_per_item"] is not None else r.get("price_per_item")
            revenue, estimated = _revenue(sold, price, prev["payment"], r.get("payment"))
            # Close-time changes can be associated with a reporter, but remain observations,
            # not transaction proofs (e.g. another player may have the barrel open too).
            buyer = r.get("buyer") if r.get("phase") == "close" else None
            self._event(conn, prev, "sale", ts, prev["last_seen"], sold, revenue, estimated, buyer=buyer)
            events += 1
        if was_stocked and sold_out_now:
            self._event(conn, prev, "sold_out", ts, prev["last_seen"], 0, None, False)
            events += 1
        # Someone else's observation updates what the barrel holds; the owner stays the same.
        self._store(conn, place, r, signs, ts, created_at=prev["created_at"],
                    owner_uuid=prev["owner_uuid"], owner_name=prev["owner_name"],
                    keep_payment=prev["payment"] if r.get("payment") is None else None,
                    keep_slots=prev["slots_json"] if r.get("slots_json") is None else None,
                    keep_item=(prev["item"], prev["variant"], prev["max_stack"], prev["price_per_item"])
                    if sold_out_now else None)
        return events

    @staticmethod
    def _store(conn: sqlite3.Connection, place: tuple, r: dict[str, Any], signs: list, ts: int, *,
               created_at: int, owner_uuid: str | None = None, owner_name: str | None = None,
               keep_payment: int | None = None, keep_slots: str | None = None,
               keep_item: tuple | None = None) -> None:
        item, variant, max_stack, price = r["item"], r["variant"], r["max_stack"], r.get("price_per_item")
        count = r["count"]
        if _sold_out(item, variant):
            count = 0
            # Remember what was sold here, so the dashboard still says "netherite: sold out".
            if keep_item is not None:
                item, variant, max_stack, price = keep_item
            elif item == EMPTY_ITEM:
                existing = conn.execute(
                    "SELECT item, variant, max_stack, price_per_item FROM shop_barrels "
                    "WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", place,
                ).fetchone()
                if existing is not None:
                    item, variant, max_stack, price = tuple(existing)
            variant = variant if variant != SOLD_OUT_VARIANT else ""
        payment = r.get("payment") if r.get("payment") is not None else keep_payment
        slots = r.get("slots_json") if r.get("slots_json") is not None else keep_slots
        existing = conn.execute(
            "SELECT item, variant, history_after FROM shop_barrels "
            "WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", place,
        ).fetchone()
        changed_product = existing is not None and (item, variant) != (existing["item"], existing["variant"])
        if existing is None or changed_product:
            # A new claim/product starts its own sales-rate history, even if a product changes
            # A -> B -> A within one second. Global revenue/history is not deleted.
            history_after = conn.execute("SELECT COALESCE(MAX(id), 0) FROM shop_events").fetchone()[0]
            created_at = ts
            conn.execute(
                "DELETE FROM shop_undercuts WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", place,
            )
        else:
            history_after = existing["history_after"]
        conn.execute(
            "INSERT INTO shop_barrels (world, dimension, x, y, z, owner_uuid, owner_name, item, variant, count, "
            "max_stack, payment, price_per_item, signs_json, slots_json, created_at, last_seen, history_after) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(world, dimension, x, y, z) DO UPDATE SET "
            "owner_uuid=excluded.owner_uuid, owner_name=excluded.owner_name, item=excluded.item, "
            "variant=excluded.variant, count=excluded.count, max_stack=excluded.max_stack, "
            "payment=excluded.payment, price_per_item=excluded.price_per_item, signs_json=excluded.signs_json, "
            "slots_json=excluded.slots_json, created_at=excluded.created_at, last_seen=excluded.last_seen, "
            "history_after=excluded.history_after",
            (*place, owner_uuid or r["uuid"], owner_name or r["name"], item, variant, count, max_stack,
             payment, price, json.dumps(signs, ensure_ascii=False), slots, created_at, ts, history_after),
        )

    @staticmethod
    def _competition_links(
        conn: sqlite3.Connection, place: tuple, cutoff: int, price: float | None,
    ) -> tuple[list[sqlite3.Row], bool]:
        """Bounded, primary-key-prefix cleanup/admission check for one owner's barrel.

        Pre-limit before checking freshness: even a legacy oversized/stale set cannot turn an
        ingestion into an unbounded scan/delete. Oversized sets drain incrementally; never grow
        them while there may be unseen rows.
        """
        rows = conn.execute(
            "SELECT rowid AS link_id, price, last_seen "
            "FROM shop_undercuts WHERE world=? AND dimension=? AND x=? AND y=? AND z=? LIMIT ?",
            (*place, MAX_UNDERCUTS_PER_BARREL + 1),
        ).fetchall()
        kept = []
        for i, link in enumerate(rows):
            if (i >= MAX_UNDERCUTS_PER_BARREL or link["last_seen"] < cutoff or price is None
                    or link["price"] >= price * (1 - PRICE_EPSILON)):
                conn.execute("DELETE FROM shop_undercuts WHERE rowid=?", (link["link_id"],))
            else:
                kept.append(link)
        return kept, len(rows) > MAX_UNDERCUTS_PER_BARREL

    def _competition(self, conn: sqlite3.Connection, r: dict[str, Any]) -> int:
        """Refresh bounded links, then consider an indexed, bounded set of fresh targets."""
        world = r.get("world", "")
        competitor = (world, r["dimension"], r["x"], r["y"], r["z"])
        ts = r.get("observed_at", r["ts"])
        cutoff = r["ts"] - COMPETITION_SECONDS
        price = r.get("price_per_item")
        priced = price is not None and price > 0 and r["count"] > 0 and not _sold_out(r["item"], r["variant"]) \
            and r["variant"] != UNRESOLVED_VARIANT
        own = conn.execute(
            "SELECT owner_uuid, price_per_item, count FROM shop_barrels "
            "WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", competitor,
        ).fetchone()
        if own is not None:
            # A tracked barrel changed: forget competitors that are no longer cheaper than its price.
            own_price = own["price_per_item"]
            if own["count"] <= 0 or own_price is None or own_price <= 0:
                own_price = None
            self._competition_links(conn, competitor, cutoff, own_price)
        competitor_owner = own["owner_uuid"] if own is not None else ""
        links = conn.execute(
            "SELECT rowid AS link_id, dimension, x, y, z, price, last_seen "
            "FROM shop_undercuts WHERE world=? AND cdimension=? AND cx=? AND cy=? AND cz=? LIMIT ?",
            (*competitor, MAX_COMPETITION_TARGETS + 1),
        ).fetchall()
        oversized = len(links) > MAX_COMPETITION_TARGETS
        if oversized:
            conn.execute("DELETE FROM shop_undercuts WHERE rowid=?", (links.pop()["link_id"],))
        if not priced:
            for link in links:
                conn.execute("DELETE FROM shop_undercuts WHERE rowid=?", (link["link_id"],))
            return 0
        # Refresh existing links even if newer, unrelated barrels fill the candidate window.
        # All reverse-link reads/deletes are bounded too, including pre-hardening databases.
        columns = "world, dimension, x, y, z, owner_uuid, item, variant, count, price_per_item, last_seen"
        mine = []
        seen = set()
        for link in links:
            place = (world, link["dimension"], link["x"], link["y"], link["z"])
            seen.add(place)
            barrel = conn.execute(
                f"SELECT {columns} FROM shop_barrels WHERE world=? AND dimension=? AND x=? AND y=? AND z=?",
                place,
            ).fetchone()
            if barrel is None:
                conn.execute("DELETE FROM shop_undercuts WHERE rowid=?", (link["link_id"],))
            else:
                mine.append((barrel, link))
        budget = MAX_COMPETITION_TARGETS - len(links)
        if budget > 0 and not oversized:
            # LIMIT must precede owner/price exclusions. Filtering those in SQL could walk
            # arbitrarily many same-owner/non-undercut rows before satisfying the limit.
            candidates = conn.execute(
                f"SELECT {columns} FROM shop_barrels INDEXED BY idx_shop_barrels_competition "
                "WHERE world=? AND item=? AND variant=? AND count>0 AND price_per_item>0 AND last_seen>=? "
                "ORDER BY last_seen DESC LIMIT ?",
                (world, r["item"], r["variant"], cutoff, MAX_COMPETITION_TARGETS),
            ).fetchall()
            for barrel in candidates:
                place = (world, barrel["dimension"], barrel["x"], barrel["y"], barrel["z"])
                if place not in seen:
                    mine.append((barrel, None))
                    budget -= 1
                    if budget == 0:
                        break
        events = 0
        for barrel, known in mine:
            place = (world, barrel["dimension"], barrel["x"], barrel["y"], barrel["z"])
            if (place == competitor or barrel["owner_uuid"] == competitor_owner
                    or (barrel["item"], barrel["variant"]) != (r["item"], r["variant"])
                    or barrel["last_seen"] < cutoff or barrel["count"] <= 0
                    or barrel["price_per_item"] is None or barrel["price_per_item"] <= 0
                    or price >= barrel["price_per_item"] * (1 - PRICE_EPSILON)):
                # Product switches, price rises, owner claims and stale owners end a period.
                if known is not None:
                    conn.execute("DELETE FROM shop_undercuts WHERE rowid=?", (known["link_id"],))
                continue
            target_links, target_oversized = self._competition_links(
                conn, place, cutoff, barrel["price_per_item"],
            )
            if known is not None and not any(link["link_id"] == known["link_id"] for link in target_links):
                # A stale link starts a new period; a legacy overflow link is not re-admitted.
                conn.execute("DELETE FROM shop_undercuts WHERE rowid=?", (known["link_id"],))
                known = None
            if known is None and (target_oversized or len(target_links) >= MAX_UNDERCUTS_PER_BARREL):
                continue
            key = (*place, r["dimension"], r["x"], r["y"], r["z"])
            if known is not None and price >= known["price"] * (1 - PRICE_EPSILON):
                conn.execute(
                    "UPDATE shop_undercuts SET price=?, last_seen=? "
                    "WHERE world=? AND dimension=? AND x=? AND y=? AND z=? "
                    "AND cdimension=? AND cx=? AND cy=? AND cz=?", (price, ts, *key),
                )
                continue  # already reported at this (or a lower) price
            conn.execute(
                "INSERT INTO shop_undercuts (world, dimension, x, y, z, cdimension, cx, cy, cz, price, first_seen, last_seen) "
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(world, dimension, x, y, z, cdimension, cx, cy, cz) "
                "DO UPDATE SET price=excluded.price, last_seen=excluded.last_seen",
                (*key, price, ts, ts),
            )
            self._event(conn, barrel, "undercut", ts, None, 0, None, False,
                        price=price, my_price=barrel["price_per_item"], competitor=(r["x"], r["y"], r["z"]))
            events += 1
        return events

    def _event(self, conn: sqlite3.Connection, barrel: sqlite3.Row, kind: str, ts: int, since: int | None,
               quantity: int, revenue: float | None, estimated: bool, *, buyer: str | None = None,
               price: float | None = None, my_price: float | None = None,
               competitor: tuple[int, int, int] | None = None) -> None:
        cx, cy, cz = competitor or (None, None, None)
        conn.execute(
            "INSERT INTO shop_events (owner_uuid, ts, since, kind, world, dimension, x, y, z, item, variant, "
            "quantity, revenue, estimated, buyer, price, my_price, cx, cy, cz) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (barrel["owner_uuid"], ts, since, kind, barrel["world"], barrel["dimension"], barrel["x"],
             barrel["y"], barrel["z"], barrel["item"], barrel["variant"], quantity, revenue, int(estimated),
             buyer, price, my_price, cx, cy, cz),
        )
        if self.max_events_per_owner > 0:
            excess = conn.execute(
                "SELECT id FROM shop_events WHERE owner_uuid=? ORDER BY id DESC LIMIT 1 OFFSET ?",
                (barrel["owner_uuid"], self.max_events_per_owner),
            ).fetchone()
            if excess is not None:
                conn.execute("DELETE FROM shop_events WHERE owner_uuid=? AND id<=?",
                             (barrel["owner_uuid"], excess[0]))

    # --- owner API ----------------------------------------------------------------

    def overview(self, uuid: str, now: int | None = None) -> dict:
        now = int(time.time()) if now is None else now

        def run(conn: sqlite3.Connection) -> dict:
            barrels = conn.execute(
                "SELECT * FROM shop_barrels WHERE owner_uuid=? ORDER BY item, variant, world, dimension, x, y, z",
                (uuid,),
            ).fetchall()
            sales = conn.execute(
                "SELECT id, item, variant, world, dimension, x, y, z, ts, quantity, revenue, estimated, buyer FROM shop_events "
                "WHERE owner_uuid=? AND kind='sale' AND ts>=? ORDER BY ts DESC, id DESC LIMIT ?",
                (uuid, now - HISTORY_SECONDS, MAX_HISTORY_ROWS),
            ).fetchall()
            undercuts = conn.execute(
                "SELECT u.* FROM shop_undercuts u JOIN shop_barrels b ON b.world=u.world AND "
                "b.dimension=u.dimension AND b.x=u.x AND b.y=u.y AND b.z=u.z "
                "WHERE b.owner_uuid=? AND u.last_seen>=?",
                (uuid, now - COMPETITION_SECONDS),
            ).fetchall()
            unread = conn.execute(
                "SELECT COUNT(*) FROM shop_events WHERE owner_uuid=? AND delivered=0", (uuid,),
            ).fetchone()[0]
            first_sale = conn.execute(
                "SELECT MIN(ts) FROM shop_events WHERE owner_uuid=? AND kind='sale'", (uuid,),
            ).fetchone()[0]
            return {"barrels": barrels, "sales": sales[::-1], "undercuts": undercuts, "unread": unread,
                    "firstSale": first_sale}

        data = self.db._tx(run)
        places = [(b["world"], b["dimension"], b["x"], b["y"], b["z"]) for b in data["barrels"]]
        index = {place: i for i, place in enumerate(places)}

        # Buyers become per-response numbers: enough to count unique and returning buyers, no identity.
        buyer_numbers: dict[str, int] = {}
        history = []
        for s in data["sales"]:
            buyer = None
            if s["buyer"] is not None:
                buyer = buyer_numbers.setdefault(s["buyer"], len(buyer_numbers) + 1)
            barrel_index = index.get((s["world"], s["dimension"], s["x"], s["y"], s["z"]), -1)
            if barrel_index >= 0:
                b = data["barrels"][barrel_index]
                if s["id"] <= b["history_after"] or (s["item"], s["variant"]) != (b["item"], b["variant"]):
                    barrel_index = -1
            history.append({
                "ts": s["ts"], "barrel": barrel_index,
                "quantity": s["quantity"], "revenue": s["revenue"], "estimated": bool(s["estimated"]),
                "buyer": buyer,
            })

        def window_stats(rows: list[dict]) -> dict:
            out = {}
            for name, span in WINDOWS.items():
                recent = [h for h in rows if h["ts"] >= now - span]
                known = [h["buyer"] for h in recent if h["buyer"] is not None]
                out[name] = {
                    "quantity": sum(h["quantity"] for h in recent),
                    "revenue": round(sum(h["revenue"] or 0.0 for h in recent), 2),
                    "sales": len(recent),
                    "buyers": len(set(known)),
                    "anonymousSales": len(recent) - len(known),
                }
            return out

        undercut_since: dict[tuple, dict[tuple, sqlite3.Row]] = {}
        for u in data["undercuts"]:
            undercut_since.setdefault((u["world"], u["dimension"], u["x"], u["y"], u["z"]), {})[
                (u["cdimension"], u["cx"], u["cy"], u["cz"])] = u

        own_places = set(places)
        listings_cache: dict[tuple[str, str], list[dict]] = {}
        barrels = []
        for i, b in enumerate(data["barrels"]):
            place = places[i]
            entry = {
                "world": b["world"], "dimension": b["dimension"], "x": b["x"], "y": b["y"], "z": b["z"],
                "item": b["item"], "variant": b["variant"], "key": _key(b["item"], b["variant"]),
                "count": b["count"], "maxStack": b["max_stack"], "payment": b["payment"],
                "price": b["price_per_item"], "signs": json.loads(b["signs_json"]),
                "slots": json.loads(b["slots_json"]) if b["slots_json"] else None,
                "soldOut": b["count"] <= 0, "lastSeen": b["last_seen"], "since": b["created_at"],
                "sales": window_stats([h for h in history if h["barrel"] == i]),
            }
            pair = (b["item"], b["variant"])
            if pair not in listings_cache:
                listings_cache[pair] = self._listings(b["item"], b["variant"], now)
            entry["competition"] = self._competition_summary(
                b, listings_cache[pair], own_places, undercut_since.get(place, {}))
            barrels.append(entry)
        return {"generatedAt": now, "barrels": barrels, "totals": window_stats(history), "history": history,
                "firstSale": data["firstSale"], "unread": data["unread"]}

    def _listings(self, item: str, variant: str, now: int) -> list[dict]:
        try:
            listings, _ = self.db.latest_listings(item, variant, now - COMPETITION_SECONDS, 200)
        except sqlite3.Error:
            return []
        return listings

    @staticmethod
    def _competition_summary(barrel: sqlite3.Row, listings: list[dict], own_places: set,
                             undercuts: dict[tuple, sqlite3.Row]) -> dict:
        others = [l for l in listings
                  if (l.get("world", ""), l["dimension"], l["x"], l["y"], l["z"]) not in own_places
                  and l.get("price") is not None]
        prices = sorted(l["price"] for l in others)
        mine = barrel["price_per_item"]
        result: dict[str, Any] = {"offers": len(others), "cheaper": 0, "rank": None, "cheapest": None,
                                  "median": None, "undercutSince": None}
        if prices:
            mid = len(prices) // 2
            result["median"] = prices[mid] if len(prices) % 2 else (prices[mid - 1] + prices[mid]) / 2
            best = min(others, key=lambda l: l["price"])
            result["cheapest"] = {"price": best["price"], "x": best["x"], "y": best["y"], "z": best["z"],
                                  "count": best.get("count"), "lastSeen": best.get("lastSeen")}
        if mine is not None:
            cheaper = [l for l in others if l["price"] < mine * (1 - PRICE_EPSILON)]
            result["cheaper"] = len(cheaper)
            result["rank"] = len(cheaper) + 1
            since = []
            for l in cheaper:
                known = undercuts.get((l["dimension"], l["x"], l["y"], l["z"]))
                since.append(known["first_seen"] if known is not None else l.get("lastSeen"))
            since = [t for t in since if t is not None]
            result["undercutSince"] = min(since) if since else None
        return result

    def site_snapshot(self, conn: sqlite3.Connection, uuid: str) -> dict:
        """Only the signed-in owner's stock and sold-out events; independent of mod acknowledgements."""
        barrels = conn.execute(
            "SELECT item, variant, dimension, x, y, z, count, price_per_item, last_seen FROM shop_barrels "
            "WHERE owner_uuid=? ORDER BY last_seen DESC, dimension, x, y, z LIMIT 200", (uuid,),
        )
        result = [
            {"item": r["item"], "key": _key(r["item"], r["variant"]), "dimension": r["dimension"],
             "x": r["x"], "y": r["y"], "z": r["z"],
             "soldOut": r["count"] == 0 and r["variant"] != UNRESOLVED_VARIANT,
             "stock": None if r["variant"] == UNRESOLVED_VARIANT else r["count"],
             "price": r["price_per_item"], "lastSeen": r["last_seen"]} for r in barrels
        ]
        events = conn.execute(
            "SELECT id, item, variant, dimension, x, y, z, ts FROM shop_events "
            "WHERE owner_uuid=? AND kind='sold_out' ORDER BY id DESC LIMIT 50", (uuid,),
        )
        return {"barrels": result, "sellouts": [
            {"id": r["id"], "item": r["item"], "key": _key(r["item"], r["variant"]),
             "dimension": r["dimension"], "x": r["x"], "y": r["y"], "z": r["z"], "ts": r["ts"]} for r in events
        ]}

    def events(self, uuid: str, *, after: int, limit: int, unread_only: bool) -> list[dict]:
        sql = "SELECT * FROM shop_events WHERE owner_uuid=? AND id>?"
        if unread_only:
            sql += " AND delivered=0"
        sql += " ORDER BY id DESC LIMIT ?" if not unread_only else " ORDER BY id LIMIT ?"
        with self.db._lock:
            rows = self.db._conn.execute(sql, (uuid, after, limit)).fetchall()
        return [{
            "id": row["id"], "ts": row["ts"], "since": row["since"], "kind": row["kind"],
            "world": row["world"], "dimension": row["dimension"], "x": row["x"], "y": row["y"], "z": row["z"],
            "item": row["item"], "variant": row["variant"], "key": _key(row["item"], row["variant"]),
            "quantity": row["quantity"], "revenue": row["revenue"], "estimated": bool(row["estimated"]),
            "delivered": bool(row["delivered"]),
            **({"price": row["price"], "myPrice": row["my_price"],
                "competitor": {"x": row["cx"], "y": row["cy"], "z": row["cz"]}} if row["kind"] == "undercut" else {}),
        } for row in rows]

    def state(self, uuid: str) -> dict:
        """How many barrels are tracked for this owner and how many events are unread.

        The mod polls for purchases only while there is something to report; both are indexed COUNTs."""
        with self.db._lock:
            tracked = self.db._conn.execute(
                "SELECT COUNT(*) FROM shop_barrels WHERE owner_uuid=?", (uuid,)).fetchone()[0]
            unread = self.db._conn.execute(
                "SELECT COUNT(*) FROM shop_events WHERE owner_uuid=? AND delivered=0", (uuid,)).fetchone()[0]
        return {"tracked": tracked, "unread": unread}

    def ack(self, uuid: str, up_to: int) -> int:
        return self.db._tx(lambda conn: conn.execute(
            "UPDATE shop_events SET delivered=1 WHERE owner_uuid=? AND id<=? AND delivered=0", (uuid, up_to),
        ).rowcount)

    def remove(self, uuid: str, place: tuple[str, str, int, int, int]) -> bool:
        def run(conn: sqlite3.Connection) -> bool:
            removed = conn.execute(
                "DELETE FROM shop_barrels WHERE owner_uuid=? AND world=? AND dimension=? AND x=? AND y=? AND z=?",
                (uuid, *place),
            ).rowcount > 0
            if removed:
                conn.execute("DELETE FROM shop_undercuts WHERE world=? AND dimension=? AND x=? AND y=? AND z=?",
                             place)
            return removed

        return self.db._tx(run)

    def purge(self, now: int | None = None) -> int:
        now = int(time.time()) if now is None else now

        def run(conn: sqlite3.Connection) -> int:
            deleted = 0
            if self.event_retention_seconds > 0:
                deleted = conn.execute("DELETE FROM shop_events WHERE ts<?",
                                       (now - self.event_retention_seconds,)).rowcount
            conn.execute("DELETE FROM shop_ingestions WHERE received_at<?", (now - INGESTION_RETENTION_SECONDS,))
            conn.execute("DELETE FROM shop_observation_clock WHERE received_at<?", (now - CLOCK_RETENTION_SECONDS,))
            conn.execute(
                "DELETE FROM shop_undercuts WHERE last_seen<? OR NOT EXISTS "
                "(SELECT 1 FROM shop_barrels b WHERE b.world=shop_undercuts.world "
                "AND b.dimension=shop_undercuts.dimension AND b.x=shop_undercuts.x "
                "AND b.y=shop_undercuts.y AND b.z=shop_undercuts.z)",
                (now - COMPETITION_SECONDS,),
            )
            return deleted

        return self.db._tx(run)
