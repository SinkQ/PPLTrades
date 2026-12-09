"""Persistent, browser-bound Minecraft pairing and opaque website sessions.

Only HMAC digests of credentials are stored. All state transitions share the
database's transaction lock and BEGIN IMMEDIATE also serializes other workers.
The browser lineage is not a credential: it lets a logout carrying an old cookie
revoke a session minted concurrently, without ever returning that session again.
"""

from __future__ import annotations

import hashlib
import hmac
import re
import secrets
import sqlite3
import time
from collections.abc import Callable
from typing import Any

from . import config
from .auth import Identity
from .db import Database

CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
CODE_RE = re.compile(r"^[A-HJ-NP-Z2-9]{12}$")
SECRET_RE = re.compile(r"^[A-Za-z0-9_-]{43}$")


class PairingNotFound(Exception):
    pass


class PairingUnavailable(Exception):
    pass


class SiteLoginStore:
    def __init__(self, db: Database, secret: str) -> None:
        self.db = db
        self._key = secret.encode("utf-8")

    def _hash(self, scope: str, value: str) -> str:
        return hmac.new(
            self._key, f"site-login:{scope}\0{value}".encode("utf-8"), hashlib.sha256,
        ).hexdigest()

    def _credential(self, scope: str, value: str | None) -> str:
        # Bound work for attacker-controlled cookie values; malformed cookies are
        # simply anonymous, and are replaced/cleared by the caller.
        return self._hash(scope, value) if value and SECRET_RE.fullmatch(value) else ""

    @staticmethod
    def _cleanup(conn: sqlite3.Connection, now: int) -> None:
        conn.execute("DELETE FROM site_login_pairings WHERE expires_at<=?", (now,))
        conn.execute("DELETE FROM site_login_sessions WHERE expires_at<=?", (now,))
        # Revoked rows keep their browser lineage until expiry too. An in-flight
        # logout using an old cookie must still find a concurrently rotated login.

    @staticmethod
    def _browser_ids(
        conn: sqlite3.Connection, pairing_hash: str, session_hash: str,
    ) -> list[str]:
        ids = []
        for table, value in (
            ("site_login_pairings", pairing_hash), ("site_login_sessions", session_hash),
        ):
            row = conn.execute(
                f"SELECT browser_id FROM {table} WHERE secret_hash=?", (value,),
            ).fetchone()
            if row and row["browser_id"] not in ids:
                ids.append(row["browser_id"])
        # The pairing cookie may expire while the successful status response is
        # in flight. Cleanup must not sever its link to the minted session.
        row = conn.execute(
            "SELECT browser_id FROM site_login_sessions WHERE pairing_hash=?", (pairing_hash,),
        ).fetchone()
        if row and row["browser_id"] not in ids:
            ids.append(row["browser_id"])
        return ids

    @staticmethod
    def _cancel_browsers(conn: sqlite3.Connection, ids: list[str], now: int) -> None:
        for browser_id in ids:
            conn.execute(
                "UPDATE site_login_pairings SET state='cancelled' "
                "WHERE browser_id=? AND state IN ('pending','approved')", (browser_id,),
            )
            conn.execute(
                "UPDATE site_login_sessions SET revoked_at=? "
                "WHERE browser_id=? AND revoked_at IS NULL", (now, browser_id),
            )

    @staticmethod
    def _revoke_banned(conn: sqlite3.Connection, uuid: str, now: int) -> bool:
        if conn.execute("SELECT 1 FROM bans WHERE uuid=?", (uuid,)).fetchone() is None:
            return False
        conn.execute(
            "UPDATE site_login_sessions SET revoked_at=? WHERE uuid=? AND revoked_at IS NULL",
            (now, uuid),
        )
        conn.execute(
            "UPDATE site_login_pairings SET state='cancelled' WHERE approved_uuid=?", (uuid,),
        )
        return True

    def start(
        self, nickname: str, origin: str, pairing: str | None, session: str | None,
    ) -> tuple[str, str, int]:
        def run(conn: sqlite3.Connection) -> tuple[str, str, int]:
            now = int(time.time())
            self._cleanup(conn, now)
            ids = self._browser_ids(
                conn, self._credential("pairing", pairing), self._credential("session", session),
            )
            self._cancel_browsers(conn, ids, now)
            if conn.execute("SELECT COUNT(*) FROM site_login_pairings").fetchone()[0] >= \
                    config.SITE_LOGIN_MAX_PAIRINGS:
                raise PairingUnavailable()
            for _ in range(5):
                code = "".join(secrets.choice(CODE_ALPHABET) for _ in range(12))
                code_hash = self._hash("code", code)
                if not conn.execute(
                    "SELECT 1 FROM site_login_pairings WHERE code_hash=?", (code_hash,),
                ).fetchone():
                    break
            else:
                raise PairingUnavailable()
            secret = secrets.token_urlsafe(32)
            digest = self._hash("pairing", secret)
            expires_at = now + config.SITE_LOGIN_TTL_SECONDS
            conn.execute(
                "INSERT INTO site_login_pairings "
                "(secret_hash,browser_id,code_hash,nickname,origin,expires_at,state) "
                "VALUES (?,?,?,?,?,?,'pending')",
                (digest, ids[0] if ids else digest, code_hash, nickname, origin, expires_at),
            )
            return code, secret, expires_at

        return self.db._tx(run, immediate=True)

    def _pending(
        self, conn: sqlite3.Connection, code: str, identity: Identity, now: int,
    ) -> sqlite3.Row:
        code = code.upper()
        if not CODE_RE.fullmatch(code):
            raise PairingNotFound()
        row = conn.execute(
            "SELECT * FROM site_login_pairings "
            "WHERE code_hash=? AND state='pending' AND expires_at>?",
            (self._hash("code", code), now),
        ).fetchone()
        if row is None or row["nickname"].lower() != identity.name.lower():
            raise PairingNotFound()
        # Recheck inside the same write transaction as approval (a ban may have
        # arrived after require_identity ran).
        if conn.execute("SELECT 1 FROM bans WHERE uuid=?", (identity.uuid,)).fetchone():
            raise PairingNotFound()
        return row

    def inspect(self, code: str, identity: Identity) -> dict[str, Any]:
        def run(conn: sqlite3.Connection) -> dict[str, Any]:
            row = self._pending(conn, code, identity, int(time.time()))
            return {
                "nickname": row["nickname"], "origin": row["origin"],
                "expiresAt": row["expires_at"],
            }

        return self.db._tx(run, immediate=True)

    def approve(self, code: str, identity: Identity) -> None:
        def run(conn: sqlite3.Connection) -> None:
            row = self._pending(conn, code, identity, int(time.time()))
            conn.execute(
                "UPDATE site_login_pairings SET state='approved',"
                "approved_uuid=?,approved_nickname=? WHERE secret_hash=?",
                (identity.uuid, identity.name, row["secret_hash"]),
            )

        self.db._tx(run, immediate=True)

    def status(
        self, pairing: str | None, session: str | None,
    ) -> tuple[str, dict[str, str] | None, str | None]:
        def run(conn: sqlite3.Connection) -> tuple[str, dict[str, str] | None, str | None]:
            now = int(time.time())
            row = conn.execute(
                "SELECT * FROM site_login_pairings WHERE secret_hash=? AND expires_at>?",
                (self._credential("pairing", pairing), now),
            ).fetchone()
            if row is None or row["state"] not in {"pending", "approved"}:
                return "expired", None, None
            if row["state"] == "pending":
                return "pending", None, None
            if self._revoke_banned(conn, row["approved_uuid"], now):
                return "expired", None, None
            self._cleanup(conn, now)
            if conn.execute("SELECT COUNT(*) FROM site_login_sessions").fetchone()[0] >= \
                    config.SITE_LOGIN_MAX_SESSIONS:
                raise PairingUnavailable()
            ids = self._browser_ids(
                conn, row["secret_hash"], self._credential("session", session),
            )
            self._cancel_browsers(conn, ids, now)
            secret = secrets.token_urlsafe(32)
            conn.execute(
                "INSERT INTO site_login_sessions "
                "(secret_hash,pairing_hash,browser_id,uuid,nickname,expires_at) VALUES (?,?,?,?,?,?)",
                (self._hash("session", secret), row["secret_hash"], row["browser_id"], row["approved_uuid"],
                 row["approved_nickname"], now + config.SITE_SESSION_TTL_SECONDS),
            )
            conn.execute(
                "UPDATE site_login_pairings SET state='consumed' WHERE secret_hash=?",
                (row["secret_hash"],),
            )
            return "authenticated", {
                "uuid": row["approved_uuid"], "nickname": row["approved_nickname"],
            }, secret

        return self.db._tx(run, immediate=True)

    def create_verified_session(
        self, uuid: str, nickname: str, pairing: str | None, session: str | None,
    ) -> str | None:
        """Mint a session for an identity verified out of band (mc-oauth code).

        Mirrors the approved-pairing branch of status(): the browser's earlier
        pairings/sessions are superseded, bans are rechecked in the same write
        transaction. Returns None for a banned account.
        """
        def run(conn: sqlite3.Connection) -> str | None:
            now = int(time.time())
            if self._revoke_banned(conn, uuid, now):
                return None
            self._cleanup(conn, now)
            if conn.execute("SELECT COUNT(*) FROM site_login_sessions").fetchone()[0] >= \
                    config.SITE_LOGIN_MAX_SESSIONS:
                raise PairingUnavailable()
            ids = self._browser_ids(
                conn, self._credential("pairing", pairing), self._credential("session", session),
            )
            self._cancel_browsers(conn, ids, now)
            secret = secrets.token_urlsafe(32)
            # A unique synthetic pairing link: no real pairing row ever matches it.
            origin_hash = self._hash("verified", secret)
            conn.execute(
                "INSERT INTO site_login_sessions "
                "(secret_hash,pairing_hash,browser_id,uuid,nickname,expires_at) VALUES (?,?,?,?,?,?)",
                (self._hash("session", secret), origin_hash, ids[0] if ids else origin_hash,
                 uuid, nickname, now + config.SITE_SESSION_TTL_SECONDS),
            )
            return secret

        return self.db._tx(run, immediate=True)

    def cancel(self, pairing: str | None) -> None:
        def run(conn: sqlite3.Connection) -> None:
            ids = self._browser_ids(conn, self._credential("pairing", pairing), "")
            self._cancel_browsers(conn, ids, int(time.time()))

        self.db._tx(run, immediate=True)

    def _active_account(
        self, conn: sqlite3.Connection, secret_hash: str, now: int,
    ) -> dict[str, str] | None:
        row = conn.execute(
            "SELECT uuid,nickname FROM site_login_sessions "
            "WHERE secret_hash=? AND revoked_at IS NULL AND expires_at>?",
            (secret_hash, now),
        ).fetchone()
        if row is None or self._revoke_banned(conn, row["uuid"], now):
            return None
        return dict(row)

    def session(self, secret: str | None) -> dict[str, str] | None:
        secret_hash = self._credential("session", secret)
        if not secret_hash:
            return None
        return self.db._tx(
            lambda conn: self._active_account(conn, secret_hash, int(time.time())), immediate=True,
        )

    def with_session(
        self, secret: str | None,
        action: Callable[[sqlite3.Connection, dict[str, str]], Any],
    ) -> Any | None:
        """Run private account work atomically with session/ban validation.

        The callback already owns the database lock and transaction: it must use
        the supplied connection, never call another Database transaction/method.
        None means unauthenticated; successful callbacks must return a value.
        """
        secret_hash = self._credential("session", secret)
        if not secret_hash:
            return None

        def run(conn: sqlite3.Connection) -> Any | None:
            account = self._active_account(conn, secret_hash, int(time.time()))
            return action(conn, account) if account is not None else None

        # Logout, account switching and bans use the same lock/BEGIN IMMEDIATE.
        return self.db._tx(run, immediate=True)

    def create_comment(
        self, secret: str | None, key: str, text: str, check: Callable[[str], None],
    ) -> dict | None:
        secret_hash = self._credential("session", secret)
        if not secret_hash:
            return None

        def run(conn: sqlite3.Connection) -> dict | None:
            now = int(time.time())
            account = self._active_account(conn, secret_hash, now)
            if account is None:
                return None
            check(account["uuid"])
            return self.db._insert_comment(conn, key, account["uuid"], account["nickname"], text, now)

        # A logout or ban committed before this write must prevent it.
        return self.db._tx(run, immediate=True)

    def logout(self, pairing: str | None, session: str | None) -> None:
        def run(conn: sqlite3.Connection) -> None:
            ids = self._browser_ids(
                conn, self._credential("pairing", pairing), self._credential("session", session),
            )
            self._cancel_browsers(conn, ids, int(time.time()))

        self.db._tx(run, immediate=True)
