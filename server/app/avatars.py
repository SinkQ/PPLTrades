"""Safe, bounded retrieval and rendering of official Minecraft skin heads."""

from __future__ import annotations

import asyncio
import base64
import binascii
import io
import json
import re
import time
from collections import OrderedDict

import httpx
from PIL import Image, UnidentifiedImageError

UUID_COMPACT_RE = re.compile(r"[0-9a-f]{32}\Z")
UUID_HYPHENATED_RE = re.compile(
    r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\Z"
)
TEXTURE_URL_RE = re.compile(r"https://textures\.minecraft\.net/texture/[0-9a-f]{32,64}\Z")

PROFILE_URL = "https://sessionserver.mojang.com/session/minecraft/profile/"
MAX_PROFILE_BYTES = 256 * 1024
MAX_TEXTURE_BYTES = 1024 * 1024
MAX_TEXTURE_PROPERTY_CHARS = 128 * 1024

SUCCESS_TTL_SECONDS = 6 * 60 * 60
BROWSER_TTL_SECONDS = 60 * 60
NEGATIVE_TTL_SECONDS = 5 * 60
MAX_CACHE_ENTRIES = 2048
MAX_INFLIGHT = 64
MAX_CONCURRENT_FETCHES = 4


class AvatarOverloaded(Exception):
    """The small avatar fetch queue is full."""


def normalize_avatar_uuid(value: str) -> str:
    """Accept only canonical lowercase compact or hyphenated UUID strings."""
    if UUID_COMPACT_RE.fullmatch(value):
        return value
    if UUID_HYPHENATED_RE.fullmatch(value):
        return value.replace("-", "")
    raise ValueError("invalid uuid")


def _texture_url(profile_url: object) -> str | None:
    if not isinstance(profile_url, str):
        return None
    if profile_url.startswith("http://"):
        profile_url = "https://" + profile_url[len("http://"):]
    if not TEXTURE_URL_RE.fullmatch(profile_url):
        return None
    return profile_url


def _decode_skin_url(profile: bytes, uuid: str) -> str | None:
    try:
        data = json.loads(profile)
        if not isinstance(data, dict) or data.get("id") != uuid:
            return None
        properties = data.get("properties")
        if not isinstance(properties, list):
            return None
        for prop in properties:
            if not isinstance(prop, dict) or prop.get("name") != "textures":
                continue
            value = prop.get("value")
            if (not isinstance(value, str)
                    or len(value) > MAX_TEXTURE_PROPERTY_CHARS):
                continue
            decoded = base64.b64decode(value, validate=True)
            texture_data = json.loads(decoded)
            textures = texture_data.get("textures") if isinstance(texture_data, dict) else None
            skin = textures.get("SKIN") if isinstance(textures, dict) else None
            url = skin.get("url") if isinstance(skin, dict) else None
            validated = _texture_url(url)
            if validated is not None:
                return validated
        return None
    except (ValueError, TypeError, UnicodeDecodeError, binascii.Error, json.JSONDecodeError):
        return None


def _render_head(skin_png: bytes) -> bytes | None:
    """Validate a vanilla skin PNG and return its front face with hat composited."""
    try:
        with Image.open(io.BytesIO(skin_png), formats=("PNG",)) as source:
            if source.size not in {(64, 32), (64, 64)}:
                return None
            source.verify()
        with Image.open(io.BytesIO(skin_png), formats=("PNG",)) as source:
            source.load()
            rgba = source.convert("RGBA")
            face = rgba.crop((8, 8, 16, 16))
            # The game treats the base face as opaque, even if a malformed or
            # transparent skin marks those pixels otherwise.
            face.putalpha(255)
            has_legacy_overlay = True
            if rgba.size == (64, 32):
                legacy_alpha = rgba.getchannel("A").crop((32, 0, 64, 32))
                has_legacy_overlay = legacy_alpha.getextrema()[0] < 128
            if has_legacy_overlay:
                hat = rgba.crop((40, 8, 48, 16))
                head = Image.alpha_composite(face, hat)
            else:
                head = face
            output = io.BytesIO()
            head.save(output, format="PNG", optimize=False)
            return output.getvalue()
    except (UnidentifiedImageError, OSError, ValueError, SyntaxError, Image.DecompressionBombError):
        return None


async def _read_limited(response: httpx.Response, maximum: int) -> bytes | None:
    content_length = response.headers.get("content-length")
    if content_length is not None:
        try:
            if int(content_length) > maximum:
                return None
        except ValueError:
            return None
    body = bytearray()
    async for chunk in response.aiter_bytes():
        if len(body) + len(chunk) > maximum:
            return None
        body.extend(chunk)
    return bytes(body)


class AvatarService:
    """Per-app bounded success/negative cache and deduplicated fetch queue."""

    def __init__(self) -> None:
        self._cache: OrderedDict[str, tuple[float, bytes | None]] = OrderedDict()
        self._inflight: dict[str, asyncio.Task[bytes | None]] = {}
        self._lock = asyncio.Lock()
        self._fetch_slots = asyncio.Semaphore(MAX_CONCURRENT_FETCHES)

    async def get(self, uuid: str, client: httpx.AsyncClient) -> bytes | None:
        now = time.monotonic()
        async with self._lock:
            cached = self._cache.get(uuid)
            if cached is not None:
                expires_at, result = cached
                if now < expires_at:
                    self._cache.move_to_end(uuid)
                    return result
                del self._cache[uuid]

            task = self._inflight.get(uuid)
            if task is None:
                if len(self._inflight) >= MAX_INFLIGHT:
                    raise AvatarOverloaded
                task = asyncio.create_task(self._load_and_cache(uuid, client))
                self._inflight[uuid] = task
        return await asyncio.shield(task)

    async def _load_and_cache(self, uuid: str, client: httpx.AsyncClient) -> bytes | None:
        try:
            async with self._fetch_slots:
                result = await self._fetch(uuid, client)
            ttl = SUCCESS_TTL_SECONDS if result is not None else NEGATIVE_TTL_SECONDS
            async with self._lock:
                self._cache[uuid] = (time.monotonic() + ttl, result)
                self._cache.move_to_end(uuid)
                while len(self._cache) > MAX_CACHE_ENTRIES:
                    self._cache.popitem(last=False)
            return result
        finally:
            async with self._lock:
                if self._inflight.get(uuid) is asyncio.current_task():
                    del self._inflight[uuid]

    async def _fetch(self, uuid: str, client: httpx.AsyncClient) -> bytes | None:
        async with client.stream(
            "GET", PROFILE_URL + uuid, follow_redirects=False,
        ) as response:
            if response.status_code == 404:
                return None
            if response.status_code >= 400:
                raise httpx.HTTPStatusError(
                    "Mojang profile service unavailable",
                    request=response.request,
                    response=response,
                )
            if response.status_code != 200:
                return None
            profile_bytes = await _read_limited(response, MAX_PROFILE_BYTES)
        if profile_bytes is None:
            return None

        skin_url = _decode_skin_url(profile_bytes, uuid)
        if skin_url is None:
            return None
        async with client.stream("GET", skin_url, follow_redirects=False) as response:
            if response.status_code == 404:
                return None
            if response.status_code >= 400:
                raise httpx.HTTPStatusError(
                    "Minecraft texture service unavailable",
                    request=response.request,
                    response=response,
                )
            if response.status_code != 200:
                return None
            skin_bytes = await _read_limited(response, MAX_TEXTURE_BYTES)
        return _render_head(skin_bytes) if skin_bytes is not None else None
