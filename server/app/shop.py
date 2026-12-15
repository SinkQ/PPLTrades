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
retained as an ingestion receipt for durable retries (opaque ids for seven days from receipt). Legacy
reports use a five-second fingerprint tolerance for rounded-age retry drift; without stable ids,
rapid identical real states and replays cannot always be distinguished. A delayed observation that is
older than the place's current public state is acknowledged but discarded: it neither updates live shop
stock nor adds a historical price sample.
"""

from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import time
from typing import Any, Literal

from .db import Database
from .market import NICK_RE, seller_of
from .matching import EMPTY_ITEM, SOLD_OUT_VARIANT, UNRESOLVED_VARIANT
from .observations import admit_receipt, advance_public, capture_ms, visit_nonce, prune_receipts, record_outcome, reserve_order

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
    payment_known INTEGER NOT NULL DEFAULT 0,
    -- other products of the barrel at the same price (reports.co_items_json)
    co_items_json TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (world, dimension, x, y, z)
);
CREATE INDEX IF NOT EXISTS idx_shop_barrels_owner ON shop_barrels(owner_uuid);
DROP INDEX IF EXISTS idx_shop_barrels_competition;
CREATE INDEX IF NOT EXISTS idx_shop_barrels_competition_dim
    ON shop_barrels(world, dimension, item, variant, last_seen DESC) WHERE count>0 AND price_per_item>0;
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
    observation_order INTEGER NOT NULL DEFAULT 0,
    reporter_uuid TEXT NULL,
    capture_ms INTEGER NULL,
    PRIMARY KEY (world, dimension, x, y, z)
);
CREATE INDEX IF NOT EXISTS idx_shop_clock_received ON shop_observation_clock(received_at);
-- "/ppltrades friend add <nick>": a link exists only when both accounts named each other, so one player's
-- second account (or a partner) sees the other's barrels in "My barrels". Names are stored lowercase.
-- When the link first becomes mutual both rows are pinned to the other account's uuid (target_uuid):
-- from then on a rename keeps the link, and whoever takes a released name later does not inherit it.
CREATE TABLE IF NOT EXISTS shop_friends (
    requester_uuid TEXT NOT NULL,
    requester_name TEXT NOT NULL,
    target_name TEXT NOT NULL,
    target_uuid TEXT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY (requester_uuid, target_name)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_shop_friends_target ON shop_friends(target_name, requester_name);
"""

MAX_BARRELS_PER_OWNER = 200
MAX_FRIENDS = 10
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


_NAME_CHARS = "A-Za-z0-9_"


def sign_mentions(signs: list[list[str]], name: str) -> bool:
    """The nickname stands on a sign as a whole word (case-insensitive).

    Looser than sign_identifies_owner on purpose: used only to refuse visit evidence when the
    reporter may be the seller, where a false "mentioned" is the safe side.
    """
    if not name:
        return False
    pattern = re.compile(rf"(?<![{_NAME_CHARS}]){re.escape(name)}(?![{_NAME_CHARS}])", re.IGNORECASE)
    return any(pattern.search(line) for sign in signs for line in sign)


# Mods from this version on count the goods inside shulker boxes of a barrel (candidates carry inShulker,
# slots carry contents); older ones see only the boxes.
SHULKER_AWARE_VERSION = (1, 0, 6, 2)


def _mod_version(version: str) -> tuple[int, ...] | None:
    match = re.match(r"(\d+(?:\.\d+)*)", version or "")
    return tuple(int(part) for part in match.group(1).split(".")) if match else None


def is_shulker_box(item: str) -> bool:
    return item == "shulker_box" or item.endswith("_shulker_box")


