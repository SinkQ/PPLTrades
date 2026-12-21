"""PPLTrades price collection service."""

# No `from __future__ import annotations` here: FastAPI must resolve the
# Annotated[..., Depends(local_function)] hints at definition time.
import asyncio
import base64
import binascii
import hashlib
import hmac
import ipaddress
import io
import json
import logging
import math
import os
import re
import sqlite3
import sys
import tempfile
import threading
import time
import unicodedata
from collections import OrderedDict
from concurrent.futures import Future
from contextlib import asynccontextmanager
from enum import Enum
from pathlib import Path
from typing import Annotated, Any, AsyncIterator, Callable
from urllib.parse import urlsplit

import httpx
from fastapi import Depends, FastAPI, Header, HTTPException, Path as ApiPath, Query, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse, Response
from PIL import Image
from starlette.background import BackgroundTask
from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator
from starlette.staticfiles import StaticFiles
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from . import config
from .api_keys import ApiKeyCreateIn, ApiKeyRevokeIn, ApiKeyStore, ApiScope, SCOPES as API_KEY_SCOPES
from .avatars import BROWSER_TTL_SECONDS, NEGATIVE_TTL_SECONDS, AvatarOverloaded, AvatarService, normalize_avatar_uuid
from .auth import (
    FINANCIAL_SCOPE, FINANCIAL_TOKEN_TTL_SECONDS, STANDARD_SCOPE, ChallengeStore, Identity,
    derive_session_server_id, issue_token, verify_token,
)
from .comment_moderation import contains_blocked_word
from .config import Settings
from .db import Database
from .market import NICK_RE, key_analysis, market_stats
from .players import PROFILE_LOOKBACK, build_profiles, profile_details
from .matching import EMPTY_ITEM, map_set_stock, resolve_offer, resolve_shulker_map_set
from .rentals import current_rentals
from .sign_scan import (MAX_SCANS_PER_REQUEST, MAX_SIGN_LISTINGS, SCANS_PER_HOUR_PER_ACCOUNT,
                        SCANS_PER_HOUR_PER_IP, SignScanStore, resolve_scan)
from .observations import (ACK_VERSION, RETRY_SECONDS, LegacyDeliveryError, capture_ms, observed_at,
                           record_outcome, window_for)
from .portfolio import AssetIn, PortfolioStore, PositionIn, validate_asset_id, value_portfolio
from .ratelimit import RateLimiter
from .shop import ShopStore, shulker_blind
from .site_login import PairingNotFound, PairingUnavailable, SiteLoginStore
from .spot import OrderIn as SpotOrderIn, SpotStore
from .paper import Action as PaperAction, PaperStore
from . import exchange as ex
from .exchange import ExchangeStore
from .stats import (HISTORY_RANGES, MAX_UPDATE_ROWS, WINDOWS, HistoryLimit, compute_stats, history,
                    history_updates)
from .vault import EmptyIn as VaultEmptyIn, MemberIn as VaultMemberIn, OperationIn as VaultOperationIn
from .vault import MAX_SAFE_INTEGER, VaultStore, value_vault
from .vault import PlayerWithdrawalIn

log = logging.getLogger("ppltrades")

ITEM_RE = re.compile(r"^[a-z0-9_./-]{1,64}$")
# comma-separated "name" or "name=level" parts; names may carry a namespace for modded entries
VARIANT_RE = re.compile(r"^[a-z0-9_./:-]+(=\d{1,3})?(,[a-z0-9_./:-]+(=\d{1,3})?)*$")
DIMENSION_RE = re.compile(r"^[a-z0-9_.-]+:[a-z0-9_./-]+$")
UUID_RE = re.compile(r"^[0-9a-f]{32}$")
USERNAME_RE = re.compile(r"^[A-Za-z0-9_]{1,16}$")
SERVER_ID_RE = re.compile(r"^[0-9a-f]{40}$")
CLIENT_NONCE_RE = re.compile(r"^[0-9a-f]{64}$")
MAX_MAP_PREVIEW_CHARS = 32_768
MAX_MAP_PREVIEW_BYTES = MAX_MAP_PREVIEW_CHARS // 4 * 3
# Shulker contents in a barrel slot preview: a few distinct goods, at most 27 stacks of 99.
MAX_SLOT_CONTENTS = 8
MAX_SHULKER_ITEMS = 27 * 99


# --- request models --------------------------------------------------------------


class CandidateIn(BaseModel):
    """One distinct item of the barrel (the server picks the product by the sign text)."""

    item: str
    variant: str = Field(default="", max_length=160)
    count: int = Field(ge=1, le=100_000)
    maxStack: int = Field(ge=1, le=99)
    # items per barrel slot when all slots of this item hold the same amount (e.g. 8): "слот" on the sign
    slotSize: int | None = Field(default=None, ge=1, le=99)
    # newer mods: the item was counted inside shulker boxes of the barrel ("1 шб" = 27 stacks of it)
    inShulker: bool | None = None

    @field_validator("item")
    @classmethod
    def _item(cls, v: str) -> str:
        v = v.removeprefix("minecraft:")
        if not ITEM_RE.match(v):
            raise ValueError("invalid item")
        return v

    @field_validator("variant")
    @classmethod
    def _variant(cls, v: str) -> str:
        if v and not VARIANT_RE.match(v):
            raise ValueError("invalid variant")
        return v


class SlotIn(BaseModel):
    """One occupied barrel slot (only used for the owner's barrel preview)."""

    model_config = ConfigDict(extra="ignore")

    slot: int = Field(ge=0, le=53)
    item: str
    count: int = Field(ge=1, le=99)
    # Newer mods, shulker boxes only: what is inside ([] = an empty box). Missing = unknown (old mods).
    # Purely a preview: malformed entries are dropped instead of rejecting the whole report.
    contents: list[dict] | None = None
    contentsMore: int | None = None

    @field_validator("item")
    @classmethod
    def _item(cls, v: str) -> str:
        v = v.removeprefix("minecraft:")
        if not ITEM_RE.match(v):
            raise ValueError("invalid item")
        return v

    @field_validator("contents", mode="before")
    @classmethod
    def _contents(cls, v: Any) -> list[dict] | None:
        if not isinstance(v, list):
            return None
        out: list[dict] = []
        for entry in v[:MAX_SLOT_CONTENTS]:
            if not isinstance(entry, dict):
                continue
            item, variant, count = entry.get("item"), entry.get("variant", ""), entry.get("count")
            if not isinstance(item, str) or not isinstance(variant, str) or isinstance(count, bool) \
                    or not isinstance(count, int) or not 1 <= count <= MAX_SHULKER_ITEMS:
                continue
            item = item.removeprefix("minecraft:")
            if not ITEM_RE.match(item) or len(variant) > 160 or (variant and not VARIANT_RE.match(variant)):
                continue
            out.append({"item": item, "variant": variant, "count": count} if variant
                       else {"item": item, "count": count})
        return out

    @field_validator("contentsMore", mode="before")
    @classmethod
    def _contents_more(cls, v: Any) -> int | None:
        if isinstance(v, bool) or not isinstance(v, int) or v <= 0:
            return None
        return min(v, MAX_SHULKER_ITEMS)


