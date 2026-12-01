"""Local-only, fully collateralized NTH/DIA spot limit orders.

The caller owns SiteLoginStore.with_session's BEGIN IMMEDIATE transaction.
Reservations use the physical vault's *same* balances, not a trading wallet or
manual portfolio. Every reserve, cancellation and trade has a conserved,
append-only delta journal. There is no credit, borrowing or short position.
"""

from __future__ import annotations

import sqlite3
import time
from typing import Literal

from fastapi import HTTPException
from pydantic import Field, model_validator

from .db import Database
from .vault import MAX_QUANTITY, MAX_SAFE_INTEGER, EmptyIn, VaultStore

MARKET = "NTH/DIA"
BASE = "netherite_ingot"
QUOTE = "diamond"
MAX_ACTIVE_ORDERS_PER_MEMBER = 50
MAX_ACTIVE_ORDERS = 1000
MAX_ORDER_HISTORY = 100
MAX_BOOK_LEVELS = 100
MAX_TRADES = 100


class OrderIn(EmptyIn):
    requestId: str = Field(
        min_length=36, max_length=36,
        pattern=r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$",
    )
    side: Literal["buy", "sell"]
    priceDiamonds: int = Field(ge=1, le=MAX_QUANTITY)
    quantity: int = Field(ge=1, le=MAX_QUANTITY)

    @model_validator(mode="after")
    def _exposure(self) -> OrderIn:
        if self.priceDiamonds > MAX_QUANTITY // self.quantity:
            raise ValueError("order notional exceeds vault quantity limit")
        return self