def shulker_blind(mod_version: str, items: list[str], product: str) -> bool:
    """An old mod saw shulker boxes in a barrel whose product is something else: the goods may be
    inside them, so its stock count (and "sold out") is unknown, not zero. Unknown versions are trusted."""
    parsed = _mod_version(mod_version)
    if parsed is None or parsed >= SHULKER_AWARE_VERSION or is_shulker_box(product):
        return False
    return any(is_shulker_box(item) for item in items)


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
            if "payment_known" not in columns:
                db._conn.execute("ALTER TABLE shop_barrels ADD COLUMN payment_known INTEGER NOT NULL DEFAULT 0")
            if "co_items_json" not in columns:
                db._conn.execute("ALTER TABLE shop_barrels ADD COLUMN co_items_json TEXT NOT NULL DEFAULT ''")
            clock_columns = {r[1] for r in db._conn.execute("PRAGMA table_info(shop_observation_clock)")}
            for field, declaration in (("observation_order", "INTEGER NOT NULL DEFAULT 0"),
                                       ("reporter_uuid", "TEXT"), ("capture_ms", "INTEGER")):
                if field not in clock_columns:
                    db._conn.execute(f"ALTER TABLE shop_observation_clock ADD COLUMN {field} {declaration}")

            columns = {r[1] for r in db._conn.execute("PRAGMA table_info(shop_undercuts)")}
            if "last_seen" not in columns:
                db._conn.execute("ALTER TABLE shop_undercuts ADD COLUMN last_seen INTEGER NOT NULL DEFAULT 0")
                db._conn.execute("UPDATE shop_undercuts SET last_seen=first_seen")

    # --- ingest -----------------------------------------------------------------

    def observe(self, rows: list[dict[str, Any]]) -> int:
        """Compare report rows (already resolved, in arrival order) with the owners' barrels.

        Returns the number of new events."""

        def run(conn: sqlite3.Connection) -> int:
            created = 0
            for received in rows:
                row = dict(received, observation_order=reserve_order(conn))
                if self._receive(conn, row, None, None) == "processed":
                    legacy = self._legacy_ingestion(conn, row)
                    added = self._process_one(conn, row, legacy)
                    created += added
            return created

        return self.db._tx(run, immediate=True)

    def ingest(self, rows: list[dict[str, Any]], duplicate_window: int, *,
               changed_keys: set[tuple[str, str]] | None = None, outcomes: dict | None = None,
               secret: str | None = None) -> tuple[int, int, int]:
        """Commit each receipt with both projections; rows in a batch see previous rows."""
        def run(conn: sqlite3.Connection) -> tuple[int, int, int]:
            accepted = duplicates = unparsed = 0
            for received in rows:
                row = dict(received, observation_order=reserve_order(conn))
                status = self._receive(conn, row, outcomes, secret)
                if status != "processed":
                    if status == "duplicate":
                        duplicates += int(row.get("phase") != "close" or row["item"] == EMPTY_ITEM)
                    continue
                ts = row.get("observed_at", row["ts"])
                legacy = self._legacy_ingestion(conn, row)
                seen = legacy[1]
                if seen is not None and row["ts"] - ts > LEGACY_RETRY_DRIFT_SECONDS and seen[0] < row["ts"]:
                    duplicates += int(row.get("phase") != "close" or row["item"] == EMPTY_ITEM)
                    continue
                public = dict(row, ts=ts)
                generation = advance_public(conn, public)
                if generation is None:
                    continue  # processed, but superseded by newer knowledge
                self._process_one(conn, row, legacy)
                public.update(generation=generation, verified_close=row.get("verified_close", False))
                a, d, u = self.db.insert_reports([public], duplicate_window, connection=conn, changed_keys=changed_keys)
                accepted += a
                duplicates += d
                unparsed += u
            return accepted, duplicates, unparsed

        return self.db._tx(run, immediate=True)

    @staticmethod
    def _receive(conn: sqlite3.Connection, row: dict, outcomes: dict | None, secret: str | None) -> str:
        observation_id = row.get("observation_id")
        if observation_id is None:
            return "processed"
        status, reason = admit_receipt(conn, row["uuid"], observation_id, row["ts"], secret=secret)
        record_outcome(outcomes, observation_id, status, reason)
        return status

    def _process_one(self, conn: sqlite3.Connection, row: dict, legacy: tuple[str | None, sqlite3.Row | None]) -> int:
        if self._admit(conn, row, legacy) != "accepted":
            return 0
        row["verified_close"] = self._visit_evidence(conn, row)
        return self._observe_one(conn, row) + self._competition(conn, row)

    @staticmethod
    def _legacy_ingestion(conn: sqlite3.Connection, r: dict) -> tuple[str | None, sqlite3.Row | None]:
        if r.get("observation_id") is not None:
            return None, None
        ts = r.get("observed_at", r["ts"])
        # Do not fingerprint the receipt time, derived age or keyed buyer hash. A retry can
        # change these without changing the observation; a mod upgrade can change its version.
        content = {k: v for k, v in r.items()
                   if k not in {"ts", "observed_at", "observation_id", "buyer", "mod_version",
                                "observation_order", "capture_ms", "open_observation_id", "shulker_blind"}}
        token = "legacy:" + hashlib.sha256(
            json.dumps(content, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode(),
        ).hexdigest()
        seen = conn.execute(
            "SELECT received_at FROM shop_ingestions WHERE reporter_uuid=? AND token=? "
            "AND observed_at BETWEEN ? AND ? LIMIT 1",
            (r["uuid"], token, ts - LEGACY_RETRY_DRIFT_SECONDS, ts + LEGACY_RETRY_DRIFT_SECONDS),
        ).fetchone()
        return token, seen

    @staticmethod
    def _admit(
        conn: sqlite3.Connection, r: dict[str, Any], legacy: tuple[str | None, sqlite3.Row | None],
    ) -> Literal["accepted", "legacy_duplicate", "stale", "old", "untrusted"]:
        """The private seller gate: ownership, retry heuristics, and live-stock age."""
        ts = r.get("observed_at", r["ts"])
        if ts > r["ts"]:
            return "stale"
        token, seen = legacy
        place = (r.get("world", ""), r["dimension"], r["x"], r["y"], r["z"])
        captured = r.get("capture_ms")
        clock = conn.execute(
            "SELECT observed_at,observation_order,reporter_uuid,capture_ms FROM shop_observation_clock "
            "WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", place,
        ).fetchone()
        prev = conn.execute(
            "SELECT owner_uuid, owner_name, last_seen FROM shop_barrels "
            "WHERE world=? AND dimension=? AND x=? AND y=? AND z=?", place,
        ).fetchone()
        if clock is not None:
            if (ts, r["observation_order"]) < (clock["observed_at"], clock["observation_order"]):
                return "stale"
        if prev is not None and ts < prev["last_seen"]:
            return "stale"
        if seen is not None:
            return "legacy_duplicate"
        if r["ts"] - ts > MAX_OBSERVATION_AGE:
            return "old"
        if token is not None:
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
            "INSERT INTO shop_observation_clock (world,dimension,x,y,z,observed_at,received_at,observation_order,reporter_uuid,capture_ms) "
            "VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT(world, dimension, x, y, z) DO UPDATE SET "
            "observed_at=excluded.observed_at, received_at=excluded.received_at, observation_order=excluded.observation_order, "
            "reporter_uuid=excluded.reporter_uuid,capture_ms=excluded.capture_ms",
            (*place, ts, r["ts"], r["observation_order"], r["uuid"], captured),
        )
        return "accepted"

    @staticmethod
    def _visit_evidence(conn: sqlite3.Connection, r: dict[str, Any]) -> bool:
        """Link an empty close to one recent stocked open by the same non-owner.

        Receipts record the link even when that open did not need a public price row.
        A link is single-use, cannot cross places or signs, and must not contradict
        both readings when the payment delta is actually known.
        """
        captured = r.get("capture_ms")
        if captured is None or not seller_of(r["signs_json"]) or sign_mentions(json.loads(r["signs_json"]), r["name"]):
            return False
        scope = r.get("capture_scope")
        identity = r["observation_id"] if r.get("phase") == "open" else r.get("open_observation_id")
        nonce = visit_nonce(identity) if scope is not None else None
        if scope is not None and nonce is None:
            return False
        key = [r.get("world", ""), r["dimension"], r["x"], r["y"], r["z"], r["signs_json"]]
        if scope is not None:
            key.extend((scope, nonce))
        place = hashlib.sha256(json.dumps(key, ensure_ascii=False).encode()).hexdigest()
        if r.get("phase") == "open" and r["count"] > 0 and r.get("price_per_item") is not None:
            conn.execute("UPDATE report_receipts SET opened_place=?,opened_payment=?,opened_capture_ms=? "
                         "WHERE reporter_uuid=? AND observation_id=?",
                         (place, r.get("payment"), captured, r["uuid"], r["observation_id"]))
            return False
        if r.get("phase") != "close" or not _sold_out(r["item"], r["variant"]):
            return False
        if scope is None:
            opening = conn.execute("SELECT opened_payment,observation_id,opened_capture_ms FROM report_receipts "
                                   "WHERE reporter_uuid=? AND observation_id=? AND opened_place=?",
                                   (r["uuid"], identity, place)).fetchone()
            opened_at = capture_ms(identity)
        else:
            opening = conn.execute("SELECT opened_payment,observation_id,opened_capture_ms FROM report_receipts "
                                   "WHERE reporter_uuid=? AND opened_place=? LIMIT 1", (r["uuid"], place)).fetchone()
            opened_at = opening[2] if opening is not None else None
        if opening is None or opened_at is None or not 0 <= captured - opened_at <= 10 * 60 * 1000:
            return False
        if opening[1] == r["observation_id"]:
            return False
        conn.execute("UPDATE report_receipts SET opened_place=NULL,opened_payment=NULL,opened_capture_ms=NULL "
                     "WHERE reporter_uuid=? AND observation_id=?", (r["uuid"], opening[1]))
        return opening[0] is None or r.get("payment") is None or r["payment"] > opening[0]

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

        if r.get("shulker_blind"):
            # An old mod cannot see goods kept in shulker boxes: comparing its count with a modern
            # baseline would report sales and "sold out" while the boxes are still full. Keep the
            # baseline; the next modern reading compares against it.
            return 0

        events = 0
        # Co-products ("Удача/Шёлк"): their count in this reading, while the sign is the same.
        co_sales = []
        if prev["co_items_json"] and json.loads(prev["signs_json"]) == signs:
            held: dict[tuple[str, str], int] = {}
            if r["item"] != EMPTY_ITEM:
                for c in json.loads(r.get("candidates_json") or "[]"):
                    pair = (c.get("item"), c.get("variant", ""))
                    held[pair] = held.get(pair, 0) + int(c.get("count", 0))
            for co in json.loads(prev["co_items_json"]):
                sold_co = co["count"] - held.get((co["item"], co["variant"]), 0)
                if sold_co > 0:
                    co_sales.append((co, sold_co))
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
            previous_payment = prev["payment"] if prev["payment_known"] and not co_sales else None
            # With co-product sales in the same reading the payment change is shared: estimate by price.
            revenue, estimated = _revenue(sold, price, previous_payment, r.get("payment") if not co_sales else None)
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
        # A co-product can become the newly resolved primary item. Store that product boundary first
        # so the sale is included in its new history instead of being hidden by history_after.
        for co, sold_co in co_sales:
            revenue, estimated = _revenue(sold_co, co.get("price"), None, None)
            buyer = r.get("buyer") if r.get("phase") == "close" else None
            self._event(conn, {**dict(prev), "item": co["item"], "variant": co["variant"]}, "sale", ts,
                        prev["last_seen"], sold_co, revenue, estimated, buyer=buyer)
            events += 1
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
            "max_stack, payment, price_per_item, signs_json, slots_json, created_at, last_seen, history_after, payment_known, "
            "co_items_json) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(world, dimension, x, y, z) DO UPDATE SET "
            "owner_uuid=excluded.owner_uuid, owner_name=excluded.owner_name, item=excluded.item, "
            "variant=excluded.variant, count=excluded.count, max_stack=excluded.max_stack, "
            "payment=excluded.payment, price_per_item=excluded.price_per_item, signs_json=excluded.signs_json, "
            "slots_json=excluded.slots_json, created_at=excluded.created_at, last_seen=excluded.last_seen, "
            "history_after=excluded.history_after, payment_known=excluded.payment_known, "
            "co_items_json=excluded.co_items_json",
            (*place, owner_uuid or r["uuid"], owner_name or r["name"], item, variant, count, max_stack,
             payment, price, json.dumps(signs, ensure_ascii=False), slots, created_at, ts, history_after,
             int(r.get("payment") is not None), r.get("co_items_json") or ""),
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
                f"SELECT {columns} FROM shop_barrels INDEXED BY idx_shop_barrels_competition_dim "
                "WHERE world=? AND dimension=? AND item=? AND variant=? AND count>0 AND price_per_item>0 "
                "AND last_seen>=? ORDER BY last_seen DESC LIMIT ?",
                (world, r["dimension"], r["item"], r["variant"], cutoff, MAX_COMPETITION_TARGETS),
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
                    or barrel["dimension"] != r["dimension"]  # competition stays within one dimension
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

    def overview(self, uuid: str, now: int | None = None, name: str | None = None) -> dict:
        """The owner's barrels plus, when ``name`` is given, those of mutually linked accounts (friends)."""
        now = int(time.time()) if now is None else now

        def run(conn: sqlite3.Connection) -> dict:
            owners = [uuid, *(self._linked(conn, uuid, name) if name else {})]
            marks = ",".join("?" * len(owners))
            barrels = conn.execute(
                f"SELECT * FROM shop_barrels WHERE owner_uuid IN ({marks}) "
                "ORDER BY item, variant, world, dimension, x, y, z",
                owners,
            ).fetchall()
            sales = conn.execute(
                "SELECT id, item, variant, world, dimension, x, y, z, ts, quantity, revenue, estimated, buyer FROM shop_events "
                f"WHERE owner_uuid IN ({marks}) AND kind='sale' AND ts>=? ORDER BY ts DESC, id DESC LIMIT ?",
                (*owners, now - HISTORY_SECONDS, MAX_HISTORY_ROWS),
            ).fetchall()
            undercuts = conn.execute(
                "SELECT u.* FROM shop_undercuts u JOIN shop_barrels b ON b.world=u.world AND "
                "b.dimension=u.dimension AND b.x=u.x AND b.y=u.y AND b.z=u.z "
                f"WHERE b.owner_uuid IN ({marks}) AND u.last_seen>=?",
                (*owners, now - COMPETITION_SECONDS),
            ).fetchall()
            unread = conn.execute(
                "SELECT COUNT(*) FROM shop_events WHERE owner_uuid=? AND delivered=0", (uuid,),
            ).fetchone()[0]
            first_sale = conn.execute(
                f"SELECT MIN(ts) FROM shop_events WHERE owner_uuid IN ({marks}) AND kind='sale'", owners,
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
                products = {(b["item"], b["variant"])} | {
                    (c["item"], c["variant"]) for c in json.loads(b["co_items_json"] or "[]")}
                if s["id"] <= b["history_after"] or (s["item"], s["variant"]) not in products:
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
        listings_cache: dict[tuple[str, str, str, str], tuple[list[dict], bool]] = {}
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
            if b["co_items_json"]:
                # Other products of this barrel at the same price ("Удача/Шёлк").
                entry["coItems"] = [{"item": c["item"], "variant": c["variant"], "key": c["key"],
                                     "count": c["count"], "price": c["price"]}
                                    for c in json.loads(b["co_items_json"])]
            if b["owner_uuid"] != uuid:
                # A linked account's barrel: shown and counted, but only its owner can remove it.
                entry["owner"] = b["owner_name"]
            pair = (b["item"], b["variant"], b["world"], b["dimension"])
            if pair not in listings_cache:
                listings_cache[pair] = self._listings(*pair, now)
            listings, complete = listings_cache[pair]
            entry["competition"] = self._competition_summary(
                b, listings, own_places, undercut_since.get(place, {}), complete)
            barrels.append(entry)
        return {"generatedAt": now, "barrels": barrels, "totals": window_stats(history), "history": history,
                "firstSale": data["firstSale"], "unread": data["unread"]}

    def _listings(self, item: str, variant: str, world: str, dimension: str, now: int) -> tuple[list[dict], bool]:
        try:
            listings, after = self.db.latest_listings(item, variant, now - COMPETITION_SECONDS, 250,
                                                       place_scope=(world, dimension))
        except sqlite3.Error:
            return [], False
        return listings, after is None

    @staticmethod
    def _competition_summary(barrel: sqlite3.Row, listings: list[dict], own_places: set,
                             undercuts: dict[tuple, sqlite3.Row], complete: bool) -> dict:
        others = [l for l in listings
                  if (l.get("world", ""), l["dimension"], l["x"], l["y"], l["z"]) not in own_places
                  and l.get("price") is not None]
        prices = sorted(l["price"] for l in others)
        mine = barrel["price_per_item"]
        result: dict[str, Any] = {"offers": len(others), "cheaper": 0, "rank": None, "cheapest": None,
                                  "median": None, "undercutSince": None}
        if not complete:
            result["partial"] = True
        if prices:
            if complete:
                mid = len(prices) // 2
                result["median"] = prices[mid] if len(prices) % 2 else (prices[mid - 1] + prices[mid]) / 2
            best = min(others, key=lambda l: l["price"])
            result["cheapest"] = {"price": best["price"], "x": best["x"], "y": best["y"], "z": best["z"],
                                  "count": best.get("count"), "lastSeen": best.get("lastSeen")}
        if mine is not None:
            cheaper = [l for l in others if l["price"] < mine * (1 - PRICE_EPSILON)]
            result["cheaper"] = len(cheaper)
            result["rank"] = len(cheaper) + 1 if complete else None
            since = []
            for l in cheaper:
                known = undercuts.get((l["dimension"], l["x"], l["y"], l["z"]))
                since.append(known["first_seen"] if known is not None else l.get("lastSeen"))
            since = [t for t in since if t is not None]
            result["undercutSince"] = min(since) if since else None
        return result

    # --- linked accounts ("friends") -------------------------------------------------

    @staticmethod
    def _linked(conn: sqlite3.Connection, uuid: str, name: str) -> dict[str, str]:
        """uuid -> current name of every account linked both ways with this one."""
        me = name.lower()
        # Keep the stored name current: a renamed player stays linked only under the new name.
        conn.execute("UPDATE shop_friends SET requester_name=? WHERE requester_uuid=? AND requester_name<>?",
                     (me, uuid, me))
        # Pin requests that just became mutual by name. Already pinned rows never match by name again.
        for mine_target, other in conn.execute(
            "SELECT mine.target_name, theirs.requester_uuid FROM shop_friends mine "
            "JOIN shop_friends theirs ON theirs.requester_name=mine.target_name AND theirs.target_name=? "
            "AND (theirs.target_uuid IS NULL OR theirs.target_uuid=?) "
            "WHERE mine.requester_uuid=? AND mine.target_uuid IS NULL AND theirs.requester_uuid<>?",
            (me, uuid, uuid, uuid),
        ).fetchall():
            conn.execute("UPDATE shop_friends SET target_uuid=? WHERE requester_uuid=? AND target_name=?",
                         (other, uuid, mine_target))
            conn.execute("UPDATE shop_friends SET target_uuid=? WHERE requester_uuid=? AND target_name=?",
                         (uuid, other, me))
        rows = conn.execute(
            "SELECT theirs.requester_uuid, theirs.requester_name FROM shop_friends mine "
            "JOIN shop_friends theirs ON theirs.requester_uuid=mine.target_uuid AND theirs.target_uuid=? "
            "WHERE mine.requester_uuid=?",
            (uuid, uuid),
        ).fetchall()
        return {r[0]: r[1] for r in rows}

    def friends(self, uuid: str, name: str) -> dict:
        """Linked accounts and this account's own unanswered requests. Requests to it are never revealed."""
        def run(conn: sqlite3.Connection) -> dict:
            linked = self._linked(conn, uuid, name)
            asked = conn.execute(
                "SELECT target_name, target_uuid FROM shop_friends WHERE requester_uuid=? "
                "ORDER BY created_at, target_name", (uuid,),
            ).fetchall()
            return {"friends": [linked[r[1]] for r in asked if r[1] in linked],
                    "pending": [r[0] for r in asked if r[1] not in linked]}

        return self.db._tx(run, immediate=True)

    def add_friend(self, uuid: str, name: str, target: str, now: int | None = None) -> dict:
        """Returns {"status": "linked" | "pending" | "self" | "limit"} and the current lists."""
        now = int(time.time()) if now is None else now
        target = target.lower()
        if target == name.lower():
            return {"status": "self", **self.friends(uuid, name)}

        def run(conn: sqlite3.Connection) -> str:
            linked = self._linked(conn, uuid, name)
            if target in linked.values():
                return "linked"
            exists = conn.execute("SELECT 1 FROM shop_friends WHERE requester_uuid=? AND target_name=?",
                                  (uuid, target)).fetchone()
            if not exists:
                count = conn.execute("SELECT COUNT(*) FROM shop_friends WHERE requester_uuid=?",
                                     (uuid,)).fetchone()[0]
                if count >= MAX_FRIENDS:
                    return "limit"
                conn.execute("INSERT INTO shop_friends (requester_uuid, requester_name, target_name, created_at) "
                             "VALUES (?, ?, ?, ?)", (uuid, name.lower(), target, now))
            return "linked" if target in self._linked(conn, uuid, name).values() else "pending"

        status = self.db._tx(run, immediate=True)
        return {"status": status, **self.friends(uuid, name)}

    def remove_friend(self, uuid: str, name: str, target: str) -> dict:
        def run(conn: sqlite3.Connection) -> bool:
            # by the name asked for, or by a linked account's current name
            return conn.execute(
                "DELETE FROM shop_friends WHERE requester_uuid=? AND (target_name=? OR target_uuid IN "
                "(SELECT requester_uuid FROM shop_friends WHERE requester_name=? AND target_uuid=?))",
                (uuid, target.lower(), target.lower(), uuid)).rowcount > 0

        removed = self.db._tx(run, immediate=True)
        return {"removed": removed, **self.friends(uuid, name)}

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
            prune_receipts(conn, now)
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
