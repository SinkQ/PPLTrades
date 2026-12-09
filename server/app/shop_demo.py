"""Demo data for the seller dashboard ("My barrels") on a local backend.

Seeds 30 days of believable trading for one player and can fire live events while the game is running:

    python -m app.shop_demo seed --nick YourNick [--db demo.db]
    python -m app.shop_demo sale --nick YourNick       # someone buys now -> toast in game
    python -m app.shop_demo undercut --nick YourNick   # a rival drops the netherite price
    python -m app.shop_demo soldout --nick YourNick    # gold gets bought out

Everything goes through ShopStore.observe(), the same code the /v1/reports endpoint uses, so the dashboard
shows exactly what real observations would produce. By default it uses server/demo.db and ignores DB_PATH.
An explicit --db path must be new or already marked as a database created by this demo tool.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import random
import sqlite3
import sys
import time
from dataclasses import dataclass
from pathlib import Path

import httpx

from .db import Database
from .shop import ShopStore

WORLD = "demo"
DIMENSION = "minecraft:overworld"
DAY = 86400
HOUR = 3600
DEFAULT_DEMO_DB_PATH = Path(__file__).resolve().parents[1] / "demo.db"
DEMO_DB_MARKER_TABLE = "shop_demo_metadata"
DEMO_DB_MARKER = "ppltrades-shop-demo-v1"


@dataclass
class Product:
    x: int
    item: str
    variant: str
    price: float          # diamonds per item
    sign: str             # second sign line
    max_stack: int
    stock: int            # restocked to this amount
    per_day: float        # purchases per day
    qty: tuple[int, ...]  # possible quantities per purchase
    restock: bool = True


PRODUCTS = [
    Product(100, "netherite_ingot", "", 9.0, "1 шт - 9 алм", 64, 32, 3.0, (1, 1, 2, 3)),
    Product(102, "gold_ingot", "", 0.25, "1 ст - 16 алм", 64, 1728, 4.0, (32, 64, 64, 128)),
    Product(104, "elytra", "", 40.0, "1 шт - 40 алм", 1, 3, 0.4, (1,)),
    Product(106, "enchanted_book", "mending=1", 12.0, "1 шт - 12 алм", 1, 10, 1.2, (1, 1, 2)),
    Product(108, "shulker_box", "", 18.0, "1 шт - 18 алм", 1, 12, 1.5, (1, 1, 2), restock=False),
]
RIVAL_X = 140
RIVAL_UUID = "f" * 32
OBSERVER_UUID = "e" * 32
# Evening peak, quiet night (local hours do not matter here: the mod converts to the player's zone).
HOUR_WEIGHTS = [0.2, 0.1, 0.1, 0.1, 0.1, 0.2, 0.3, 0.5, 0.7, 0.8, 0.9, 1.0,
                1.1, 1.2, 1.3, 1.4, 1.6, 1.9, 2.4, 2.8, 2.6, 2.0, 1.2, 0.5]


def resolve_uuid(nick: str) -> str:
    resp = httpx.get(f"https://api.mojang.com/users/profiles/minecraft/{nick}", timeout=10)
    if resp.status_code != 200:
        sys.exit(f"Could not resolve {nick} via Mojang (HTTP {resp.status_code}); pass --uuid instead")
    return resp.json()["id"]


def buyer_hash(n: int) -> str:
    return hashlib.sha256(f"demo-buyer-{n}".encode()).hexdigest()[:32]


class World:
    """Barrel states and an append-only list of observations, replayed in time order."""

    def __init__(self, db: Database, store: ShopStore, owner: str, nick: str) -> None:
        self.db, self.store, self.owner, self.nick = db, store, owner, nick

    def signs(self, p: Product, name: str, price_line: str | None = None) -> list[list[str]]:
        title = {"netherite_ingot": "Незерит", "gold_ingot": "Золото", "elytra": "Элитры",
                 "enchanted_book": "Починка", "shulker_box": "Шалкер"}[p.item]
        return [[title, price_line or p.sign, "", name]]

    def observe(self, *, ts: int, uuid: str, name: str, p: Product, x: int, count: int, payment: int,
                phase: str = "open", buyer: str | None = None, price: float | None = None,
                signs: list[list[str]] | None = None, public: bool = True) -> None:
        signs = signs or self.signs(p, self.nick)
        empty = count <= 0
        slots = []
        left = count
        for slot in range(27):
            if left <= 0:
                break
            n = min(left, p.max_stack)
            slots.append({"slot": slot, "item": p.item, "count": n})
            left -= n
        if payment > 0 and len(slots) < 27:
            slots.append({"slot": 26, "item": "diamond", "count": min(payment, 64)})
        row = {
            "ts": ts, "observed_at": ts, "uuid": uuid, "name": name, "server": "mc.pepeland.net", "world": WORLD,
            "dimension": DIMENSION, "x": x, "y": 64, "z": 0,
            "item": "air" if empty else p.item, "variant": "sold_out" if empty else p.variant,
            "count": max(count, 0), "max_stack": p.max_stack, "candidates_json": "", "distinct_items": 0 if empty else 1,
            "signs_json": json.dumps(signs, ensure_ascii=False), "price_per_item": None if empty else (price or p.price),
            "parse_error": None, "mod_version": "demo", "map_preview": None,
            "payment": payment, "phase": phase, "buyer": buyer,
            "slots_json": json.dumps(slots, separators=(",", ":")),
        }
        if (public and phase == "open") or empty:
            self.db.insert_reports([row], duplicate_window=0)
        self.store.observe([row])


def seed(world: World, now: int, rng: random.Random) -> None:
    start = now - 30 * DAY
    actions: list[tuple[int, int, callable]] = []  # (ts, order, action)
    order = 0

    def at(ts: int, fn) -> None:
        nonlocal order
        order += 1
        actions.append((ts, order, fn))

    buyers = list(range(1, 41))
    buyer_weights = [1 / math.sqrt(i) for i in buyers]  # a few regulars, many one-time buyers

    for p in PRODUCTS:
        state = {"count": p.stock, "payment": 0}
        # Generate purchase times hour by hour.
        times = []
        for h in range(30 * 24):
            ts = start + h * HOUR
            weekday = time.gmtime(ts).tm_wday
            rate = p.per_day / 24 * HOUR_WEIGHTS[time.gmtime(ts).tm_hour] / (sum(HOUR_WEIGHTS) / 24)
            rate *= 1.35 if weekday >= 5 else 1.0
            if p.item == "netherite_ingot" and ts >= now - 8 * DAY:
                rate *= 0.3  # undercut by a rival: sales drop
            if rng.random() < rate:
                times.append(ts + rng.randint(0, HOUR - 60))
        stop_restock = now - 3 * DAY

        # Initial claim by the owner.
        first = start + rng.randint(0, 2 * HOUR)
        at(first, lambda p=p, ts=first, s=state: world.observe(
            ts=ts, uuid=world.owner, name=world.nick, p=p, x=p.x, count=s["count"], payment=s["payment"]))
        for ts in sorted(t for t in times if t > first):
            def purchase(ts=ts, p=p, s=state) -> None:
                if s["count"] <= 0:
                    if not p.restock and ts >= stop_restock:
                        return
                    s["count"], s["payment"] = p.stock, 0
                    world.observe(ts=ts - 4, uuid=world.owner, name=world.nick, p=p, x=p.x,
                                  count=s["count"], payment=0, phase="close")
                qty = min(rng.choice(p.qty), s["count"])
                pay = round(qty * p.price)
                if rng.random() < 0.7:  # the buyer has the mod: open -> close
                    who = rng.choices(buyers, buyer_weights)[0]
                    uuid = hashlib.md5(f"b{who}".encode()).hexdigest()
                    world.observe(ts=ts - 2, uuid=uuid, name=f"Buyer{who}", p=p, x=p.x,
                                  count=s["count"], payment=s["payment"])
                    s["count"] -= qty
                    s["payment"] += pay
                    world.observe(ts=ts, uuid=uuid, name=f"Buyer{who}", p=p, x=p.x, count=s["count"],
                                  payment=s["payment"], phase="close", buyer=buyer_hash(who))
                else:  # bought without the mod: noticed by the next visitor with PPLTrades
                    s["count"] -= qty
                    s["payment"] += pay
                    # Detection time; the dashboard shows "between <previous look> and <now>".
                    world.observe(ts=ts, uuid=OBSERVER_UUID, name="Observer", p=p, x=p.x,
                                  count=s["count"], payment=s["payment"])
                # The owner collects diamonds now and then and tops up popular barrels.
                if s["payment"] > 300 or (p.restock and s["count"] < p.stock * 0.2):
                    s["payment"] = 0
                    if p.restock or ts < stop_restock:
                        s["count"] = p.stock
                    world.observe(ts=ts + 1, uuid=world.owner, name=world.nick, p=p, x=p.x,
                                  count=s["count"], payment=0, phase="close")
            at(ts, purchase)

    # The rival: netherite at 7 from 8 days ago, 6.5 from 3 days ago; gold more expensive (no undercut).
    nether, gold = PRODUCTS[0], PRODUCTS[1]
    for day in range(8, -1, -1):
        ts = now - day * DAY - 5 * HOUR
        line = "2 шт - 13 алм" if day <= 3 else "1 шт - 7 алм"
        price = 6.5 if day <= 3 else 7.0
        at(ts, lambda ts=ts, line=line, price=price: world.observe(
            ts=ts, uuid=RIVAL_UUID, name="Rival", p=nether, x=RIVAL_X, count=40, payment=0, price=price,
            signs=[["Незерит", line, "", "Rival"]]))
        at(ts + 60, lambda ts=ts: world.observe(
            ts=ts + 60, uuid=RIVAL_UUID, name="Rival", p=gold, x=RIVAL_X + 2, count=900, payment=0,
            price=0.3125, signs=[["Золото", "1 ст - 20 алм", "", "Rival"]]))

    for ts, _, fn in sorted(actions, key=lambda a: (a[0], a[1])):
        if ts <= now:
            fn()

    # Keep the newest events unread, so the "while you were away" summary shows up on join.
    with world.db._lock:
        world.db._conn.execute("UPDATE shop_events SET delivered=1 WHERE owner_uuid=? AND ts<?",
                               (world.owner, now - 6 * HOUR))


def current(world: World, p: Product) -> tuple[int, int]:
    with world.db._lock:
        row = world.db._conn.execute(
            "SELECT count, payment FROM shop_barrels WHERE world=? AND x=? AND owner_uuid=?",
            (WORLD, p.x, world.owner)).fetchone()
    if row is None:
        sys.exit("Run `seed` first")
    return row["count"], row["payment"] or 0


def live_sale(world: World, p: Product, qty: int | None = None) -> None:
    now = int(time.time())
    count, payment = current(world, p)
    if count <= 0:
        count, payment = p.stock, 0
        world.observe(ts=now - 2, uuid=world.owner, name=world.nick, p=p, x=p.x, count=count, payment=0,
                      phase="close")
    qty = min(qty or random.choice(p.qty), count)
    who = random.randint(1, 40)
    uuid = hashlib.md5(f"b{who}".encode()).hexdigest()
    world.observe(ts=now - 1, uuid=uuid, name=f"Buyer{who}", p=p, x=p.x, count=count, payment=payment)
    world.observe(ts=now, uuid=uuid, name=f"Buyer{who}", p=p, x=p.x, count=count - qty,
                  payment=payment + round(qty * p.price), phase="close", buyer=buyer_hash(who))
    print(f"Buyer{who} bought {qty} x {p.item}")


def _existing_demo_database(path: str) -> bool:
    """Return whether an existing non-empty SQLite file is marked as a demo database.

    Check read-only and before Database() so an accidental --db pointing at a production
    database cannot initialize/migrate it before being rejected.
    """
    db_path = Path(path)
    if not db_path.exists() or db_path.stat().st_size == 0:
        return False

    uri = f"{db_path.resolve().as_uri()}?mode=ro"
    conn: sqlite3.Connection | None = None
    try:
        conn = sqlite3.connect(uri, uri=True)
        has_marker = conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
            (DEMO_DB_MARKER_TABLE,),
        ).fetchone()
        if has_marker is None:
            return False
        row = conn.execute(
            f"SELECT marker FROM {DEMO_DB_MARKER_TABLE} WHERE id=1"
        ).fetchone()
        return row is not None and row[0] == DEMO_DB_MARKER
    except sqlite3.Error:
        # Fail closed for existing files that are not readable SQLite databases.
        return False
    finally:
        if conn is not None:
            conn.close()


def _mark_demo_database(db: Database, *, is_new: bool) -> None:
    """Mark a newly created database or verify the marker before any reset."""
    def mark(conn: sqlite3.Connection) -> None:
        has_marker = conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
            (DEMO_DB_MARKER_TABLE,),
        ).fetchone()
        if has_marker is None:
            if not is_new:
                raise SystemExit("Refusing to use an existing database without a shop-demo marker.")
            conn.execute(
                f"CREATE TABLE {DEMO_DB_MARKER_TABLE} "
                "(id INTEGER PRIMARY KEY CHECK (id=1), marker TEXT NOT NULL)"
            )
            conn.execute(
                f"INSERT INTO {DEMO_DB_MARKER_TABLE} (id, marker) VALUES (1, ?)",
                (DEMO_DB_MARKER,),
            )
            return

        row = conn.execute(
            f"SELECT marker FROM {DEMO_DB_MARKER_TABLE} WHERE id=1"
        ).fetchone()
        if row is None or row["marker"] != DEMO_DB_MARKER:
            raise SystemExit("Refusing to use an existing database without a valid shop-demo marker.")

    db._tx(mark, immediate=True)


def _reset_demo_data(db: Database) -> None:
    """Clear demo tables as one transaction; caller must have verified the demo marker."""
    def reset(conn: sqlite3.Connection) -> None:
        for table in ("shop_events", "shop_barrels", "shop_undercuts"):
            conn.execute(f"DELETE FROM {table} WHERE world=?", (WORLD,))
        conn.execute("DELETE FROM reports WHERE world=? AND mod_version='demo'", (WORLD,))

    db._tx(reset, immediate=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["seed", "sale", "undercut", "soldout"])
    parser.add_argument("--nick", required=True, help="your Minecraft nickname (it goes on the demo signs)")
    parser.add_argument("--uuid", help="your account UUID without dashes (default: looked up via Mojang)")
    parser.add_argument(
        "--db",
        default=str(DEFAULT_DEMO_DB_PATH),
        help=("dedicated demo SQLite database (default: %(default)s); DB_PATH is ignored. "
              "An existing database must have been initialized by this demo tool."),
    )
    parser.add_argument("--seed", type=int, default=7, help="random seed for reproducible demo data")
    args = parser.parse_args()

    db_is_demo = _existing_demo_database(args.db)
    db_path = Path(args.db)
    is_new_db = not db_path.exists() or db_path.stat().st_size == 0
    if not is_new_db and not db_is_demo:
        sys.exit(
            "Refusing to use an existing unmarked database. Choose a new demo-only --db path; "
            "DB_PATH is ignored."
        )

    uuid = (args.uuid or resolve_uuid(args.nick)).replace("-", "").lower()
    db = Database(args.db)
    _mark_demo_database(db, is_new=is_new_db)
    world = World(db, ShopStore(db), uuid, args.nick)
    now = int(time.time())
    if args.command == "seed":
        _reset_demo_data(db)
        seed(world, now, random.Random(args.seed))
        data = world.store.overview(uuid, now)
        month = data["totals"]["month"]
        print(f"Seeded {len(data['barrels'])} barrels, {month['sales']} purchases, "
              f"{month['revenue']} diamonds over 30 days, {data['unread']} unread events -> {args.db}")
    elif args.command == "sale":
        live_sale(world, random.choice([p for p in PRODUCTS if p.restock]))
    elif args.command == "soldout":
        gold = PRODUCTS[1]
        live_sale(world, gold, current(world, gold)[0])
    elif args.command == "undercut":
        nether = PRODUCTS[0]
        with db._lock:
            row = db._conn.execute("SELECT MIN(price) FROM shop_undercuts WHERE world=? AND x=? AND cx=?",
                                   (WORLD, nether.x, RIVAL_X)).fetchone()
        price = max(1.0, round((row[0] or nether.price) - 0.5, 2))
        world.observe(ts=now, uuid=RIVAL_UUID, name="Rival", p=nether, x=RIVAL_X, count=40, payment=0,
                      price=price, signs=[["Незерит", f"1 шт - {price:g} алм", "", "Rival"]])
        print(f"Rival now sells netherite at {price:g}")


if __name__ == "__main__":
    main()