# Only installed after the local vault has been enabled/initialized.
# Each order's notional is <= MAX_QUANTITY and there are <= 1000 active
# orders: sums in book/exposure queries stay below MAX_SAFE_INTEGER.
SCHEMA = (
    f"""
    CREATE TABLE IF NOT EXISTS spot_orders (
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND {MAX_SAFE_INTEGER}),
        uuid TEXT NOT NULL REFERENCES vault_members(uuid),
        request_id TEXT NOT NULL,
        side TEXT NOT NULL CHECK(side IN ('buy','sell')),
        price_diamonds INTEGER NOT NULL CHECK(
            typeof(price_diamonds)='integer' AND price_diamonds BETWEEN 1 AND {MAX_QUANTITY}
        ),
        quantity INTEGER NOT NULL CHECK(typeof(quantity)='integer' AND quantity BETWEEN 1 AND {MAX_QUANTITY}),
        remaining INTEGER NOT NULL CHECK(typeof(remaining)='integer' AND remaining BETWEEN 0 AND quantity),
        status TEXT NOT NULL CHECK(status IN ('open','filled','cancelled')),
        created_at INTEGER NOT NULL,
        CHECK(price_diamonds <= {MAX_QUANTITY} / quantity),
        CHECK((status='filled' AND remaining=0) OR (status IN ('open','cancelled') AND remaining>0)),
        UNIQUE(uuid,request_id)
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_spot_orders_owner ON spot_orders(uuid,status,id DESC)",
    "CREATE INDEX IF NOT EXISTS idx_spot_orders_book ON spot_orders(side,price_diamonds,id) WHERE status='open'",
    f"""
    CREATE TABLE IF NOT EXISTS spot_trades (
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND {MAX_SAFE_INTEGER}),
        buy_order_id INTEGER NOT NULL REFERENCES spot_orders(id),
        sell_order_id INTEGER NOT NULL REFERENCES spot_orders(id),
        maker_order_id INTEGER NOT NULL REFERENCES spot_orders(id),
        taker_order_id INTEGER NOT NULL REFERENCES spot_orders(id),
        price_diamonds INTEGER NOT NULL CHECK(
            typeof(price_diamonds)='integer' AND price_diamonds BETWEEN 1 AND {MAX_QUANTITY}
        ),
        quantity INTEGER NOT NULL CHECK(typeof(quantity)='integer' AND quantity BETWEEN 1 AND {MAX_QUANTITY}),
        created_at INTEGER NOT NULL,
        CHECK(price_diamonds <= {MAX_QUANTITY} / quantity),
        CHECK(buy_order_id!=sell_order_id AND maker_order_id<taker_order_id),
        CHECK(maker_order_id IN (buy_order_id,sell_order_id) AND taker_order_id IN (buy_order_id,sell_order_id))
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS spot_events (
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND {MAX_SAFE_INTEGER}),
        order_id INTEGER NOT NULL REFERENCES spot_orders(id),
        trade_id INTEGER UNIQUE REFERENCES spot_trades(id),
        kind TEXT NOT NULL CHECK(kind IN ('placed','trade','cancelled')),
        reason TEXT NOT NULL CHECK(reason IN ('player','banned','market_disabled','balance_limit')),
        created_at INTEGER NOT NULL,
        CHECK((kind='trade' AND trade_id IS NOT NULL) OR (kind!='trade' AND trade_id IS NULL))
    )
    """,
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_spot_events_once ON spot_events(order_id,kind) WHERE kind!='trade'",
    f"""
    CREATE TABLE IF NOT EXISTS spot_ledger (
        event_id INTEGER NOT NULL REFERENCES spot_events(id),
        uuid TEXT NOT NULL REFERENCES vault_members(uuid),
        asset_id TEXT NOT NULL REFERENCES portfolio_assets(id) CHECK(asset_id IN ('diamond','netherite_ingot')),
        available_delta INTEGER NOT NULL CHECK(
            typeof(available_delta)='integer' AND available_delta BETWEEN -{MAX_QUANTITY} AND {MAX_QUANTITY}
        ),
        reserved_delta INTEGER NOT NULL CHECK(
            typeof(reserved_delta)='integer' AND reserved_delta BETWEEN -{MAX_QUANTITY} AND {MAX_QUANTITY}
        ),
        CHECK(available_delta!=0 OR reserved_delta!=0),
        PRIMARY KEY(event_id,uuid,asset_id)
    )
    """,
    """
    CREATE TRIGGER IF NOT EXISTS spot_order_transition BEFORE UPDATE ON spot_orders
    WHEN NEW.id!=OLD.id OR NEW.uuid!=OLD.uuid OR NEW.request_id!=OLD.request_id
         OR NEW.side!=OLD.side OR NEW.price_diamonds!=OLD.price_diamonds
         OR NEW.quantity!=OLD.quantity OR NEW.created_at!=OLD.created_at
         OR OLD.status!='open' OR NOT (
             (NEW.status='open' AND NEW.remaining<OLD.remaining) OR
             (NEW.status='filled' AND NEW.remaining=0) OR
             (NEW.status='cancelled' AND NEW.remaining=OLD.remaining)
         )
    BEGIN SELECT RAISE(ABORT,'invalid spot order transition'); END
    """,
    f"""
    CREATE TRIGGER IF NOT EXISTS spot_order_limit BEFORE INSERT ON spot_orders
    WHEN (SELECT COUNT(*) FROM spot_orders WHERE status='open')>={MAX_ACTIVE_ORDERS}
         OR (SELECT COUNT(*) FROM spot_orders WHERE uuid=NEW.uuid AND status='open')>={MAX_ACTIVE_ORDERS_PER_MEMBER}
    BEGIN SELECT RAISE(ABORT,'active spot order limit'); END
    """,
    """
    CREATE TRIGGER IF NOT EXISTS spot_trade_valid BEFORE INSERT ON spot_trades
    WHEN NOT EXISTS (
        SELECT 1 FROM spot_orders b JOIN spot_orders s ON s.id=NEW.sell_order_id
        WHERE b.id=NEW.buy_order_id AND b.side='buy' AND s.side='sell' AND b.uuid!=s.uuid
              AND b.status='open' AND s.status='open'
              AND NEW.quantity<=b.remaining AND NEW.quantity<=s.remaining
              AND NEW.price_diamonds BETWEEN s.price_diamonds AND b.price_diamonds
              AND ((NEW.maker_order_id=b.id AND NEW.price_diamonds=b.price_diamonds)
                   OR (NEW.maker_order_id=s.id AND NEW.price_diamonds=s.price_diamonds))
    )
    BEGIN SELECT RAISE(ABORT,'invalid spot trade'); END
    """,
    "CREATE TRIGGER IF NOT EXISTS spot_orders_no_delete BEFORE DELETE ON spot_orders "
    "BEGIN SELECT RAISE(ABORT,'immutable spot order'); END",
) + tuple(
    f"CREATE TRIGGER IF NOT EXISTS {table}_no_{action.lower()} BEFORE {action} ON {table} "
    "BEGIN SELECT RAISE(ABORT,'immutable spot journal'); END"
    for table in ("spot_trades", "spot_events", "spot_ledger")
    for action in ("UPDATE", "DELETE")
)


def _order(row: sqlite3.Row) -> dict:
    return {
        "id": row["id"], "side": row["side"], "priceDiamonds": row["price_diamonds"],
        "quantity": row["quantity"], "remaining": row["remaining"],
        "status": row["status"], "createdAt": row["created_at"],
    }


def _market_active(conn: sqlite3.Connection) -> bool:
    return conn.execute(
        "SELECT COUNT(*) FROM portfolio_assets WHERE active=1 "
        "AND ((id='diamond' AND kind='currency') OR (id='netherite_ingot' AND kind='item'))",
    ).fetchone()[0] == 2


def _holding(conn: sqlite3.Connection, uuid: str, asset: str) -> int:
    row = conn.execute(
        "SELECT available,reserved FROM vault_balances WHERE uuid=? AND asset_id=?", (uuid, asset),
    ).fetchone()
    return row["available"] + row["reserved"] if row else 0


def _journal(
    conn: sqlite3.Connection, order_id: int, kind: str, reason: str, now: int,
    deltas: list[tuple[str, str, int, int]], trade_id: int | None = None,
) -> None:
    totals: dict[str, int] = {}
    for _, asset, available, reserved in deltas:
        if type(available) is not int or type(reserved) is not int:
            raise RuntimeError("noninteger spot settlement")
        totals[asset] = totals.get(asset, 0) + available + reserved
    if any(totals.values()):
        raise RuntimeError("nonconserving spot settlement")
    event_id = conn.execute(
        "INSERT INTO spot_events (order_id,trade_id,kind,reason,created_at) VALUES (?,?,?,?,?)",
        (order_id, trade_id, kind, reason, now),
    ).lastrowid
    for uuid, asset, available, reserved in deltas:
        VaultStore._adjust(conn, uuid, asset, available, reserved)
        conn.execute(
            "INSERT INTO spot_ledger (event_id,uuid,asset_id,available_delta,reserved_delta) VALUES (?,?,?,?,?)",
            (event_id, uuid, asset, available, reserved),
        )


def _cancel(conn: sqlite3.Connection, order: sqlite3.Row, reason: str, now: int) -> None:
    asset = QUOTE if order["side"] == "buy" else BASE
    amount = order["remaining"] * (order["price_diamonds"] if order["side"] == "buy" else 1)
    conn.execute("UPDATE spot_orders SET status='cancelled' WHERE id=?", (order["id"],))
    _journal(conn, order["id"], "cancelled", reason, now, [(order["uuid"], asset, amount, -amount)])


class SpotStore:
    def __init__(self, db: Database) -> None:
        self.db = db

        def initialize(conn: sqlite3.Connection) -> None:
            for statement in SCHEMA:
                conn.execute(statement)
            self._reconcile(conn)

        db._tx(initialize, immediate=True)

    @staticmethod
    def _reconcile(conn: sqlite3.Connection) -> None:
        """Release banned/disabled makers; never depend on their website login.

        Runs at startup, on authenticated exchange work, and after API bans.
        Bans written directly to SQLite are reconciled on the next exchange
        read/write or restart. Existing operator withdrawals can then return the
        released physical resources even though the banned user cannot log in.
        Session expiry/logout alone deliberately does not cancel resting orders.
        """
        active = _market_active(conn)
        orders = conn.execute(
            "SELECT o.* FROM spot_orders o WHERE o.status='open' "
            + ("AND EXISTS (SELECT 1 FROM bans b WHERE b.uuid=o.uuid) " if active else "")
            + "ORDER BY o.id",
        ).fetchall()
        now = int(time.time())
        for order in orders:
            _cancel(conn, order, "banned" if active else "market_disabled", now)

    def reconcile(self) -> None:
        self.db._tx(self._reconcile, immediate=True)

    @staticmethod
    def snapshot(conn: sqlite3.Connection, uuid: str) -> dict:
        SpotStore._reconcile(conn)
        member = conn.execute("SELECT 1 FROM vault_members WHERE uuid=?", (uuid,)).fetchone()
        balances = {QUOTE: {"available": 0, "reserved": 0}, BASE: {"available": 0, "reserved": 0}} if member else {}
        for row in conn.execute(
            "SELECT asset_id,available,reserved FROM vault_balances WHERE uuid=? AND asset_id IN (?,?)",
            (uuid, QUOTE, BASE),
        ).fetchall():
            balances[row["asset_id"]] = {"available": row["available"], "reserved": row["reserved"]}
        book = {}
        for side, key, direction in (("buy", "bids", "DESC"), ("sell", "asks", "ASC")):
            book[key] = [
                {"priceDiamonds": row["price_diamonds"], "quantity": row["quantity"]}
                for row in conn.execute(
                    "SELECT price_diamonds,SUM(remaining) AS quantity FROM spot_orders "
                    f"WHERE status='open' AND side=? GROUP BY price_diamonds ORDER BY price_diamonds {direction} LIMIT ?",
                    (side, MAX_BOOK_LEVELS),
                ).fetchall()
            ]
        orders = conn.execute(
            "SELECT * FROM spot_orders WHERE uuid=? "
            "ORDER BY CASE WHEN status='open' THEN 0 ELSE 1 END,id DESC LIMIT ?", (uuid, MAX_ORDER_HISTORY),
        ).fetchall()
        trades = conn.execute("SELECT * FROM spot_trades ORDER BY id DESC LIMIT ?", (MAX_TRADES,)).fetchall()
        return {
            "market": MARKET, "balances": balances, "book": book,
            "orders": [_order(row) for row in orders],
            "trades": [
                {"id": row["id"], "priceDiamonds": row["price_diamonds"],
                 "quantity": row["quantity"], "createdAt": row["created_at"]} for row in trades
            ],
        }

    @staticmethod
    def place(conn: sqlite3.Connection, uuid: str, body: OrderIn) -> dict:
        if not conn.execute("SELECT 1 FROM vault_members WHERE uuid=?", (uuid,)).fetchone():
            raise HTTPException(404, "vault member not found")
        previous = conn.execute(
            "SELECT * FROM spot_orders WHERE uuid=? AND request_id=?", (uuid, body.requestId),
        ).fetchone()
        if previous is not None:
            if (previous["side"], previous["price_diamonds"], previous["quantity"]) != (
                body.side, body.priceDiamonds, body.quantity,
            ):
                raise HTTPException(409, "requestId already used for a different order")
            return _order(previous)
        if not _market_active(conn):
            raise HTTPException(409, "spot market is disabled")
        opposite = "sell" if body.side == "buy" else "buy"
        comparison = "<=" if body.side == "buy" else ">="
        # Reject *any* crossing own order, even if external liquidity would fill
        # the incoming quantity first. Check after idempotency, before mutation.
        if conn.execute(
            "SELECT 1 FROM spot_orders WHERE uuid=? AND status='open' AND side=? "
            f"AND price_diamonds{comparison}? LIMIT 1", (uuid, opposite, body.priceDiamonds),
        ).fetchone():
            raise HTTPException(409, "order would cross your own resting order")
        SpotStore._reconcile(conn)
        if conn.execute(
            "SELECT COUNT(*) FROM spot_orders WHERE uuid=? AND status='open'", (uuid,),
        ).fetchone()[0] >= MAX_ACTIVE_ORDERS_PER_MEMBER:
            raise HTTPException(409, "member active order limit reached")
        if conn.execute(
            "SELECT COUNT(*) FROM spot_orders WHERE status='open'",
        ).fetchone()[0] >= MAX_ACTIVE_ORDERS:
            raise HTTPException(409, "market active order limit reached")
        # Bound gross incoming exposure as well as the outgoing reservation.
        # Physical deposits can change capacity later; matching rechecks actual
        # capacity and safely releases a maker that can no longer receive.
        pending = conn.execute(
            "SELECT side,price_diamonds,remaining FROM spot_orders WHERE uuid=? AND status='open'", (uuid,),
        ).fetchall()
        incoming_nth = sum(row["remaining"] for row in pending if row["side"] == "buy")
        incoming_dia = sum(row["price_diamonds"] * row["remaining"] for row in pending if row["side"] == "sell")
        incoming_nth += body.quantity if body.side == "buy" else 0
        incoming_dia += body.priceDiamonds * body.quantity if body.side == "sell" else 0
        if (_holding(conn, uuid, BASE) + incoming_nth > MAX_QUANTITY
                or _holding(conn, uuid, QUOTE) + incoming_dia > MAX_QUANTITY):
            raise HTTPException(409, "spot incoming exposure limit exceeded")
        now = int(time.time())
        order_id = conn.execute(
            "INSERT INTO spot_orders (uuid,request_id,side,price_diamonds,quantity,remaining,status,created_at) "
            "VALUES (?,?,?,?,?,?,'open',?)",
            (uuid, body.requestId, body.side, body.priceDiamonds, body.quantity, body.quantity, now),
        ).lastrowid
        asset = QUOTE if body.side == "buy" else BASE
        amount = body.priceDiamonds * body.quantity if body.side == "buy" else body.quantity
        _journal(conn, order_id, "placed", "player", now, [(uuid, asset, -amount, amount)])
        SpotStore._match(conn, order_id, now)
        return _order(conn.execute("SELECT * FROM spot_orders WHERE id=?", (order_id,)).fetchone())

    @staticmethod
    def _match(conn: sqlite3.Connection, order_id: int, now: int) -> None:
        taker = conn.execute("SELECT * FROM spot_orders WHERE id=?", (order_id,)).fetchone()
        buying = taker["side"] == "buy"
        comparison, direction = ("<=", "ASC") if buying else (">=", "DESC")
        makers = conn.execute(
            "SELECT o.* FROM spot_orders o WHERE o.status='open' AND o.side=? AND o.id!=? "
            f"AND o.price_diamonds{comparison}? "
            "AND NOT EXISTS (SELECT 1 FROM bans b WHERE b.uuid=o.uuid) "
            f"ORDER BY o.price_diamonds {direction},o.id ASC",
            ("sell" if buying else "buy", order_id, taker["price_diamonds"]),
        ).fetchall()
        remaining = taker["remaining"]
        for maker in makers:
            if not remaining:
                break
            if maker["uuid"] == taker["uuid"]:
                raise RuntimeError("spot self trade")
            quantity = min(remaining, maker["remaining"])
            price = maker["price_diamonds"]
            # A later vault deposit may have used up the maker's incoming
            # capacity. Cancel rather than let that maker block the order book
            # or ever consume the other player's collateral without delivery.
            maker_asset = BASE if maker["side"] == "buy" else QUOTE
            maker_receives = quantity if maker_asset == BASE else price * quantity
            if _holding(conn, maker["uuid"], maker_asset) + maker_receives > MAX_QUANTITY:
                _cancel(conn, maker, "balance_limit", now)
                continue
            buy, sell = (taker, maker) if buying else (maker, taker)
            trade_id = conn.execute(
                "INSERT INTO spot_trades "
                "(buy_order_id,sell_order_id,maker_order_id,taker_order_id,price_diamonds,quantity,created_at) "
                "VALUES (?,?,?,?,?,?,?)", (buy["id"], sell["id"], maker["id"], order_id, price, quantity, now),
            ).lastrowid
            cost = price * quantity
            buy_reserve = buy["price_diamonds"] * quantity
            _journal(conn, order_id, "trade", "player", now, [
                (buy["uuid"], QUOTE, buy_reserve - cost, -buy_reserve),
                (buy["uuid"], BASE, quantity, 0),
                (sell["uuid"], BASE, 0, -quantity),
                (sell["uuid"], QUOTE, cost, 0),
            ], trade_id)
            remaining -= quantity
            maker_remaining = maker["remaining"] - quantity
            conn.execute(
                "UPDATE spot_orders SET remaining=?,status=? WHERE id=?",
                (maker_remaining, "open" if maker_remaining else "filled", maker["id"]),
            )
            conn.execute(
                "UPDATE spot_orders SET remaining=?,status=? WHERE id=?",
                (remaining, "open" if remaining else "filled", order_id),
            )

    @staticmethod
    def cancel(conn: sqlite3.Connection, uuid: str, order_id: int) -> dict:
        order = conn.execute("SELECT * FROM spot_orders WHERE id=? AND uuid=?", (order_id, uuid)).fetchone()
        if order is None:
            raise HTTPException(404, "order not found")
        if not conn.execute("SELECT 1 FROM vault_members WHERE uuid=?", (uuid,)).fetchone():
            raise HTTPException(404, "vault member not found")
        if order["status"] == "cancelled":
            return _order(order)
        if order["status"] != "open":
            raise HTTPException(409, "order cannot be cancelled")
        _cancel(conn, order, "player", int(time.time()))
        SpotStore._reconcile(conn)
        return _order(conn.execute("SELECT * FROM spot_orders WHERE id=?", (order_id,)).fetchone())