class CaptureIn(BaseModel):
    captureClock: str | None = Field(default=None, pattern=r"^[0-9a-f]{32}$")
    captureMs: int | None = Field(default=None, ge=0, le=2**53-1, strict=True)
    ageMs: int | None = Field(default=None, ge=0, le=60 * 86400 * 1000, strict=True)

    def capture(self, now_ms: int, modern: bool) -> dict | None:
        if modern and self.observationId and self.observationId.startswith("v3-"):
            if self.captureClock is None or self.captureMs is None or self.ageMs is None:
                return None
            at = now_ms - self.ageMs
            return {"capture_ms": self.captureMs, "capture_scope": self.captureClock,
                    "estimated_ms": at, "observed_at": at // 1000}
        captured = capture_ms(self.observationId)
        at = observed_at(now_ms // 1000, self.age, captured)
        return {"capture_ms": captured, "observed_at": at}


class ReportIn(CaptureIn):
    dimension: str = Field(max_length=64)
    x: int = Field(ge=-30_000_000, le=30_000_000)
    y: int = Field(ge=-2048, le=2048)
    z: int = Field(ge=-30_000_000, le=30_000_000)
    # The barrel holds nothing but payment (or nothing at all): sold out, item fields are omitted.
    empty: bool = False
    item: str = EMPTY_ITEM
    # enchanted_book: "mending=1,unbreaking=3"; potions/tipped arrows: "strong_swiftness"
    variant: str = Field(default="", max_length=160)
    count: int = Field(default=0, ge=0, le=100_000)
    maxStack: int = Field(default=64, ge=1, le=99)
    distinctItems: int = Field(default=0, ge=0, le=54)
    signs: list[list[str]] = Field(min_length=1, max_length=4)
    candidates: list[CandidateIn] = Field(default_factory=list, max_length=27)
    # This is deliberately untyped/uncapped at model validation: an invalid optional
    # preview must not invalidate the containing report.
    mapPreview: Any = None
    mapSet: Any = None
    # world id = hashed seed in hex (all PepeLand worlds are "minecraft:overworld"); '' from old mods
    world: str = Field(default="", pattern=r"^[0-9a-f]{0,16}$")
    # Seller dashboard (optional, newer mods): diamonds in the barrel (blocks count as 9), the slot layout,
    # whether the state was read when the barrel was opened or closed, and how many seconds ago.
    payment: int | None = Field(default=None, ge=0, le=54 * 99 * 9)
    slots: list[SlotIn] | None = Field(default=None, max_length=54)
    phase: str = Field(default="open", pattern=r"^(open|close)$")
    age: int = Field(default=0, ge=0, le=60 * 86400)
    # Generated once per collector observation and preserved across retries/offline queue copies.
    observationId: str | None = Field(default=None, pattern=r"^[A-Za-z0-9_-]{1,64}$")
    openObservationId: str | None = Field(default=None, pattern=r"^[A-Za-z0-9_-]{1,64}$")

    @model_validator(mode="after")
    def _empty_or_stocked(self) -> "ReportIn":
        if self.empty:
            if self.candidates or self.count or self.distinctItems:
                raise ValueError("an empty barrel can't have items")
        elif self.item == EMPTY_ITEM or self.count < 1 or self.distinctItems < 1:
            raise ValueError("item, count and distinctItems are required")
        return self

    @field_validator("variant")
    @classmethod
    def _variant(cls, v: str) -> str:
        if v and not VARIANT_RE.match(v):
            raise ValueError("invalid variant")
        return v

    @field_validator("dimension")
    @classmethod
    def _dimension(cls, v: str) -> str:
        if not DIMENSION_RE.match(v):
            raise ValueError("invalid dimension")
        return v

    @field_validator("item")
    @classmethod
    def _item(cls, v: str) -> str:
        if v.startswith("minecraft:"):
            v = v[len("minecraft:"):]
        if not ITEM_RE.match(v):
            raise ValueError("invalid item")
        return v

    @field_validator("signs")
    @classmethod
    def _signs(cls, v: list[list[str]]) -> list[list[str]]:
        out = []
        for sign in v:
            if len(sign) > 4:
                raise ValueError("a sign has at most 4 lines")
            if any(len(line) > 90 for line in sign):
                raise ValueError("sign line too long")
            out.append(list(sign) + [""] * (4 - len(sign)))
        return out


class ReportsIn(BaseModel):
    modVersion: str = Field(max_length=32)
    server: str = Field(max_length=255)
    reports: list[ReportIn] = Field(min_length=1, max_length=50)


class SignScanIn(CaptureIn):
    """One barrel seen only from outside: its signs and the product the mod recognized by name."""

    x: int = Field(ge=-30_000_000, le=30_000_000)
    y: int = Field(ge=-2048, le=2048)
    z: int = Field(ge=-30_000_000, le=30_000_000)
    item: str = EMPTY_ITEM
    variant: str = Field(default="", max_length=160)
    maxStack: int = Field(default=64, ge=1, le=99)
    signs: list[list[str]] = Field(max_length=4)
    withdrawn: bool = False
    age: int = Field(default=0, ge=0, le=60 * 86400)
    observationId: str | None = Field(default=None, pattern=r"^[A-Za-z0-9_-]{1,64}$")

    @model_validator(mode="after")
    def _offer_or_withdrawal(self) -> "SignScanIn":
        if not self.withdrawn and (not self.signs or self.item == EMPTY_ITEM or "maxStack" not in self.model_fields_set):
            raise ValueError("a sign offer requires item, maxStack and signs")
        return self

    @field_validator("item")
    @classmethod
    def _item(cls, v: str) -> str:
        v = v.removeprefix("minecraft:")
        if not ITEM_RE.match(v):
            raise ValueError("invalid item")
        return v

    @field_validator("variant")
    @classmethod
    def _variant(cls, v: str) -> str:
        if v and not VARIANT_RE.match(v):
            raise ValueError("invalid variant")
        return v

    @field_validator("signs")
    @classmethod
    def _signs(cls, v: list[list[str]]) -> list[list[str]]:
        return ReportIn._signs(v)


class SignScansIn(BaseModel):
    modVersion: str = Field(max_length=32)
    server: str = Field(max_length=255)
    world: str = Field(default="", pattern=r"^[0-9a-f]{0,16}$")
    dimension: str = Field(max_length=64, pattern=r"^[a-z0-9_.-]+:[a-z0-9_./-]+$")
    scans: list[SignScanIn] = Field(min_length=1, max_length=MAX_SCANS_PER_REQUEST)


class ShopAckIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    upTo: int = Field(ge=0, le=2**63 - 1)


class ShopFriendIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str = Field(pattern=r"^[A-Za-z0-9_]{3,16}$")


class ShopBarrelIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    world: str = Field(default="", pattern=r"^[0-9a-f]{0,16}$")
    dimension: str = Field(max_length=64, pattern=r"^[a-z0-9_.-]+:[a-z0-9_./-]+$")
    x: int = Field(ge=-30_000_000, le=30_000_000)
    y: int = Field(ge=-2048, le=2048)
    z: int = Field(ge=-30_000_000, le=30_000_000)


class VerifyIn(BaseModel):
    username: str
    serverId: str
    clientNonce: str | None = None

    @field_validator("clientNonce")
    @classmethod
    def _client_nonce(cls, value: str | None) -> str:
        # Only an omitted nonce selects legacy auth; malformed v2 must not downgrade.
        if value is None or not CLIENT_NONCE_RE.fullmatch(value):
            raise ValueError("clientNonce must be 64 lowercase hex characters")
        return value


class BanIn(BaseModel):
    uuid: str
    reason: str = Field(default="", max_length=500)


class CommentIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    key: str = Field(max_length=230)
    text: str

    @field_validator("text")
    @classmethod
    def _text(cls, value: str) -> str:
        value = unicodedata.normalize("NFC", value)
        if any(unicodedata.category(char) in {"Cc", "Cs", "Zl", "Zp"} for char in value):
            raise ValueError("text must be a single line without control characters")
        value = value.strip()
        if not value or len(value) > 280:
            raise ValueError("text must contain 1 to 280 characters")
        return value


class CommentReportReason(str, Enum):
    prohibited_words = "prohibited_words"
    harassment = "harassment"
    spam = "spam"
    other = "other"


class CommentReportIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    reason: CommentReportReason


class SiteLoginEmptyIn(BaseModel):
    model_config = ConfigDict(extra="forbid")


class SiteLoginStartIn(SiteLoginEmptyIn):
    nickname: str

    @field_validator("nickname")
    @classmethod
    def _nickname(cls, value: str) -> str:
        if not USERNAME_RE.fullmatch(value):
            raise ValueError("invalid nickname")
        return value


class SiteLoginCodeIn(SiteLoginEmptyIn):
    code: str


MC_OAUTH_CODE_RE = re.compile(r"^[0-9]{6}$")


# --- helpers ---------------------------------------------------------------------


def normalize_uuid(value: str) -> str:
    v = value.strip().lower().replace("-", "")
    if not UUID_RE.match(v):
        raise HTTPException(400, "invalid uuid")
    return v


def normalize_map_preview(value: Any) -> str | None:
    """Validate and metadata-strip one optional 128x128 PNG preview."""
    if not isinstance(value, str) or not value or len(value) > MAX_MAP_PREVIEW_CHARS:
        return None
    try:
        data = base64.b64decode(value, validate=True)
    except (binascii.Error, ValueError):
        return None
    if (
        len(data) > MAX_MAP_PREVIEW_BYTES
        or base64.b64encode(data).decode("ascii") != value
    ):
        return None

    try:
        with Image.open(io.BytesIO(data)) as image:
            if image.format != "PNG" or image.size != (128, 128):
                return None
            image.verify()

        # Verify checks PNG structure before pixel decoding. Re-open and fully load
        # only after the format and dimensions have passed, then create a fresh image
        # so Pillow has no source ancillary metadata to carry into the re-encoded PNG.
        with Image.open(io.BytesIO(data)) as image:
            if image.format != "PNG" or image.size != (128, 128):
                return None
            image.load()
            rgba = image.convert("RGBA")
            clean = Image.frombytes("RGBA", (128, 128), rgba.tobytes())
            output = io.BytesIO()
            clean.save(output, format="PNG")
        normalized = output.getvalue()
    except (OSError, SyntaxError, ValueError, Image.DecompressionBombError):
        return None

    if len(normalized) > MAX_MAP_PREVIEW_BYTES:
        return None
    return base64.b64encode(normalized).decode("ascii")


class BodySizeLimit:
    """Pure ASGI middleware rejecting request bodies larger than `limit` bytes."""

    def __init__(self, app: ASGIApp, limit: int) -> None:
        self.app = app
        self.limit = limit

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        headers = dict(scope.get("headers") or [])
        length = headers.get(b"content-length")
        if length is not None:
            try:
                too_big = int(length) > self.limit
            except ValueError:
                too_big = True
            if too_big:
                await self._reject(scope, receive, send)
                return
        chunks: list[bytes] = []
        size = 0
        while True:
            message = await receive()
            if message["type"] != "http.request":
                break
            chunk = message.get("body", b"")
            size += len(chunk)
            if size > self.limit:
                await self._reject(scope, receive, send)
                return
            chunks.append(chunk)
            if not message.get("more_body", False):
                break
        body = b"".join(chunks)
        sent = False

        async def replay() -> Message:
            nonlocal sent
            if not sent:
                sent = True
                return {"type": "http.request", "body": body, "more_body": False}
            return await receive()

        await self.app(scope, replay, send)

    @staticmethod
    async def _reject(scope: Scope, receive: Receive, send: Send) -> None:
        response = JSONResponse({"error": "request body too large"}, status_code=413)
        await response(scope, receive, send)


class SiteSessionGuard:
    """CSRF/content-type policy and no-store even on validation/limit failures."""

    def __init__(self, app: ASGIApp, local_site: bool, public_profiles: bool = False,
                 pilot_origin: str = "", spot_pilot: bool = False, office_wallet: bool = False) -> None:
        self.app = app
        self.local_site = local_site
        self.public_profiles = public_profiles
        self.pilot_origin = pilot_origin
        self.spot_pilot = spot_pilot
        self.office_wallet = office_wallet
        self.origins = {config.SITE_LOGIN_ORIGIN}
        if local_site:
            self.origins.add(config.SITE_LOGIN_LOCAL_ORIGIN)
        self.wallet_origins = self.origins | {config.SITE_LOGIN_MIRROR_ORIGIN}
        if pilot_origin:
            self.wallet_origins.add(pilot_origin)

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        path = scope["path"]
        # Match the new private routes relative to ASGI root_path, as the router
        # does, including when a reverse proxy mounts the app under a prefix.
        root = scope.get("root_path", "")
        route_path = path[len(root):] if root and (path == root or path.startswith(root + "/")) else path
        site_api_keys = route_path == "/v1/site-api-keys" or route_path.startswith("/v1/site-api-keys/")
        player_api = route_path == "/v1/api" or route_path.startswith("/v1/api/")
        if site_api_keys or player_api:
            path = route_path
        financial_auth = path.startswith("/v1/auth/financial/")
        login = path == "/v1/site-login" or path.startswith("/v1/site-login/")
        site_wallet = path == "/v1/site-wallet" or path.startswith("/v1/site-wallet/")
        comment = path == "/v1/comments" and scope["method"] == "POST"
        portfolio = path == "/v1/portfolio" or path.startswith("/v1/portfolio/") or path == "/v1/site-shop"
        admin_portfolio = path == "/v1/admin/portfolio/assets" or path.startswith("/v1/admin/portfolio/assets/")
        vault = path == "/v1/vault" or path.startswith("/v1/vault/")
        exchange = path.startswith("/v1/exchange/")
        paper = path == "/v1/site-paper"
        admin_vault = path == "/v1/admin/vault" or path.startswith("/v1/admin/vault/")
        admin_api = path == "/v1/admin" or path.startswith("/v1/admin/")
        players = path == "/v1/players" or path.startswith("/v1/players/")
        shop = path == "/v1/shop" or path.startswith("/v1/shop/")
        if (not login and not comment and not portfolio and not admin_portfolio and not vault
                and not admin_api and not shop and not players and not exchange and not financial_auth
                and not site_wallet and not site_api_keys and not player_api and not paper):
            await self.app(scope, receive, send)
            return
        if exchange:
            if self.spot_pilot and scope["method"] in {"GET", "HEAD"} and path in {
                "/v1/exchange/pilot", "/v1/exchange/pilot.js", "/v1/exchange/pilot.css",
            }:
                # The public terminal shell carries no account data. Direct
                # navigation/bookmarks can carry a session cookie and
                # Sec-Fetch-Site: none; private API requests still use _exchange.
                await self.app(scope, receive, send)
                return
            await self._exchange(scope, receive, send)
            return

        response_started = False

        async def no_store(message: Message) -> None:
            nonlocal response_started
            if message["type"] == "http.response.start":
                response_started = True
                message["headers"] = [
                    (k, v) for k, v in message.get("headers", []) if k.lower() != b"cache-control"
                ] + [(b"cache-control", b"no-store")]
            await send(message)

        raw_headers = scope.get("headers") or []
        headers = dict(raw_headers)
        if site_wallet or site_api_keys:
            if site_wallet and not self.office_wallet:
                await JSONResponse({"error": "office wallet unavailable"}, status_code=404)(
                    scope, receive, no_store,
                )
                return
            write = scope["method"] not in {"GET", "HEAD"}
            origins = [v.decode("latin-1") for k, v in raw_headers if k == b"origin"]
            fetch_sites = [v for k, v in raw_headers if k == b"sec-fetch-site"]
            public_origin = "https://" + headers.get(b"host", b"").decode("latin-1").lower()
            # The Pages proxy can rewrite Host. Require the exact public Origin
            # AND browser-generated same-origin metadata for writes; neither an
            # allowlisted sibling Origin alone nor a client-supplied forwarding
            # header establishes the browser's destination.
            if (
                ((origins or write) and (len(origins) != 1 or origins[0] not in self.wallet_origins))
                or (write and public_origin in self.wallet_origins and origins[0] != public_origin)
                or ((fetch_sites or write) and fetch_sites != [b"same-origin"])
            ):
                await JSONResponse({"error": "same origin required"}, status_code=403)(
                    scope, receive, no_store,
                )
                return
            if b"authorization" in headers:
                await JSONResponse({"error": "website sign-in required"}, status_code=401)(
                    scope, receive, no_store,
                )
                return
            if scope["method"] == "POST":
                receive = await self._strict_json(scope, receive, no_store)
                if receive is None:
                    return
            try:
                await self.app(scope, receive, no_store)
            except Exception:
                if response_started:
                    raise
                if site_api_keys:
                    log.exception("site API key request failed")
                    error = "API keys temporarily unavailable"
                else:
                    log.exception("site wallet request failed")
                    error = "office wallet temporarily unavailable"
                await JSONResponse({"error": error}, status_code=500)(
                    scope, receive, no_store,
                )
            return
        if financial_auth:
            await self.app(scope, receive, no_store)
            return
        if shop or player_api:
            # These API callers authenticate with bearer tokens, not browser cookies;
            # apply only the cache policy, never the cookie-site CSRF checks below.
            try:
                if player_api and scope["method"] == "POST":
                    receive = await self._strict_json(scope, receive, no_store)
                    if receive is None:
                        return
                await self.app(scope, receive, no_store)
            except Exception:
                # ServerErrorMiddleware is outside user middleware, so an unhandled
                # exception there would otherwise produce a cacheable generic 500.
                if response_started:
                    raise
                if player_api:
                    log.exception("player API request failed")
                    error = "player API temporarily unavailable"
                else:
                    log.exception("shop request failed")
                    error = "shop temporarily unavailable"
                await JSONResponse({"error": error}, status_code=500)(
                    scope, receive, no_store,
                )
            return
        if paper:
            await self._local_preview(scope, receive, no_store, vault=True)
            return
        if players and self.public_profiles:
            await self.app(scope, receive, no_store)
            return
        pilot_admin = (self.spot_pilot or self.office_wallet) and (
            admin_vault or path == "/v1/admin/exchange" or path.startswith("/v1/admin/exchange/")
        )
        if pilot_admin:
            await self._local_preview(scope, receive, no_store, vault=True, pilot_admin=True)
            return
        if vault or admin_vault or players:
            await self._local_preview(scope, receive, no_store, vault=not players)
            return
        if admin_portfolio:
            # Admin credentials are not browser cookies; never expose these
            # routes through the website's session/CSRF authentication.
            if scope["method"] == "PUT" and (
                sum(k == b"content-type" for k, _ in raw_headers) != 1
                or headers.get(b"content-type", b"").split(b";", 1)[0].strip().lower() != b"application/json"
            ):
                await JSONResponse({"error": "application/json required"}, status_code=415)(
                    scope, receive, no_store,
                )
                return
            await self.app(scope, receive, no_store)
            return
        if admin_api:
            if path.startswith("/v1/admin/exchange/") and scope["method"] == "POST":
                receive = await self._strict_json(scope, receive, no_store)
                if receive is None:
                    return
            await self.app(scope, receive, no_store)
            return
        # Only cookie-based posts need CSRF checks; the existing mod uses
        # Authorization, and requests without credentials cannot write.
        if comment and (b"authorization" in headers or b"cookie" not in headers):
            await self.app(scope, receive, no_store)
            return
        origin = headers.get(b"origin")
        fetch_site = headers.get(b"sec-fetch-site")
        mod = path in {"/v1/site-login/inspect", "/v1/site-login/approve"}
        error: tuple[int, str] | None = None
        if sum(k == b"origin" for k, _ in raw_headers) > 1:
            error = (403, "origin not allowed")
        elif portfolio and sum(k == b"sec-fetch-site" for k, _ in raw_headers) > 1:
            error = (403, "cross-origin request not allowed")
        elif fetch_site is not None and fetch_site != b"same-origin":
            error = (403, "cross-origin request not allowed")
        elif mod:
            if origin is not None:
                error = (403, "native client required")
        elif origin is not None:
            request_origin = origin.decode("latin-1")
            login_origin = login and (request_origin == config.SITE_LOGIN_MIRROR_ORIGIN
                                      or (self.pilot_origin and request_origin == self.pilot_origin))
            if request_origin not in self.origins and not login_origin:
                error = (403, "origin not allowed")
        elif scope["method"] != "GET":
            error = (403, "origin required")
        if error is None and (scope["method"] == "POST" or (portfolio and scope["method"] == "PUT")):
            media_type = headers.get(b"content-type", b"").split(b";", 1)[0].strip().lower()
            if media_type != b"application/json" or (
                portfolio and sum(k == b"content-type" for k, _ in raw_headers) != 1
            ):
                error = (415, "application/json required")
        if error:
            await JSONResponse({"error": error[1]}, status_code=error[0])(scope, receive, no_store)
            return
        await self.app(scope, receive, no_store)

    async def _exchange(self, scope: Scope, receive: Receive, send: Send) -> None:
        """/v1/exchange/*: anonymous GETs stay cacheable; credentials mean no-store.

        Bearer (mod) requests carry no ambient browser credential and skip the
        cookie CSRF checks; cookie (website) requests get the same Origin /
        Sec-Fetch-Site rules as other private site routes. Every POST must be a
        single unambiguous JSON object.
        """
        raw_headers = scope.get("headers") or []
        headers = dict(raw_headers)
        bearer = b"authorization" in headers
        cookie = b"cookie" in headers
        method = scope["method"]
        if method in {"GET", "HEAD"} and not bearer and not cookie:
            async def vary(message: Message) -> None:
                if message["type"] == "http.response.start":
                    message["headers"] = [*message.get("headers", []), (b"vary", b"Authorization, Cookie")]
                await send(message)

            await self.app(scope, receive, vary)
            return

        async def no_store(message: Message) -> None:
            if message["type"] == "http.response.start":
                message["headers"] = [
                    (k, v) for k, v in message.get("headers", []) if k.lower() != b"cache-control"
                ] + [(b"cache-control", b"no-store"), (b"vary", b"Authorization, Cookie")]
            await send(message)

        error: tuple[int, str] | None = None
        if not bearer:
            origin = headers.get(b"origin")
            fetch_site = headers.get(b"sec-fetch-site")
            if sum(k == b"origin" for k, _ in raw_headers) > 1 or sum(
                k == b"sec-fetch-site" for k, _ in raw_headers
            ) > 1:
                error = (403, "cross-origin request not allowed")
            elif fetch_site is not None and fetch_site != b"same-origin":
                error = (403, "cross-origin request not allowed")
            elif origin is not None and origin.decode("latin-1") not in self.origins and not (
                self.pilot_origin and origin.decode("latin-1") == self.pilot_origin
            ):
                error = (403, "origin not allowed")
            elif method not in {"GET", "HEAD"} and origin is None:
                error = (403, "origin required")
        if error:
            await JSONResponse({"error": error[1]}, status_code=error[0])(scope, receive, no_store)
            return
        if method == "POST":
            receive = await self._strict_json(scope, receive, no_store)
            if receive is None:
                return
        started = False

        async def tracked(message: Message) -> None:
            nonlocal started
            if message["type"] == "http.response.start":
                started = True
            await no_store(message)

        try:
            await self.app(scope, receive, tracked)
        except Exception:
            if started:
                raise
            log.exception("exchange request failed")
            await JSONResponse({"error": "exchange temporarily unavailable"}, status_code=500)(
                scope, receive, no_store,
            )

    @staticmethod
    async def _strict_json(scope: Scope, receive: Receive, send: Send) -> Receive | None:
        """Read the whole body once; reject non-JSON, duplicate keys, NaN or non-objects.

        Returns a replaying receive callable, or None once an error response was sent.
        """
        raw_headers = scope.get("headers") or []
        headers = dict(raw_headers)
        if (
            sum(k == b"content-type" for k, _ in raw_headers) != 1
            or headers.get(b"content-type", b"").split(b";", 1)[0].strip().lower() != b"application/json"
        ):
            await JSONResponse({"error": "application/json required"}, status_code=415)(scope, receive, send)
            return None
        # FastAPI's normal JSON parser accepts duplicate keys and NaN. A
        # custody mutation must have exactly one unambiguous JSON meaning.
        length = headers.get(b"content-length")
        try:
            too_big = length is not None and int(length) > config.MAX_BODY_BYTES
            invalid_length = length is not None and int(length) < 0
        except ValueError:
            too_big, invalid_length = False, True
        if sum(k == b"content-length" for k, _ in raw_headers) > 1 or invalid_length:
            await JSONResponse({"error": "invalid content length"}, status_code=400)(scope, receive, send)
            return None
        if too_big:
            await BodySizeLimit._reject(scope, receive, send)
            return None
        chunks: list[bytes] = []
        size = 0
        while True:
            message = await receive()
            if message["type"] == "http.disconnect":
                return None
            chunk = message.get("body", b"")
            size += len(chunk)
            if size > config.MAX_BODY_BYTES:
                await BodySizeLimit._reject(scope, receive, send)
                return None
            chunks.append(chunk)
            if not message.get("more_body", False):
                break
        body = b"".join(chunks)

        def unique_object(pairs: list[tuple[str, Any]]) -> dict:
            result = {}
            for key, value in pairs:
                if key in result:
                    raise ValueError("duplicate JSON key")
                result[key] = value
            return result

        def invalid_constant(_: str) -> None:
            raise ValueError("invalid JSON constant")

        try:
            parsed = json.loads(body.decode("utf-8"), object_pairs_hook=unique_object,
                                parse_constant=invalid_constant)
            if not isinstance(parsed, dict):
                raise ValueError("JSON object required")
        except (ValueError, RecursionError):
            await JSONResponse({"error": "invalid JSON object"}, status_code=400)(scope, receive, send)
            return None
        original_receive = receive
        sent = False

        async def replay() -> Message:
            nonlocal sent
            if not sent:
                sent = True
                return {"type": "http.request", "body": body, "more_body": False}
            return await original_receive()

        return replay

    async def _local_preview(self, scope: Scope, receive: Receive, send: Send, *,
                             vault: bool, pilot_admin: bool = False) -> None:
        """Fail closed before routing/body parsing; forwarded headers are not authority."""
        raw_headers = scope.get("headers") or []
        headers = dict(raw_headers)
        local_origin = config.SITE_LOGIN_LOCAL_ORIGIN
        origin_url = urlsplit(local_origin)
        client = scope.get("client")
        try:
            loopback = bool(client) and ipaddress.ip_address(client[0]).is_loopback
        except ValueError:
            loopback = False
        if (
            not (self.local_site or pilot_admin) or not loopback or scope.get("scheme") != "http"
            or origin_url.scheme != "http" or origin_url.path or origin_url.query or origin_url.fragment
            or origin_url.username is not None or origin_url.password is not None
            or sum(k == b"host" for k, _ in raw_headers) != 1
            or headers.get(b"host", b"").decode("latin-1") != origin_url.netloc
        ):
            await JSONResponse({"error": "Not Found"}, status_code=404)(scope, receive, send)
            return
        origin = headers.get(b"origin")
        fetch_site = headers.get(b"sec-fetch-site")
        write = scope["method"] not in {"GET", "HEAD", "OPTIONS"}
        if (
            sum(k == b"origin" for k, _ in raw_headers) > 1
            or sum(k == b"sec-fetch-site" for k, _ in raw_headers) > 1
            or (origin is not None and origin.decode("latin-1") != local_origin)
            or (write and origin is None)
            or (fetch_site is not None and fetch_site != b"same-origin")
        ):
            await JSONResponse({"error": "same local origin required"}, status_code=403)(scope, receive, send)
            return
        if vault and scope["method"] == "POST":
            receive = await self._strict_json(scope, receive, send)
            if receive is None:
                return
        started = False

        async def mark_started(message: Message) -> None:
            nonlocal started
            if message["type"] == "http.response.start":
                started = True
            await send(message)

        try:
            await self.app(scope, receive, mark_started)
        except Exception:
            # ServerErrorMiddleware sits outside user middleware. Handle private
            # failures here so its generic 500 cannot lose the no-store policy.
            if started:
                raise
            feature = "vault" if vault else "players"
            log.exception("local %s request failed", feature)
            await JSONResponse({"error": f"{feature} temporarily unavailable"}, status_code=500)(scope, receive, send)


def _json_weight(value: Any) -> int:
    """Estimate retained Python JSON objects, charging even for shared values."""
    size = sys.getsizeof(value)
    if isinstance(value, dict):
        return size + sum(_json_weight(k) + _json_weight(v) for k, v in value.items())
    if isinstance(value, (list, tuple)):
        return size + sum(map(_json_weight, value))
    return size


class KeyedCache:
    """Bounded LRU by approximate retained bytes; one loader per key and cache generation."""

    MAX_ENTRIES = 2000
    MAX_BYTES = 32 * 1024 * 1024

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._values: OrderedDict[tuple, tuple[float, dict, int]] = OrderedDict()
        self._inflight: dict[tuple, Future[dict]] = {}
        self._bytes = 0

    def get_or_compute(self, key: tuple, max_age: int, loader: Callable[[], dict]) -> dict:
        with self._lock:
            hit = self._values.get(key)
            if hit is not None:
                if time.monotonic() - hit[0] < max_age:
                    self._values.move_to_end(key)
                    return hit[1]
                self._drop(key)
            flight = self._inflight.get(key)
            if flight is None:
                flight = self._inflight[key] = Future()
                owner = True
            else:
                owner = False
        if not owner:
            return flight.result()  # never wait under the cache lock
        try:
            value = loader()
            if max_age > 0:
                # Charge container/ordering overhead in addition to the payload and key.
                size = _json_weight(key) + _json_weight(value) + 256
                with self._lock:
                    if size <= self.MAX_BYTES and self._inflight.get(key) is flight:
                        while self._values and (len(self._values) >= self.MAX_ENTRIES
                                                or self._bytes + size > self.MAX_BYTES):
                            self._drop(next(iter(self._values)))
                        self._values[key] = (time.monotonic(), value, size)
                        self._bytes += size
            flight.set_result(value)
            return value
        except BaseException as exc:
            flight.set_exception(exc)
            raise
        finally:
            with self._lock:
                if self._inflight.get(key) is flight:
                    self._inflight.pop(key, None)

    def _drop(self, key: tuple) -> None:
        _, _, size = self._values.pop(key)
        self._bytes -= size

    def invalidate_listings(self, keys: set[tuple[str, str]]) -> None:
        """Drop per-key entries for changed offers. Aggregates (prices, stats, overview)
        deliberately stay on their TTL so ingestion traffic cannot defeat their cache."""
        if not keys:
            return
        names = {f"{item}@{variant}" if variant else item for item, variant in keys}
        def invalid(key):
            return key[0] in {"listings", "listing-history", "analysis", "history", "history-updates"} and key[1] in names

        with self._lock:
            for key in list(self._values):
                if invalid(key):
                    self._drop(key)
            # Current callers still receive their result, but it cannot become a cache hit.
            for key in list(self._inflight):
                if invalid(key):
                    self._inflight.pop(key, None)

    def clear(self) -> None:
        with self._lock:
            self._inflight.clear()
            self._values.clear()
            self._bytes = 0


PUBLIC_PER_MINUTE_PER_IP = 240
COMMENT_REPORTS_PER_MINUTE_PER_IP = 5
# price key: item id, optionally "@variant" (enchanted_book@mending=1,unbreaking=3)
PRICE_KEY_RE = re.compile(r"^(?P<item>[a-z0-9_./-]{1,64})(?:@(?P<variant>[a-z0-9_./:=,-]{1,160}))?$")
LISTINGS_DEFAULT_LIMIT = 200
LISTINGS_MAX_LIMIT = 250
LISTINGS_PREVIEW_MAX_LIMIT = 30
LOCAL_SITE_DIRECTORY = Path(__file__).resolve().parent.parent / "site"
SPOT_PILOT_DIRECTORY = Path(__file__).resolve().parent / "spot_pilot"


# --- application -----------------------------------------------------------------


def create_app(
    settings: Settings | None = None,
    http_transport: httpx.AsyncBaseTransport | None = None,
) -> FastAPI:
    settings = settings or Settings.from_env()
    db = Database(settings.db_path, settings.trading_worlds)
    site_logins = SiteLoginStore(db, settings.secret)
    api_keys = ApiKeyStore(db)
    portfolio_store = PortfolioStore(db)
    shop_store = ShopStore(db, event_retention_days=settings.shop_event_retention_days,
                           max_events_per_owner=settings.shop_max_events_per_owner)
    sign_scans = SignScanStore(db)
    local_site = os.environ.get("PPLTRADES_LOCAL_SITE") == "1"
    public_profiles = os.environ.get("PPLTRADES_PUBLIC_PROFILES") == "1"
    vault = VaultStore(db)
    office_wallet = os.environ.get("PPLTRADES_OFFICE_WALLET") == "1"
    vault_store = vault if local_site or settings.exchange.spot_pilot or office_wallet else None
    spot_store = SpotStore(db) if local_site else None
    paper_store = PaperStore() if local_site else None
    # Always installed (CREATE IF NOT EXISTS); EXCHANGE_ENABLED gates every write.
    exchange = ExchangeStore(db, settings.exchange)
    vault_point = os.environ.get("PPLTRADES_VAULT_POINT", "").strip()[:120] or None
    moh_bank = {key: os.environ.get("PPLTRADES_MOH_" + key.upper(), "").strip()[:1024]
                for key in ("description", "deposit", "withdraw", "url")}
    challenges = ChallengeStore(config.CHALLENGE_TTL_SECONDS)
    financial_challenges = ChallengeStore(config.CHALLENGE_TTL_SECONDS)
    limiter = RateLimiter()
    public_cache = KeyedCache()
    avatars = AvatarService()

    def purge() -> None:
        deleted = 0
        if settings.retention_days > 0:
            cutoff = int(time.time()) - settings.retention_days * 86400
            deleted = db.purge_older_than(cutoff)
            deleted += sign_scans.purge_older_than(cutoff)
        shop_store.purge()
        db.purge_public_capture_clocks(int(time.time()) - 2 * RETRY_SECONDS)
        if deleted:
            public_cache.clear()
            log.info("purged %d old reports", deleted)

    async def purge_loop() -> None:
        while True:
            try:
                await asyncio.to_thread(purge)
            except Exception:  # keep the loop alive
                log.exception("purge failed")
            await asyncio.sleep(3600)

    async def exchange_risk_loop() -> None:
        # Marks, interest, circuit-breaker reopen and liquidations; idempotent.
        while True:
            await asyncio.sleep(settings.exchange.risk_interval_seconds)
            # A paused spot pilot still releases unsold primary inventory at expiry.
            if not settings.exchange.enabled and not settings.exchange.spot_pilot:
                continue
            try:
                await asyncio.to_thread(exchange.risk_tick)
            except Exception:  # keep the loop alive
                log.exception("exchange risk tick failed")

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        app.state.http = httpx.AsyncClient(transport=http_transport, timeout=10.0)
        task = asyncio.create_task(purge_loop())
        risk_task = asyncio.create_task(exchange_risk_loop())
        try:
            yield
        finally:
            task.cancel()
            risk_task.cancel()
            await app.state.http.aclose()
            db.close()

    app = FastAPI(title="PPLTrades", lifespan=lifespan, docs_url=None, redoc_url=None,
                  openapi_url=None)
    app.add_middleware(BodySizeLimit, limit=config.MAX_BODY_BYTES)
    app.add_middleware(SiteSessionGuard, local_site=local_site, public_profiles=public_profiles, office_wallet=office_wallet,
                       pilot_origin=settings.exchange.pilot_origin, spot_pilot=settings.exchange.spot_pilot)
    app.state.settings = settings
    app.state.db = db
    app.state.avatars = avatars
    app.state.site_logins = site_logins
    app.state.shop = shop_store
    app.state.sign_scans = sign_scans
    app.state.vault = vault_store
    app.state.spot = spot_store
    app.state.exchange = exchange

    @app.exception_handler(HTTPException)
    async def http_error(_: Request, exc: HTTPException) -> JSONResponse:
        return JSONResponse({"error": str(exc.detail)}, status_code=exc.status_code,
                            headers=getattr(exc, "headers", None))

    @app.exception_handler(LegacyDeliveryError)
    async def legacy_delivery_error(_: Request, exc: LegacyDeliveryError) -> JSONResponse:
        reason = str(exc)
        if reason == "protocol_upgrade_required":  # a v3 (1.1+) ID sent to the old endpoint
            return JSONResponse({"error": "legacy observation uploads require an upgraded client", "reason": reason},
                                status_code=426)
        return JSONResponse({"error": "legacy observation not delivered", "reason": reason}, status_code=409)

    @app.exception_handler(RequestValidationError)
    async def validation_error(_: Request, exc: RequestValidationError) -> JSONResponse:
        details = [
            f"{'.'.join(str(p) for p in e.get('loc', ()))}: {e.get('msg', '')}"
            for e in exc.errors()[:10]
        ]
        return JSONResponse({"error": "invalid request", "details": details}, status_code=400)

    trusted_proxies = tuple(ipaddress.ip_network(net) for net in settings.trusted_proxy_networks)
    if any(net.prefixlen == 0 for net in trusted_proxies):
        raise ValueError("TRUSTED_PROXY_NETWORKS must not trust the entire Internet")

    def parse_ip(value: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
        if len(value) > 45 or "%" in value:
            return None
        try:
            addr = ipaddress.ip_address(value)
        except ValueError:
            return None
        return (addr.ipv4_mapped or addr) if isinstance(addr, ipaddress.IPv6Address) else addr

    def client_ip(request: Request) -> str:
        peer = parse_ip(request.client.host) if request.client else None
        if settings.trust_proxy_headers and peer is not None and any(peer in net for net in trusted_proxies):
            forwarded = request.headers.getlist("x-forwarded-for")
            if len(forwarded) == 1:
                # The last proxy must replace this field with exactly one client address.
                client = parse_ip(forwarded[0].strip())
                if client is not None:
                    return str(client)
        return str(peer) if peer is not None else "unknown"

    def rate_limit(bucket: str, key: str, limit: int, window: int, cost: int = 1) -> None:
        if not limiter.hit(bucket, key, limit, window, cost):
            raise HTTPException(429, "rate limit exceeded")

    def require_identity(authorization: Annotated[str | None, Header()] = None) -> Identity:
        if not authorization or not authorization.startswith("Bearer "):
            raise HTTPException(401, "missing token")
        ident = verify_token(settings.secret, authorization[len("Bearer "):].strip())
        if ident is None:
            raise HTTPException(401, "invalid token")
        if db.is_banned(ident.uuid):
            raise HTTPException(403, "banned")
        return ident

    def financial_identity(authorizations: list[str]) -> Identity:
        if len(authorizations) != 1 or not authorizations[0].startswith("Bearer "):
            raise HTTPException(401, "financial token required")
        ident = verify_token(settings.secret, authorizations[0][len("Bearer "):].strip(), scope=FINANCIAL_SCOPE)
        if ident is None or not UUID_RE.fullmatch(ident.uuid):
            raise HTTPException(401, "financial token required")
        return ident

    def require_financial_identity(request: Request) -> Identity:
        ident = financial_identity(request.headers.getlist("authorization"))
        if db.is_banned(ident.uuid):
            raise HTTPException(403, "banned")
        return ident

    def require_admin(x_admin_token: Annotated[str | None, Header()] = None) -> None:
        if not settings.admin_token:
            raise HTTPException(404, "Not Found")
        if not x_admin_token or not hmac.compare_digest(
            x_admin_token.encode("utf-8"), settings.admin_token.encode("utf-8")
        ):
            raise HTTPException(401, "invalid admin token")

    # --- website sessions (deliberately separate from Minecraft bearer tokens) ---

    @app.exception_handler(PairingNotFound)
    async def pairing_not_found(_: Request, exc: PairingNotFound) -> JSONResponse:
        return JSONResponse({"error": "pairing not found"}, status_code=404)

    @app.exception_handler(PairingUnavailable)
    async def pairing_unavailable(_: Request, exc: PairingUnavailable) -> JSONResponse:
        return JSONResponse({"error": "login temporarily unavailable"}, status_code=503,
                            headers={"Retry-After": "5"})

    def site_cookie_options(request: Request) -> tuple[str, str, bool]:
        preview = local_site and (
            f"{request.url.scheme}://{request.url.netloc}" == config.SITE_LOGIN_LOCAL_ORIGIN
        )
        prefix = "" if preview else "__Host-"
        return f"{prefix}ppltrades_pair", f"{prefix}ppltrades_site", not preview

    def site_cookies(request: Request) -> tuple[str | None, str | None]:
        pair_name, session_name, _ = site_cookie_options(request)
        return request.cookies.get(pair_name), request.cookies.get(session_name)

    def site_bound_account(
        request: Request, action: Callable[[sqlite3.Connection, dict[str, str]], dict],
    ) -> dict:
        _, session = site_cookies(request)
        if not session:
            raise HTTPException(401, "login required")

        def run(conn: sqlite3.Connection, account: dict[str, str]) -> dict:
            uuid = account["uuid"]
            if not UUID_RE.fullmatch(uuid) or request.headers.getlist("x-exchange-account") != [uuid]:
                raise HTTPException(409, "account changed")
            return action(conn, account)

        result = site_logins.with_session(session, run)
        if result is None:
            raise HTTPException(401, "login required")
        return result

    # --- API key management (browser session only) ----------------------------

    def manage_api_keys(
        request: Request, action: Callable[[sqlite3.Connection, dict[str, str]], dict],
    ) -> dict:
        rate_limit("site-api-keys-ip", client_ip(request), 120, 60)

        def run(conn: sqlite3.Connection, account: dict[str, str]) -> dict:
            rate_limit("site-api-keys-account", account["uuid"], 30, 60)
            return action(conn, account)

        return site_bound_account(request, run)

    @app.get("/v1/site-api-keys")
    def site_api_key_list(request: Request) -> dict:
        return manage_api_keys(request, lambda conn, account: {
            "keys": api_keys.list(conn, account["uuid"]),
            "scopes": [s for s in API_KEY_SCOPES if office_wallet or not s.startswith("wallet:")],
        })

    @app.post("/v1/site-api-keys")
    def site_api_key_create(request: Request, body: ApiKeyCreateIn) -> dict:
        def run(conn: sqlite3.Connection, account: dict[str, str]) -> dict:
            rate_limit("site-api-keys-create", account["uuid"], 5, 60)
            if not office_wallet and any(scope.startswith("wallet:") for scope in body.scopes):
                raise HTTPException(404, "office wallet unavailable")
            return api_keys.create(conn, account, body)

        return manage_api_keys(request, run)

    @app.post("/v1/site-api-keys/revoke")
    def site_api_key_revoke(request: Request, body: ApiKeyRevokeIn) -> dict:
        return manage_api_keys(request, lambda conn, account: api_keys.revoke(conn, account["uuid"], body.id))

    def player_api_key(
        request: Request, scope: ApiScope, action: Callable[[sqlite3.Connection, str, str], Any],
    ) -> Any:
        rate_limit("player-api-ip", client_ip(request), 120, 60)
        authorizations = request.headers.getlist("authorization")
        if "cookie" in request.headers or len(authorizations) != 1 or not authorizations[0].startswith("Bearer "):
            raise HTTPException(401, "API key required")
        accounts = request.headers.getlist("x-exchange-account")

        def run(conn: sqlite3.Connection, uuid: str, nickname: str) -> Any:
            if accounts and accounts != [uuid]:
                raise HTTPException(409, "account changed")
            return action(conn, uuid, nickname)

        return api_keys.with_key(authorizations[0][len("Bearer "):], scope, run)

    def clear_site_cookie(request: Request, response: Response, *, session: bool = False) -> None:
        pair_name, session_name, secure = site_cookie_options(request)
        response.delete_cookie(session_name if session else pair_name, path="/",
                               secure=secure, httponly=True, samesite="strict")

    def set_site_cookie(request: Request, response: Response, value: str, *, session: bool = False) -> None:
        pair_name, session_name, secure = site_cookie_options(request)
        response.set_cookie(
            session_name if session else pair_name, value,
            max_age=config.SITE_SESSION_TTL_SECONDS if session else config.SITE_LOGIN_TTL_SECONDS,
            path="/", secure=secure, httponly=True, samesite="strict",
        )

    def site_mod_ip_limit(request: Request) -> None:
        rate_limit("site-mod-ip", client_ip(request), 120, 60)

    @app.post("/v1/site-login/start")
    def site_login_start(body: SiteLoginStartIn, request: Request, response: Response) -> dict:
        nickname_key = hmac.new(settings.secret.encode(), body.nickname.lower().encode(),
                                hashlib.sha256).hexdigest()
        if not limiter.hit_all([
            ("site-start-ip", client_ip(request), settings.auth_per_minute_per_ip, 60),
            ("site-start-nickname", nickname_key, 5, 60),
        ]):
            raise HTTPException(429, "rate limit exceeded")
        pairing, session = site_cookies(request)
        code, secret, expires_at = site_logins.start(
            body.nickname, request.headers["origin"], pairing, session,
        )
        set_site_cookie(request, response, secret)
        # A fresh login supersedes both pending attempts and the old account.
        clear_site_cookie(request, response, session=True)
        return {"code": code, "expiresAt": expires_at,
                **({"spotPilot": True} if settings.exchange.spot_pilot else {})}

    @app.post("/v1/site-login/status")
    def site_login_status(body: SiteLoginEmptyIn, request: Request, response: Response) -> dict:
        pairing, session = site_cookies(request)
        browser_key = hashlib.sha256((pairing or session or "")[:128].encode()).hexdigest()
        if not limiter.hit_all([
            ("site-status-ip", client_ip(request), 180, 60),
            ("site-status-browser", browser_key, 90, 60),
        ]):
            raise HTTPException(429, "rate limit exceeded")
        status, account, secret = site_logins.status(pairing, session)
        if status != "pending":
            clear_site_cookie(request, response)
        if secret is not None:
            set_site_cookie(request, response, secret, session=True)
        return {"status": status, **({"account": account} if account is not None else {})}

    @app.post("/v1/site-login/cancel")
    def site_login_cancel(body: SiteLoginEmptyIn, request: Request, response: Response) -> dict:
        rate_limit("site-control", client_ip(request), 60, 60)
        pairing, _ = site_cookies(request)
        site_logins.cancel(pairing)
        clear_site_cookie(request, response)
        return {"ok": True}

    @app.get("/v1/site-login/session")
    def site_login_session(request: Request, response: Response) -> dict:
        rate_limit("site-session", client_ip(request), 120, 60)
        _, session = site_cookies(request)
        if office_wallet and request.query_params.get("balance") == "1":
            result = site_logins.with_session(session, lambda conn, player: {
                "account": player, "availableUnits": ex._balance(conn, player["uuid"], ex.DIA)[0],
            })
            if result is not None:
                return result
        account = site_logins.session(session)
        if account is None and session is not None:
            clear_site_cookie(request, response, session=True)
        return {"account": account}

    @app.post("/v1/site-login/logout")
    def site_login_logout(body: SiteLoginEmptyIn, request: Request, response: Response) -> dict:
        rate_limit("site-control", client_ip(request), 60, 60)
        site_logins.logout(*site_cookies(request))
        clear_site_cookie(request, response)
        clear_site_cookie(request, response, session=True)
        return {"ok": True}

    @app.post("/v1/site-login/mc-code")
    async def site_login_mc_code(body: SiteLoginCodeIn, request: Request, response: Response) -> dict:
        """Website login with a one-time code from the mc-oauth Minecraft server."""
        if not settings.mc_oauth_enabled:
            raise HTTPException(404, "Not Found")
        rate_limit("site-mc-code-ip", client_ip(request), 10, 60)
        code = body.code.strip()
        if not MC_OAUTH_CODE_RE.fullmatch(code):
            raise HTTPException(400, "invalid or expired code")
        code_key = hmac.new(settings.secret.encode(), b"mc-code\0" + code.encode(),
                            hashlib.sha256).hexdigest()
        # The code space is small (10^6): bound guesses per code and globally,
        # so distributed guessing cannot cover a meaningful share of live codes.
        if not limiter.hit_all([
            ("site-mc-code-code", code_key, 5, 300),
            ("site-mc-code-global", "all", 300, 60),
        ]):
            raise HTTPException(429, "rate limit exceeded")
        try:
            resp = await request.app.state.http.get(
                f"{settings.mc_oauth_url}/code/{code}",
                headers={"X-MC-OAuth-Secret": settings.mc_oauth_secret},
                timeout=settings.mc_oauth_timeout_seconds,
                follow_redirects=False,
            )
        except httpx.HTTPError:
            log.warning("mc-oauth request failed", exc_info=True)
            raise HTTPException(503, "Minecraft login server unavailable")
        if resp.status_code in (400, 404, 410):
            raise HTTPException(400, "invalid or expired code")
        if resp.status_code != 200:
            log.warning("mc-oauth returned HTTP %d", resp.status_code)
            raise HTTPException(503, "Minecraft login server unavailable")
        try:
            data = resp.json()
            nickname = str(data["nickname"])
            uuid = normalize_uuid(str(data["UUID"]))
            if not USERNAME_RE.fullmatch(nickname):
                raise ValueError("invalid nickname")
        except (ValueError, KeyError, TypeError, HTTPException):
            log.warning("mc-oauth returned a malformed profile")
            raise HTTPException(503, "Minecraft login server unavailable")
        pairing, session = site_cookies(request)
        secret = await asyncio.to_thread(
            site_logins.create_verified_session, uuid, nickname, pairing, session,
        )
        if secret is None:
            raise HTTPException(403, "banned")
        clear_site_cookie(request, response)
        set_site_cookie(request, response, secret, session=True)
        return {"status": "authenticated", "account": {"uuid": uuid, "nickname": nickname}}

    @app.post("/v1/site-login/inspect", dependencies=[Depends(site_mod_ip_limit)])
    def site_login_inspect(
        body: SiteLoginCodeIn, ident: Annotated[Identity, Depends(require_identity)],
    ) -> dict:
        rate_limit("site-mod-account", ident.uuid, 60, 60)
        return site_logins.inspect(body.code, ident)

    @app.post("/v1/site-login/approve", dependencies=[Depends(site_mod_ip_limit)])
    def site_login_approve(
        body: SiteLoginCodeIn, ident: Annotated[Identity, Depends(require_financial_identity)],
    ) -> dict:
        rate_limit("site-mod-account", ident.uuid, 60, 60)
        site_logins.approve(body.code, ident)
        return {"ok": True}

    # --- public --------------------------------------------------------------

    @app.get("/v1/health")
    def health() -> dict:
        return {"ok": True}

    @app.get("/v1/config")
    def client_config() -> dict:
        """Settings the mod reads on join: barrels are collected only in these worlds (empty = all),
        plus the latest mod release for the in-game update notice (omitted when not configured)."""
        result: dict[str, Any] = {
            "tradingWorlds": list(settings.trading_worlds),
            "observationProtocol": 2,
        }
        if settings.latest_mod_version and settings.mod_download_url.startswith("https://"):
            result["latestVersion"] = settings.latest_mod_version
            result["downloadUrl"] = settings.mod_download_url
        if office_wallet:
            result["officeWallet"] = True
        if moh_bank["deposit"] or moh_bank["withdraw"]:
            result["mohBank"] = moh_bank
        if settings.mc_oauth_enabled:
            # The website shows "login through the Minecraft server" only when set.
            result["mcAuthServer"] = settings.mc_oauth_display_server
        return result

    @app.get("/v1/auth/challenge")
    def challenge(request: Request) -> dict:
        rate_limit("auth", client_ip(request), settings.auth_per_minute_per_ip, 60)
        return {"serverId": challenges.create(), "authVersion": 2}

    @app.get("/v1/auth/financial/challenge")
    def financial_challenge(request: Request) -> dict:
        rate_limit("auth", client_ip(request), settings.auth_per_minute_per_ip, 60)
        return {"serverId": financial_challenges.create(), "authVersion": 2}

    async def verify_mojang(
        body: VerifyIn, request: Request, store: ChallengeStore, *, financial: bool,
    ) -> dict:
        rate_limit("auth", client_ip(request), settings.auth_per_minute_per_ip, 60)
        if financial and body.clientNonce is None:
            raise HTTPException(400, "clientNonce required")
        if not USERNAME_RE.fullmatch(body.username) or not SERVER_ID_RE.fullmatch(body.serverId):
            raise HTTPException(401, "invalid username or serverId")
        if not store.consume(body.serverId):
            raise HTTPException(401, "unknown or expired serverId")
        # Derive only from a live, single-use challenge, never a supplied Mojang proof.
        session_server_id = (
            derive_session_server_id(body.serverId, body.clientNonce)
            if body.clientNonce is not None else body.serverId
        )
        try:
            resp = await request.app.state.http.get(
                settings.mojang_has_joined_url,
                params={"username": body.username, "serverId": session_server_id},
            )
        except httpx.HTTPError:
            log.warning("mojang request failed", exc_info=True)
            raise HTTPException(503, "session server unavailable")
        if resp.status_code != 200 or not resp.content:
            raise HTTPException(401, "session not verified")
        try:
            data = resp.json()
            uuid = normalize_uuid(str(data["id"]))
            name = str(data["name"])[:32]
        except (ValueError, KeyError, TypeError, HTTPException):
            raise HTTPException(401, "session not verified")
        if db.is_banned(uuid):
            raise HTTPException(403, "banned")
        if not financial and USERNAME_RE.fullmatch(name):
            # Only a fresh Mojang proof may change the nickname-to-account mapping.
            await asyncio.to_thread(shop_store.record_friend_profile, uuid, name)
        ttl = FINANCIAL_TOKEN_TTL_SECONDS if financial else settings.token_ttl_seconds
        scope = FINANCIAL_SCOPE if financial else STANDARD_SCOPE
        exp = int(time.time()) + ttl
        result = {"token": issue_token(settings.secret, uuid, name, exp, scope=scope),
                  "expiresAt": exp, "uuid": uuid, "name": name, "expiresIn": ttl}
        if financial:
            result["scope"] = scope
        return result

    @app.post("/v1/auth/verify")
    async def verify(body: VerifyIn, request: Request) -> dict:
        return await verify_mojang(body, request, challenges, financial=False)

    @app.post("/v1/auth/financial/verify")
    async def financial_verify(body: VerifyIn, request: Request) -> dict:
        return await verify_mojang(body, request, financial_challenges, financial=True)

    def account_observation_window(uuid: str) -> dict:
        rate_limit("observation-window", uuid, 60, 60)
        return {"ackVersion": ACK_VERSION, "window": window_for(settings.secret, uuid, int(time.time()))}

    @app.get("/v2/observation-window")
    def observation_window(ident: Annotated[Identity, Depends(require_identity)]) -> dict:
        return account_observation_window(ident.uuid)

    @app.get("/v1/api/observation-window")
    def api_observation_window(request: Request) -> dict:
        return player_api_key(request, "observations:write",
                              lambda _conn, uuid, _nickname: account_observation_window(uuid))

    def delivery_outcomes(versioned: bool, rows: list) -> dict | None:
        if not versioned:
            return None
        if any(row.observationId is None for row in rows):
            raise HTTPException(400, "versioned observation uploads require observationId")
        return {}

    def with_outcomes(result: dict, outcomes: dict | None) -> dict:
        if outcomes is not None:
            result.update(ackVersion=ACK_VERSION, outcomes=list(outcomes.values()))
        return result

    def ingest_reports(
        body: ReportsIn, request: Request, uuid: str, nickname: str, *,
        versioned: bool, changed_keys: set[tuple[str, str]], connection: sqlite3.Connection | None = None,
    ) -> dict:
        if settings.allowed_server_substring not in body.server.lower():
            raise HTTPException(400, "server not allowed")
        ip = client_ip(request)
        n = len(body.reports)
        if not limiter.hit_all(
            [("reports-acc", uuid, settings.reports_per_hour_per_account, 3600),
             ("reports-ip", ip, settings.reports_per_hour_per_ip, 3600)],
            cost=n,
        ):
            raise HTTPException(429, "rate limit exceeded")
        outcomes = delivery_outcomes(versioned, body.reports)
        now_ms = int(time.time() * 1000)
        now = now_ms // 1000
        # Seller statistics count unique buyers by this keyed hash; it is never returned by the API.
        buyer_hash = hmac.new(settings.secret.encode(), b"shop-buyer\0" + uuid.encode(),
                              hashlib.sha256).hexdigest()[:32]
        rows: list[dict[str, Any]] = []
        ignored = 0
        for r in body.reports:
            if settings.trading_worlds and r.world and r.world not in settings.trading_worlds:
                ignored += 1  # barrel outside the trading world: not stored at all
                if outcomes is not None:
                    record_outcome(outcomes, r.observationId, "rejected", "world_not_allowed")
                continue
            capture = r.capture(now_ms, outcomes is not None)
            if capture is None:
                record_outcome(outcomes, r.observationId, "rejected", "missing_capture")
                continue
            candidates = [c.model_dump(exclude_none=True) for c in r.candidates]
            item, variant, count, max_stack, price, error = resolve_offer(
                candidates, r.signs,
                {"item": r.item, "variant": r.variant, "count": r.count, "maxStack": r.maxStack},
                empty=r.empty,
            )
            slots = [s.model_dump(exclude_none=True) for s in r.slots] if r.slots is not None else None
            map_set = map_set_stock(r.mapSet, slots or [], item, variant, count)
            if map_set is not None and map_set[0] == "shulker":
                item, variant, count, max_stack, price, error = resolve_shulker_map_set(r.signs, map_set[2])
            rows.append({
                "ts": now, "uuid": uuid, "name": nickname,
                "server": body.server, "world": r.world, "dimension": r.dimension,
                "x": r.x, "y": r.y, "z": r.z,
                "item": item, "variant": variant, "count": count, "max_stack": max_stack,
                "candidates_json": json.dumps(candidates, ensure_ascii=False) if candidates else "",
                "distinct_items": r.distinctItems,
                "signs_json": json.dumps(r.signs, ensure_ascii=False),
                "map_preview": normalize_map_preview(r.mapPreview)
                if map_set is not None or (item == "filled_map" and r.mapSet is None) else None,
                **({"map_set_kind": map_set[0], "map_set_count": map_set[1]} if map_set is not None else {}),
                "price_per_item": price, "parse_error": error,
                "mod_version": body.modVersion,
                **capture, "payment": r.payment, "phase": r.phase,
                "observation_id": r.observationId, "open_observation_id": r.openObservationId,
                "buyer": buyer_hash,
                "slots_json": json.dumps(slots, separators=(",", ":")) if slots is not None else None,
                # Mods before 1.0.6.2 count a shulker box as itself, not its goods: their reading of
                # a barrel with shulkers says nothing about the stock kept inside them.
                "shulker_blind": shulker_blind(
                    body.modVersion, [c["item"] for c in candidates] + [s.item for s in r.slots or []], item),
            })
        accepted, duplicates, unparsed = shop_store.ingest(
            rows, settings.duplicate_window_seconds, changed_keys=changed_keys, outcomes=outcomes,
            secret=settings.secret if outcomes is not None else None, connection=connection,
        ) if rows else (0, 0, 0)
        return with_outcomes({"accepted": accepted, "duplicates": duplicates, "unparsed": unparsed,
                              "ignored": ignored}, outcomes)

    @app.post("/v2/reports")
    @app.post("/v1/reports")
    def reports(
        body: ReportsIn,
        request: Request,
        ident: Annotated[Identity, Depends(require_identity)],
    ) -> dict:
        changed_keys: set[tuple[str, str]] = set()
        result = ingest_reports(body, request, ident.uuid, ident.name,
                                versioned=request.scope["route"].path == "/v2/reports", changed_keys=changed_keys)
        public_cache.invalidate_listings(changed_keys)
        # Optional (mod 1.0.7+): the reporter's own seller state, so the mod polls /v1/shop/events only
        # when it has barrels or unread events. Older mods ignore the extra field.
        try:
            result["shop"] = shop_store.state(ident.uuid)
        except sqlite3.Error:
            log.warning("shop state lookup failed", exc_info=True)
        return result

    @app.post("/v1/api/observations")
    def api_observations(body: ReportsIn, request: Request) -> dict:
        changed_keys: set[tuple[str, str]] = set()

        def run(conn: sqlite3.Connection, uuid: str, nickname: str) -> dict:
            return ingest_reports(body, request, uuid, nickname, versioned=True,
                                  changed_keys=changed_keys, connection=conn)

        # Authenticate and ingest in one write transaction; invalidate only after commit.
        result = player_api_key(request, "observations:write", run)
        public_cache.invalidate_listings(changed_keys)
        return result

    @app.post("/v2/sign-scans")
    @app.post("/v1/sign-scans")
    def post_sign_scans(
        body: SignScansIn,
        request: Request,
        ident: Annotated[Identity, Depends(require_identity)],
    ) -> dict:
        """Signs read around the player in the trading zone (mod 1.0.7+). Stock is unknown: shown only in
        /v1/listings as signListings, never in statistics or the seller dashboard."""
        if settings.allowed_server_substring not in body.server.lower():
            raise HTTPException(400, "server not allowed")
        n = len(body.scans)
        if not limiter.hit_all(
            [("signscan-acc", ident.uuid, SCANS_PER_HOUR_PER_ACCOUNT, 3600),
             ("signscan-ip", client_ip(request), SCANS_PER_HOUR_PER_IP, 3600)],
            cost=n,
        ):
            raise HTTPException(429, "rate limit exceeded")
        outcomes = delivery_outcomes(request.scope["route"].path == "/v2/sign-scans", body.scans)
        if settings.trading_worlds and body.world not in settings.trading_worlds:
            if outcomes is not None:
                for scan in body.scans:
                    record_outcome(outcomes, scan.observationId, "rejected", "world_not_allowed")
            return with_outcomes({"accepted": 0, "changed": 0, "ignored": n}, outcomes)
        now_ms = int(time.time() * 1000)
        rows = []
        for scan in body.scans:
            capture = scan.capture(now_ms, outcomes is not None)
            if capture is None:
                record_outcome(outcomes, scan.observationId, "rejected", "missing_capture")
                continue
            # Older clients mark unknown sign text as withdrawn. Only an absent sign is
            # an explicit withdrawal; unchanged unknown text must not erase known stock.
            explicit_withdrawal = scan.withdrawn and not scan.signs
            price = None if scan.withdrawn else resolve_scan(scan.item, scan.variant, scan.maxStack, scan.signs)
            # A legacy, now-unparseable update can supersede an earlier offer at a
            # known place without occupying storage for arbitrary new non-offers.
            rows.append({
                "world": body.world, "dimension": body.dimension, "x": scan.x, "y": scan.y, "z": scan.z,
                "item": scan.item if price is not None else EMPTY_ITEM,
                "variant": scan.variant if price is not None else "", "max_stack": scan.maxStack,
                "signs_json": json.dumps(scan.signs, ensure_ascii=False), "price_per_item": price or 0.0,
                **capture, "ts": capture["observed_at"], "received_at": now_ms // 1000,
                "uuid": ident.uuid, "only_known": price is None and not explicit_withdrawal,
                "observation_id": scan.observationId,
            })
        changed_keys: set[tuple[str, str]] = set()
        accepted, changed = sign_scans.upsert(rows, changed_keys=changed_keys, outcomes=outcomes,
                                              secret=settings.secret if outcomes is not None else None)
        public_cache.invalidate_listings(changed_keys)
        return with_outcomes({"accepted": accepted, "changed": changed, "ignored": n - accepted}, outcomes)

    def price_snapshot() -> dict:
        """Shared canonical statistics/cache; internal consumers spend no public quota."""
        def load() -> dict:
            now = int(time.time())
            rows = db.price_rows_since(now - 2 * max(WINDOWS.values()))  # + previous periods
            items = compute_stats(
                rows,
                now=now,
                min_reporters=settings.min_reporters,
                max_solo=settings.max_solo_listings_per_account,
                outlier_factor=settings.outlier_factor,
            )
            return {"generatedAt": now, "unit": "diamond_per_item", "items": items}

        return public_cache.get_or_compute(("prices",), settings.prices_cache_seconds, load)

    @app.get("/v1/prices")
    def prices(request: Request) -> dict:
        rate_limit("prices", client_ip(request), config.PRICES_PER_MINUTE_PER_IP, 60)
        return price_snapshot()

    @app.get("/v1/rentals")
    def rentals(request: Request) -> dict:
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)

        def load() -> dict:
            return {"listings": current_rentals(db, int(time.time()) - WINDOWS["week"])}

        return public_cache.get_or_compute(("rentals",), min(settings.prices_cache_seconds, 60), load)

    # --- seller dashboard (the mod's "My barrels") -------------------------------

    def shop_limit(ident: Annotated[Identity, Depends(require_identity)]) -> Identity:
        rate_limit("shop", ident.uuid, config.SHOP_PER_MINUTE_PER_ACCOUNT, 60)
        return ident

    @app.get("/v1/shop")
    def shop_overview(ident: Annotated[Identity, Depends(shop_limit)]) -> dict:
        return shop_store.overview(ident.uuid, include_friends=True)

    @app.get("/v1/shop/friends")
    def shop_friends(ident: Annotated[Identity, Depends(shop_limit)]) -> dict:
        return shop_store.friends(ident.uuid)

    @app.post("/v1/shop/friends/add")
    def shop_friend_add(body: ShopFriendIn, ident: Annotated[Identity, Depends(shop_limit)]) -> dict:
        return shop_store.add_friend(ident.uuid, ident.name, body.name)

    @app.post("/v1/shop/friends/remove")
    def shop_friend_remove(body: ShopFriendIn, ident: Annotated[Identity, Depends(shop_limit)]) -> dict:
        return shop_store.remove_friend(ident.uuid, body.name)

    def shop_events_for(uuid: str, after: int, limit: int, unread: bool) -> dict:
        result: dict[str, Any] = {
            "events": shop_store.events(uuid, after=after, limit=limit, unread_only=unread)}
        # Optional (mod 1.0.7+): "tracked" barrels and "unread" events let the mod stop polling idle accounts.
        result.update(shop_store.state(uuid))
        return result

    @app.get("/v1/shop/events")
    def shop_events(
        ident: Annotated[Identity, Depends(shop_limit)],
        after: Annotated[int, Query(ge=0, le=2**63 - 1)] = 0,
        limit: Annotated[int, Query(ge=1, le=200)] = 50,
        unread: bool = False,
    ) -> dict:
        return shop_events_for(ident.uuid, after, limit, unread)

    @app.post("/v1/shop/events/ack")
    def shop_ack(body: ShopAckIn, ident: Annotated[Identity, Depends(shop_limit)]) -> dict:
        return {"acked": shop_store.ack(ident.uuid, body.upTo)}

    @app.post("/v1/shop/barrels/remove")
    def shop_remove(body: ShopBarrelIn, ident: Annotated[Identity, Depends(shop_limit)]) -> dict:
        return shop_remove_for(ident.uuid, body)

    def shop_remove_for(uuid: str, body: ShopBarrelIn) -> dict:
        place = (body.world, body.dimension, body.x, body.y, body.z)
        return {"removed": shop_store.remove(uuid, place)}

    def player_shop_account(request: Request, scope: ApiScope) -> str:
        def account(_conn: sqlite3.Connection, uuid: str, _nickname: str) -> str:
            rate_limit("shop", uuid, config.SHOP_PER_MINUTE_PER_ACCOUNT, 60)
            return uuid

        # ShopStore owns its own transactions. As with mod requests, an already
        # authorized shop request may complete while credentials are revoked.
        return player_api_key(request, scope, account)

    @app.get("/v1/api/shop")
    def api_shop_overview(request: Request) -> dict:
        return shop_store.overview(player_shop_account(request, "shop:read"), include_friends=False)

    @app.get("/v1/api/shop/events")
    def api_shop_events(
        request: Request,
        after: Annotated[int, Query(ge=0, le=2**63 - 1)] = 0,
        limit: Annotated[int, Query(ge=1, le=200)] = 50,
        unread: bool = False,
    ) -> dict:
        return shop_events_for(player_shop_account(request, "events:read"), after, limit, unread)

    @app.post("/v1/api/shop/events/ack")
    def api_shop_ack(request: Request, body: ShopAckIn) -> dict:
        return {"acked": shop_store.ack(player_shop_account(request, "events:ack"), body.upTo)}

    @app.post("/v1/api/shop/barrels/remove")
    def api_shop_remove(request: Request, body: ShopBarrelIn) -> dict:
        return shop_remove_for(player_shop_account(request, "barrels:remove"), body)

    @app.get("/v1/site-shop")
    def site_shop(request: Request) -> dict:
        rate_limit("site-shop-ip", client_ip(request), 120, 60)
        _, session = site_cookies(request)

        def read(conn, account: dict) -> dict:
            rate_limit("site-shop-account", account["uuid"], 30, 60)
            return shop_store.site_snapshot(conn, account["uuid"])

        result = site_logins.with_session(session, read)
        if result is None:
            raise HTTPException(401, "website login required")
        return result

    # --- private website portfolio -------------------------------------------

    @app.get("/v1/portfolio")
    def get_portfolio(request: Request) -> dict:
        rate_limit("portfolio-read-ip", client_ip(request), 240, 60)
        _, session = site_cookies(request)

        def read(conn, account: dict) -> dict:
            rate_limit("portfolio-read-account", account["uuid"], 120, 60)
            return portfolio_store.snapshot(conn, account["uuid"])

        snapshot = site_logins.with_session(session, read)
        if snapshot is None:
            raise HTTPException(401, "website login required")
        return value_portfolio(snapshot, price_snapshot()["items"])

    @app.put("/v1/portfolio/positions/{asset_id}")
    def put_portfolio_position(asset_id: str, body: PositionIn, request: Request) -> dict:
        rate_limit("portfolio-write-ip", client_ip(request), 240, 60)
        validate_asset_id(asset_id)
        _, session = site_cookies(request)

        def write(conn, account: dict) -> dict:
            rate_limit("portfolio-write-account", account["uuid"], 120, 60)
            return portfolio_store.put_position(conn, account["uuid"], asset_id, body.quantity)

        result = site_logins.with_session(session, write)
        if result is None:
            raise HTTPException(401, "website login required")
        return result

    # --- local-only physical vault (authority/CSRF/no-store guarded above) ------

    def require_vault_store() -> VaultStore:
        if vault_store is None:
            raise HTTPException(404, "Not Found")
        return vault_store

    def vault_admin(request: Request) -> None:
        # Never authorize a custody administrator from a website session.
        rate_limit("vault-admin-ip", request.client.host, 180, 60)
        tokens = request.headers.getlist("x-admin-token")
        if len(tokens) > 1:
            raise HTTPException(401, "invalid admin token")
        require_admin(tokens[0] if tokens else None)
        if request.method != "GET":
            rate_limit("vault-admin-write", request.client.host, 120, 60)

    @app.get("/v1/vault")
    def get_vault(request: Request) -> dict:
        store = require_vault_store()
        rate_limit("vault-read-ip", request.client.host, 180, 60)
        _, session = site_cookies(request)

        def read(conn, account: dict) -> dict:
            rate_limit("vault-read-account", account["uuid"], 120, 60)
            return store.snapshot(conn, account)

        snapshot = site_logins.with_session(session, read)
        if snapshot is None:
            raise HTTPException(401, "website login required")
        # price_snapshot uses the database too: never call it inside with_session.
        return {**value_vault(snapshot, price_snapshot()["items"]), "pickupPoint": vault_point}

    @app.post("/v1/vault/withdrawals")
    def submit_vault_withdrawal(body: PlayerWithdrawalIn, request: Request) -> dict:
        store = require_vault_store()
        rate_limit("vault-submit-ip", request.client.host, 60, 60)
        _, session = site_cookies(request)

        def reserve(conn, account: dict) -> dict:
            rate_limit("vault-submit-account", account["uuid"], 20, 60)
            return store.player_withdrawal(conn, account["uuid"], body)

        operation = site_logins.with_session(session, reserve)
        if operation is None:
            raise HTTPException(401, "website login required")
        return {"operation": operation}

    @app.post("/v1/vault/withdrawals/{operation_id}/received")
    def vault_received(
        operation_id: Annotated[int, ApiPath(ge=1, le=MAX_SAFE_INTEGER)],
        body: VaultEmptyIn, request: Request,
    ) -> dict:
        store = require_vault_store()
        rate_limit("vault-receive-ip", request.client.host, 60, 60)
        _, session = site_cookies(request)

        def receive(conn, account: dict) -> dict:
            rate_limit("vault-receive-account", account["uuid"], 30, 60)
            return store.transition(conn, operation_id, "completed", owner=account["uuid"])

        operation = site_logins.with_session(session, receive)
        if operation is None:
            raise HTTPException(401, "website login required")
        return {"operation": operation}

    vault_admin_dependencies = [Depends(vault_admin)]

    # --- local-only, fully collateralized NTH/DIA spot exchange ----------------

    def require_spot_store() -> SpotStore:
        if spot_store is None:
            raise HTTPException(404, "Not Found")
        return spot_store

    @app.get("/v1/vault/exchange")
    def get_spot_exchange(request: Request) -> dict:
        store = require_spot_store()
        rate_limit("spot-read-ip", request.client.host, 180, 60)
        _, session = site_cookies(request)

        def read(conn, account: dict) -> dict:
            rate_limit("spot-read-account", account["uuid"], 120, 60)
            return store.snapshot(conn, account["uuid"])

        snapshot = site_logins.with_session(session, read)
        if snapshot is None:
            raise HTTPException(401, "website login required")
        return snapshot

    @app.post("/v1/vault/exchange/orders")
    def place_spot_order(body: SpotOrderIn, request: Request) -> dict:
        store = require_spot_store()
        rate_limit("spot-write-ip", request.client.host, 120, 60)
        _, session = site_cookies(request)

        def write(conn, account: dict) -> dict:
            rate_limit("spot-write-account", account["uuid"], 60, 60)
            return store.place(conn, account["uuid"], body)

        order = site_logins.with_session(session, write)
        if order is None:
            raise HTTPException(401, "website login required")
        return {"order": order}

    @app.post("/v1/vault/exchange/orders/{order_id}/cancel")
    def cancel_spot_order(
        order_id: Annotated[int, ApiPath(ge=1, le=MAX_SAFE_INTEGER)],
        body: VaultEmptyIn, request: Request,
    ) -> dict:
        store = require_spot_store()
        rate_limit("spot-write-ip", request.client.host, 120, 60)
        _, session = site_cookies(request)

        def write(conn, account: dict) -> dict:
            rate_limit("spot-write-account", account["uuid"], 60, 60)
            return store.cancel(conn, account["uuid"], order_id)

        order = site_logins.with_session(session, write)
        if order is None:
            raise HTTPException(401, "website login required")
        return {"order": order}

    @app.get("/v1/admin/vault", dependencies=vault_admin_dependencies)
    def admin_vault(uuid: Annotated[str | None, Query(max_length=36)] = None) -> dict:
        return require_vault_store().admin_snapshot(normalize_uuid(uuid) if uuid is not None else None)

    @app.post("/v1/admin/vault/members", dependencies=vault_admin_dependencies)
    def admin_vault_member(body: VaultMemberIn) -> dict:
        return {"member": require_vault_store().put_member(body)}

    @app.post("/v1/admin/vault/deposits", dependencies=vault_admin_dependencies)
    def admin_vault_deposit(body: VaultOperationIn) -> dict:
        return {"operation": require_vault_store().create_operation(body, "deposit")}

    @app.post("/v1/admin/vault/withdrawals", dependencies=vault_admin_dependencies)
    def admin_vault_withdrawal(body: VaultOperationIn) -> dict:
        return {"operation": require_vault_store().create_operation(body, "withdrawal")}

    @app.post("/v1/admin/vault/withdrawals/{operation_id}/{action}", dependencies=vault_admin_dependencies)
    def admin_vault_transition(
        operation_id: Annotated[int, ApiPath(ge=1, le=MAX_SAFE_INTEGER)],
        action: str, body: VaultEmptyIn,
    ) -> dict:
        target = {"ready": "ready", "complete": "completed", "cancel": "cancelled"}.get(action)
        if target is None:
            raise HTTPException(404, "Not Found")
        return {"operation": require_vault_store().admin_transition(operation_id, target)}

    # --- real-diamond share exchange (docs/exchange-api.md) ---------------------

    def spot_pilot_file(name: str, media_type: str) -> FileResponse:
        if not settings.exchange.spot_pilot:
            raise HTTPException(404, "Not Found")
        return FileResponse(SPOT_PILOT_DIRECTORY / name, media_type=media_type, headers={
            "Cache-Control": "no-store",
            "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self'; "
                                       "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
            "Referrer-Policy": "no-referrer",
            "X-Content-Type-Options": "nosniff",
            "X-Robots-Tag": "noindex, nofollow",
        })

    @app.get("/v1/exchange/pilot", include_in_schema=False)
    def spot_pilot_page() -> FileResponse:
        return spot_pilot_file("index.html", "text/html")

    @app.get("/v1/exchange/pilot.js", include_in_schema=False)
    def spot_pilot_js() -> FileResponse:
        return spot_pilot_file("pilot.js", "text/javascript")

    @app.get("/v1/exchange/pilot.css", include_in_schema=False)
    def spot_pilot_css() -> FileResponse:
        return spot_pilot_file("pilot.css", "text/css")

    def exchange_account(request: Request, action: Callable[[Any, str], Any], *, write: bool) -> Any:
        """Run ``action(conn, uuid)`` in one BEGIN IMMEDIATE transaction.

        Identity is the Minecraft UUID from either the mod's financial Bearer token or the
        website session cookie; Bearer wins when both are present.
        """
        ip = client_ip(request)
        rate_limit("exchange-write-ip" if write else "exchange-read-ip", ip, 120 if write else 240, 60)
        authorizations = request.headers.getlist("authorization")

        def limited(conn, uuid: str) -> Any:
            expected = request.headers.getlist("x-exchange-account")
            if (expected or (write and settings.exchange.spot_pilot and not authorizations)) and expected != [uuid]:
                raise HTTPException(409, "exchange account changed; refresh before trading")
            mode = request.headers.getlist("x-exchange-mode") if write else []
            if mode and (mode != ["spot-pilot"] or not settings.exchange.spot_pilot):
                raise HTTPException(409, "server is not running the spot pilot")
            rate_limit("exchange-write-account" if write else "exchange-read-account", uuid,
                       60 if write else 120, 60)
            return action(conn, uuid)

        if authorizations:
            ident = financial_identity(authorizations)

            def run(conn) -> Any:
                if conn.execute("SELECT 1 FROM bans WHERE uuid=?", (ident.uuid,)).fetchone():
                    raise HTTPException(403, "banned")
                return limited(conn, ident.uuid)

            return db._tx(run, immediate=True)
        _, session = site_cookies(request)
        result = site_logins.with_session(session, lambda conn, account: limited(conn, account["uuid"]))
        if result is None:
            raise HTTPException(401, "login required")
        return result

    def has_credentials(request: Request) -> bool:
        return "authorization" in request.headers or site_cookies(request)[1] is not None

    def exchange_public(key: tuple, max_age: int, loader: Callable[[Any], dict]) -> dict:
        return public_cache.get_or_compute(("exchange",) + key, max_age, lambda: db._tx(loader))

    def after_trades(result: dict) -> None:
        # Risk is re-evaluated right after every trade, outside the order's transaction.
        if result.get("trades"):
            try:
                exchange.risk_tick()
            except Exception:
                log.exception("post-trade exchange risk tick failed")

    @app.get("/v1/exchange/instruments")
    def exchange_instruments(request: Request, response: Response) -> dict:
        rate_limit("exchange-public-ip", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        response.headers["Cache-Control"] = "public, max-age=10"
        return exchange_public(("instruments",), 5, lambda conn: {
            "unitsPerDiamond": ex.UNITS, "exchangeEnabled": settings.exchange.enabled,
            "spotPilot": settings.exchange.spot_pilot,
            "minecraftCodeServer": settings.mc_oauth_display_server if settings.mc_oauth_enabled else None,
            "instruments": exchange.instruments(conn),
        })

    @app.get("/v1/exchange/market")
    def exchange_market(
        request: Request, response: Response,
        symbol: Annotated[str, Query(pattern=ex.SYMBOL_PATTERN)],
        depth: Annotated[int, Query(ge=1, le=50)] = 20,
    ) -> dict:
        rate_limit("exchange-public-ip", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        public = exchange_public(("market", symbol, depth), 1, lambda conn: exchange.market(conn, symbol, depth))
        if not has_credentials(request):
            response.headers["Cache-Control"] = "public, max-age=2"
            return {**public, "account": None}
        account = exchange_account(request, lambda conn, uuid: exchange.account(conn, uuid, symbol), write=False)
        return {**public, "account": account}

    @app.get("/v1/exchange/candles")
    def exchange_candles(
        request: Request, response: Response,
        symbol: Annotated[str, Query(pattern=ex.SYMBOL_PATTERN)],
        interval: Annotated[str, Query(pattern=r"^(1m|5m|1h|1d)$")] = "5m",
        limit: Annotated[int, Query(ge=1, le=500)] = 200,
    ) -> dict:
        rate_limit("exchange-public-ip", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        response.headers["Cache-Control"] = "public, max-age=15"
        return exchange_public(("candles", symbol, interval, limit), 10,
                               lambda conn: exchange.candles(conn, symbol, interval, limit))

    def office_player(request: Request, response: Response) -> Identity:
        if not office_wallet:
            raise HTTPException(404, "office wallet unavailable")
        response.headers["Cache-Control"] = "no-store"
        if "origin" in request.headers or "cookie" in request.headers:
            raise HTTPException(401, "mod authentication required")
        ident = require_financial_identity(request)
        if request.headers.getlist("x-exchange-account") != [ident.uuid]:
            raise HTTPException(409, "account changed")
        rate_limit("office-ip", client_ip(request), 120, 60)
        rate_limit("office-player", ident.uuid, 30, 60)
        return ident

    def office_balance_for(conn, uuid: str) -> dict:
        account = exchange.account(conn, uuid)
        requests = exchange.office_requests(conn, uuid)
        journal = exchange.history(conn, uuid, None, 100)
        entries = journal["entries"]
        trade_ids = [entry["tradeId"] for entry in entries if entry["tradeId"] is not None]
        trades = {}
        if trade_ids:
            marks = ",".join("?" for _ in trade_ids)
            trades = {
                row["id"]: row for row in conn.execute(
                    "SELECT t.id,t.buyer,t.seller,t.buyer_fee,t.seller_fee,i.symbol "
                    "FROM ex_trades t JOIN ex_instruments i ON i.id=t.instrument_id "
                    f"WHERE t.id IN ({marks}) AND (t.buyer=? OR t.seller=?)",
                    (*trade_ids, uuid, uuid),
                ).fetchall()
            }
        movements = []
        for entry in entries:
            delta = sum(line["available"] + line["reserved"] for line in entry["lines"]
                        if line["asset"] == ex.DIA)
            if not delta:
                continue
            movement = {"id": entry["id"], "kind": entry["kind"], "createdAt": entry["createdAt"],
                        "delta": delta}
            trade = trades.get(entry["tradeId"])
            if trade is not None:
                buyer = trade["buyer"] == uuid
                movement.update({"symbol": trade["symbol"], "side": "buy" if buyer else "sell",
                                 "fee": trade["buyer_fee"] if buyer else trade["seller_fee"]})
            movements.append(movement)
        return {"uuid": uuid, "unitsPerDiamond": ex.UNITS, "diamonds": account["diamonds"],
                "officeWallet": True, "withdrawals": requests, "withdrawal": requests[0] if requests else None,
                "history": movements, "historyCursor": max((entry["id"] for entry in entries), default=0)}

    @app.get("/v1/exchange/wallet")
    def office_balance(ident: Annotated[Identity, Depends(office_player)]) -> dict:
        return db._tx(lambda conn: office_balance_for(conn, ident.uuid))

    @app.post("/v1/exchange/wallet/withdrawals")
    def office_withdrawal(body: ex.OfficeWithdrawalIn, ident: Annotated[Identity, Depends(office_player)]) -> dict:
        rate_limit("office-withdraw", ident.uuid, 10, 60)
        return db._tx(lambda conn: exchange.office_withdraw(conn, ident.uuid, body), immediate=True)

    @app.post("/v1/exchange/wallet/deposit-notices")
    def office_deposit_notice(
        body: ex.OfficeWithdrawalIn, ident: Annotated[Identity, Depends(office_player)],
    ) -> dict:
        return db._tx(
            lambda conn: exchange.office_deposit_notice(conn, ident.uuid, ident.name, body),
            immediate=True,
        )

    def site_office_account(
        request: Request, action: Callable[[Any, dict[str, str]], dict], *, write_limit: str | None = None,
    ) -> dict:
        rate_limit("office-ip", client_ip(request), 120, 60)

        def run(conn, account: dict[str, str]) -> dict:
            uuid = account["uuid"]
            rate_limit("office-player", uuid, 30, 60)
            if write_limit:
                rate_limit(write_limit, uuid, 10, 60)
            return action(conn, account)

        return site_bound_account(request, run)

    @app.get("/v1/site-wallet")
    def site_wallet_balance(request: Request) -> dict:
        return site_office_account(request, lambda conn, account: office_balance_for(conn, account["uuid"]))

    @app.post("/v1/site-wallet/withdrawals")
    def site_wallet_withdrawal(body: ex.OfficeWithdrawalIn, request: Request) -> dict:
        return site_office_account(
            request, lambda conn, account: exchange.office_withdraw(conn, account["uuid"], body),
            write_limit="office-withdraw",
        )

    @app.post("/v1/site-wallet/deposit-notices")
    def site_wallet_deposit_notice(body: ex.OfficeWithdrawalIn, request: Request) -> dict:
        return site_office_account(
            request, lambda conn, account: exchange.office_deposit_notice(
                conn, account["uuid"], account["nickname"], body,
            ),
            write_limit="office-deposit-notice",
        )

    def api_wallet_account(
        request: Request, scope: ApiScope, action: Callable[[sqlite3.Connection, str, str], dict],
        *, write_limit: str | None = None,
    ) -> dict:
        if not office_wallet:
            raise HTTPException(404, "office wallet unavailable")
        rate_limit("office-ip", client_ip(request), 120, 60)

        def run(conn: sqlite3.Connection, uuid: str, nickname: str) -> dict:
            rate_limit("office-player", uuid, 30, 60)
            if write_limit:
                rate_limit(write_limit, uuid, 10, 60)
            return action(conn, uuid, nickname)

        return player_api_key(request, scope, run)

    @app.get("/v1/api/wallet")
    def api_wallet_balance(request: Request) -> dict:
        return api_wallet_account(request, "wallet:read", lambda conn, uuid, _: office_balance_for(conn, uuid))

    @app.post("/v1/api/wallet/withdrawals")
    def api_wallet_withdrawal(request: Request, body: ex.OfficeWithdrawalIn) -> dict:
        return api_wallet_account(
            request, "wallet:withdraw", lambda conn, uuid, _: exchange.office_withdraw(conn, uuid, body),
            write_limit="office-withdraw",
        )

    @app.post("/v1/api/wallet/deposit-notices")
    def api_wallet_deposit_notice(request: Request, body: ex.OfficeWithdrawalIn) -> dict:
        return api_wallet_account(
            request, "wallet:deposit", lambda conn, uuid, nickname: exchange.office_deposit_notice(
                conn, uuid, nickname, body,
            ),
            write_limit="office-deposit-notice",
        )

    @app.get("/v1/exchange/account")
    def exchange_get_account(request: Request) -> dict:
        return exchange_account(request, lambda conn, uuid: exchange.account(conn, uuid), write=False)

    @app.get("/v1/exchange/history")
    def exchange_history(
        request: Request,
        before: Annotated[int | None, Query(ge=1, le=MAX_SAFE_INTEGER)] = None,
        limit: Annotated[int, Query(ge=1, le=100)] = 50,
    ) -> dict:
        return exchange_account(request, lambda conn, uuid: exchange.history(conn, uuid, before, limit), write=False)

    @app.get("/v1/exchange/orders")
    def exchange_orders(
        request: Request,
        before: Annotated[int | None, Query(ge=1, le=MAX_SAFE_INTEGER)] = None,
        limit: Annotated[int, Query(ge=1, le=100)] = 50,
    ) -> dict:
        def read(conn, uuid: str) -> dict:
            orders = exchange.order_history(conn, uuid, before, limit)
            return {"orders": orders, "nextBefore": orders[-1]["id"] if len(orders) == limit else None}

        return exchange_account(request, read, write=False)

    @app.post("/v1/exchange/preview")
    def exchange_preview(body: ex.OrderPreviewIn, request: Request) -> dict:
        return exchange_account(request, lambda conn, uuid: exchange.preview_order(conn, uuid, body), write=False)

    def require_offering_pilot() -> None:
        if not settings.exchange.spot_pilot:
            raise HTTPException(404, "Not Found")

    def company_site_account(request: Request, action: Callable[[Any, str], Any], *, write: bool) -> Any:
        require_offering_pilot()
        if request.headers.getlist("authorization"):
            raise HTTPException(401, "website sign-in required")
        return exchange_account(request, action, write=write)

    @app.get("/v1/exchange/companies/mine")
    def exchange_my_companies(request: Request) -> dict:
        return company_site_account(request, exchange.company_dashboard, write=False)

    @app.post("/v1/exchange/companies/{symbol}/draft")
    def exchange_save_company_draft(
        symbol: Annotated[str, ApiPath(pattern=ex.SYMBOL_PATTERN)], body: ex.OfferingDraftIn, request: Request,
    ) -> dict:
        return company_site_account(
            request, lambda conn, uuid: exchange.save_company_draft(conn, uuid, symbol, body), write=True,
        )

    @app.get("/v1/exchange/offerings")
    def exchange_offerings(request: Request, response: Response) -> dict:
        require_offering_pilot()
        rate_limit("exchange-public-ip", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        response.headers["Cache-Control"] = "no-store"
        return db._tx(lambda conn: {"serverTime": int(ex.time.time()), **exchange.public_offerings(conn)})

    def primary_account(request: Request, action: Callable[[Any, str], Any]) -> Any:
        require_offering_pilot()
        if request.headers.getlist("authorization"):
            if "cookie" in request.headers or "origin" in request.headers:
                raise HTTPException(401, "mixed credentials")
            if ("x-exchange-account" not in request.headers
                    or request.headers.getlist("x-exchange-mode") != ["spot-pilot"]):
                raise HTTPException(409, "refresh exchange account before buying")
        return exchange_account(request, action, write=True)

    @app.post("/v1/exchange/offerings/{sale_id}/preview")
    def exchange_offering_preview(
        sale_id: Annotated[int, ApiPath(ge=1, le=MAX_SAFE_INTEGER)],
        body: ex.PrimaryQuoteIn, request: Request,
    ) -> dict:
        return primary_account(
            request, lambda conn, uuid: exchange.primary_quote(conn, uuid, sale_id, body.quantity),
        )

    @app.post("/v1/exchange/offerings/{sale_id}/buy")
    def exchange_offering_buy(
        sale_id: Annotated[int, ApiPath(ge=1, le=MAX_SAFE_INTEGER)], body: ex.PrimaryOrderIn, request: Request,
    ) -> dict:
        result = primary_account(
            request, lambda conn, uuid: exchange.primary_buy(conn, uuid, sale_id, body),
        )
        after_trades(result)
        return result

    @app.post("/v1/exchange/orders")
    def exchange_place(body: ex.OrderIn, request: Request) -> dict:
        result = exchange_account(request, lambda conn, uuid: exchange.place_order(conn, uuid, body), write=True)
        after_trades(result)
        return result

    @app.post("/v1/exchange/orders/cancel-all")
    def exchange_cancel_all(body: ex.CancelAllIn, request: Request) -> dict:
        return exchange_account(
            request, lambda conn, uuid: {"cancelled": exchange.cancel_all(conn, uuid, body.symbol)}, write=True,
        )

    @app.post("/v1/exchange/orders/{order_id}/cancel")
    def exchange_cancel(
        order_id: Annotated[int, ApiPath(ge=1, le=MAX_SAFE_INTEGER)], body: ex.EmptyIn, request: Request,
    ) -> dict:
        return exchange_account(
            request, lambda conn, uuid: {"order": exchange.cancel(conn, uuid, order_id)}, write=True,
        )

    @app.post("/v1/exchange/lending")
    def exchange_lending(body: ex.LendingIn, request: Request) -> dict:
        return exchange_account(request, lambda conn, uuid: exchange.lending(conn, uuid, body), write=True)

    @app.post("/v1/exchange/margin/repay")
    def exchange_repay(body: ex.RepayIn, request: Request) -> dict:
        return exchange_account(request, lambda conn, uuid: exchange.repay(conn, uuid), write=True)

    @app.post("/v1/exchange/margin/close")
    def exchange_close(body: ex.CloseIn, request: Request) -> dict:
        result = exchange_account(
            request, lambda conn, uuid: exchange.close_position(conn, uuid, body.symbol), write=True,
        )
        after_trades(result)
        return result

    def exchange_admin(request: Request) -> None:
        # Admin token only; never a website session. Not exposed by the public worker.
        rate_limit("exchange-admin-ip", client_ip(request), 180, 60)
        tokens = request.headers.getlist("x-admin-token")
        if len(tokens) > 1:
            raise HTTPException(401, "invalid admin token")
        require_admin(tokens[0] if tokens else None)

    exchange_admin_dependencies = [Depends(exchange_admin)]

    def admin_symbol(symbol: str) -> str:
        if not ex.SYMBOL_RE.fullmatch(symbol):
            raise HTTPException(404, "instrument not found")
        return symbol

    @app.get("/v1/admin/exchange", dependencies=exchange_admin_dependencies)
    def admin_exchange() -> dict:
        return exchange.admin_dashboard()

    @app.get("/v1/admin/exchange/accounts/{uuid}", dependencies=exchange_admin_dependencies)
    def admin_exchange_account(uuid: str) -> dict:
        target = normalize_uuid(uuid)
        return db._tx(lambda conn: {**exchange.account(conn, target),
                                    "history": exchange.history(conn, target, None, 100)})

    @app.get("/v1/admin/exchange/companies", dependencies=exchange_admin_dependencies)
    def admin_exchange_companies() -> dict:
        require_offering_pilot()
        return exchange.admin_companies()

    @app.post("/v1/admin/exchange/companies", dependencies=exchange_admin_dependencies)
    def admin_exchange_company(body: ex.CompanyOwnerIn) -> dict:
        require_offering_pilot()
        result = exchange.admin_company(body)
        public_cache.clear()
        return result

    @app.post("/v1/admin/exchange/offerings", dependencies=exchange_admin_dependencies)
    def admin_exchange_offering(body: ex.OfferingIn) -> dict:
        require_offering_pilot()
        result = exchange.admin_offering(body)
        public_cache.clear()
        return result

    @app.post("/v1/admin/exchange/offerings/{campaign_id}/cancel", dependencies=exchange_admin_dependencies)
    def admin_exchange_cancel_offering(
        campaign_id: Annotated[int, ApiPath(ge=1, le=MAX_SAFE_INTEGER)], body: ex.EmptyIn,
    ) -> dict:
        require_offering_pilot()
        result = exchange.admin_cancel_offering(campaign_id)
        public_cache.clear()
        return result

    @app.post("/v1/admin/exchange/instruments", dependencies=exchange_admin_dependencies)
    def admin_exchange_create(body: ex.InstrumentCreateIn) -> dict:
        result = {"instrument": exchange.admin_create_instrument(body)}
        public_cache.clear()
        return result

    @app.post("/v1/admin/exchange/instruments/{symbol}", dependencies=exchange_admin_dependencies)
    def admin_exchange_update(symbol: str, body: ex.InstrumentParams) -> dict:
        result = {"instrument": exchange.admin_update_instrument(admin_symbol(symbol), body)}
        public_cache.clear()
        return result

    @app.post("/v1/admin/exchange/instruments/{symbol}/{action}", dependencies=exchange_admin_dependencies)
    def admin_exchange_status(symbol: str, action: str, body: ex.HaltIn | ex.EmptyIn) -> dict:
        if action not in {"halt", "resume", "delist"}:
            raise HTTPException(404, "Not Found")
        reason = getattr(body, "reason", None)
        result = {"instrument": exchange.admin_status(admin_symbol(symbol), action, reason)}
        public_cache.clear()
        return result

    @app.post("/v1/admin/exchange/custody", dependencies=exchange_admin_dependencies)
    def admin_exchange_custody(body: ex.CustodyIn) -> dict:
        return exchange.admin_custody(body)

    if office_wallet:
        @app.post("/v1/admin/exchange/office-deposit", dependencies=exchange_admin_dependencies)
        def admin_exchange_office_deposit(body: ex.OfficeDepositIn) -> dict:
            return exchange.admin_office_deposit(body)

    @app.post("/v1/admin/exchange/shares", dependencies=exchange_admin_dependencies)
    def admin_exchange_shares(body: ex.SharesIn) -> dict:
        return exchange.admin_shares(body)

    @app.post("/v1/admin/exchange/transfer", dependencies=exchange_admin_dependencies)
    def admin_exchange_transfer(body: ex.TransferIn) -> dict:
        return exchange.admin_transfer(body)

    @app.post("/v1/admin/exchange/margin", dependencies=exchange_admin_dependencies)
    def admin_exchange_margin(body: ex.MarginSwitchIn) -> dict:
        return exchange.admin_margin(body.enabled)

    @app.post("/v1/admin/exchange/orders/{order_id}/cancel", dependencies=exchange_admin_dependencies)
    def admin_exchange_cancel(order_id: Annotated[int, ApiPath(ge=1, le=MAX_SAFE_INTEGER)], body: ex.EmptyIn) -> dict:
        return {"order": exchange.admin_cancel_order(order_id)}

    @app.post("/v1/admin/exchange/accounts/{uuid}/cancel-all", dependencies=exchange_admin_dependencies)
    def admin_exchange_cancel_all(uuid: str, body: ex.EmptyIn) -> dict:
        return exchange.admin_cancel_all(normalize_uuid(uuid))

    @app.post("/v1/admin/exchange/accounts/{uuid}/liquidate", dependencies=exchange_admin_dependencies)
    def admin_exchange_liquidate(uuid: str, body: ex.ForceLiquidateIn) -> dict:
        return exchange.admin_liquidate(normalize_uuid(uuid), body)

    @app.post("/v1/admin/exchange/risk/run", dependencies=exchange_admin_dependencies)
    def admin_exchange_risk(body: ex.EmptyIn) -> dict:
        return exchange.risk_tick()

    # --- public read API for the website --------------------------------------

    def parse_key(key: str) -> tuple[str, str]:
        match = PRICE_KEY_RE.match(key)
        if not match:
            raise HTTPException(400, "invalid key")
        return match.group("item"), match.group("variant") or ""

    @app.get("/v1/overview")
    def overview(request: Request) -> dict:
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        def load() -> dict:
            now = int(time.time())
            week = WINDOWS["week"]
            prices_now = price_snapshot()["items"]
            result = {"generatedAt": now, **db.overview(now - week),
                      "items": sum(1 for v in prices_now.values() if "week" in v)}
            return result

        return public_cache.get_or_compute(("overview",), settings.prices_cache_seconds, load)

    @app.get("/v1/history")
    def price_history(
        request: Request,
        key: Annotated[str, Query(max_length=230)],
        range: Annotated[str, Query(pattern="^(day|week|month)$")] = "week",  # noqa: A002
        resolution: str = "sampled",
    ) -> dict:
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        item, variant = parse_key(key)
        cache_key = (("history-updates", key, range) if resolution == "updates"
                     else ("history", key, range))
        def load() -> dict:
            now = int(time.time())
            span, _, lookback = HISTORY_RANGES[range]
            limit = MAX_UPDATE_ROWS + 1 if resolution == "updates" else None
            rows = db.price_rows_for_key(item, variant, now - span - lookback, max_rows=limit)
            if resolution == "updates":
                try:
                    return {"key": key, "range": range, "resolution": "updates", **history_updates(
                        rows, key=key, now=now, range_name=range,
                        min_reporters=settings.min_reporters,
                        max_solo=settings.max_solo_listings_per_account,
                        outlier_factor=settings.outlier_factor,
                    )}
                except HistoryLimit as exc:
                    raise HTTPException(422, "update history too large; request a shorter range or sampled resolution") from exc
            else:
                result = {"key": key, "range": range, **history(
                    rows, key=key, now=now, range_name=range,
                    min_reporters=settings.min_reporters,
                    max_solo=settings.max_solo_listings_per_account,
                    outlier_factor=settings.outlier_factor,
                )}
            return result

        return public_cache.get_or_compute(cache_key, settings.prices_cache_seconds, load)

    def encode_listings_cursor(
        key: str, after: tuple[float, str, str, int, int, int], include_map_sets: bool,
    ) -> str:
        scope = {"mapSets": True} if include_map_sets else {}
        payload = json.dumps(
            {"v": 1, "key": key, "after": after, **scope},
            ensure_ascii=False, separators=(",", ":"), allow_nan=False,
        ).encode("utf-8")
        signature = hmac.new(
            settings.secret.encode("utf-8"), b"listings-cursor\0" + payload, hashlib.sha256,
        ).digest()
        token = base64.urlsafe_b64encode(payload).rstrip(b"=")
        return f"{token.decode('ascii')}.{base64.urlsafe_b64encode(signature).rstrip(b'=').decode('ascii')}"

    def decode_listings_cursor(
        value: str, key: str, include_map_sets: bool,
    ) -> tuple[float, str, str, int, int, int]:
        def invalid() -> HTTPException:
            return HTTPException(400, "invalid cursor")

        if not re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]{43}", value):
            raise invalid()
        encoded_payload, encoded_signature = value.split(".", 1)
        try:
            payload = base64.b64decode(
                encoded_payload + "=" * (-len(encoded_payload) % 4), altchars=b"-_", validate=True,
            )
            signature = base64.b64decode(
                encoded_signature + "=" * (-len(encoded_signature) % 4), altchars=b"-_", validate=True,
            )
        except (binascii.Error, ValueError):
            raise invalid()
        expected = hmac.new(
            settings.secret.encode("utf-8"), b"listings-cursor\0" + payload, hashlib.sha256,
        ).digest()
        if not hmac.compare_digest(signature, expected):
            raise invalid()
        try:
            decoded = json.loads(payload)
        except (UnicodeDecodeError, ValueError, RecursionError):
            raise invalid()
        if not isinstance(decoded, dict) or decoded.get("v") != 1 or decoded.get("key") != key:
            raise invalid()
        if decoded.get("mapSets", False) is not include_map_sets:
            raise invalid()
        after = decoded.get("after")
        if (
            not isinstance(after, list) or len(after) != 6
            or isinstance(after[0], bool) or not isinstance(after[0], (int, float))
            or not math.isfinite(after[0])
            or not isinstance(after[1], str) or not isinstance(after[2], str)
            or any(type(value) is not int for value in after[3:])
        ):
            raise invalid()
        return float(after[0]), after[1], after[2], after[3], after[4], after[5]

    @app.get("/v1/market/changes")
    def market_changes(
        request: Request, response: Response,
        after: Annotated[int, Query(ge=0, le=2**63 - 1)] = 0,
        limit: Annotated[int, Query(ge=1, le=250)] = 200,
    ) -> dict:
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        response.headers["Cache-Control"] = "no-store"
        return db.market_changes(int(time.time()) - WINDOWS["week"], after, limit)

    @app.get("/v1/listings")
    def listings(
        request: Request,
        key: Annotated[str, Query(max_length=230)],
        limit: Annotated[int | None, Query(ge=1, le=LISTINGS_MAX_LIMIT)] = None,
        cursor: Annotated[str | None, Query(max_length=1024)] = None,
        include_map_previews: Annotated[bool, Query(alias="includeMapPreviews")] = False,
        include_map_sets: Annotated[bool, Query(alias="includeMapSets")] = False,
    ) -> dict:
        """Return a bounded price-ordered page; concurrent changes are not snapshot-isolated."""
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        item, variant = parse_key(key)
        if include_map_previews and item != "filled_map":
            raise HTTPException(400, "map previews are only available for filled_map")
        if include_map_sets and (item, variant) != ("filled_map", ""):
            raise HTTPException(400, "map sets are only available for the filled_map key")
        if include_map_previews and limit is not None and limit > LISTINGS_PREVIEW_MAX_LIMIT:
            raise HTTPException(400, f"limit must be at most {LISTINGS_PREVIEW_MAX_LIMIT} with map previews")
        page_limit = limit if limit is not None else (
            LISTINGS_PREVIEW_MAX_LIMIT if include_map_previews else LISTINGS_DEFAULT_LIMIT
        )
        after = decode_listings_cursor(cursor, key, include_map_sets) if cursor is not None else None
        cache_key = ("listings", key, page_limit, cursor, include_map_previews, include_map_sets)
        def load() -> dict:
            now = int(time.time())
            since = now - WINDOWS["week"]
            rows, next_after = db.latest_listings(
                item, variant, since, page_limit, after, include_map_previews,
                supersede_with_sign_scans=True, include_map_sets=include_map_sets,
            )
            result = {
                "key": key,
                "listings": rows,
                "nextCursor": encode_listings_cursor(key, next_after, include_map_sets) if next_after is not None else None,
            }
            if cursor is None and not include_map_previews:
                # Barrels known only by their sign (price, unknown stock). A separate field, omitted when empty:
                # older mods require a count for every entry of "listings".
                sign_only = sign_scans.listings(item, variant, since, MAX_SIGN_LISTINGS + 1)
                # A report may arrive between the two reads. Prefer the resulting
                # confirmed row and never return a second row for the same barrel.
                def place(row: dict) -> tuple:
                    return row["dimension"], row.get("world", ""), row["x"], row["y"], row["z"]

                confirmed = {place(row) for row in rows}
                sign_only = [row for row in sign_only if place(row) not in confirmed]
                if sign_only:
                    result["signListings"] = sign_only[:MAX_SIGN_LISTINGS]
                    if len(sign_only) > MAX_SIGN_LISTINGS:
                        result["signListingsPartial"] = True
            return result

        # The cache charges each result by its retained size (inline map previews included).
        return public_cache.get_or_compute(cache_key, settings.prices_cache_seconds, load)

    @app.get("/v1/listing-history")
    def listing_history(
        request: Request,
        key: Annotated[str, Query(max_length=230)],
        dimension: Annotated[str, Query(pattern=r"^[a-z0-9_.-]+:[a-z0-9_./-]+$")],
        x: Annotated[int, Query(ge=-30_000_000, le=30_000_000)],
        y: Annotated[int, Query(ge=-2048, le=2048)],
        z: Annotated[int, Query(ge=-30_000_000, le=30_000_000)],
        seller: Annotated[str, Query(pattern=r"^[A-Za-z0-9_]{3,16}$")],
        world: Annotated[str, Query(pattern=r"^[0-9a-f]{0,16}$")] = "",
        range_name: Annotated[str, Query(alias="range", pattern="^(day|week|month)$")] = "month",
    ) -> dict:
        """Public, privacy-minimal price changes for the exact place, product and sign seller."""
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        item, variant = parse_key(key)
        cache_key = ("listing-history", key, dimension, world, x, y, z, seller.casefold(), range_name)

        def load() -> dict:
            now = int(time.time())
            since = now - HISTORY_RANGES[range_name][0]
            return {
                "key": key,
                "range": range_name,
                "generatedAt": now,
                "points": db.barrel_price_history(
                    item, variant, seller, dimension, world, x, y, z, since,
                ),
            }

        return public_cache.get_or_compute(cache_key, settings.prices_cache_seconds, load)

    @app.get("/v1/comments")
    def get_comments(
        request: Request,
        key: Annotated[str, Query(max_length=230)],
        before: Annotated[int | None, Query(gt=0, le=2**63 - 1)] = None,
    ) -> dict:
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        parse_key(key)
        rows = db.list_comments(key, before, 31)
        has_more = len(rows) > 30
        comments = rows[:30]
        next_before = comments[-1]["id"] if has_more else None
        return {"key": key, "comments": comments, "nextBefore": next_before}

    @app.get("/v1/comments/avatar/{uuid}")
    async def comment_avatar(uuid: str, request: Request) -> Response:
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        try:
            normalized_uuid = normalize_avatar_uuid(uuid)
        except ValueError:
            raise HTTPException(400, "invalid uuid")
        try:
            avatar = await avatars.get(normalized_uuid, request.app.state.http)
        except AvatarOverloaded:
            raise HTTPException(503, "avatar service busy", headers={"Retry-After": "5"})
        except httpx.HTTPError:
            raise HTTPException(503, "avatar service unavailable")
        if avatar is None:
            raise HTTPException(
                404, "no custom skin available",
                headers={"Cache-Control": f"public, max-age={NEGATIVE_TTL_SECONDS}"},
            )
        return Response(
            content=avatar,
            media_type="image/png",
            headers={
                "Cache-Control": f"public, max-age={BROWSER_TTL_SECONDS}",
                "X-Content-Type-Options": "nosniff",
            },
        )

    @app.post("/v1/comments", status_code=201)
    def post_comment(
        body: CommentIn,
        request: Request,
    ) -> dict:
        ip = client_ip(request)

        def check(uuid: str) -> None:
            parse_key(body.key)
            if contains_blocked_word(body.text, settings.comment_extra_blocked_words):
                raise HTTPException(422, "comment_blocked")
            if not limiter.hit_all([
                ("comments-acc", uuid, settings.comments_per_minute_per_account, 60),
                ("comments-ip", ip, settings.comments_per_minute_per_ip, 60),
            ]):
                raise HTTPException(429, "rate limit exceeded")

        authorization = request.headers.getlist("authorization")
        if authorization:
            if len(authorization) != 1:
                raise HTTPException(401, "invalid token")
            ident = require_identity(authorization[0])
            check(ident.uuid)
            comment = db.create_comment(body.key, ident.uuid, ident.name, body.text, int(time.time()))
            if comment is None:
                raise HTTPException(403, "banned")
        else:
            _, session = site_cookies(request)
            comment = site_logins.create_comment(session, body.key, body.text, check)
            if comment is None:
                raise HTTPException(401, "website login required")
        return {"comment": comment}

    @app.post("/v1/comments/{comment_id}/reports")
    def report_comment(
        comment_id: Annotated[int, ApiPath(gt=0, le=2**63 - 1)],
        body: CommentReportIn,
        request: Request,
    ) -> dict:
        # Do not accept simple cross-origin browser writes to the anonymous report queue.
        # The mod sends JSON directly, without browser Fetch Metadata.
        media_type = request.headers.get("content-type", "").partition(";")[0].strip().lower()
        if media_type != "application/json":
            raise HTTPException(415, "application/json required")
        if request.headers.get("sec-fetch-site") in {"cross-site", "same-site"}:
            raise HTTPException(403, "cross-origin report not allowed")
        ip = client_ip(request)
        rate_limit("comment-reports", ip, COMMENT_REPORTS_PER_MINUTE_PER_IP, 60)
        authorization = request.headers.getlist("authorization")
        nickname = None
        uuid = None
        if authorization:
            if len(authorization) != 1:
                raise HTTPException(401, "invalid token")
            identity = require_identity(authorization[0])
            nickname, uuid = identity.name, identity.uuid
        else:
            origins = request.headers.getlist("origin")
            allowed = {config.SITE_LOGIN_ORIGIN}
            if local_site:
                allowed.add(config.SITE_LOGIN_LOCAL_ORIGIN)
            if origins and (len(origins) != 1 or origins[0] not in allowed):
                raise HTTPException(403, "cross-origin report not allowed")
            _, session = site_cookies(request)
            account = site_logins.session(session)
            if account is not None:
                nickname, uuid = account["nickname"], account["uuid"]
        principal = b"comment-report-account\0" + uuid.encode() if uuid else b"comment-report-ip\0" + ip.encode()
        fingerprint = hmac.new(
            settings.secret.encode("utf-8"),
            principal,
            hashlib.sha256,
        ).hexdigest()
        exists = db.create_comment_report(
            comment_id, fingerprint, body.reason.value, int(time.time()), reporter_nickname=nickname,
        )
        if not exists:
            raise HTTPException(404, "comment not found")
        return {"reported": True}

    # rows for the market statistics: 30 daily points, each looking 3 days back (+ a day of margin)
    market_span = HISTORY_RANGES["month"][0] + HISTORY_RANGES["month"][2] + 86400

    @app.get("/v1/stats")
    def market_stats_endpoint(request: Request) -> dict:
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        ttl = max(settings.prices_cache_seconds, 300)  # heavier than the other endpoints, changes slowly
        def load() -> dict:
            now = int(time.time())
            recent_since = now - market_span
            retention_since = (
                now - settings.retention_days * 86400 if settings.retention_days > 0 else 0
            )
            # One indexed read serves both the existing ~34-day metrics and the
            # retention-bounded leaderboard; the cache above keeps this work off
            # the request path except once per stats refresh.
            loaded_rows = db.market_rows_since(min(recent_since, retention_since))
            rows = [row for row in loaded_rows if row.ts >= recent_since]
            ranking_rows = (
                [row for row in loaded_rows if row.ts >= retention_since]
                if settings.retention_days > 0 else loaded_rows
            )
            result = market_stats(
                rows, ranking_rows=ranking_rows, now=now,
                sign_generations=sign_scans.current_generations(now - WINDOWS["week"]),
                min_reporters=settings.min_reporters,
                max_solo=settings.max_solo_listings_per_account,
                outlier_factor=settings.outlier_factor,
            )
            return result

        return public_cache.get_or_compute(("stats",), ttl, load)

    if local_site or public_profiles:
        def player_snapshot() -> dict:
            def load() -> dict:
                now = int(time.time())
                profiles = build_profiles(db.market_rows_since(now - PROFILE_LOOKBACK), now=now)
                summary_keys = ("name", "activeListings", "sales7d", "sales30d")
                directory = [{key: p[key] for key in summary_keys} for _, p in sorted(profiles.items())]
                return {"asOf": now, "profiles": profiles, "directory": directory}

            return public_cache.get_or_compute(("players-preview",), settings.prices_cache_seconds, load)

        @app.get("/v1/players", include_in_schema=False)
        def players_directory(request: Request) -> dict:
            rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
            snapshot = player_snapshot()
            return {"asOf": snapshot["asOf"], "players": snapshot["directory"]}

        @app.get("/v1/players/{nick}", include_in_schema=False)
        def player_profile(request: Request, nick: str) -> dict:
            rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
            if not NICK_RE.fullmatch(nick):
                raise HTTPException(404, "player not found")
            profile = player_snapshot()["profiles"].get(nick.lower())
            if profile is None:
                raise HTTPException(404, "player not found")
            return profile_details(profile)

    @app.get("/v1/analysis")
    def analysis(request: Request, key: Annotated[str, Query(max_length=230)]) -> dict:
        rate_limit("public", client_ip(request), PUBLIC_PER_MINUTE_PER_IP, 60)
        item, variant = parse_key(key)
        def load() -> dict:
            now = int(time.time())
            result = key_analysis(
                db.market_rows_since(now - market_span, item, variant), key=key, now=now,
                sign_generations=sign_scans.current_generations(now - WINDOWS["week"]),
                min_reporters=settings.min_reporters,
                max_solo=settings.max_solo_listings_per_account,
                outlier_factor=settings.outlier_factor,
            )
            return result

        return public_cache.get_or_compute(("analysis", key), settings.prices_cache_seconds, load)

    # --- admin ---------------------------------------------------------------

    admin = [Depends(require_admin)]

    @app.get("/v1/admin/portfolio/assets", dependencies=admin)
    def admin_portfolio_assets() -> dict:
        # These are configured manual fallback prices, not resolved market quotes.
        return {"assets": portfolio_store.list_assets()}

    @app.put("/v1/admin/portfolio/assets/{asset_id}", dependencies=admin)
    def admin_put_portfolio_asset(asset_id: str, body: AssetIn) -> dict:
        return portfolio_store.put_asset(validate_asset_id(asset_id), body)

    @app.post("/v1/admin/bans", dependencies=admin)
    def add_ban(body: BanIn) -> dict:
        uuid = normalize_uuid(body.uuid)
        db.add_ban(uuid, body.reason, int(time.time()))
        if spot_store is not None:
            # The ban is already committed; another worker's matcher also checks
            # bans under BEGIN IMMEDIATE. Release resting collateral immediately
            # so the existing operator custody flow can return physical items.
            spot_store.reconcile()
        exchange.reconcile_bans()
        public_cache.clear()
        return {"ok": True, "uuid": uuid}

    @app.delete("/v1/admin/bans/{uuid}", dependencies=admin)
    def remove_ban(uuid: str) -> dict:
        removed = db.remove_ban(normalize_uuid(uuid))
        public_cache.clear()
        return {"ok": True, "removed": removed}

    @app.get("/v1/admin/bans", dependencies=admin)
    def list_bans() -> dict:
        return {"bans": db.list_bans()}

    @app.get("/v1/admin/reports", dependencies=admin)
    def list_reports(
        uuid: str | None = None,
        item: str | None = None,
        limit: Annotated[int, Query(ge=1, le=1000)] = 100,
    ) -> dict:
        uuid_n = normalize_uuid(uuid) if uuid else None
        if item and item.startswith("minecraft:"):
            item = item[len("minecraft:"):]
        return {"reports": db.list_reports(uuid_n, item or None, limit)}

    @app.delete("/v1/admin/reports", dependencies=admin)
    def delete_reports(uuid: str) -> dict:
        deleted = db.delete_reports_of(normalize_uuid(uuid))
        sign_scans.delete_of(normalize_uuid(uuid))
        public_cache.clear()
        return {"deleted": deleted}

    @app.post("/v1/admin/reparse", dependencies=admin)
    def reparse() -> dict:
        counts = db.reparse_all()
        public_cache.clear()
        return counts

    @app.get("/v1/admin/snapshot", dependencies=admin)
    def snapshot() -> FileResponse:
        """Download a consistent copy of the whole SQLite database."""
        fd, path = tempfile.mkstemp(prefix="ppltrades-snapshot-", suffix=".db")
        os.close(fd)
        try:
            db.snapshot(path)
        except BaseException:
            Path(path).unlink(missing_ok=True)
            raise
        name = time.strftime("ppltrades-%Y%m%d-%H%M%S.db", time.gmtime())
        return FileResponse(path, filename=name, media_type="application/vnd.sqlite3",
                            background=BackgroundTask(os.remove, path))

    @app.get("/v1/admin/worlds", dependencies=admin)
    def admin_worlds(days: Annotated[int, Query(ge=1, le=60)] = 7) -> dict:
        """Reports per world id over the last `days`: shows which id is the trading world."""
        return {"tradingWorlds": list(settings.trading_worlds),
                "worlds": db.worlds(int(time.time()) - days * 86400)}

    @app.get("/v1/admin/unparsed", dependencies=admin)
    def unparsed(limit: Annotated[int, Query(ge=1, le=1000)] = 100) -> dict:
        return {"unparsed": db.unparsed(limit)}

    @app.delete("/v1/admin/comments/{comment_id}", dependencies=admin)
    def delete_comment(comment_id: Annotated[int, ApiPath(gt=0, le=2**63 - 1)]) -> dict:
        return {"ok": True, "removed": db.delete_comment(comment_id)}

    @app.get("/v1/admin/comment-reports", dependencies=admin)
    def list_comment_reports(
        limit: Annotated[int, Query(ge=1, le=500)] = 100,
    ) -> dict:
        return {"reports": db.list_comment_reports(limit)}

    @app.delete("/v1/admin/comment-reports/{report_id}", dependencies=admin)
    def dismiss_comment_report(
        report_id: Annotated[int, ApiPath(gt=0, le=2**63 - 1)],
    ) -> dict:
        return {"ok": True, "removed": db.delete_comment_report(report_id)}

    if paper_store is not None:
        def paper_symbol_mark(symbol: str) -> int:
            market = db._tx(lambda conn: exchange.market(conn, symbol, 20))
            mark = market["ticker"]["last"]
            if type(mark) is not int:
                raise HTTPException(409, "Symbol has no last trade price")
            return mark

        @app.get("/v1/site-paper", include_in_schema=False)
        def paper_state(
            request: Request, response: Response,
            symbol: Annotated[str | None, Query(pattern=ex.SYMBOL_PATTERN)] = None,
        ) -> dict:
            rate_limit("paper", client_ip(request), 240, 60)
            mark = paper_symbol_mark(symbol) if symbol is not None else None
            token, state = paper_store.snapshot(request.cookies.get("ppltrades_paper"), symbol=symbol, mark=mark)
            response.set_cookie("ppltrades_paper", token, httponly=True, samesite="strict", path="/v1/site-paper")
            return state

        @app.post("/v1/site-paper", include_in_schema=False)
        def paper_action(
            request: Request, body: PaperAction,
            symbol: Annotated[str | None, Query(pattern=ex.SYMBOL_PATTERN)] = None,
        ) -> dict:
            rate_limit("paper", client_ip(request), 240, 60)
            mark = paper_symbol_mark(symbol) if symbol is not None else None
            return paper_store.snapshot(
                request.cookies.get("ppltrades_paper"), body, symbol=symbol, mark=mark,
            )[1]

    if local_site:
        app.mount("/", StaticFiles(directory=LOCAL_SITE_DIRECTORY, html=True), name="local-site")

    return app


def app_factory() -> FastAPI:
    """Entry point for `uvicorn app.main:app_factory --factory`."""
    logging.basicConfig(level=logging.INFO)
    return create_app()
