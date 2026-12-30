from __future__ import annotations

import os
from dataclasses import dataclass, field
from urllib.parse import urlsplit

from .exchange import ExchangeConfig

PRICES_PER_MINUTE_PER_IP = 120
SHOP_PER_MINUTE_PER_ACCOUNT = 60
CHALLENGE_TTL_SECONDS = 120
MAX_BODY_BYTES = 64 * 1024
SITE_LOGIN_ORIGIN = "https://ppltrades.pages.dev"
SITE_LOGIN_MIRROR_ORIGIN = "https://ppltrades.chickenkiller.com"
SITE_LOGIN_LOCAL_ORIGIN = "http://127.0.0.1:8788"
SITE_LOGIN_TTL_SECONDS = 300
SITE_SESSION_TTL_SECONDS = 7 * 86400
SITE_LOGIN_MAX_PAIRINGS = 50_000
SITE_LOGIN_MAX_SESSIONS = 100_000


def _int(name: str, default: int) -> int:
    raw = os.environ.get(name, "").strip()
    return int(raw) if raw else default


def _float(name: str, default: float) -> float:
    raw = os.environ.get(name, "").strip()
    return float(raw) if raw else default


def _bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name, "").strip().lower()
    if not raw:
        return default
    return raw in ("1", "true", "yes", "on")


