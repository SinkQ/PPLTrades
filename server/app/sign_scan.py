"""Sign-only observations: trade signs read around a player in the trading zone, without opening the barrel.

The mod reads every barrel sign it has loaded and sends the sign text with the product it recognized by name.
Such an observation has a price but no stock: nobody looked inside the barrel. It is kept apart from
``reports`` on purpose. Statistics and the seller dashboard never treat a scan as stock or a price witness.
Scans share public ordering with barrel observations, and can invalidate stock from a prior offer.

One row per barrel (the latest scan). The server re-checks the mod's guess: the price must parse and the
sign heading must name the product.
"""

from __future__ import annotations

import json
import os
import sqlite3
from typing import Any

from .db import Database
from .market import Barrel, is_hidden_market_item
from .matching import MIN_SCORE, SOLD_OUT_VARIANT, UNRESOLVED_VARIANT, _label, _sign_titles, _words, resolve_offer, score
from .observations import admit_receipt, advance_public, place_of, record_outcome, reserve_order
from .parser import has_rental_sign, parse_actual_offer, shulker_size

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

    def upsert(self, rows: list[dict[str, Any]], *, changed_keys: set[tuple[str, str]] | None = None,
               outcomes: dict | None = None, secret: str | None = None) -> tuple[int, int]:
        """Store the latest scan at each barrel. Return counts of admissible scans and changed rows."""

        def run(conn: sqlite3.Connection) -> tuple[int, int]:
            accepted = changed = 0
            for received in rows:
                r = dict(received)
                observation_id = r.get("observation_id")
                if observation_id is not None:
                    status, reason = admit_receipt(conn, r["uuid"], observation_id, r.get("received_at", r["ts"]),
                                                  scan=True, secret=secret)
                    record_outcome(outcomes, observation_id, status, reason)
                    if status != "processed":
                        continue
                place = place_of(r)
                old = conn.execute(
                    "SELECT signs_json,item,variant,max_stack,price_per_item,generation FROM sign_scans "
                    "WHERE dimension=? AND world=? AND x=? AND y=? AND z=?", place,
                ).fetchone()
                if old is None and r.get("only_known") and conn.execute(
                    "SELECT 1 FROM reports WHERE dimension=? AND world=? AND x=? AND y=? AND z=? LIMIT 1",
                    (r["dimension"], r["world"], r["x"], r["y"], r["z"]),
                ).fetchone() is None:
                    continue
                order = r["observation_order"] = reserve_order(conn)
                generation = advance_public(conn, r, scan=True)
                if generation is None:
                    continue
                accepted += not r.get("only_known", False)
                if old is None or tuple(old) != (r["signs_json"], r["item"], r["variant"],
                                                 r["max_stack"], r["price_per_item"], generation):
                    changed += 1
                if changed_keys is not None:
                    self.db.add_listing_keys(conn, place, changed_keys)
                    changed_keys.add((r["item"], r["variant"]))
                conn.execute(
                    "INSERT INTO sign_scans (world, dimension, x, y, z, item, variant, max_stack, signs_json, "
                    "price_per_item, ts, uuid, observation_order,capture_ms,generation) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                    "ON CONFLICT(dimension, world, x, y, z) DO UPDATE SET item=excluded.item, "
                    "variant=excluded.variant, max_stack=excluded.max_stack, signs_json=excluded.signs_json, "
                    "price_per_item=excluded.price_per_item, ts=excluded.ts, uuid=excluded.uuid, "
                    "observation_order=excluded.observation_order,capture_ms=excluded.capture_ms,generation=excluded.generation",
                    (r["world"], r["dimension"], r["x"], r["y"], r["z"], r["item"], r["variant"], r["max_stack"],
                     r["signs_json"], r["price_per_item"], r["ts"], r["uuid"], order, r.get("capture_ms"), generation),
                )
            return accepted, changed

        return self.db._tx(run, immediate=True)

    def listings(self, item: str, variant: str, since: int, limit: int = MAX_SIGN_LISTINGS) -> list[dict]:
        """Show a scan only if no relevant inventory observation is available for its offer."""
        if is_hidden_market_item(item, variant):
            return []
        where, params = self.db._world_filter("s")
        with self.db._lock:
            rows = self.db._conn.execute(
                "SELECT s.dimension, s.world, s.x, s.y, s.z, s.price_per_item, s.max_stack, s.signs_json, s.ts "
                "FROM sign_scans s "
                f"WHERE s.item=? AND s.variant=? AND s.ts>=? AND s.price_per_item>0 "
                f"AND s.uuid NOT IN (SELECT uuid FROM bans){where} "
                "AND NOT EXISTS (SELECT 1 FROM (SELECT r.ts,r.observation_order,r.generation FROM reports r "
                "WHERE r.dimension=s.dimension AND r.world=s.world "
                "AND r.x=s.x AND r.y=s.y AND r.z=s.z AND r.ts>=? AND r.uuid NOT IN (SELECT uuid FROM bans) "
                "ORDER BY r.ts DESC,r.observation_order DESC,r.id DESC LIMIT 1) last "
                "WHERE (last.ts,last.observation_order)>=(s.ts,s.observation_order) OR last.generation=s.generation) "
                "ORDER BY s.price_per_item, s.dimension, s.world, s.x, s.y, s.z LIMIT ?",
                (item, variant, since, *params, since, limit),
            ).fetchall()
        out = []
        for dimension, world, x, y, z, price, max_stack, signs_json, ts in rows:
            signs = json.loads(signs_json)
            if has_rental_sign(signs):
                continue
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

    def current_generations(self, since: int) -> dict[Barrel, tuple[int, int, int]]:
        """Sign generations can invalidate live stock; they are not sale or price samples."""
        where, params = self.db._world_filter()
        with self.db._lock:
            rows = self.db._conn.execute(
                "SELECT dimension,world,x,y,z,ts,observation_order,generation FROM sign_scans WHERE ts>=? "
                f"AND uuid NOT IN (SELECT uuid FROM bans){where}", (since, *params),
            ).fetchall()
        return {(f"{dimension}#{world}", x, y, z): (ts, order, generation)
                for dimension, world, x, y, z, ts, order, generation in rows}

    def purge_older_than(self, ts: int) -> int:
        return self.db._tx(lambda c: c.execute("DELETE FROM sign_scans WHERE ts<?", (ts,)).rowcount)

    def delete_of(self, uuid: str) -> int:
        def delete(conn):
            conn.execute("DELETE FROM sign_boundaries WHERE uuid=?", (uuid,))
            return conn.execute("DELETE FROM sign_scans WHERE uuid=?", (uuid,)).rowcount
        return self.db._tx(delete)
