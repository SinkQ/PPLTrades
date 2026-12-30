"""Player API credentials; independent of browser, Minecraft and admin auth."""

import hashlib
import re
import secrets
import sqlite3
import time
from collections.abc import Callable
from typing import Annotated, Any, Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator

from .db import Database

ApiScope = Literal[
    "shop:read", "events:read", "events:ack", "barrels:remove",
    "wallet:read", "wallet:withdraw", "wallet:deposit",
    "observations:write",
]
SCOPES = ApiScope.__args__
MAX_ACTIVE_KEYS = 10
MAX_KEYS_PER_ACCOUNT = 50
TOKEN_PREFIX = "pplk_"
TOKEN_RE = re.compile(r"pplk_[0-9a-f]{64}")


class ApiKeyCreateIn(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    name: str = Field(min_length=1, max_length=80)
    scopes: list[ApiScope] = Field(min_length=1, max_length=len(SCOPES))
    days: int = Field(ge=1, le=365)
    confirmWithdrawal: bool = False

    @field_validator("name")
    @classmethod
    def _name(cls, name: str) -> str:
        name = name.strip()
        if not name or not name.isprintable():
            raise ValueError("name must be printable and nonblank")
        return name

    @field_validator("scopes")
    @classmethod
    def _scopes(cls, scopes: list[ApiScope]) -> list[ApiScope]:
        if len(set(scopes)) != len(scopes):
            raise ValueError("duplicate scope")
        return scopes


class ApiKeyRevokeIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    id: Annotated[str, Field(pattern=r"^[0-9a-f]{32}$")]


class ApiKeyStore:
    def __init__(self, db: Database) -> None:
        self.db = db

        def install(conn: sqlite3.Connection) -> None:
            conn.execute("""
                CREATE TABLE IF NOT EXISTS player_api_keys (
                    id TEXT PRIMARY KEY NOT NULL,
                    token_hash BLOB UNIQUE NOT NULL,
                    uuid TEXT NOT NULL,
                    nickname TEXT NOT NULL,
                    name TEXT NOT NULL,
                    scopes TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    last_used_at INTEGER,
                    revoked_at INTEGER
                )
            """)
            conn.execute("CREATE INDEX IF NOT EXISTS idx_player_api_keys_account "
                         "ON player_api_keys(uuid, created_at DESC, id DESC)")

        db._tx(install, immediate=True)

    @staticmethod
    def _metadata(row: sqlite3.Row) -> dict:
        return {
            "id": row["id"], "name": row["name"], "scopes": row["scopes"].split(),
            "createdAt": row["created_at"], "expiresAt": row["expires_at"],
            "lastUsedAt": row["last_used_at"], "revokedAt": row["revoked_at"],
        }

    def list(self, conn: sqlite3.Connection, uuid: str) -> list[dict]:
        return [self._metadata(row) for row in conn.execute(
            "SELECT id,name,scopes,created_at,expires_at,last_used_at,revoked_at FROM player_api_keys "
            "WHERE uuid=? ORDER BY created_at DESC,id DESC", (uuid,),
        )]

    def create(self, conn: sqlite3.Connection, account: dict[str, str], body: ApiKeyCreateIn) -> dict:
        if "wallet:withdraw" in body.scopes and not body.confirmWithdrawal:
            raise HTTPException(400, "withdrawal permission requires explicit confirmation")
        uuid = account["uuid"]
        now = int(time.time())
        active = conn.execute(
            "SELECT COUNT(*) FROM player_api_keys WHERE uuid=? AND revoked_at IS NULL AND expires_at>?",
            (uuid, now),
        ).fetchone()[0]
        if active >= MAX_ACTIVE_KEYS:
            raise HTTPException(409, "active API key limit reached")

        # Reserve one slot for the new key; never discard an active credential.
        conn.execute(
            "DELETE FROM player_api_keys WHERE id IN ("
            "SELECT id FROM player_api_keys WHERE uuid=? AND (revoked_at IS NOT NULL OR expires_at<=?) "
            "ORDER BY created_at DESC,id DESC LIMIT -1 OFFSET ?)",
            (uuid, now, MAX_KEYS_PER_ACCOUNT - active - 1),
        )
        key_id = secrets.token_hex(16)
        token = TOKEN_PREFIX + secrets.token_hex(32)
        row = conn.execute(
            "INSERT INTO player_api_keys(id,token_hash,uuid,nickname,name,scopes,created_at,expires_at) "
            "VALUES (?,?,?,?,?,?,?,?) RETURNING id,name,scopes,created_at,expires_at,last_used_at,revoked_at",
            (key_id, hashlib.sha256(token.encode("ascii")).digest(), uuid, account["nickname"],
             body.name, " ".join(body.scopes), now, now + body.days * 86400),
        ).fetchone()
        return {"key": self._metadata(row), "token": token}

    @staticmethod
    def revoke(conn: sqlite3.Connection, uuid: str, key_id: str) -> dict:
        updated = conn.execute(
            "UPDATE player_api_keys SET revoked_at=COALESCE(revoked_at,?) WHERE uuid=? AND id=?",
            (int(time.time()), uuid, key_id),
        )
        if not updated.rowcount:
            raise HTTPException(404, "API key not found")
        return {"revoked": True}

    def with_key(
        self, token: str, scope: ApiScope, action: Callable[[sqlite3.Connection, str, str], Any],
    ) -> Any:
        if not TOKEN_RE.fullmatch(token):
            raise HTTPException(401, "invalid API key")
        digest = hashlib.sha256(token.encode("ascii")).digest()

        def run(conn: sqlite3.Connection) -> Any:
            now = int(time.time())
            row = conn.execute(
                "SELECT id,uuid,nickname,scopes,last_used_at FROM player_api_keys "
                "WHERE token_hash=? AND revoked_at IS NULL AND expires_at>?", (digest, now),
            ).fetchone()
            if row is None:
                raise HTTPException(401, "invalid API key")
            uuid = row["uuid"]
            if conn.execute("SELECT 1 FROM bans WHERE uuid=?", (uuid,)).fetchone():
                raise HTTPException(403, "banned")
            if scope not in row["scopes"].split():
                raise HTTPException(403, "API key lacks required scope")
            if row["last_used_at"] is None or row["last_used_at"] < now:
                conn.execute("UPDATE player_api_keys SET last_used_at=? WHERE id=?", (now, row["id"]))
            return action(conn, uuid, row["nickname"])

        # With financial actions, revocation, expiry/auth checks, and the
        # wallet operation are serialized in the same SQLite transaction.
        return self.db._tx(run, immediate=True)
