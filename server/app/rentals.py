"""Current rental offers, kept separate from sale-price listings."""

import json

from .db import Database
from .matching import EMPTY_ITEM, SOLD_OUT_VARIANT
from .parser import is_rental, normalize


def current_rentals(db: Database, since: int) -> list[dict]:
    """Return recognized rentals from the latest report at each position in the time window."""
    worlds = db.trading_worlds
    r_world = t_world = ""
    world_args: list[str] = []
    if worlds:
        marks = ",".join("?" for _ in worlds)
        r_world = f" AND (r.world IN ({marks}) OR r.world='')"
        t_world = f" AND (t.world IN ({marks}) OR t.world='')"
        world_args = list(worlds)

    with db._lock:
        rows = db._conn.execute(
            "SELECT r.dimension, r.world, r.x, r.y, r.z, r.item, r.variant, r.signs_json, r.ts, "
            "r.observation_order, r.generation "
            "FROM reports r "
            "WHERE r.ts>=? AND r.uuid NOT IN (SELECT uuid FROM bans)"
            f"{r_world} AND r.id=(SELECT t.id FROM reports t "
            "WHERE t.dimension=r.dimension AND t.world=r.world AND t.x=r.x AND t.y=r.y AND t.z=r.z "
            "AND t.ts>=? AND t.uuid NOT IN (SELECT uuid FROM bans)"
            f"{t_world} ORDER BY t.ts DESC, t.observation_order DESC, t.id DESC LIMIT 1) "
            "AND NOT EXISTS (SELECT 1 FROM sign_scans s WHERE s.dimension=r.dimension AND s.world=r.world "
            "AND s.x=r.x AND s.y=r.y AND s.z=r.z AND (s.ts,s.observation_order)>(r.ts,r.observation_order) "
            "AND s.generation<>r.generation AND s.uuid NOT IN (SELECT uuid FROM bans)) "
            "ORDER BY r.ts DESC, r.observation_order DESC, r.id DESC",
            (since, *world_args, since, *world_args),
        ).fetchall()

    rentals: list[dict] = []
    for row in rows:
        if row["item"] == EMPTY_ITEM or row["variant"] == SOLD_OUT_VARIANT:
            continue
        try:
            signs = json.loads(row["signs_json"])
        except (TypeError, ValueError):
            continue
        if not isinstance(signs, list):
            continue

        conditions = []
        for sign in signs:
            if not isinstance(sign, list) or not all(isinstance(line, str) for line in sign):
                continue
            if is_rental(normalize(" ".join(sign))):
                conditions.append("\n".join(sign))
        if not conditions:
            continue

        listing = {
            "item": row["item"],
            "variant": row["variant"],
            "conditions": conditions,
            "dimension": row["dimension"],
            "x": row["x"],
            "y": row["y"],
            "z": row["z"],
            "lastSeen": row["ts"],
        }
        if row["world"]:
            listing["world"] = row["world"]
        rentals.append(listing)
    return rentals