@dataclass(frozen=True)
class Settings:
    secret: str
    admin_token: str = ""
    db_path: str = "/data/ppltrades.db"
    allowed_server_substring: str = "pepeland"
    token_ttl_seconds: int = 86400
    min_reporters: int = 1
    max_solo_listings_per_account: int = 25
    outlier_factor: float = 8.0
    reports_per_hour_per_account: int = 300
    reports_per_hour_per_ip: int = 600
    auth_per_minute_per_ip: int = 10
    duplicate_window_seconds: int = 600
    # Price/barrel observations and shop sale events are kept for the whole season by default
    # (0 = never delete by age). Set a positive number of days to purge older rows.
    retention_days: int = 0
    shop_event_retention_days: int = 0
    shop_max_events_per_owner: int = 0  # 0 = no per-owner cap
    prices_cache_seconds: int = 60
    trust_proxy_headers: bool = False
    trusted_proxy_networks: tuple[str, ...] = ()
    mojang_has_joined_url: str = "https://sessionserver.mojang.com/session/minecraft/hasJoined"
    # World ids (hashed seed, hex) of the trading world. Empty = accept every world (discovery mode).
    trading_worlds: tuple[str, ...] = ()
    # Update notice for the mod: when set, players on an older version get a chat message with the link.
    latest_mod_version: str = ""
    mod_download_url: str = ""
    comments_per_minute_per_account: int = 5
    comments_per_minute_per_ip: int = 25
    comment_extra_blocked_words: tuple[str, ...] = ()
    # Website login through a self-hosted mc-oauth-rs: the player joins the
    # Minecraft server MC_OAUTH_SERVER and is kicked with a one-time code that
    # the backend resolves at MC_OAUTH_URL (base, "/<code>" is appended).
    # Empty URL = feature off.
    mc_oauth_url: str = ""
    mc_oauth_secret: str = ""
    mc_oauth_server: str = ""
    mc_oauth_timeout_seconds: float = 4.0
    # Real-diamond share exchange (see docs/exchange.md). Off unless EXCHANGE_ENABLED=true.
    exchange: ExchangeConfig = field(default_factory=ExchangeConfig)

    @property
    def mc_oauth_enabled(self) -> bool:
        return bool(self.mc_oauth_url)

    @property
    def mc_oauth_display_server(self) -> str:
        """Server address shown to players (defaults to the mc-oauth host)."""
        return self.mc_oauth_server or (urlsplit(self.mc_oauth_url).hostname or "")

    def __post_init__(self) -> None:
        if len(self.secret) < 16:
            raise ValueError("SECRET must be set and at least 16 characters long")
        if self.retention_days < 0:
            raise ValueError("RETENTION_DAYS must be non-negative (0 disables automatic deletion)")
        if self.shop_event_retention_days < 0:
            raise ValueError("SHOP_EVENT_RETENTION_DAYS must be non-negative (0 disables automatic deletion)")
        if self.shop_max_events_per_owner < 0:
            raise ValueError("SHOP_MAX_EVENTS_PER_OWNER must be non-negative (0 disables the cap)")
        if self.mc_oauth_url:
            if not (self.mc_oauth_url.startswith("https://")
                    or self.mc_oauth_url.startswith("http://127.0.0.1")
                    or self.mc_oauth_url.startswith("http://localhost")):
                raise ValueError("MC_OAUTH_URL must be https:// (or a loopback http:// URL)")
            if not self.mc_oauth_secret:
                raise ValueError("MC_OAUTH_SECRET is required when MC_OAUTH_URL is set")
            if not 0 < self.mc_oauth_timeout_seconds <= 30:
                raise ValueError("MC_OAUTH_TIMEOUT_SECONDS must be in (0, 30]")

    @classmethod
    def from_env(cls) -> Settings:
        return cls(
            secret=os.environ.get("SECRET", ""),
            admin_token=os.environ.get("ADMIN_TOKEN", "").strip(),
            db_path=os.environ.get("DB_PATH", "").strip() or "/data/ppltrades.db",
            allowed_server_substring=(
                os.environ.get("ALLOWED_SERVER_SUBSTRING", "pepeland").strip().lower()
            ),
            token_ttl_seconds=_int("TOKEN_TTL_SECONDS", 86400),
            min_reporters=_int("MIN_REPORTERS", 1),
            max_solo_listings_per_account=_int("MAX_SOLO_LISTINGS_PER_ACCOUNT", 25),
            outlier_factor=_float("OUTLIER_FACTOR", 8.0),
            reports_per_hour_per_account=_int("REPORTS_PER_HOUR_PER_ACCOUNT", 300),
            reports_per_hour_per_ip=_int("REPORTS_PER_HOUR_PER_IP", 600),
            auth_per_minute_per_ip=_int("AUTH_PER_MINUTE_PER_IP", 10),
            duplicate_window_seconds=_int("DUPLICATE_WINDOW_SECONDS", 600),
            retention_days=_int("RETENTION_DAYS", 0),
            shop_event_retention_days=_int("SHOP_EVENT_RETENTION_DAYS", 0),
            shop_max_events_per_owner=_int("SHOP_MAX_EVENTS_PER_OWNER", 0),
            prices_cache_seconds=_int("PRICES_CACHE_SECONDS", 60),
            trust_proxy_headers=_bool("TRUST_PROXY_HEADERS", False),
            trusted_proxy_networks=tuple(
                net.strip() for net in os.environ.get("TRUSTED_PROXY_NETWORKS", "").split(",") if net.strip()
            ),
            mojang_has_joined_url=(
                os.environ.get("MOJANG_HAS_JOINED_URL", "").strip()
                or "https://sessionserver.mojang.com/session/minecraft/hasJoined"
            ),
            latest_mod_version=os.environ.get("LATEST_MOD_VERSION", "").strip(),
            mod_download_url=os.environ.get("MOD_DOWNLOAD_URL", "").strip(),
            comments_per_minute_per_account=_int("COMMENTS_PER_MINUTE_PER_ACCOUNT", 5),
            comments_per_minute_per_ip=_int("COMMENTS_PER_MINUTE_PER_IP", 25),
            comment_extra_blocked_words=tuple(
                word.strip()
                for word in os.environ.get("COMMENT_EXTRA_BLOCKED_WORDS", "").split(",")
                if word.strip()
            ),
            mc_oauth_url=os.environ.get("MC_OAUTH_URL", "").strip().rstrip("/"),
            mc_oauth_secret=os.environ.get("MC_OAUTH_SECRET", "").strip(),
            mc_oauth_server=os.environ.get("MC_OAUTH_SERVER", "").strip(),
            mc_oauth_timeout_seconds=_float("MC_OAUTH_TIMEOUT_SECONDS", 4.0),
            trading_worlds=tuple(
                w.strip().lower() for w in os.environ.get("TRADING_WORLDS", "").split(",") if w.strip()
            ),
            exchange=ExchangeConfig.from_env(),
        )
