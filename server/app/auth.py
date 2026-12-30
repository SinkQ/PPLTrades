"""Stateless HMAC tokens and one-time Mojang session challenges."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import secrets
import threading
import time
from dataclasses import dataclass

STANDARD_SCOPE = "standard"
FINANCIAL_SCOPE = "financial"
FINANCIAL_TOKEN_TTL_SECONDS = 600


def _b64e(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64d(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


@dataclass(frozen=True)
class Identity:
    uuid: str
    name: str
    exp: int


def _signature(secret: str, body: str, scope: str) -> bytes:
    # Keep the regular wire format/signature; older verifiers that ignore
    # unknown payload fields must still reject financial tokens.
    if scope == FINANCIAL_SCOPE:
        body = f"ppltrades-financial-v1:{body}"
    elif scope != STANDARD_SCOPE:
        raise ValueError("unknown token scope")
    return hmac.new(secret.encode("utf-8"), body.encode("ascii"), hashlib.sha256).digest()


def issue_token(secret: str, uuid: str, name: str, exp: int, *, scope: str = STANDARD_SCOPE) -> str:
    claims = {"uuid": uuid, "name": name, "exp": exp}
    if scope != STANDARD_SCOPE:
        claims["scope"] = scope
    payload = json.dumps(claims, separators=(",", ":"))
    body = _b64e(payload.encode("utf-8"))
    sig = _signature(secret, body, scope)
    return f"{body}.{_b64e(sig)}"


def verify_token(
    secret: str, token: str, now: float | None = None, *, scope: str = STANDARD_SCOPE,
) -> Identity | None:
    try:
        body, sig = token.split(".")
        expected = _signature(secret, body, scope)
        if not hmac.compare_digest(expected, _b64d(sig)):
            return None
        data = json.loads(_b64d(body))
        if not isinstance(data, dict) or data.get("scope", STANDARD_SCOPE) != scope:
            return None
        ident = Identity(uuid=str(data["uuid"]), name=str(data["name"]), exp=int(data["exp"]))
    except (ValueError, KeyError, TypeError, UnicodeError):
        return None
    if ident.exp <= (time.time() if now is None else now):
        return None
    return ident


def derive_session_server_id(server_id: str, client_nonce: str) -> str:
    """V2 Mojang proof: bind the issued challenge to the client's private nonce."""
    message = f"ppltrades-auth-v2:{server_id}:{client_nonce}".encode("ascii")
    return hashlib.sha256(message).hexdigest()[:40]


class ChallengeStore:
    """In-memory single-use serverIds with expiry."""

    def __init__(self, ttl_seconds: int, max_size: int = 50_000) -> None:
        self._ttl = ttl_seconds
        self._max = max_size
        self._items: dict[str, float] = {}
        self._lock = threading.Lock()

    def create(self) -> str:
        server_id = secrets.token_hex(20)
        now = time.monotonic()
        with self._lock:
            self._purge(now)
            if len(self._items) >= self._max:
                self._items.pop(next(iter(self._items)))
            self._items[server_id] = now + self._ttl
        return server_id

    def consume(self, server_id: str) -> bool:
        with self._lock:
            expiry = self._items.pop(server_id, None)
        return expiry is not None and expiry > time.monotonic()

    def _purge(self, now: float) -> None:
        expired = [k for k, exp in self._items.items() if exp <= now]
        for k in expired:
            del self._items[k]
