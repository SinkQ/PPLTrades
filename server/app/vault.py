"""Local-only, physically administered vault; never imports manual portfolios.

All mutations run under BEGIN IMMEDIATE, including session-authorized receipts.
The immutable operation lines, event journal and balance-delta ledger commit
together. Market estimates are deliberately calculated outside the transaction.
"""

from __future__ import annotations

import re
import sqlite3
import time
import unicodedata
from collections.abc import Callable
from typing import Any

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from .db import Database
from .portfolio import MAX_ASSETS, _asset, validate_asset_id, value_portfolio

MAX_QUANTITY = 999_999_999_999
MAX_SAFE_INTEGER = 9_007_199_254_740_991
MAX_MEMBERS = 1000
MAX_OPERATIONS = 100
MAX_OPEN_WEB_WITHDRAWALS = 20
NICKNAME_RE = re.compile(r"[A-Za-z0-9_]{1,16}")
UUID_RE = re.compile(r"[0-9a-f]{32}")
REFERENCE_RE = re.compile(r"[A-Za-z0-9_-]{1,64}")


class EmptyIn(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class MemberIn(EmptyIn):
    nickname: str = Field(min_length=1, max_length=16)
    depositBox: str = Field(min_length=1, max_length=80)
    pickupBox: str = Field(min_length=1, max_length=80)

    @field_validator("nickname")
    @classmethod
    def _nickname(cls, value: str) -> str:
        if not NICKNAME_RE.fullmatch(value):
            raise ValueError("invalid nickname")
        return value

    @field_validator("depositBox", "pickupBox")
    @classmethod
    def _box(cls, value: str) -> str:
        value = unicodedata.normalize("NFKC", value).strip()
        if not value or len(value) > 80 or any(
            unicodedata.category(char)[0] == "C" or char in "\u2028\u2029" for char in value
        ):
            raise ValueError("expected a single-line box label without control characters")
        return value


class LineIn(EmptyIn):
    assetId: str = Field(min_length=1, max_length=64)
    quantity: int = Field(ge=1, le=MAX_QUANTITY)

    @field_validator("assetId")
    @classmethod
    def _asset(cls, value: str) -> str:
        return validate_asset_id(value)


class OperationLinesIn(EmptyIn):
    lines: list[LineIn] = Field(min_length=1, max_length=20)

    @model_validator(mode="after")
    def _lines(self) -> OperationLinesIn:
        if len({line.assetId for line in self.lines}) != len(self.lines):
            raise ValueError("duplicate asset lines")
        self.lines.sort(key=lambda line: line.assetId)
        return self


class PlayerWithdrawalIn(OperationLinesIn):
    requestId: str = Field(
        min_length=36, max_length=36,
        pattern=r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$",
    )


class OperationIn(OperationLinesIn):
    uuid: str = Field(min_length=32, max_length=36)
    reference: str = Field(min_length=1, max_length=64)

    @field_validator("uuid")
    @classmethod
    def _uuid(cls, value: str) -> str:
        if not re.fullmatch(
            r"(?:[0-9A-Fa-f]{32}|[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12})", value,
        ):
            raise ValueError("invalid uuid")
        return value.lower().replace("-", "")

    @field_validator("reference")
    @classmethod
    def _reference(cls, value: str) -> str:
        if not REFERENCE_RE.fullmatch(value):
            raise ValueError("reference must contain only ASCII letters, digits, underscore or hyphen")
        normalized = value.lower()
        if re.fullmatch(r"web-[0-9a-f]{32}", normalized):
            raise ValueError("reference is reserved for website requests")
        return normalized


# Installed only when PPLTRADES_LOCAL_SITE=1; no production migration or backfill.
# Separate statements avoid executescript's implicit transaction commits.
SCHEMA = (
    """
    CREATE TABLE IF NOT EXISTS vault_members (
        uuid TEXT PRIMARY KEY CHECK(length(uuid)=32 AND uuid NOT GLOB '*[^0-9a-f]*'),
        nickname TEXT NOT NULL,
        deposit_box TEXT NOT NULL,
        pickup_box TEXT NOT NULL,
        deposit_box_key TEXT NOT NULL UNIQUE,
        pickup_box_key TEXT NOT NULL UNIQUE
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS vault_member_assignments (
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND {MAX_SAFE_INTEGER}),
        uuid TEXT NOT NULL REFERENCES vault_members(uuid),
        nickname TEXT NOT NULL,
        deposit_box TEXT NOT NULL,
        pickup_box TEXT NOT NULL,
        actor TEXT NOT NULL CHECK(actor='admin'),
        created_at INTEGER NOT NULL
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS vault_balances (
        uuid TEXT NOT NULL REFERENCES vault_members(uuid),
        asset_id TEXT NOT NULL REFERENCES portfolio_assets(id),
        available INTEGER NOT NULL CHECK(typeof(available)='integer' AND available BETWEEN 0 AND {MAX_QUANTITY}),
        reserved INTEGER NOT NULL CHECK(typeof(reserved)='integer' AND reserved BETWEEN 0 AND {MAX_QUANTITY}),
        CHECK(available + reserved <= {MAX_QUANTITY}),
        PRIMARY KEY(uuid, asset_id)
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS vault_operations (
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND {MAX_SAFE_INTEGER}),
        uuid TEXT NOT NULL REFERENCES vault_members(uuid),
        kind TEXT NOT NULL CHECK(kind IN ('deposit','withdrawal')),
        status TEXT NOT NULL,
        reference TEXT NOT NULL CHECK(
            length(reference) BETWEEN 1 AND 64 AND reference=lower(reference)
            AND reference NOT GLOB '*[^a-z0-9_-]*'
        ),
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL CHECK(updated_at>=created_at),
        CHECK((kind='deposit' AND status='credited') OR
              (kind='withdrawal' AND status IN ('reserved','ready','completed','cancelled'))),
        UNIQUE(uuid, reference)
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_vault_operations_uuid_id ON vault_operations(uuid,id DESC)",
    f"""
    CREATE TABLE IF NOT EXISTS vault_operation_lines (
        operation_id INTEGER NOT NULL REFERENCES vault_operations(id),
        asset_id TEXT NOT NULL REFERENCES portfolio_assets(id),
        quantity INTEGER NOT NULL CHECK(typeof(quantity)='integer' AND quantity BETWEEN 1 AND {MAX_QUANTITY}),
        PRIMARY KEY(operation_id,asset_id)
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS vault_operation_events (
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND {MAX_SAFE_INTEGER}),
        operation_id INTEGER NOT NULL REFERENCES vault_operations(id),
        status TEXT NOT NULL CHECK(status IN ('credited','reserved','ready','completed','cancelled')),
        actor TEXT NOT NULL CHECK(actor IN ('admin','player')),
        created_at INTEGER NOT NULL,
        UNIQUE(operation_id,status)
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS vault_ledger (
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND {MAX_SAFE_INTEGER}),
        operation_id INTEGER NOT NULL,
        asset_id TEXT NOT NULL,
        status TEXT NOT NULL,
        available_delta INTEGER NOT NULL CHECK(
            typeof(available_delta)='integer' AND available_delta BETWEEN -{MAX_QUANTITY} AND {MAX_QUANTITY}
        ),
        reserved_delta INTEGER NOT NULL CHECK(
            typeof(reserved_delta)='integer' AND reserved_delta BETWEEN -{MAX_QUANTITY} AND {MAX_QUANTITY}
        ),
        created_at INTEGER NOT NULL,
        FOREIGN KEY(operation_id,asset_id) REFERENCES vault_operation_lines(operation_id,asset_id),
        FOREIGN KEY(operation_id,status) REFERENCES vault_operation_events(operation_id,status),
        UNIQUE(operation_id,asset_id,status)
    )
    """,
    """
    CREATE TRIGGER IF NOT EXISTS vault_operation_transition BEFORE UPDATE ON vault_operations
    WHEN NEW.id!=OLD.id OR NEW.uuid!=OLD.uuid OR NEW.kind!=OLD.kind
         OR NEW.reference!=OLD.reference OR NEW.created_at!=OLD.created_at
         OR NEW.updated_at<OLD.updated_at OR NOT (
             NEW.status=OLD.status OR
             (OLD.status='reserved' AND NEW.status IN ('ready','cancelled')) OR
             (OLD.status='ready' AND NEW.status='completed')
         )
    BEGIN SELECT RAISE(ABORT,'invalid vault operation transition'); END
    """,
    """
    CREATE TRIGGER IF NOT EXISTS vault_line_limit BEFORE INSERT ON vault_operation_lines
    WHEN (SELECT COUNT(*) FROM vault_operation_lines WHERE operation_id=NEW.operation_id)>=20
    BEGIN SELECT RAISE(ABORT,'vault operation line limit'); END
    """,
) + tuple(
    f"CREATE TRIGGER IF NOT EXISTS {table}_no_{action.lower()} BEFORE {action} ON {table} "
    "BEGIN SELECT RAISE(ABORT,'immutable vault journal'); END"
    for table in ("vault_member_assignments", "vault_operation_lines", "vault_operation_events", "vault_ledger")
    for action in ("UPDATE", "DELETE")
) + (
    "CREATE TRIGGER IF NOT EXISTS vault_operations_no_delete BEFORE DELETE ON vault_operations "
    "BEGIN SELECT RAISE(ABORT,'immutable vault operation'); END",
)


def _member(row: sqlite3.Row | None) -> dict | None:
    return None if row is None else {
        "uuid": row["uuid"], "nickname": row["nickname"],
        "depositBox": row["deposit_box"], "pickupBox": row["pickup_box"],
    }


def _balances(conn: sqlite3.Connection, uuid: str) -> list[dict]:
    return [
        {"assetId": row["asset_id"], "available": row["available"], "reserved": row["reserved"]}
        for row in conn.execute(
            "SELECT * FROM vault_balances WHERE uuid=? AND (available>0 OR reserved>0) "
            "ORDER BY asset_id LIMIT ?", (uuid, MAX_ASSETS),
        ).fetchall()
    ]


def _operations(conn: sqlite3.Connection, rows: list[sqlite3.Row]) -> list[dict]:
    if not rows:
        return []
    operations = {
        row["id"]: {
            "id": row["id"], "uuid": row["uuid"], "kind": row["kind"], "status": row["status"],
            "reference": row["reference"], "lines": [], "createdAt": row["created_at"],
            "updatedAt": row["updated_at"], "events": [],
        } for row in rows
    }
    marks = ",".join("?" for _ in operations)
    ids = list(operations)
    for row in conn.execute(
        f"SELECT * FROM vault_operation_lines WHERE operation_id IN ({marks}) ORDER BY asset_id", ids,
    ).fetchall():
        operations[row["operation_id"]]["lines"].append({
            "assetId": row["asset_id"], "quantity": row["quantity"],
        })
    for row in conn.execute(
        f"SELECT * FROM vault_operation_events WHERE operation_id IN ({marks}) ORDER BY id", ids,
    ).fetchall():
        operations[row["operation_id"]]["events"].append({
            "status": row["status"], "actor": row["actor"], "createdAt": row["created_at"],
        })
    return list(operations.values())


def _operation(conn: sqlite3.Connection, operation_id: int) -> dict:
    rows = conn.execute("SELECT * FROM vault_operations WHERE id=?", (operation_id,)).fetchall()
    if not rows:
        raise HTTPException(404, "operation not found")
    return _operations(conn, rows)[0]


def value_vault(snapshot: dict, items: dict) -> dict:
    """Reuse canonical weekly/manual pricing, but never manual position rows."""
    valued = value_portfolio({
        "assets": snapshot["assets"],
        "positions": [
            {"assetId": row["assetId"], "quantity": str(row["available"] + row["reserved"])}
            for row in snapshot["balances"] if row["available"] + row["reserved"] > 0
        ],
    }, items)
    values = {row["assetId"]: row["valueDiamonds"] for row in valued["positions"]}
    return {
        **snapshot,
        "assets": [
            {key: asset[key] for key in ("id", "name", "nameEn", "kind", "priceDiamonds", "priceSource")}
            for asset in valued["assets"]
        ],
        "balances": [{**row, "valueDiamonds": values.get(row["assetId"], "0")} for row in snapshot["balances"]],
        "summary": valued["summary"],
    }


class VaultStore:
    def __init__(self, db: Database) -> None:
        self.db = db

        def initialize(conn: sqlite3.Connection) -> None:
            for statement in SCHEMA:
                conn.execute(statement)

        db._tx(initialize, immediate=True)

    def _write(self, action: Callable[[sqlite3.Connection], Any]) -> Any:
        try:
            return self.db._tx(action, immediate=True)
        except sqlite3.IntegrityError:
            raise HTTPException(409, "vault constraint conflict") from None

    @staticmethod
    def snapshot(conn: sqlite3.Connection, account: dict) -> dict:
        uuid = account["uuid"]
        assets = conn.execute(
            "SELECT a.* FROM portfolio_assets a WHERE "
            "(a.active=1 AND (a.id='diamond' OR a.kind='item')) OR EXISTS "
            "(SELECT 1 FROM vault_balances b WHERE b.uuid=? AND b.asset_id=a.id) "
            "ORDER BY a.id LIMIT ?", (uuid, MAX_ASSETS),
        ).fetchall()
        rows = conn.execute(
            "SELECT * FROM vault_operations WHERE uuid=? "
            "ORDER BY CASE WHEN status IN ('reserved','ready') THEN 0 ELSE 1 END,id DESC LIMIT ?",
            (uuid, MAX_OPERATIONS),
        ).fetchall()
        return {
            "account": account,
            "membership": _member(conn.execute("SELECT * FROM vault_members WHERE uuid=?", (uuid,)).fetchone()),
            "assets": [_asset(row) for row in assets], "balances": _balances(conn, uuid),
            "operations": _operations(conn, rows),
        }

    def admin_snapshot(self, uuid: str | None) -> dict:
        def read(conn: sqlite3.Connection) -> dict:
            rows = conn.execute(
                "SELECT * FROM vault_operations " + ("WHERE uuid=? " if uuid else "") +
                "ORDER BY CASE WHEN status IN ('reserved','ready') THEN 0 ELSE 1 END,id DESC LIMIT ?",
                (uuid, MAX_OPERATIONS) if uuid else (MAX_OPERATIONS,),
            ).fetchall()
            return {
                "members": [_member(row) for row in conn.execute(
                    "SELECT * FROM vault_members ORDER BY nickname COLLATE NOCASE,uuid LIMIT ?", (MAX_MEMBERS,),
                ).fetchall()],
                "assets": [
                    {"id": row["id"], "name": row["name"], "nameEn": row["name_en"],
                     "kind": row["kind"], "active": bool(row["active"])}
                    for row in conn.execute(
                        "SELECT a.* FROM portfolio_assets a WHERE a.id='diamond' OR a.kind='item' OR EXISTS "
                        "(SELECT 1 FROM vault_balances b WHERE b.asset_id=a.id) ORDER BY a.id LIMIT ?", (MAX_ASSETS,),
                    ).fetchall()
                ],
                "balances": _balances(conn, uuid) if uuid else [], "operations": _operations(conn, rows),
            }

        return self.db._tx(read)

    @staticmethod
    def active_identity(conn: sqlite3.Connection, nickname: str, now: int) -> sqlite3.Row:
        # A nickname in a book, portfolio, old membership or pairing is not authority.
        identities = conn.execute(
            "SELECT uuid FROM site_login_sessions WHERE nickname=? COLLATE NOCASE "
            "AND revoked_at IS NULL AND expires_at>? GROUP BY uuid LIMIT 2", (nickname, now),
        ).fetchall()
        if not identities:
            raise HTTPException(404, "active verified identity not found")
        if len(identities) != 1:
            raise HTTPException(409, "ambiguous verified nickname")
        uuid = identities[0]["uuid"]
        if not UUID_RE.fullmatch(uuid):
            raise HTTPException(409, "invalid verified identity")
        return conn.execute(
            "SELECT uuid,nickname FROM site_login_sessions WHERE uuid=? AND nickname=? COLLATE NOCASE "
            "AND revoked_at IS NULL AND expires_at>? ORDER BY expires_at DESC,rowid DESC LIMIT 1",
            (uuid, nickname, now),
        ).fetchone()

    @staticmethod
    def _put_member(
        conn: sqlite3.Connection, uuid: str, body: MemberIn, now: int, previous: sqlite3.Row | None,
    ) -> dict:
        if previous is None and conn.execute("SELECT COUNT(*) FROM vault_members").fetchone()[0] >= MAX_MEMBERS:
            raise HTTPException(409, "member limit reached")
        member = {"uuid": uuid, "nickname": body.nickname, "depositBox": body.depositBox, "pickupBox": body.pickupBox}
        if _member(previous) == member:
            return member
        if previous is not None and (
            previous["deposit_box"] != body.depositBox or previous["pickup_box"] != body.pickupBox
        ) and conn.execute(
            "SELECT 1 FROM vault_operations WHERE uuid=? AND status IN ('reserved','ready') LIMIT 1", (uuid,),
        ).fetchone():
            raise HTTPException(409, "box assignment is locked by a pending withdrawal")
        conn.execute(
            "INSERT INTO vault_members (uuid,nickname,deposit_box,pickup_box,deposit_box_key,pickup_box_key) "
            "VALUES (?,?,?,?,?,?) ON CONFLICT(uuid) DO UPDATE SET nickname=excluded.nickname,"
            "deposit_box=excluded.deposit_box,pickup_box=excluded.pickup_box,"
            "deposit_box_key=excluded.deposit_box_key,pickup_box_key=excluded.pickup_box_key",
            (uuid, body.nickname, body.depositBox, body.pickupBox, body.depositBox.casefold(), body.pickupBox.casefold()),
        )
        conn.execute(
            "INSERT INTO vault_member_assignments (uuid,nickname,deposit_box,pickup_box,actor,created_at) "
            "VALUES (?,?,?,?,'admin',?)", (uuid, body.nickname, body.depositBox, body.pickupBox, now),
        )
        return member

    def put_member(self, body: MemberIn) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            now = int(time.time())
            identity = self.active_identity(conn, body.nickname, now)
            uuid = identity["uuid"]
            if conn.execute("SELECT 1 FROM bans WHERE uuid=?", (uuid,)).fetchone():
                raise HTTPException(403, "banned")
            previous = conn.execute("SELECT * FROM vault_members WHERE uuid=?", (uuid,)).fetchone()
            return self._put_member(conn, uuid, body.model_copy(update={"nickname": identity["nickname"]}), now, previous)

        return self._write(write)

    @staticmethod
    def ensure_office_member(conn: sqlite3.Connection, uuid: str, nickname: str, now: int) -> None:
        if conn.execute("SELECT 1 FROM vault_members WHERE uuid=?", (uuid,)).fetchone():
            return
        occupied = {row[0] for row in conn.execute(
            "SELECT deposit_box_key FROM vault_members UNION SELECT pickup_box_key FROM vault_members"
        )}

        def free_box(kind: str) -> str:
            base = f"office-{kind}-{uuid}"
            label = base
            suffix = 1
            while label in occupied:
                label = f"{base}-{suffix}"
                suffix += 1
            return label

        VaultStore._put_member(conn, uuid, MemberIn(
            nickname=nickname, depositBox=free_box("deposit"), pickupBox=free_box("pickup"),
        ), now, None)

    @staticmethod
    def _adjust(conn: sqlite3.Connection, uuid: str, asset_id: str, available_delta: int, reserved_delta: int) -> None:
        row = conn.execute(
            "SELECT available,reserved FROM vault_balances WHERE uuid=? AND asset_id=?", (uuid, asset_id),
        ).fetchone()
        available = (row["available"] if row else 0) + available_delta
        reserved = (row["reserved"] if row else 0) + reserved_delta
        if available < 0 or reserved < 0:
            raise HTTPException(409, "insufficient vault balance")
        if available + reserved > MAX_QUANTITY:
            raise HTTPException(409, "vault balance limit exceeded")
        if row is None and conn.execute(
            "SELECT COUNT(*) FROM vault_balances WHERE uuid=?", (uuid,),
        ).fetchone()[0] >= MAX_ASSETS:
            raise HTTPException(409, "vault asset limit reached")
        # MAX_ASSETS * MAX_QUANTITY < MAX_SAFE_INTEGER: the member's aggregate
        # integer holdings are bounded too, without SQLite sum/float overflow.
        conn.execute(
            "INSERT INTO vault_balances (uuid,asset_id,available,reserved) VALUES (?,?,?,?) "
            "ON CONFLICT(uuid,asset_id) DO UPDATE SET available=excluded.available,reserved=excluded.reserved",
            (uuid, asset_id, available, reserved),
        )

    @staticmethod
    def record_exchange_transfer(
        conn: sqlite3.Connection, custody_id: int, uuid: str, diamond_delta: int,
    ) -> None:
        """Adjust available whole diamonds and journal the linked exchange transfer."""
        if not conn.execute("SELECT 1 FROM vault_members WHERE uuid=?", (uuid,)).fetchone():
            raise HTTPException(404, "vault member not found")
        VaultStore._adjust(conn, uuid, "diamond", diamond_delta, 0)
        conn.execute(
            "INSERT INTO vault_exchange_transfers (custody_id,uuid,diamond_delta) VALUES (?,?,?)",
            (custody_id, uuid, diamond_delta),
        )

    @staticmethod
    def _event(conn: sqlite3.Connection, operation: dict, status: str, actor: str, now: int) -> None:
        conn.execute(
            "INSERT INTO vault_operation_events (operation_id,status,actor,created_at) VALUES (?,?,?,?)",
            (operation["id"], status, actor, now),
        )
        for line in operation["lines"]:
            quantity = line["quantity"]
            available, reserved = {
                "credited": (quantity, 0), "reserved": (-quantity, quantity),
                "ready": (0, 0), "completed": (0, -quantity), "cancelled": (quantity, -quantity),
            }[status]
            if available or reserved:
                VaultStore._adjust(conn, operation["uuid"], line["assetId"], available, reserved)
            conn.execute(
                "INSERT INTO vault_ledger "
                "(operation_id,asset_id,status,available_delta,reserved_delta,created_at) VALUES (?,?,?,?,?,?)",
                (operation["id"], line["assetId"], status, available, reserved, now),
            )

    def create_operation(self, body: OperationIn, kind: str) -> dict:
        if kind not in {"deposit", "withdrawal"}:
            raise ValueError("invalid operation kind")
        return self._write(lambda conn: self._create_operation(
            conn, body.uuid, body.reference, body.lines, kind, "admin",
        ))

    @staticmethod
    def player_withdrawal(conn: sqlite3.Connection, uuid: str, body: PlayerWithdrawalIn) -> dict:
        # Caller is already in the authenticated website-session transaction.
        reference = "web-" + body.requestId.replace("-", "")
        return VaultStore._create_operation(conn, uuid, reference, body.lines, "withdrawal", "player")

    @staticmethod
    def _create_operation(
        conn: sqlite3.Connection, uuid: str, reference: str, quantities: list[LineIn], kind: str, actor: str,
    ) -> dict:
        # A ban can stop new custody and site access, but must not strand
        # physical resources already owed to the player by the operator.
        if kind == "deposit" and conn.execute("SELECT 1 FROM bans WHERE uuid=?", (uuid,)).fetchone():
            raise HTTPException(403, "banned")
        if not conn.execute("SELECT 1 FROM vault_members WHERE uuid=?", (uuid,)).fetchone():
            raise HTTPException(404, "vault member not found")
        lines = [line.model_dump() for line in quantities]
        existing = conn.execute(
            "SELECT id FROM vault_operations WHERE uuid=? AND reference=?", (uuid, reference),
        ).fetchone()
        if existing:
            operation = _operation(conn, existing["id"])
            if operation["kind"] != kind or operation["lines"] != lines:
                raise HTTPException(409, "reference already used for a different operation")
            return operation
        if actor == "player" and conn.execute(
            "SELECT COUNT(*) FROM vault_operations WHERE uuid=? AND status IN ('reserved','ready')", (uuid,),
        ).fetchone()[0] >= MAX_OPEN_WEB_WITHDRAWALS:
            raise HTTPException(409, "pending withdrawal limit reached")
        for line in lines:
            asset = conn.execute(
                "SELECT id,kind,active FROM portfolio_assets WHERE id=?", (line["assetId"],),
            ).fetchone()
            if asset is None:
                raise HTTPException(404, "asset not found")
            if kind == "deposit" and (not asset["active"] or (asset["id"] != "diamond" and asset["kind"] != "item")):
                raise HTTPException(409, "only active physical vault assets can be deposited")
            # Catalog edits must not strand already held physical items.
        now = int(time.time())
        status = "credited" if kind == "deposit" else "reserved"
        cursor = conn.execute(
            "INSERT INTO vault_operations (uuid,kind,status,reference,created_at,updated_at) VALUES (?,?,?,?,?,?)",
            (uuid, kind, status, reference, now, now),
        )
        operation_id = cursor.lastrowid
        conn.executemany(
            "INSERT INTO vault_operation_lines (operation_id,asset_id,quantity) VALUES (?,?,?)",
            [(operation_id, line["assetId"], line["quantity"]) for line in lines],
        )
        VaultStore._event(conn, {"id": operation_id, "uuid": uuid, "lines": lines}, status, actor, now)
        return _operation(conn, operation_id)

    @staticmethod
    def transition(
        conn: sqlite3.Connection, operation_id: int, target: str, *, owner: str | None = None,
    ) -> dict:
        operation = _operation(conn, operation_id)
        if owner is not None and operation["uuid"] != owner:
            raise HTTPException(404, "operation not found")
        if operation["kind"] != "withdrawal":
            raise HTTPException(409, "not a withdrawal")
        # An applied transition may be replayed even after a later transition,
        # but cancelled withdrawals never acquired a 'ready' event.
        if any(event["status"] == target for event in operation["events"]):
            return operation
        required = {"ready": "reserved", "completed": "ready", "cancelled": "reserved"}.get(target)
        if required is None or operation["status"] != required:
            raise HTTPException(409, "invalid withdrawal transition")
        now = max(int(time.time()), operation["updatedAt"])
        conn.execute(
            "UPDATE vault_operations SET status=?,updated_at=? WHERE id=?", (target, now, operation_id),
        )
        VaultStore._event(conn, operation, target, "player" if owner is not None else "admin", now)
        return _operation(conn, operation_id)

    def admin_transition(self, operation_id: int, target: str) -> dict:
        return self._write(lambda conn: self.transition(conn, operation_id, target))
