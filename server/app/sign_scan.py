"""Sign-only observations: trade signs read around a player in the trading zone, without opening the barrel.

The mod reads every barrel sign it has loaded and sends the sign text with the product it recognized by name.
Such an observation has a price but no stock: nobody looked inside the barrel. It is kept apart from
``reports`` on purpose. Statistics, the seller dashboard and the "current state" of a barrel use only real
barrel observations; a sign scan is shown in ``/v1/listings`` (``signListings``) only for barrels that nobody
opened with the mod since the sign got its current text.

One row per barrel (the latest scan). The server re-checks the mod's guess: the price must parse and the
sign heading must name the product.
"""

from __future__ import annotations

import json
import os
import sqlite3
from typing import Any

from .db import Database
from .market import is_hidden_market_item
from .matching import MIN_SCORE, SOLD_OUT_VARIANT, UNRESOLVED_VARIANT, _label, _sign_titles, _words, resolve_offer, score
from .parser import parse_actual_offer, shulker_size

SCHEMA = """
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
    PRIMARY KEY (dimension, world, x, y, z)
);
CREATE INDEX IF NOT EXISTS idx_sign_scans_key ON sign_scans(item, variant, ts);
CREATE INDEX IF NOT EXISTS idx_sign_scans_ts ON sign_scans(ts);
CREATE INDEX IF NOT EXISTS idx_reports_place_ts ON reports(dimension, world, x, y, z, ts);
"""

# A trading zone holds a few thousand barrels; a scan resends a barrel only when its text changes
# (or after several hours), so these limits leave a wide margin and stay apart from /v1/reports.
SCANS_PER_HOUR_PER_ACCOUNT = int(os.environ.get("SIGN_SCANS_PER_HOUR_PER_ACCOUNT", "5000") or 5000)
SCANS_PER_HOUR_PER_IP = int(os.environ.get("SIGN_SCANS_PER_HOUR_PER_IP", "10000") or 10000)
MAX_SCANS_PER_REQUEST = 100
MAX_SIGN_LISTINGS = 200


def resolve_scan(item: str, variant: str, max_stack: int, signs: list[list[str]]) -> float | None:
    """Price per item when the signs sell exactly this product, else None.

    The barrel content is unknown, so the mod's guess is treated as the only candidate and must survive the
    same rules as a real observation (sets, quoted products, "sold out" wording). On top of that, the sign
    heading has to name the product, so a wrong guess of the mod does not turn into a listing.
    """
    candidate = {"item": item, "variant": variant, "count": 1, "maxStack": max_stack}
    got_item, got_variant, _, _, price, error = resolve_offer([candidate], signs, candidate)
    if (error is not None or price is None or got_item != item or got_variant != variant
            or got_variant in (SOLD_OUT_VARIANT, UNRESOLVED_VARIANT)):
        return None
    headings = [_label(title) for title in _sign_titles(signs)]
    if score(item, variant, _words(" ".join(headings))) < MIN_SCORE:
        return None
    return price


class SignScanStore:
    def __init__(self, db: Database) -> None:
        self.db = db
        with db._lock:
            db._conn.executescript(SCHEMA)

    def upsert(self, rows: list[dict[str, Any]]) -> int:
        """Store the latest scan of each barrel. Returns how many rows changed (new barrel or new text)."""

        def run(conn: sqlite3.Connection) -> int:
            changed = 0
            for r in rows:
                old = conn.execute(
                    "SELECT signs_json, item, variant FROM sign_scans "
                    "WHERE dimension=? AND world=? AND x=? AND y=? AND z=?",
                    (r["dimension"], r["world"], r["x"], r["y"], r["z"]),
                ).fetchone()
                if old is None or tuple(old) != (r["signs_json"], r["item"], r["variant"]):
                    changed += 1
                conn.execute(
                    "INSERT INTO sign_scans (world, dimension, x, y, z, item, variant, max_stack, signs_json, "
                    "price_per_item, ts, uuid) VALUES (?,?,?,?,?,?,?,?,?,?,?,?) "
                    "ON CONFLICT(dimension, world, x, y, z) DO UPDATE SET item=excluded.item, "
                    "variant=excluded.variant, max_stack=excluded.max_stack, signs_json=excluded.signs_json, "
                    "price_per_item=excluded.price_per_item, ts=excluded.ts, uuid=excluded.uuid",
                    (r["world"], r["dimension"], r["x"], r["y"], r["z"], r["item"], r["variant"], r["max_stack"],
                     r["signs_json"], r["price_per_item"], r["ts"], r["uuid"]),
                )
            return changed

        return self.db._tx(run, immediate=True)

    def listings(self, item: str, variant: str, since: int, limit: int = MAX_SIGN_LISTINGS) -> list[dict]:
        """Barrels known only by their sign: no real observation since the sign got this text.

        A barrel opened with the mod is shown by the regular listing (with stock, or not at all when it is
        sold out or sells something else). The scan wins only when it is newer and the text differs: the
        seller has put up a new sign since then.
        """
        if is_hidden_market_item(item, variant):
            return []
        where, params = self.db._world_filter("s")
        with self.db._lock:
            rows = self.db._conn.execute(
                "SELECT s.dimension, s.world, s.x, s.y, s.z, s.price_per_item, s.max_stack, s.signs_json, s.ts "
                "FROM sign_scans s "
                f"WHERE s.item=? AND s.variant=? AND s.ts>=? AND s.uuid NOT IN (SELECT uuid FROM bans){where} "
                "AND COALESCE((SELECT r.ts<s.ts AND r.signs_json<>s.signs_json FROM reports r "
                "WHERE r.dimension=s.dimension AND r.world=s.world "
                "AND r.x=s.x AND r.y=s.y AND r.z=s.z AND r.ts>=? AND r.uuid NOT IN (SELECT uuid FROM bans) "
                "ORDER BY r.ts DESC, r.id DESC LIMIT 1), 1) "
                "ORDER BY s.price_per_item, s.dimension, s.world, s.x, s.y, s.z LIMIT ?",
                (item, variant, since, *params, since, limit),
            ).fetchall()
        out = []
        for dimension, world, x, y, z, price, max_stack, signs_json, ts in rows:
            signs = json.loads(signs_json)
            listing: dict[str, Any] = {
                "dimension": dimension, "x": x, "y": y, "z": z, "price": price, "maxStack": max_stack,
                "signs": signs, "lastSeen": ts, "stockUnknown": True,
            }
            if world:
                listing["world"] = world
            terms = parse_actual_offer(signs, max_stack, None, expected_price=price,
                                       shulker=shulker_size(item, max_stack))
            if terms is not None:
                listing.update({"packSize": terms.pack_size, "packPrice": terms.pack_price,
                                "signIndex": terms.sign_index})
            out.append(listing)
        return out

    def purge_older_than(self, ts: int) -> int:
        return self.db._tx(lambda c: c.execute("DELETE FROM sign_scans WHERE ts<?", (ts,)).rowcount)

    def delete_of(self, uuid: str) -> int:
        return self.db._tx(lambda c: c.execute("DELETE FROM sign_scans WHERE uuid=?", (uuid,)).rowcount)
