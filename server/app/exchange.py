"""Real-diamond share exchange (release 1.1, closed test).

Money is an integer number of *units*: 1 diamond = 100 units. Shares are
integers. No float ever touches a money path.

Custody: the exchange keeps its own sub-ledger (``ex_balances``). Only the
administrator credits/debits diamonds (physical custody) and issues/burns
shares; every such external change also updates ``ex_supply`` so that

    sum(ex_balances[asset]) == ex_supply[asset]        for every asset

holds after every transaction. Every other mutation is a ``Journal`` whose
balance lines sum to zero per asset; it is verified before COMMIT.

Borrowing: loans are *claims* (``ex_loans``), never negative balances. A
borrow moves real diamonds/shares out of a lending pool account
(``@pool:<asset>``) into the borrower's balance. Any asset that becomes
*available* to a borrower automatically repays (nets) the loan in that asset;
accrued interest is paid in diamonds first. All balances carry SQLite CHECKs
(>= 0), so a negative balance aborts the transaction.

Callers own the transaction (BEGIN IMMEDIATE via Database._tx or
SiteLoginStore.with_session); this module never opens its own except in the
ExchangeStore helpers that explicitly do so.
"""

from __future__ import annotations

import json
import logging
import os
import re
import sqlite3
import time
from dataclasses import dataclass
from typing import Any, Literal
from urllib.parse import urlsplit

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from .vault import MAX_QUANTITY as MAX_VAULT_QUANTITY, NICKNAME_RE, LineIn, VaultStore

log = logging.getLogger("ppltrades.exchange")

UNITS = 100  # units per diamond
DIA = "DIA"
BPS = 10_000
FRAC = 10 ** 9  # interest sub-unit precision
MAX_BALANCE = 10 ** 15
MAX_PRICE = 10 ** 9
MAX_QTY = 10 ** 9
MAX_NOTIONAL = 10 ** 14
MAX_DIAMONDS = min(MAX_BALANCE // UNITS, MAX_VAULT_QUANTITY)
MAX_OPEN_ORDERS_TOTAL = 5000
MAX_LENDERS_PER_POOL = 500
MAX_LIQUIDATIONS_PER_TICK = 20
MAX_MAKERS_PER_MATCH = 500
INTEREST_INTERVAL_SECONDS = 300
FEES = "@fees"
INSURANCE = "@insurance"
SYMBOL_PATTERN = r"^[A-Z][A-Z0-9]{1,7}$"
SYMBOL_RE = re.compile(SYMBOL_PATTERN)
UUID_RE = re.compile(r"[0-9a-f]{32}")
CLIENT_ID_PATTERN = r"^[A-Za-z0-9_-]{1,36}$"
REFERENCE_PATTERN = r"^[a-z0-9_-]{1,64}$"
SYSTEM_RE = re.compile(r"@(?:fees|insurance)")


def POOL(asset: str) -> str:
    return f"@pool:{asset}"


def LENDINT(asset: str) -> str:
    return f"@lendint:{asset}"


def diamonds(units: int) -> str:
    """Exact decimal display of an integer unit amount: 1234 -> '12.34'."""
    sign = "-" if units < 0 else ""
    units = abs(units)
    return f"{sign}{units // UNITS}.{units % UNITS:02d}"


# --- configuration ---------------------------------------------------------------


def _env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name, "").strip().lower()
    return default if not raw else raw in ("1", "true", "yes", "on")


def _env_int(name: str, default: int) -> int:
    raw = os.environ.get(name, "").strip()
    return int(raw) if raw else default


@dataclass(frozen=True)
class ExchangeConfig:
    # Kill switches. Both default OFF: the owner must opt in explicitly.
    enabled: bool = False
    margin_enabled: bool = False
    spot_pilot: bool = False
    pilot_origin: str = ""
    # Closed-test allowlist of Minecraft UUIDs (32 lowercase hex). Empty =
    # nobody may open new exposure (fail closed); "*" = every logged-in player.
    allowed_uuids: frozenset[str] = frozenset()
    public_spot: bool = False
    initial_margin_bps: int = 5000      # 50% -> max leverage 2x
    maintenance_margin_bps: int = 3000  # 30% -> early liquidation
    liquidation_fee_bps: int = 100      # 1% of liquidated notional -> insurance
    liquidation_band_bps: int = 1000    # liquidation orders fill within +-10% of mark
    dia_borrow_rate_bps_day: int = 10   # 0.10% per day on borrowed diamonds
    interest_insurance_bps: int = 1000  # 10% of paid interest -> insurance, rest to lenders
    risk_interval_seconds: int = 3
    mark_stale_seconds: int = 900
    max_open_orders_per_member: int = 50

    def __post_init__(self) -> None:
        if self.public_spot and (not self.spot_pilot or not self.pilot_origin
                                 or self.allowed_uuids != frozenset({"*"})):
            raise ValueError("EXCHANGE_PUBLIC_SPOT requires spot mode, HTTPS origin and explicit '*'")
        if self.spot_pilot and (self.margin_enabled or ("*" in self.allowed_uuids and not self.public_spot)):
            raise ValueError("EXCHANGE_SPOT_PILOT requires margin off and an explicit UUID allowlist")
        if self.pilot_origin:
            origin = urlsplit(self.pilot_origin)
            if not self.spot_pilot or not re.fullmatch(r"https://[a-z0-9.-]+(?::[0-9]{1,5})?", self.pilot_origin) \
                    or not origin.hostname or origin.port == 0:
                raise ValueError("EXCHANGE_PILOT_ORIGIN requires the spot pilot and an exact HTTPS origin")
        if not 3334 <= self.initial_margin_bps <= BPS:
            raise ValueError("EXCHANGE_INITIAL_MARGIN_BPS must be in [3334, 10000] (leverage <= 3x)")
        if not 1500 <= self.maintenance_margin_bps <= self.initial_margin_bps - 500:
            raise ValueError("EXCHANGE_MAINTENANCE_MARGIN_BPS must be in [1500, initial-500]")
        if not 0 <= self.liquidation_fee_bps <= 500:
            raise ValueError("EXCHANGE_LIQUIDATION_FEE_BPS must be in [0, 500]")
        if not 100 <= self.liquidation_band_bps <= 3000:
            raise ValueError("EXCHANGE_LIQUIDATION_BAND_BPS must be in [100, 3000]")
        if not 0 <= self.dia_borrow_rate_bps_day <= 1000:
            raise ValueError("EXCHANGE_DIA_BORROW_RATE_BPS_DAY must be in [0, 1000]")
        if not 0 <= self.interest_insurance_bps <= BPS:
            raise ValueError("EXCHANGE_INTEREST_INSURANCE_BPS must be in [0, 10000]")
        if not 1 <= self.risk_interval_seconds <= 60:
            raise ValueError("EXCHANGE_RISK_INTERVAL_SECONDS must be in [1, 60]")
        if not 60 <= self.mark_stale_seconds <= 86400:
            raise ValueError("EXCHANGE_MARK_STALE_SECONDS must be in [60, 86400]")
        if not 1 <= self.max_open_orders_per_member <= 200:
            raise ValueError("EXCHANGE_MAX_OPEN_ORDERS_PER_MEMBER must be in [1, 200]")
        for value in self.allowed_uuids:
            if value != "*" and not UUID_RE.fullmatch(value):
                raise ValueError("EXCHANGE_ALLOWED_UUIDS: expected 32-hex UUIDs or '*'")

    @classmethod
    def from_env(cls) -> ExchangeConfig:
        allowed = frozenset(
            part.strip().lower().replace("-", "")
            for part in os.environ.get("EXCHANGE_ALLOWED_UUIDS", "").split(",") if part.strip()
        )
        return cls(
            enabled=_env_bool("EXCHANGE_ENABLED", False),
            margin_enabled=_env_bool("EXCHANGE_MARGIN_ENABLED", False),
            spot_pilot=_env_bool("EXCHANGE_SPOT_PILOT", False),
            public_spot=_env_bool("EXCHANGE_PUBLIC_SPOT", False),
            pilot_origin=os.environ.get("EXCHANGE_PILOT_ORIGIN", "").strip(),
            allowed_uuids=allowed,
            initial_margin_bps=_env_int("EXCHANGE_INITIAL_MARGIN_BPS", 5000),
            maintenance_margin_bps=_env_int("EXCHANGE_MAINTENANCE_MARGIN_BPS", 3000),
            liquidation_fee_bps=_env_int("EXCHANGE_LIQUIDATION_FEE_BPS", 100),
            liquidation_band_bps=_env_int("EXCHANGE_LIQUIDATION_BAND_BPS", 1000),
            dia_borrow_rate_bps_day=_env_int("EXCHANGE_DIA_BORROW_RATE_BPS_DAY", 10),
            interest_insurance_bps=_env_int("EXCHANGE_INTEREST_INSURANCE_BPS", 1000),
            risk_interval_seconds=_env_int("EXCHANGE_RISK_INTERVAL_SECONDS", 3),
            mark_stale_seconds=_env_int("EXCHANGE_MARK_STALE_SECONDS", 900),
            max_open_orders_per_member=_env_int("EXCHANGE_MAX_OPEN_ORDERS_PER_MEMBER", 50),
        )

    def allowed(self, uuid: str) -> bool:
        return "*" in self.allowed_uuids or uuid in self.allowed_uuids


# --- request models ----------------------------------------------------------------


class StrictIn(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class OrderPreviewIn(StrictIn):
    symbol: str = Field(pattern=SYMBOL_PATTERN)
    side: Literal["buy", "sell"]
    type: Literal["limit", "market"]
    quantity: int = Field(ge=1, le=MAX_QTY)
    price: int | None = Field(default=None, ge=1, le=MAX_PRICE)
    maxSlippageBps: int | None = Field(default=None, ge=1, le=3000)

    @model_validator(mode="after")
    def _shape(self) -> OrderPreviewIn:
        if self.type == "limit" and (self.price is None or self.maxSlippageBps is not None):
            raise ValueError("limit orders need price and no maxSlippageBps")
        if self.type == "market" and self.price is not None:
            raise ValueError("market orders must not have a price")
        return self


class OrderIn(OrderPreviewIn):
    clientOrderId: str = Field(pattern=CLIENT_ID_PATTERN)
    margin: bool = False


class CancelAllIn(StrictIn):
    symbol: str | None = Field(default=None, pattern=SYMBOL_PATTERN)


class LendingIn(StrictIn):
    asset: str = Field(pattern=r"^(DIA|[A-Z][A-Z0-9]{1,7})$")
    action: Literal["supply", "withdraw"]
    amount: int | None = Field(default=None, ge=1, le=MAX_BALANCE)  # None = all possible


class RepayIn(StrictIn):
    asset: str | None = Field(default=None, pattern=r"^(DIA|[A-Z][A-Z0-9]{1,7})$")


class CloseIn(StrictIn):
    symbol: str = Field(pattern=SYMBOL_PATTERN)


class EmptyIn(StrictIn):
    pass


class CompanyOwnerIn(StrictIn):
    symbol: str = Field(pattern=SYMBOL_PATTERN)
    ownerUuid: str = Field(min_length=32, max_length=36)

    @field_validator("ownerUuid")
    @classmethod
    def _uuid(cls, value: str) -> str:
        value = value.lower().replace("-", "")
        if not UUID_RE.fullmatch(value):
            raise ValueError("invalid uuid")
        return value


class OfferingDraftIn(StrictIn):
    price: int = Field(ge=1, le=MAX_PRICE)
    quantity: int = Field(ge=1, le=MAX_QTY)
    perPlayerLimit: int | None = Field(default=None, ge=1, le=MAX_QTY)


class OfferingLegIn(OfferingDraftIn):
    symbol: str = Field(pattern=SYMBOL_PATTERN)


class OfferingIn(StrictIn):
    startsAt: int = Field(ge=1, le=2 ** 53 - 3601)
    legs: list[OfferingLegIn] = Field(min_length=1, max_length=64)
    reference: str | None = Field(default=None, pattern=REFERENCE_PATTERN)

    @model_validator(mode="after")
    def _symbols(self) -> OfferingIn:
        if len({leg.symbol for leg in self.legs}) != len(self.legs):
            raise ValueError("duplicate offering symbol")
        return self


class PrimaryQuoteIn(StrictIn):
    quantity: int = Field(ge=1, le=MAX_QTY)


class PrimaryOrderIn(PrimaryQuoteIn):
    clientOrderId: str = Field(pattern=CLIENT_ID_PATTERN)


class InstrumentParams(StrictIn):
    name: str | None = Field(default=None, min_length=1, max_length=64)
    nameEn: str | None = Field(default=None, min_length=1, max_length=64)
    authorizedShares: int | None = Field(default=None, ge=1, le=MAX_QTY)
    tickSize: int | None = Field(default=None, ge=1, le=10 ** 6)
    lotSize: int | None = Field(default=None, ge=1, le=10 ** 6)
    minQty: int | None = Field(default=None, ge=1, le=MAX_QTY)
    maxQty: int | None = Field(default=None, ge=1, le=MAX_QTY)
    minNotional: int | None = Field(default=None, ge=1, le=MAX_NOTIONAL)
    maxNotional: int | None = Field(default=None, ge=1, le=MAX_NOTIONAL)
    makerFeeBps: int | None = Field(default=None, ge=0, le=500)
    takerFeeBps: int | None = Field(default=None, ge=0, le=500)
    marginEnabled: bool | None = None
    borrowRateBpsDay: int | None = Field(default=None, ge=0, le=1000)
    priceBandBps: int | None = Field(default=None, ge=100, le=9000)
    marketSlippageBps: int | None = Field(default=None, ge=10, le=3000)
    cbMoveBps: int | None = Field(default=None, ge=100, le=9000)
    cbWindowSeconds: int | None = Field(default=None, ge=10, le=86400)
    cbCooldownSeconds: int | None = Field(default=None, ge=10, le=7 * 86400)
    markDepth: int | None = Field(default=None, ge=1, le=MAX_QTY)
    refPrice: int | None = Field(default=None, ge=1, le=MAX_PRICE)
    sortOrder: int | None = Field(default=None, ge=0, le=10 ** 6)

    @field_validator("name", "nameEn")
    @classmethod
    def _line(cls, value: str | None) -> str | None:
        if value is not None and (value != value.strip() or any(ord(c) < 32 or c in "  " for c in value)):
            raise ValueError("single-line trimmed text required")
        return value


class InstrumentCreateIn(InstrumentParams):
    symbol: str = Field(pattern=SYMBOL_PATTERN)
    name: str = Field(min_length=1, max_length=64)
    nameEn: str = Field(min_length=1, max_length=64)
    authorizedShares: int = Field(ge=1, le=MAX_QTY)


class HaltIn(StrictIn):
    reason: str = Field(min_length=1, max_length=120, pattern=r"^[A-Za-z0-9 _.,:-]+$")


class OfficeWithdrawalIn(StrictIn):
    requestId: str = Field(pattern=r"^[a-f0-9]{32}$")
    diamonds: int = Field(ge=1, le=MAX_DIAMONDS)


class OfficeDepositIn(StrictIn):
    nickname: str = Field(pattern=f"^{NICKNAME_RE.pattern}$")
    uuid: str = Field(pattern=r"^[0-9A-Fa-f]{32}$")
    diamonds: int = Field(ge=1, le=MAX_DIAMONDS)
    reference: str = Field(max_length=64, pattern=r"^(?:tg|manual)-[A-Za-z0-9_-]+$")

    @field_validator("uuid", "reference")
    @classmethod
    def _canonical(cls, value: str) -> str:
        return value.lower()


class CustodyIn(StrictIn):
    account: str = Field(min_length=4, max_length=36)
    vaultUuid: str | None = Field(default=None, pattern=r"^[0-9a-f]{32}$")
    kind: Literal["deposit", "withdraw"]
    diamonds: int = Field(ge=1, le=MAX_DIAMONDS)
    reference: str = Field(pattern=REFERENCE_PATTERN)

    @field_validator("account")
    @classmethod
    def _account(cls, value: str) -> str:
        return _account_id(value)

    @model_validator(mode="after")
    def vault_owner(self):
        if self.account.startswith("@"):
            if self.vaultUuid is None:
                raise ValueError("system accounts require an explicit vaultUuid")
        elif self.vaultUuid is not None and self.vaultUuid != self.account:
            raise ValueError("player accounts must use their own vault")
        return self


class SharesIn(StrictIn):
    uuid: str = Field(min_length=32, max_length=36)
    symbol: str = Field(pattern=SYMBOL_PATTERN)
    kind: Literal["issue", "burn"]
    quantity: int = Field(ge=1, le=MAX_QTY)
    reference: str = Field(pattern=REFERENCE_PATTERN)

    @field_validator("uuid")
    @classmethod
    def _uuid(cls, value: str) -> str:
        value = value.lower().replace("-", "")
        if not UUID_RE.fullmatch(value):
            raise ValueError("invalid uuid")
        return value


class TransferIn(StrictIn):
    source: Literal["@fees", "@insurance"]
    target: Literal["@fees", "@insurance"]
    units: int = Field(ge=1, le=MAX_BALANCE)
    reference: str = Field(pattern=REFERENCE_PATTERN)


class MarginSwitchIn(StrictIn):
    enabled: bool


class ForceLiquidateIn(StrictIn):
    symbol: str | None = Field(default=None, pattern=SYMBOL_PATTERN)
    bandBps: int | None = Field(default=None, ge=100, le=5000)


def _account_id(value: str) -> str:
    if SYSTEM_RE.fullmatch(value):
        return value
    value = value.lower().replace("-", "")
    if not UUID_RE.fullmatch(value):
        raise ValueError("account must be a player UUID, @fees or @insurance")
    return value


# --- schema ------------------------------------------------------------------------

_POS = "typeof({c})='integer' AND {c} BETWEEN 0 AND {m}"


def _pos(column: str, maximum: int = MAX_BALANCE) -> str:
    return _POS.format(c=column, m=maximum)


SCHEMA: tuple[str, ...] = (
    "CREATE TABLE IF NOT EXISTS ex_state (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    f"""
    CREATE TABLE IF NOT EXISTS ex_instruments (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        symbol TEXT NOT NULL UNIQUE CHECK(length(symbol) BETWEEN 2 AND 8
            AND symbol NOT GLOB '*[^A-Z0-9]*' AND symbol!='DIA'),
        name TEXT NOT NULL, name_en TEXT NOT NULL,
        status TEXT NOT NULL CHECK(status IN ('active','halted','delisted')),
        halt_reason TEXT, halted_until INTEGER,
        authorized_shares INTEGER NOT NULL CHECK({_pos('authorized_shares', MAX_QTY)}),
        tick_size INTEGER NOT NULL CHECK(tick_size>=1),
        lot_size INTEGER NOT NULL CHECK(lot_size>=1),
        min_qty INTEGER NOT NULL CHECK(min_qty>=1),
        max_qty INTEGER NOT NULL CHECK(max_qty>=min_qty AND max_qty<={MAX_QTY}),
        min_notional INTEGER NOT NULL CHECK(min_notional>=1),
        max_notional INTEGER NOT NULL CHECK(max_notional>=min_notional AND max_notional<={MAX_NOTIONAL}),
        maker_fee_bps INTEGER NOT NULL CHECK(maker_fee_bps BETWEEN 0 AND 500),
        taker_fee_bps INTEGER NOT NULL CHECK(taker_fee_bps BETWEEN maker_fee_bps AND 500),
        margin_enabled INTEGER NOT NULL CHECK(margin_enabled IN (0,1)),
        borrow_rate_bps_day INTEGER NOT NULL CHECK(borrow_rate_bps_day BETWEEN 0 AND 1000),
        price_band_bps INTEGER NOT NULL, market_slippage_bps INTEGER NOT NULL,
        cb_move_bps INTEGER NOT NULL, cb_window_seconds INTEGER NOT NULL, cb_cooldown_seconds INTEGER NOT NULL,
        mark_depth INTEGER NOT NULL CHECK(mark_depth>=1),
        ref_price INTEGER CHECK(ref_price IS NULL OR ref_price BETWEEN 1 AND {MAX_PRICE}),
        mark_price INTEGER, mark_at INTEGER, last_price INTEGER, last_trade_at INTEGER,
        sort_order INTEGER NOT NULL DEFAULT 0,
        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
    )
    """,
    f"CREATE TABLE IF NOT EXISTS ex_supply (asset TEXT PRIMARY KEY, total INTEGER NOT NULL CHECK({_pos('total')}))",
    f"""
    CREATE TABLE IF NOT EXISTS ex_balances (
        account TEXT NOT NULL, asset TEXT NOT NULL,
        available INTEGER NOT NULL CHECK({_pos('available')}),
        reserved INTEGER NOT NULL CHECK({_pos('reserved')}),
        CHECK(available + reserved <= {MAX_BALANCE}),
        PRIMARY KEY(account, asset)
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_ex_balances_asset ON ex_balances(asset)",
    f"""
    CREATE TABLE IF NOT EXISTS ex_loans (
        uuid TEXT NOT NULL CHECK(length(uuid)=32), asset TEXT NOT NULL,
        principal INTEGER NOT NULL CHECK({_pos('principal')}),
        interest_due INTEGER NOT NULL CHECK({_pos('interest_due')}),
        interest_frac INTEGER NOT NULL CHECK(interest_frac BETWEEN 0 AND {FRAC - 1}),
        accrued_at INTEGER NOT NULL,
        PRIMARY KEY(uuid, asset)
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS ex_pools (
        asset TEXT PRIMARY KEY,
        total_supplied INTEGER NOT NULL CHECK({_pos('total_supplied')}),
        borrowed INTEGER NOT NULL CHECK({_pos('borrowed')}),
        written_off INTEGER NOT NULL CHECK({_pos('written_off')})
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS ex_lenders (
        uuid TEXT NOT NULL CHECK(length(uuid)=32), asset TEXT NOT NULL,
        supplied INTEGER NOT NULL CHECK({_pos('supplied')}),
        PRIMARY KEY(uuid, asset)
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS ex_orders (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        uuid TEXT NOT NULL,
        instrument_id INTEGER NOT NULL REFERENCES ex_instruments(id),
        client_order_id TEXT,
        side TEXT NOT NULL CHECK(side IN ('buy','sell')),
        type TEXT NOT NULL CHECK(type IN ('limit','market')),
        price INTEGER NOT NULL CHECK(price BETWEEN 1 AND {MAX_PRICE}),
        quantity INTEGER NOT NULL CHECK(quantity BETWEEN 1 AND {MAX_QTY}),
        remaining INTEGER NOT NULL CHECK(remaining BETWEEN 0 AND quantity),
        filled_notional INTEGER NOT NULL DEFAULT 0 CHECK(filled_notional>=0),
        fees_paid INTEGER NOT NULL DEFAULT 0 CHECK(fees_paid>=0),
        reserve INTEGER NOT NULL CHECK({_pos('reserve')}),
        fee_cap_bps INTEGER NOT NULL CHECK(fee_cap_bps BETWEEN 0 AND 1000),
        margin INTEGER NOT NULL CHECK(margin IN (0,1)),
        borrowed INTEGER NOT NULL DEFAULT 0 CHECK(borrowed>=0),
        liquidation INTEGER NOT NULL CHECK(liquidation IN (0,1)),
        status TEXT NOT NULL CHECK(status IN ('open','filled','cancelled')),
        cancel_reason TEXT,
        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
        CHECK(status!='filled' OR remaining=0),
        CHECK(status='open' OR reserve=0)
    )
    """,
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_ex_orders_client ON ex_orders(uuid, client_order_id) "
    "WHERE client_order_id IS NOT NULL",
    "CREATE INDEX IF NOT EXISTS idx_ex_orders_book ON ex_orders(instrument_id, side, price, id) WHERE status='open'",
    "CREATE INDEX IF NOT EXISTS idx_ex_orders_owner ON ex_orders(uuid, id DESC)",
    "CREATE INDEX IF NOT EXISTS idx_ex_orders_open_owner ON ex_orders(uuid) WHERE status='open'",
    f"""
    CREATE TABLE IF NOT EXISTS ex_trades (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        instrument_id INTEGER NOT NULL REFERENCES ex_instruments(id),
        price INTEGER NOT NULL CHECK(price BETWEEN 1 AND {MAX_PRICE}),
        quantity INTEGER NOT NULL CHECK(quantity BETWEEN 1 AND {MAX_QTY}),
        buy_order_id INTEGER NOT NULL REFERENCES ex_orders(id),
        sell_order_id INTEGER NOT NULL REFERENCES ex_orders(id),
        maker_order_id INTEGER NOT NULL REFERENCES ex_orders(id),
        taker_side TEXT NOT NULL CHECK(taker_side IN ('buy','sell')),
        buyer TEXT NOT NULL, seller TEXT NOT NULL,
        buyer_fee INTEGER NOT NULL CHECK(buyer_fee>=0), seller_fee INTEGER NOT NULL CHECK(seller_fee>=0),
        liquidation INTEGER NOT NULL CHECK(liquidation IN (0,1)),
        created_at INTEGER NOT NULL,
        CHECK(buyer!=seller AND buy_order_id!=sell_order_id)
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_ex_trades_time ON ex_trades(instrument_id, created_at)",
    """
    CREATE TABLE IF NOT EXISTS ex_journal (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        kind TEXT NOT NULL, actor TEXT NOT NULL, reference TEXT,
        order_id INTEGER, trade_id INTEGER, instrument_id INTEGER,
        created_at INTEGER NOT NULL
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS ex_journal_lines (
        journal_id INTEGER NOT NULL REFERENCES ex_journal(id),
        account TEXT NOT NULL, asset TEXT NOT NULL,
        available_delta INTEGER NOT NULL CHECK(available_delta BETWEEN -{MAX_BALANCE} AND {MAX_BALANCE}),
        reserved_delta INTEGER NOT NULL CHECK(reserved_delta BETWEEN -{MAX_BALANCE} AND {MAX_BALANCE}),
        CHECK(available_delta!=0 OR reserved_delta!=0)
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_ex_journal_lines_account ON ex_journal_lines(account, journal_id)",
    f"""
    CREATE TABLE IF NOT EXISTS ex_loan_lines (
        journal_id INTEGER NOT NULL REFERENCES ex_journal(id),
        uuid TEXT NOT NULL, asset TEXT NOT NULL,
        principal_delta INTEGER NOT NULL CHECK(principal_delta BETWEEN -{MAX_BALANCE} AND {MAX_BALANCE}),
        interest_delta INTEGER NOT NULL CHECK(interest_delta BETWEEN -{MAX_BALANCE} AND {MAX_BALANCE}),
        CHECK(principal_delta!=0 OR interest_delta!=0)
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_ex_loan_lines_uuid ON ex_loan_lines(uuid, journal_id)",
    f"""
    CREATE TABLE IF NOT EXISTS ex_custody (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        account TEXT NOT NULL, kind TEXT NOT NULL CHECK(kind IN ('deposit','withdraw','issue','burn','transfer')),
        asset TEXT NOT NULL, amount INTEGER NOT NULL CHECK(amount BETWEEN 1 AND {MAX_BALANCE}),
        reference TEXT NOT NULL, journal_id INTEGER NOT NULL REFERENCES ex_journal(id),
        created_at INTEGER NOT NULL,
        UNIQUE(account, reference)
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS vault_exchange_transfers (
        custody_id INTEGER PRIMARY KEY REFERENCES ex_custody(id),
        uuid TEXT NOT NULL REFERENCES vault_members(uuid),
        diamond_delta INTEGER NOT NULL CHECK(diamond_delta != 0)
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS ex_office_deposits (
        reference TEXT PRIMARY KEY NOT NULL,
        operation_id INTEGER NOT NULL UNIQUE REFERENCES vault_operations(id),
        custody_id INTEGER NOT NULL UNIQUE REFERENCES vault_exchange_transfers(custody_id)
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS ex_office_deposit_notices (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        uuid TEXT NOT NULL CHECK(length(uuid)=32),
        request_id TEXT NOT NULL CHECK(length(request_id)=32),
        nickname TEXT NOT NULL CHECK(length(nickname) BETWEEN 1 AND 16),
        diamonds INTEGER NOT NULL CHECK(typeof(diamonds)='integer' AND diamonds>=1),
        created_at INTEGER NOT NULL,
        UNIQUE(uuid,request_id)
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_ex_office_deposit_notices_owner_time "
    "ON ex_office_deposit_notices(uuid,created_at DESC)",
    "CREATE INDEX IF NOT EXISTS idx_ex_custody_reference ON ex_custody(reference)",
    "CREATE INDEX IF NOT EXISTS idx_vault_operations_reference ON vault_operations(reference)",
    # A committed receipt reserves its reference across both ledgers, including
    # calls to the individual legacy admin endpoints.
    """
    CREATE TRIGGER IF NOT EXISTS ex_custody_office_reference BEFORE INSERT ON ex_custody
    WHEN EXISTS (SELECT 1 FROM ex_office_deposits WHERE reference=NEW.reference)
    BEGIN SELECT RAISE(ABORT,'reference already used for an office deposit'); END
    """,
    """
    CREATE TRIGGER IF NOT EXISTS vault_operations_office_reference BEFORE INSERT ON vault_operations
    WHEN EXISTS (SELECT 1 FROM ex_office_deposits WHERE reference=NEW.reference)
    BEGIN SELECT RAISE(ABORT,'reference already used for an office deposit'); END
    """,
    """
    CREATE TABLE IF NOT EXISTS ex_risk_events (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        kind TEXT NOT NULL, symbol TEXT, uuid TEXT, detail TEXT NOT NULL, created_at INTEGER NOT NULL
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS ex_bad_debt (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        uuid TEXT NOT NULL, asset TEXT NOT NULL, kind TEXT NOT NULL CHECK(kind IN ('principal','interest')),
        amount INTEGER NOT NULL CHECK(amount>=1), journal_id INTEGER NOT NULL, created_at INTEGER NOT NULL
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS ex_companies (
        instrument_id INTEGER PRIMARY KEY REFERENCES ex_instruments(id),
        owner_uuid TEXT NOT NULL UNIQUE CHECK(length(owner_uuid)=32),
        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS ex_company_drafts (
        instrument_id INTEGER PRIMARY KEY REFERENCES ex_companies(instrument_id),
        price INTEGER NOT NULL CHECK(price BETWEEN 1 AND {MAX_PRICE}),
        quantity INTEGER NOT NULL CHECK(quantity BETWEEN 1 AND {MAX_QTY}),
        per_player_limit INTEGER CHECK(per_player_limit BETWEEN 1 AND {MAX_QTY}),
        updated_at INTEGER NOT NULL
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS ex_offerings (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        starts_at INTEGER NOT NULL,
        ends_at INTEGER NOT NULL CHECK(ends_at=starts_at+3600),
        status TEXT NOT NULL CHECK(status IN ('scheduled','completed','cancelled')),
        reference TEXT UNIQUE, request_json TEXT NOT NULL,
        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
    )
    """,
    f"""
    CREATE TABLE IF NOT EXISTS ex_offering_legs (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        offering_id INTEGER NOT NULL REFERENCES ex_offerings(id),
        instrument_id INTEGER NOT NULL REFERENCES ex_instruments(id),
        owner_uuid TEXT NOT NULL CHECK(length(owner_uuid)=32),
        maker_order_id INTEGER NOT NULL UNIQUE REFERENCES ex_orders(id),
        price INTEGER NOT NULL CHECK(price BETWEEN 1 AND {MAX_PRICE}),
        quantity INTEGER NOT NULL CHECK(quantity BETWEEN 1 AND {MAX_QTY}),
        per_player_limit INTEGER CHECK(per_player_limit BETWEEN 1 AND {MAX_QTY}),
        UNIQUE(offering_id,instrument_id)
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_ex_offering_instrument ON ex_offering_legs(instrument_id,offering_id)",
    """
    CREATE TABLE IF NOT EXISTS ex_primary_orders (
        order_id INTEGER PRIMARY KEY REFERENCES ex_orders(id),
        sale_id INTEGER NOT NULL REFERENCES ex_offering_legs(id),
        response_json TEXT NOT NULL
    )
    """,
    "CREATE INDEX IF NOT EXISTS idx_ex_primary_sale ON ex_primary_orders(sale_id,order_id)",
    """
    CREATE TRIGGER IF NOT EXISTS ex_order_immutable BEFORE UPDATE ON ex_orders
    WHEN NEW.id!=OLD.id OR NEW.uuid!=OLD.uuid OR NEW.instrument_id!=OLD.instrument_id
         OR NEW.side!=OLD.side OR NEW.type!=OLD.type OR NEW.price!=OLD.price OR NEW.quantity!=OLD.quantity
         OR NEW.created_at!=OLD.created_at OR OLD.status!='open' OR NEW.remaining>OLD.remaining
         OR NEW.liquidation!=OLD.liquidation OR NEW.margin!=OLD.margin
         OR NEW.client_order_id IS NOT OLD.client_order_id
    BEGIN SELECT RAISE(ABORT,'invalid exchange order transition'); END
    """,
    "CREATE TRIGGER IF NOT EXISTS ex_orders_no_delete BEFORE DELETE ON ex_orders "
    "BEGIN SELECT RAISE(ABORT,'immutable exchange order'); END",
) + tuple(
    f"CREATE TRIGGER IF NOT EXISTS {table}_no_{action.lower()} BEFORE {action} ON {table} "
    "BEGIN SELECT RAISE(ABORT,'immutable exchange journal'); END"
    for table in ("ex_trades", "ex_journal", "ex_journal_lines", "ex_loan_lines", "ex_custody",
                  "vault_exchange_transfers", "ex_office_deposits", "ex_risk_events", "ex_bad_debt", "ex_offering_legs",
                  "ex_primary_orders")
    for action in ("UPDATE", "DELETE")
)

INSTRUMENT_DEFAULTS = {
    "tick_size": 1, "lot_size": 1, "min_qty": 1, "max_qty": 10_000,
    "min_notional": 100, "max_notional": 10_000_000,
    "maker_fee_bps": 10, "taker_fee_bps": 20, "margin_enabled": 1, "borrow_rate_bps_day": 10,
    "price_band_bps": 3000, "market_slippage_bps": 500,
    "cb_move_bps": 2000, "cb_window_seconds": 600, "cb_cooldown_seconds": 900, "mark_depth": 10,
}

# Approved by the server moderators for the closed test only.
SEED_INSTRUMENTS = (
    ("YLW", "Жёлтый автомат", "Yellow Vending", 50_000, 1),
    ("RED", "Красный автомат", "Red Vending", 40_000, 2),
    ("BLU", "Синий автомат", "Blue Vending", 80_000, 3),
    ("GRN", "Зелёный автомат", "Green Vending", 60_000, 4),
)
PILOT_SYMBOLS = frozenset(row[0] for row in SEED_INSTRUMENTS)

PARAM_COLUMNS = {
    "name": "name", "nameEn": "name_en", "authorizedShares": "authorized_shares",
    "tickSize": "tick_size", "lotSize": "lot_size", "minQty": "min_qty", "maxQty": "max_qty",
    "minNotional": "min_notional", "maxNotional": "max_notional",
    "makerFeeBps": "maker_fee_bps", "takerFeeBps": "taker_fee_bps", "marginEnabled": "margin_enabled",
    "borrowRateBpsDay": "borrow_rate_bps_day", "priceBandBps": "price_band_bps",
    "marketSlippageBps": "market_slippage_bps", "cbMoveBps": "cb_move_bps",
    "cbWindowSeconds": "cb_window_seconds", "cbCooldownSeconds": "cb_cooldown_seconds",
    "markDepth": "mark_depth", "refPrice": "ref_price", "sortOrder": "sort_order",
}


# --- ledger primitives -------------------------------------------------------------


def _balance(conn: sqlite3.Connection, account: str, asset: str) -> tuple[int, int]:
    row = conn.execute(
        "SELECT available,reserved FROM ex_balances WHERE account=? AND asset=?", (account, asset),
    ).fetchone()
    return (row["available"], row["reserved"]) if row else (0, 0)


def _adjust(conn: sqlite3.Connection, account: str, asset: str, available: int, reserved: int) -> None:
    old_a, old_r = _balance(conn, account, asset)
    new_a, new_r = old_a + available, old_r + reserved
    if new_a < 0 or new_r < 0:
        raise HTTPException(409, "insufficient balance")
    if new_a + new_r > MAX_BALANCE:
        raise HTTPException(409, "balance limit exceeded")
    conn.execute(
        "INSERT INTO ex_balances (account,asset,available,reserved) VALUES (?,?,?,?) "
        "ON CONFLICT(account,asset) DO UPDATE SET available=excluded.available,reserved=excluded.reserved",
        (account, asset, new_a, new_r),
    )


class Journal:
    """One append-only journal entry; balance lines must conserve per asset."""

    def __init__(self, conn: sqlite3.Connection, kind: str, now: int, *, actor: str = "system",
                 reference: str | None = None, order_id: int | None = None,
                 trade_id: int | None = None, instrument_id: int | None = None) -> None:
        self.conn = conn
        self.now = now
        self.id = conn.execute(
            "INSERT INTO ex_journal (kind,actor,reference,order_id,trade_id,instrument_id,created_at) "
            "VALUES (?,?,?,?,?,?,?)", (kind, actor, reference, order_id, trade_id, instrument_id, now),
        ).lastrowid
        self.totals: dict[str, int] = {}

    def move(self, account: str, asset: str, available: int = 0, reserved: int = 0) -> None:
        if type(available) is not int or type(reserved) is not int:
            raise RuntimeError("non-integer exchange movement")
        if not available and not reserved:
            return
        _adjust(self.conn, account, asset, available, reserved)
        self.conn.execute(
            "INSERT INTO ex_journal_lines (journal_id,account,asset,available_delta,reserved_delta) "
            "VALUES (?,?,?,?,?)", (self.id, account, asset, available, reserved),
        )
        self.totals[asset] = self.totals.get(asset, 0) + available + reserved

    def loan(self, uuid: str, asset: str, principal: int = 0, interest: int = 0) -> None:
        if not principal and not interest:
            return
        row = self.conn.execute(
            "SELECT principal,interest_due FROM ex_loans WHERE uuid=? AND asset=?", (uuid, asset),
        ).fetchone()
        p = (row["principal"] if row else 0) + principal
        i = (row["interest_due"] if row else 0) + interest
        if p < 0 or i < 0:
            raise RuntimeError("negative loan")
        self.conn.execute(
            "INSERT INTO ex_loans (uuid,asset,principal,interest_due,interest_frac,accrued_at) "
            "VALUES (?,?,?,?,0,?) ON CONFLICT(uuid,asset) DO UPDATE SET "
            "principal=excluded.principal,interest_due=excluded.interest_due",
            (uuid, asset, p, i, self.now),
        )
        self.conn.execute(
            "INSERT INTO ex_loan_lines (journal_id,uuid,asset,principal_delta,interest_delta) VALUES (?,?,?,?,?)",
            (self.id, uuid, asset, principal, interest),
        )

    def finish(self, external: dict[str, int] | None = None) -> None:
        expected = external or {}
        for asset in set(self.totals) | set(expected):
            if self.totals.get(asset, 0) != expected.get(asset, 0):
                raise RuntimeError(f"non-conserving exchange journal for {asset}")
        for asset, delta in expected.items():
            row = self.conn.execute("SELECT total FROM ex_supply WHERE asset=?", (asset,)).fetchone()
            total = (row["total"] if row else 0) + delta
            if total < 0 or total > MAX_BALANCE:
                raise HTTPException(409, "supply limit")
            self.conn.execute(
                "INSERT INTO ex_supply (asset,total) VALUES (?,?) ON CONFLICT(asset) DO UPDATE SET total=excluded.total",
                (asset, total),
            )


def _pool(conn: sqlite3.Connection, asset: str) -> sqlite3.Row:
    conn.execute("INSERT OR IGNORE INTO ex_pools (asset,total_supplied,borrowed,written_off) VALUES (?,0,0,0)",
                 (asset,))
    return conn.execute("SELECT * FROM ex_pools WHERE asset=?", (asset,)).fetchone()


def _pool_update(conn: sqlite3.Connection, asset: str, *, supplied: int = 0, borrowed: int = 0,
                 written_off: int = 0) -> None:
    row = _pool(conn, asset)
    values = (row["total_supplied"] + supplied, row["borrowed"] + borrowed, row["written_off"] + written_off)
    if min(values) < 0:
        raise RuntimeError("negative pool accounting")
    conn.execute("UPDATE ex_pools SET total_supplied=?,borrowed=?,written_off=? WHERE asset=?", (*values, asset))


def _interest_delta(loan: sqlite3.Row, now: int, cfg: ExchangeConfig, inst: dict | None) -> tuple[int, int]:
    if loan["asset"] == DIA:
        value, rate = loan["principal"], cfg.dia_borrow_rate_bps_day
    else:
        value = loan["principal"] * ((_effective_price(inst) or 0) if inst else 0)
        rate = inst["borrow_rate_bps_day"] if inst else 0
    elapsed = max(0, now - loan["accrued_at"])
    return divmod(loan["interest_frac"] + value * rate * elapsed * FRAC // (BPS * 86400), FRAC)


def _checkpoint_loan(j: Journal, loan: sqlite3.Row, cfg: ExchangeConfig) -> None:
    asset = loan["asset"]
    if j.now <= loan["accrued_at"]:
        return
    inst = None if asset == DIA else j.conn.execute("SELECT * FROM ex_instruments WHERE symbol=?", (asset,)).fetchone()
    whole, frac = _interest_delta(loan, j.now, cfg, inst)
    if whole:
        j.loan(loan["uuid"], asset, interest=whole)
    j.conn.execute("UPDATE ex_loans SET interest_frac=?,accrued_at=? WHERE uuid=? AND asset=?",
                   (frac, j.now, loan["uuid"], asset))


def _borrow(j: Journal, uuid: str, asset: str, amount: int, cfg: ExchangeConfig) -> None:
    if _balance(j.conn, POOL(asset), asset)[0] < amount:
        raise HTTPException(409, "lending pool has insufficient " + ("diamonds" if asset == DIA else "shares"))
    j.move(POOL(asset), asset, -amount)
    j.move(uuid, asset, amount)
    loan = j.conn.execute("SELECT * FROM ex_loans WHERE uuid=? AND asset=?", (uuid, asset)).fetchone()
    if loan is not None:
        _checkpoint_loan(j, loan, cfg)
    j.loan(uuid, asset, principal=amount)
    _pool_update(j.conn, asset, borrowed=amount)


def _repay(j: Journal, uuid: str, asset: str, amount: int) -> None:
    j.move(uuid, asset, -amount)
    j.move(POOL(asset), asset, amount)
    j.loan(uuid, asset, principal=-amount)
    _pool_update(j.conn, asset, borrowed=-amount)


def _pay_interest(j: Journal, payer: str, loan_owner: str, asset: str, amount: int, cfg: ExchangeConfig) -> None:
    """Pay ``amount`` units of interest owed by ``loan_owner`` on ``asset`` from ``payer``'s diamonds."""
    to_insurance = amount * cfg.interest_insurance_bps // BPS
    j.move(payer, DIA, -amount)
    j.move(INSURANCE, DIA, to_insurance)
    j.move(LENDINT(asset), DIA, amount - to_insurance)
    j.loan(loan_owner, asset, interest=-amount)


def _net(j: Journal, uuid: str, cfg: ExchangeConfig) -> None:
    """Auto-repay: available assets always settle outstanding debt first."""
    if uuid.startswith("@"):
        return
    loans = j.conn.execute(
        "SELECT * FROM ex_loans WHERE uuid=? AND (principal>0 OR interest_due>0) "
        "ORDER BY asset", (uuid,),
    ).fetchall()
    if not loans:
        return
    if any(loan["accrued_at"] < j.now and loan["principal"] for loan in loans):
        for loan in loans:
            _checkpoint_loan(j, loan, cfg)
        loans = j.conn.execute(
            "SELECT asset,principal,interest_due FROM ex_loans WHERE uuid=? AND (principal>0 OR interest_due>0) "
            "ORDER BY asset", (uuid,),
        ).fetchall()
    cash = _balance(j.conn, uuid, DIA)[0]
    for loan in loans:
        pay = min(cash, loan["interest_due"])
        if pay:
            _pay_interest(j, uuid, uuid, loan["asset"], pay, cfg)
            cash -= pay
    for loan in loans:
        available = cash if loan["asset"] == DIA else _balance(j.conn, uuid, loan["asset"])[0]
        repay = min(available, loan["principal"])
        if repay:
            _repay(j, uuid, loan["asset"], repay)
            if loan["asset"] == DIA:
                cash -= repay


def _risk_event(conn: sqlite3.Connection, kind: str, now: int, detail: str, *,
                symbol: str | None = None, uuid: str | None = None) -> None:
    conn.execute("INSERT INTO ex_risk_events (kind,symbol,uuid,detail,created_at) VALUES (?,?,?,?,?)",
                 (kind, symbol, uuid, detail[:500], now))
    log.warning("exchange risk event %s symbol=%s uuid=%s: %s", kind, symbol, uuid, detail)


def _ceil_div(a: int, b: int) -> int:
    return -(-a // b)


def fee(notional: int, bps: int) -> int:
    """Fees round UP to whole units, so even small orders pay at least 1 unit."""
    return _ceil_div(notional * bps, BPS) if bps and notional else 0


def reserve_for_buy(quantity: int, price: int, fee_bps: int) -> int:
    """Diamonds held for a buy of ``quantity`` at limit ``price``.

    The 2-units-per-share slack covers ceil rounding of up to two fee
    components (trading + liquidation) per fill: for any fill of q shares at
    p <= price, R(rem) - R(rem - q) >= q*p + fee(q*p, t) + fee(q*p, l) when
    t + l <= fee_bps, so a reservation can never underflow.
    """
    notional = quantity * price
    return notional + fee(notional, fee_bps) + 2 * quantity


# --- risk ---------------------------------------------------------------------------


@dataclass
class Risk:
    equity: int
    worst_equity: int
    exposure: int
    liabilities: int
    positions: dict[str, dict]

    def below(self, bps: int) -> bool:
        return self.liabilities > 0 and self.worst_equity * BPS < bps * self.exposure


def _effective_price(inst: dict) -> int | None:
    return inst["mark_price"] or inst["last_price"] or inst["ref_price"]


def _risk(account: dict, instruments: dict[str, dict]) -> Risk:
    """Cross-margin valuation of one account at mark prices (integer units)."""
    loans = account["loans"]
    debt = loans.get(DIA, (0, 0))[0]
    interest = sum(i for _, i in loans.values())
    equity = account["cash"] - debt - interest
    liabilities = debt + interest
    exposure = loss = 0
    positions: dict[str, dict] = {}
    symbols = set(account["holdings"]) | {a for a in loans if a != DIA} | set(account["orders"])
    for symbol in sorted(symbols):
        inst = instruments.get(symbol)
        price = (_effective_price(inst) if inst else None) or 0
        held = account["holdings"].get(symbol, 0)
        borrowed = loans.get(symbol, (0, 0))[0]
        net = held - borrowed
        open_buy = open_sell = 0
        for side, limit, remaining, fee_bps in account["orders"].get(symbol, ()):
            if side == "buy":
                open_buy += remaining
                loss += remaining * (max(0, limit - price) + fee(limit, fee_bps))
            else:
                open_sell += remaining
                loss += remaining * (max(0, price - limit) + fee(limit, fee_bps))
        coefficient = max(abs(net + open_buy), abs(net - open_sell))
        equity += net * price
        liabilities += borrowed * price
        exposure += coefficient * price
        positions[symbol] = {
            "held": held, "borrowed": borrowed, "net": net, "mark": price or None,
            "openBuy": open_buy, "openSell": open_sell, "coefficient": coefficient,
        }
    return Risk(equity, equity - loss, exposure, liabilities, positions)


def _load_accounts(conn: sqlite3.Connection, uuids: list[str], symbols_by_id: dict[int, str]) -> dict[str, dict]:
    accounts = {u: {"cash": 0, "dia_available": 0, "holdings": {}, "available": {}, "loans": {}, "orders": {}}
                for u in uuids}
    for start in range(0, len(uuids), 400):
        chunk = uuids[start:start + 400]
        marks = ",".join("?" for _ in chunk)
        for row in conn.execute(
            f"SELECT account,asset,available,reserved FROM ex_balances WHERE account IN ({marks})", chunk,
        ).fetchall():
            acc = accounts[row["account"]]
            total = row["available"] + row["reserved"]
            if row["asset"] == DIA:
                acc["cash"] = total
                acc["dia_available"] = row["available"]
            elif total:
                acc["holdings"][row["asset"]] = total
                acc["available"][row["asset"]] = row["available"]
        for row in conn.execute(
            f"SELECT uuid,asset,principal,interest_due FROM ex_loans WHERE uuid IN ({marks}) "
            "AND (principal>0 OR interest_due>0)", chunk,
        ).fetchall():
            accounts[row["uuid"]]["loans"][row["asset"]] = (row["principal"], row["interest_due"])
        for row in conn.execute(
            f"SELECT uuid,instrument_id,side,price,remaining,fee_cap_bps FROM ex_orders "
            f"WHERE status='open' AND uuid IN ({marks})", chunk,
        ).fetchall():
            symbol = symbols_by_id.get(row["instrument_id"])
            accounts[row["uuid"]]["orders"].setdefault(symbol, []).append(
                (row["side"], row["price"], row["remaining"], row["fee_cap_bps"]),
            )
    return accounts


def _liquidation_price(risk: Risk, symbol: str, mm_bps: int) -> int | None:
    """Mark of ``symbol`` at which maintenance is hit, other marks held constant."""
    pos = risk.positions.get(symbol)
    if not pos or risk.liabilities <= 0 or not pos["mark"] or not pos["net"]:
        return None
    # equity(P) = E0 + net*(P-P0);  exposure(P) = X0 + c*(P-P0)
    numerator = mm_bps * risk.exposure - BPS * risk.worst_equity
    denominator = BPS * pos["net"] - mm_bps * pos["coefficient"]
    if denominator == 0:
        return None
    price = pos["mark"] + numerator // denominator if denominator > 0 else pos["mark"] - (numerator // -denominator)
    return price if price > 0 else None


# --- serializers ---------------------------------------------------------------------


def _instrument_out(row: sqlite3.Row | dict) -> dict:
    return {
        "symbol": row["symbol"], "name": row["name"], "nameEn": row["name_en"], "status": row["status"],
        "haltReason": row["halt_reason"], "haltedUntil": row["halted_until"],
        "authorizedShares": row["authorized_shares"], "tickSize": row["tick_size"], "lotSize": row["lot_size"],
        "minQty": row["min_qty"], "maxQty": row["max_qty"], "minNotional": row["min_notional"],
        "maxNotional": row["max_notional"], "makerFeeBps": row["maker_fee_bps"], "takerFeeBps": row["taker_fee_bps"],
        "marginEnabled": bool(row["margin_enabled"]), "borrowRateBpsDay": row["borrow_rate_bps_day"],
        "priceBandBps": row["price_band_bps"], "marketSlippageBps": row["market_slippage_bps"],
        "cbMoveBps": row["cb_move_bps"], "cbWindowSeconds": row["cb_window_seconds"],
        "cbCooldownSeconds": row["cb_cooldown_seconds"], "markDepth": row["mark_depth"],
        "refPrice": row["ref_price"], "markPrice": row["mark_price"], "markAt": row["mark_at"],
        "lastPrice": row["last_price"], "lastTradeAt": row["last_trade_at"], "sortOrder": row["sort_order"],
    }


def _order_out(row: sqlite3.Row, symbol: str) -> dict:
    filled = row["quantity"] - row["remaining"]
    return {
        "id": row["id"], "clientOrderId": row["client_order_id"], "symbol": symbol, "side": row["side"],
        "type": row["type"], "price": row["price"], "quantity": row["quantity"], "remaining": row["remaining"],
        "filled": filled, "filledNotional": row["filled_notional"],
        "averagePrice": row["filled_notional"] // filled if filled else None,
        "feesPaid": row["fees_paid"], "reserved": row["reserve"], "margin": bool(row["margin"]),
        "borrowed": row["borrowed"], "liquidation": bool(row["liquidation"]), "status": row["status"],
        "cancelReason": row["cancel_reason"], "createdAt": row["created_at"], "updatedAt": row["updated_at"],
    }


# --- the store ------------------------------------------------------------------------


class ExchangeStore:
    def __init__(self, db: Any, config: ExchangeConfig) -> None:
        self.db = db
        self.cfg = config

        def initialize(conn: sqlite3.Connection) -> None:
            for statement in SCHEMA:
                conn.execute(statement)
            if config.enabled and self._unlinked_custody(conn):
                raise RuntimeError("exchange custody must be reconciled with the vault before enabling trading")
            if config.enabled and config.spot_pilot and conn.execute(
                "SELECT 1 FROM ex_loans WHERE principal>0 OR interest_due>0 LIMIT 1"
            ).fetchone():
                raise RuntimeError("spot pilot requires an exchange ledger without outstanding loans")
            now = int(time.time())
            for symbol, name, name_en, shares, order in SEED_INSTRUMENTS:
                self._insert_instrument(conn, symbol, name, name_en, shares, order, now, ignore=True)
            self._reconcile_offerings(conn, now)
            if config.enabled and config.spot_pilot:
                for resting in conn.execute(
                    "SELECT o.*,i.symbol FROM ex_orders o JOIN ex_instruments i ON i.id=o.instrument_id "
                    "WHERE o.status='open' ORDER BY o.id",
                ).fetchall():
                    if self._managed_order(conn, resting["id"]):
                        continue
                    if not config.allowed(resting["uuid"]) or not self._pilot_symbol(conn, resting["symbol"]) \
                            or resting["margin"]:
                        self._cancel(conn, resting, "spot_pilot_restricted", now)

        db._tx(initialize, immediate=True)

    @staticmethod
    def _unlinked_custody(conn: sqlite3.Connection) -> bool:
        return conn.execute(
            "SELECT 1 FROM ex_custody c LEFT JOIN vault_exchange_transfers v ON v.custody_id=c.id "
            "WHERE c.kind IN ('deposit','withdraw') AND v.custody_id IS NULL LIMIT 1"
        ).fetchone() is not None

    # ---- helpers ----------------------------------------------------------------

    @staticmethod
    def _insert_instrument(conn, symbol, name, name_en, shares, order, now, *, ignore=False, params=None) -> None:
        values = {**INSTRUMENT_DEFAULTS, **(params or {})}
        columns = ["symbol", "name", "name_en", "status", "authorized_shares", "sort_order", "created_at",
                   "updated_at", *INSTRUMENT_DEFAULTS]
        conn.execute(
            f"INSERT {'OR IGNORE ' if ignore else ''}INTO ex_instruments ({','.join(columns)}"
            f"{',ref_price' if values.get('ref_price') else ''}) VALUES "
            f"({','.join('?' for _ in columns)}{',?' if values.get('ref_price') else ''})",
            (symbol, name, name_en, "active", shares, order, now, now,
             *(values[c] for c in INSTRUMENT_DEFAULTS),
             *((values["ref_price"],) if values.get("ref_price") else ())),
        )

    @staticmethod
    def _instruments(conn: sqlite3.Connection) -> dict[str, dict]:
        return {row["symbol"]: dict(row) for row in conn.execute(
            "SELECT * FROM ex_instruments ORDER BY sort_order,symbol").fetchall()}

    @staticmethod
    def _instrument(conn: sqlite3.Connection, symbol: str) -> dict:
        row = conn.execute("SELECT * FROM ex_instruments WHERE symbol=?", (symbol,)).fetchone()
        if row is None:
            raise HTTPException(404, "instrument not found")
        return dict(row)

    @staticmethod
    def margin_auto_disabled(conn: sqlite3.Connection) -> str | None:
        row = conn.execute("SELECT value FROM ex_state WHERE key='margin_disabled'").fetchone()
        return row["value"] if row else None

    def margin_active(self, conn: sqlite3.Connection) -> bool:
        return self.cfg.enabled and self.cfg.margin_enabled and self.margin_auto_disabled(conn) is None

    def _require_enabled(self) -> None:
        if not self.cfg.enabled:
            raise HTTPException(503, "exchange is disabled")

    def _require_allowed(self, uuid: str) -> None:
        if not self.cfg.allowed(uuid):
            raise HTTPException(403, "not in the exchange test allowlist")

    @staticmethod
    def _require_not_banned(conn: sqlite3.Connection, uuid: str) -> None:
        if conn.execute("SELECT 1 FROM bans WHERE uuid=?", (uuid,)).fetchone():
            raise HTTPException(403, "banned")

    @staticmethod
    def _pilot_symbol(conn: sqlite3.Connection, symbol: str) -> bool:
        return symbol in PILOT_SYMBOLS or conn.execute(
            "SELECT 1 FROM ex_companies c JOIN ex_instruments i ON i.id=c.instrument_id WHERE i.symbol=?",
            (symbol,),
        ).fetchone() is not None

    @staticmethod
    def _managed_order(conn: sqlite3.Connection, order_id: int) -> bool:
        return conn.execute(
            "SELECT 1 FROM ex_offering_legs WHERE maker_order_id=?", (order_id,),
        ).fetchone() is not None

    @staticmethod
    def _offering_lock(conn: sqlite3.Connection, instrument_id: int, now: int) -> bool:
        # Publication locks the symbol immediately. Neither sell-out nor early
        # cancellation shortens the announced primary-only period.
        return conn.execute(
            "SELECT 1 FROM ex_offering_legs l JOIN ex_offerings f ON f.id=l.offering_id "
            "WHERE l.instrument_id=? AND f.ends_at>? LIMIT 1", (instrument_id, now),
        ).fetchone() is not None

    def _require_secondary(self, conn: sqlite3.Connection, inst: dict, now: int) -> None:
        if self._offering_lock(conn, inst["id"], now):
            raise HTTPException(409, "primary offering restricts this symbol until its common end; use primary buy")
        if self.cfg.spot_pilot and not self._pilot_symbol(conn, inst["symbol"]):
            raise HTTPException(409, "only approved or registered company instruments are allowed in the spot pilot")

    def _require_primary_mode(self) -> None:
        if not self.cfg.spot_pilot or self.cfg.margin_enabled:
            raise HTTPException(409, "primary offerings require the closed, unleveraged spot pilot")

    @staticmethod
    def _require_debt_free(conn: sqlite3.Connection, uuid: str) -> None:
        if conn.execute(
            "SELECT 1 FROM ex_loans WHERE uuid=? AND (principal>0 OR interest_due>0) LIMIT 1", (uuid,),
        ).fetchone():
            raise HTTPException(409, "primary offerings require debt-free accounts")

    def _mark_fresh(self, inst: dict, now: int) -> bool:
        return bool(inst["mark_price"]) and inst["mark_at"] is not None and \
            now - inst["mark_at"] <= self.cfg.mark_stale_seconds

    def _require_credit_market(self, conn: sqlite3.Connection, inst: dict, uuid: str, now: int) -> None:
        mark, last, traded_at = inst["mark_price"], inst["last_price"], inst["last_trade_at"]
        band = self.cfg.liquidation_band_bps
        if inst["status"] != "active" or not self._mark_fresh(inst, now) or not last or traded_at is None \
                or now - traded_at > self.cfg.mark_stale_seconds or abs(mark - last) * BPS > last * band:
            raise HTTPException(409, "margin unavailable: no fresh trade-backed mark")
        for side, op, bound in (
            ("buy", ">=", _ceil_div(mark * (BPS - band), BPS)),
            ("sell", "<=", mark * (BPS + band) // BPS),
        ):
            depth = conn.execute(
                f"SELECT COALESCE(SUM(o.remaining),0) FROM ex_orders o WHERE o.instrument_id=? AND o.side=? "
                f"AND o.status='open' AND o.price{op}? AND o.uuid!=? AND o.borrowed=0 "
                "AND NOT EXISTS (SELECT 1 FROM bans b WHERE b.uuid=o.uuid) "
                "AND NOT EXISTS (SELECT 1 FROM ex_offering_legs l WHERE l.maker_order_id=o.id)",
                (inst["id"], side, bound, uuid),
            ).fetchone()[0]
            if depth < inst["mark_depth"]:
                raise HTTPException(409, "margin unavailable: insufficient independent book depth")

    def _account_risk(self, conn: sqlite3.Connection, uuid: str, instruments: dict[str, dict] | None = None) -> Risk:
        instruments = instruments or self._instruments(conn)
        by_id = {inst["id"]: symbol for symbol, inst in instruments.items()}
        return _risk(_load_accounts(conn, [uuid], by_id)[uuid], instruments)

    @staticmethod
    def _book_levels(conn: sqlite3.Connection, instrument_id: int, side: str, depth: int) -> list[dict]:
        direction = "DESC" if side == "buy" else "ASC"
        return [
            {"price": row["price"], "quantity": row["qty"], "orders": row["n"]}
            for row in conn.execute(
                "SELECT price,SUM(remaining) AS qty,COUNT(*) AS n FROM ex_orders o "
                "WHERE instrument_id=? AND status='open' AND side=? "
                "AND NOT EXISTS (SELECT 1 FROM ex_offering_legs l WHERE l.maker_order_id=o.id) "
                f"GROUP BY price ORDER BY price {direction} LIMIT ?",
                (instrument_id, side, depth),
            ).fetchall()
        ]

    @staticmethod
    def _best(conn: sqlite3.Connection, instrument_id: int, side: str) -> int | None:
        aggregate = "MAX" if side == "buy" else "MIN"
        row = conn.execute(
            f"SELECT {aggregate}(price) AS p FROM ex_orders o WHERE instrument_id=? AND status='open' AND side=? "
            "AND NOT EXISTS (SELECT 1 FROM bans b WHERE b.uuid=o.uuid) "
            "AND NOT EXISTS (SELECT 1 FROM ex_offering_legs l WHERE l.maker_order_id=o.id)",
            (instrument_id, side),
        ).fetchone()
        return row["p"]

    # ---- company primary offerings ---------------------------------------------

    @staticmethod
    def _draft_out(row: sqlite3.Row | None) -> dict | None:
        if row is None:
            return None
        return {"price": row["price"], "quantity": row["quantity"], "perPlayerLimit": row["per_player_limit"]}

    @staticmethod
    def _sale_rows(conn: sqlite3.Connection, where: str = "1", params: tuple = (), limit: int = 200) -> list:
        return conn.execute(
            "SELECT l.*,f.starts_at,f.ends_at,f.status AS campaign_status,i.symbol,i.name,"
            "i.status AS instrument_status,o.status AS order_status,o.remaining,o.filled_notional,o.fees_paid "
            "FROM ex_offering_legs l JOIN ex_offerings f ON f.id=l.offering_id "
            "JOIN ex_instruments i ON i.id=l.instrument_id JOIN ex_orders o ON o.id=l.maker_order_id "
            f"WHERE {where} ORDER BY f.id DESC,l.id LIMIT ?", (*params, limit),
        ).fetchall()

    def _sale(self, conn: sqlite3.Connection, sale_id: int) -> sqlite3.Row:
        rows = self._sale_rows(conn, "l.id=?", (sale_id,), 1)
        if not rows:
            raise HTTPException(404, "primary sale not found")
        return rows[0]

    @staticmethod
    def _sale_status(row: sqlite3.Row, now: int) -> str:
        if row["campaign_status"] == "cancelled":
            return "cancelled"
        if row["campaign_status"] == "completed" or now >= row["ends_at"]:
            return "completed"
        if now < row["starts_at"]:
            return "scheduled"
        return "sold_out" if not row["remaining"] else "active"

    def _sale_out(self, conn: sqlite3.Connection, row: sqlite3.Row, now: int, *, private: bool = False) -> dict:
        status = self._sale_status(row, now)
        result = {
            "id": row["id"], "campaignId": row["offering_id"], "symbol": row["symbol"], "name": row["name"],
            "startsAt": row["starts_at"], "endsAt": row["ends_at"], "price": row["price"],
            "quantity": row["quantity"], "sold": row["quantity"] - row["remaining"],
            "perPlayerLimit": row["per_player_limit"],
            "status": {"active": "open", "sold_out": "open", "completed": "closed"}.get(status, status),
            "phase": status,
            "enabled": bool(status == "active" and self.cfg.enabled and self.cfg.spot_pilot
                            and row["instrument_status"] == "active" and row["order_status"] == "open"
                            and self.cfg.allowed(row["owner_uuid"])
                            and not conn.execute("SELECT 1 FROM bans WHERE uuid=?", (row["owner_uuid"],)).fetchone()),
        }
        if private:
            result["proceeds"] = row["filled_notional"] - row["fees_paid"]
        return result

    def _finish_offering(self, conn: sqlite3.Connection, offering_id: int, status: str, now: int) -> None:
        campaign = conn.execute("SELECT * FROM ex_offerings WHERE id=?", (offering_id,)).fetchone()
        if campaign is None:
            raise HTTPException(404, "offering campaign not found")
        if campaign["status"] != "scheduled":
            return
        for sale in self._sale_rows(conn, "l.offering_id=?", (offering_id,), 64):
            maker = conn.execute("SELECT * FROM ex_orders WHERE id=?", (sale["maker_order_id"],)).fetchone()
            if maker["status"] == "open":
                self._cancel(conn, maker, f"offering_{status}", now, managed=True)
        conn.execute(
            "UPDATE ex_offerings SET status=?,updated_at=? WHERE id=?",
            (status, max(now, campaign["updated_at"]), offering_id),
        )
        _risk_event(conn, f"offering_{status}", now, f"campaign {offering_id}")

    def _reconcile_offerings(self, conn: sqlite3.Connection, now: int) -> None:
        # Also runs while the exchange is disabled: maturity releases inventory,
        # but never trades, changes supply, or resumes a halted instrument.
        for campaign in conn.execute(
            "SELECT id,ends_at FROM ex_offerings WHERE status='scheduled' ORDER BY id",
        ).fetchall():
            if now >= campaign["ends_at"]:
                self._finish_offering(conn, campaign["id"], "completed", now)
                continue
            sales = self._sale_rows(conn, "l.offering_id=?", (campaign["id"],), 64)
            if not self.cfg.spot_pilot or any(
                not self.cfg.allowed(sale["owner_uuid"]) or sale["instrument_status"] == "delisted"
                or conn.execute("SELECT 1 FROM bans WHERE uuid=?", (sale["owner_uuid"],)).fetchone()
                for sale in sales
            ):
                self._finish_offering(conn, campaign["id"], "cancelled", now)

    def _validate_draft(self, conn: sqlite3.Connection, inst: dict, body: OfferingDraftIn, now: int) -> None:
        if inst["status"] != "active":
            raise HTTPException(409, "company instrument must be active")
        if body.price % inst["tick_size"] or body.quantity % inst["lot_size"] \
                or body.quantity < inst["min_qty"]:
            raise HTTPException(400, "offering violates tick, lot or minimum quantity")
        # Inventory is an aggregate, not a customer's maxQty-sized order.
        if not inst["min_notional"] <= body.price * body.quantity <= MAX_NOTIONAL:
            raise HTTPException(400, "offering inventory notional outside supported bounds")
        if body.perPlayerLimit is not None and (
            body.perPlayerLimit % inst["lot_size"] or body.perPlayerLimit < inst["min_qty"]
            or body.perPlayerLimit * body.price < inst["min_notional"]
        ):
            raise HTTPException(400, "per-player limit must allow a valid lot and minimum notional")
        minimum = _ceil_div(max(inst["min_qty"], _ceil_div(inst["min_notional"], body.price)),
                            inst["lot_size"]) * inst["lot_size"]
        maximum = min(inst["max_qty"], inst["max_notional"] // body.price, body.quantity,
                      body.perPlayerLimit if body.perPlayerLimit is not None else MAX_QTY)
        if minimum > maximum:
            raise HTTPException(400, "offering must permit at least one valid customer order")
        reference = inst["mark_price"] if self._mark_fresh(inst, now) else (inst["last_price"] or inst["ref_price"])
        if reference and abs(body.price - reference) * BPS > inst["price_band_bps"] * reference:
            raise HTTPException(409, "offering price outside the allowed reference band")

    def admin_companies(self) -> dict:
        def read(conn):
            companies = []
            for row in conn.execute(
                "SELECT i.symbol,i.name,i.id,c.owner_uuid FROM ex_instruments i "
                "LEFT JOIN ex_companies c ON c.instrument_id=i.id ORDER BY i.sort_order,i.symbol",
            ).fetchall():
                draft = conn.execute(
                    "SELECT * FROM ex_company_drafts WHERE instrument_id=?", (row["id"],),
                ).fetchone()
                companies.append({"symbol": row["symbol"], "name": row["name"], "ownerUuid": row["owner_uuid"],
                                  "draft": self._draft_out(draft)})
            return {"companies": companies}
        return self.db._tx(read)

    def admin_company(self, body: CompanyOwnerIn) -> dict:
        def write(conn):
            self._require_primary_mode()
            inst = self._instrument(conn, body.symbol)
            self._require_allowed(body.ownerUuid)
            self._require_not_banned(conn, body.ownerUuid)
            self._require_debt_free(conn, body.ownerUuid)
            if inst["status"] == "delisted":
                raise HTTPException(409, "instrument is delisted")
            previous = conn.execute(
                "SELECT owner_uuid FROM ex_companies WHERE instrument_id=?", (inst["id"],),
            ).fetchone()
            if previous is not None and previous["owner_uuid"] == body.ownerUuid:
                return {"company": {"symbol": body.symbol, "ownerUuid": body.ownerUuid}}
            now = int(time.time())
            if self._offering_lock(conn, inst["id"], now):
                raise HTTPException(409, "company ownership is pinned until the common offering end")
            if conn.execute(
                "SELECT 1 FROM ex_companies WHERE owner_uuid=? AND instrument_id!=?", (body.ownerUuid, inst["id"]),
            ).fetchone():
                raise HTTPException(409, "each company requires a distinct dedicated Minecraft UUID")
            self._reconcile_offerings(conn, now)
            conn.execute(
                "INSERT INTO ex_companies (instrument_id,owner_uuid,created_at,updated_at) VALUES (?,?,?,?) "
                "ON CONFLICT(instrument_id) DO UPDATE SET owner_uuid=excluded.owner_uuid,updated_at=excluded.updated_at",
                (inst["id"], body.ownerUuid, now, now),
            )
            conn.execute("DELETE FROM ex_company_drafts WHERE instrument_id=?", (inst["id"],))
            _risk_event(conn, "company_owner", now, "operator assigned dedicated company account",
                        symbol=body.symbol, uuid=body.ownerUuid)
            return {"company": {"symbol": body.symbol, "ownerUuid": body.ownerUuid}}
        return self._admin_tx(write)

    def company_dashboard(self, conn: sqlite3.Connection, uuid: str) -> dict:
        now = int(time.time())
        self._reconcile_offerings(conn, now)
        companies = []
        for row in conn.execute(
            "SELECT i.* FROM ex_companies c JOIN ex_instruments i ON i.id=c.instrument_id "
            "WHERE c.owner_uuid=? ORDER BY i.sort_order,i.symbol", (uuid,),
        ).fetchall():
            available, reserved = _balance(conn, uuid, row["symbol"])
            draft = conn.execute(
                "SELECT * FROM ex_company_drafts WHERE instrument_id=?", (row["id"],),
            ).fetchone()
            companies.append({
                "symbol": row["symbol"], "name": row["name"], "sharesAvailable": available,
                "sharesReserved": reserved, "draft": self._draft_out(draft),
                "launches": [self._sale_out(conn, sale, now, private=True) for sale in self._sale_rows(
                    conn, "l.instrument_id=? AND l.owner_uuid=?", (row["id"], uuid), 50,
                )],
            })
        return {"companies": companies}

    def save_company_draft(self, conn: sqlite3.Connection, uuid: str, symbol: str, body: OfferingDraftIn) -> dict:
        self._require_primary_mode()
        self._require_allowed(uuid)
        self._require_not_banned(conn, uuid)
        inst = self._instrument(conn, symbol)
        if not conn.execute(
            "SELECT 1 FROM ex_companies WHERE instrument_id=? AND owner_uuid=?", (inst["id"], uuid),
        ).fetchone():
            raise HTTPException(403, "company owner required")
        now = int(time.time())
        self._validate_draft(conn, inst, body, now)
        conn.execute(
            "INSERT INTO ex_company_drafts (instrument_id,price,quantity,per_player_limit,updated_at) VALUES (?,?,?,?,?) "
            "ON CONFLICT(instrument_id) DO UPDATE SET price=excluded.price,quantity=excluded.quantity,"
            "per_player_limit=excluded.per_player_limit,updated_at=excluded.updated_at",
            (inst["id"], body.price, body.quantity, body.perPlayerLimit, now),
        )
        return {"symbol": symbol, "draft": body.model_dump()}

    def admin_offering(self, body: OfferingIn) -> dict:
        # The reference belongs to the whole campaign; ordering its legs is not
        # economically meaningful and does not change an idempotent request.
        request_json = json.dumps({
            "startsAt": body.startsAt,
            "legs": sorted((leg.model_dump() for leg in body.legs), key=lambda leg: leg["symbol"]),
        }, sort_keys=True, separators=(",", ":"))

        def write(conn):
            now = int(time.time())
            self._reconcile_offerings(conn, now)
            if body.reference is not None:
                previous = conn.execute(
                    "SELECT * FROM ex_offerings WHERE reference=?", (body.reference,),
                ).fetchone()
                if previous is not None:
                    if previous["request_json"] != request_json:
                        raise HTTPException(409, "reference already used for a different offering")
                    return {"sales": [self._sale_out(conn, sale, now) for sale in self._sale_rows(
                        conn, "l.offering_id=?", (previous["id"],), 64,
                    )], "duplicate": True}
            self._require_primary_mode()
            self._require_enabled()
            if body.startsAt <= now:
                raise HTTPException(400, "offering must start in the future (UTC epoch seconds)")
            if conn.execute("SELECT COUNT(*) FROM ex_orders WHERE status='open'").fetchone()[0] \
                    + len(body.legs) > MAX_OPEN_ORDERS_TOTAL:
                raise HTTPException(409, "exchange open order limit reached")
            validated = []
            for leg in body.legs:
                inst = self._instrument(conn, leg.symbol)
                company = conn.execute(
                    "SELECT owner_uuid FROM ex_companies WHERE instrument_id=?", (inst["id"],),
                ).fetchone()
                if company is None:
                    raise HTTPException(409, "operator must assign a dedicated company owner first")
                owner = company["owner_uuid"]
                self._require_allowed(owner)
                self._require_not_banned(conn, owner)
                self._require_debt_free(conn, owner)
                self._validate_draft(conn, inst, leg, now)
                if self._offering_lock(conn, inst["id"], now):
                    raise HTTPException(409, "instrument already has an outstanding offering window")
                if conn.execute(
                    "SELECT 1 FROM ex_orders WHERE instrument_id=? AND status='open' LIMIT 1", (inst["id"],),
                ).fetchone():
                    raise HTTPException(409, "primary offering requires an empty existing order book")
                if conn.execute(
                    "SELECT 1 FROM ex_loans WHERE asset=? AND (principal>0 OR interest_due>0) LIMIT 1", (leg.symbol,),
                ).fetchone() or conn.execute(
                    "SELECT 1 FROM ex_lenders WHERE asset=? AND supplied>0 LIMIT 1", (leg.symbol,),
                ).fetchone():
                    raise HTTPException(409, "primary instrument must have no loans or lending exposure")
                if _balance(conn, owner, leg.symbol)[0] < leg.quantity:
                    raise HTTPException(409, "company has insufficient available issued shares")
                if limit := self._open_order_limit(conn, owner):
                    raise HTTPException(409, limit)
                validated.append((leg, inst, owner))
            offering_id = conn.execute(
                "INSERT INTO ex_offerings (starts_at,ends_at,status,reference,request_json,created_at,updated_at) "
                "VALUES (?,?,'scheduled',?,?,?,?)",
                (body.startsAt, body.startsAt + 3600, body.reference, request_json, now, now),
            ).lastrowid
            for leg, inst, owner in validated:
                order_id = conn.execute(
                    "INSERT INTO ex_orders (uuid,instrument_id,client_order_id,side,type,price,quantity,remaining,"
                    "reserve,fee_cap_bps,margin,borrowed,liquidation,status,created_at,updated_at) "
                    "VALUES (?,?,NULL,'sell','limit',?,?,?,?,?,0,0,0,'open',?,?)",
                    (owner, inst["id"], leg.price, leg.quantity, leg.quantity, leg.quantity,
                     inst["maker_fee_bps"], now, now),
                ).lastrowid
                conn.execute(
                    "INSERT INTO ex_offering_legs (offering_id,instrument_id,owner_uuid,maker_order_id,price,"
                    "quantity,per_player_limit) VALUES (?,?,?,?,?,?,?)",
                    (offering_id, inst["id"], owner, order_id, leg.price, leg.quantity, leg.perPlayerLimit),
                )
                j = Journal(conn, "primary_inventory", now, actor="admin", reference=body.reference,
                            order_id=order_id, instrument_id=inst["id"])
                j.move(owner, leg.symbol, -leg.quantity, leg.quantity)
                j.finish()
            _risk_event(conn, "offering_scheduled", now, f"campaign {offering_id}: common 3600 second window")
            return {"sales": [self._sale_out(conn, sale, now) for sale in self._sale_rows(
                conn, "l.offering_id=?", (offering_id,), 64,
            )], "duplicate": False}
        return self._admin_tx(write)

    def admin_cancel_offering(self, offering_id: int) -> dict:
        """Cancel a COMMON campaign ID (the campaignId on every public sale)."""
        def write(conn):
            now = int(time.time())
            self._reconcile_offerings(conn, now)
            self._finish_offering(conn, offering_id, "cancelled", now)
            return {"sales": [self._sale_out(conn, sale, now) for sale in self._sale_rows(
                conn, "l.offering_id=?", (offering_id,), 64,
            )]}
        return self._admin_tx(write)

    def public_offerings(self, conn: sqlite3.Connection) -> dict:
        now = int(time.time())
        return {"sales": [self._sale_out(conn, sale, now) for sale in self._sale_rows(conn)]}

    def _validate_primary_buy(self, conn: sqlite3.Connection, uuid: str, sale: sqlite3.Row,
                              quantity: int, now: int) -> tuple[dict, int]:
        self._require_primary_mode()
        self._require_enabled()
        self._require_allowed(uuid)
        self._require_not_banned(conn, uuid)
        self._require_debt_free(conn, uuid)
        self._require_allowed(sale["owner_uuid"])
        self._require_not_banned(conn, sale["owner_uuid"])
        self._require_debt_free(conn, sale["owner_uuid"])
        if uuid == sale["owner_uuid"]:
            raise HTTPException(409, "company cannot buy its own primary shares")
        if self._sale_status(sale, now) != "active" or sale["order_status"] != "open":
            raise HTTPException(409, "primary sale is not active")
        if type(quantity) is not int or not 1 <= quantity <= MAX_QTY or quantity > sale["remaining"]:
            raise HTTPException(409, "primary quantity exceeds remaining inventory or supported bounds")
        if sale["per_player_limit"] is not None:
            purchased = conn.execute(
                "SELECT COALESCE(SUM(o.quantity-o.remaining),0) FROM ex_primary_orders p "
                "JOIN ex_orders o ON o.id=p.order_id WHERE p.sale_id=? AND o.uuid=?", (sale["id"], uuid),
            ).fetchone()[0]
            if purchased + quantity > sale["per_player_limit"]:
                raise HTTPException(409, "cumulative primary per-player limit exceeded")
        inst = self._instrument(conn, sale["symbol"])
        self._order_price(conn, inst, OrderPreviewIn(
            symbol=sale["symbol"], side="buy", type="limit", quantity=quantity, price=sale["price"],
        ), now, primary=True)
        notional = quantity * sale["price"]
        return inst, notional + fee(notional, inst["taker_fee_bps"])

    def primary_quote(self, conn: sqlite3.Connection, uuid: str, sale_id: int, quantity: int) -> dict:
        sale = self._sale(conn, sale_id)
        _, total = self._validate_primary_buy(conn, uuid, sale, quantity, int(time.time()))
        return {"quantity": quantity, "price": sale["price"],
                "fee": total - quantity * sale["price"], "total": total}

    def primary_buy(self, conn: sqlite3.Connection, uuid: str, sale_id: int, body: PrimaryOrderIn) -> dict:
        now = int(time.time())
        self._reconcile_offerings(conn, now)
        previous = conn.execute(
            "SELECT o.*,p.sale_id,p.response_json FROM ex_orders o LEFT JOIN ex_primary_orders p ON p.order_id=o.id "
            "WHERE o.uuid=? AND o.client_order_id=?", (uuid, body.clientOrderId),
        ).fetchone()
        if previous is not None:
            if previous["sale_id"] != sale_id or previous["quantity"] != body.quantity:
                raise HTTPException(409, "clientOrderId already used for a different order")
            # A committed receipt is replayable even after expiry, halts, price
            # changes or ownership changes. It never consults today's book.
            return {**json.loads(previous["response_json"]), "duplicate": True}
        sale = self._sale(conn, sale_id)
        inst, total = self._validate_primary_buy(conn, uuid, sale, body.quantity, now)
        if _balance(conn, uuid, DIA)[0] < total:
            raise HTTPException(409, "insufficient balance")
        if limit := self._open_order_limit(conn, uuid):
            raise HTTPException(409, limit)
        order_id = conn.execute(
            "INSERT INTO ex_orders (uuid,instrument_id,client_order_id,side,type,price,quantity,remaining,reserve,"
            "fee_cap_bps,margin,borrowed,liquidation,status,created_at,updated_at) "
            "VALUES (?,?,?,'buy','limit',?,?,?,?,?,0,0,0,'open',?,?)",
            (uuid, inst["id"], body.clientOrderId, sale["price"], body.quantity, body.quantity, total,
             inst["taker_fee_bps"], now, now),
        ).lastrowid
        j = Journal(conn, "primary_order", now, actor="player", order_id=order_id, instrument_id=inst["id"])
        # Exactly one fixed-price maker fills the entire validated quantity, so
        # unlike a resting ordinary buy, no multi-fill rounding slack is needed.
        j.move(uuid, DIA, -total, total)
        j.finish()
        trades = self._match(conn, inst, order_id, now, primary_sale_id=sale_id)
        order = conn.execute("SELECT * FROM ex_orders WHERE id=?", (order_id,)).fetchone()
        if order["status"] != "filled":
            raise RuntimeError("primary purchase failed to fill its exact quoted quantity")
        result = {"order": _order_out(order, sale["symbol"]), "duplicate": False, "trades": trades}
        conn.execute(
            "INSERT INTO ex_primary_orders (order_id,sale_id,response_json) VALUES (?,?,?)",
            (order_id, sale_id, json.dumps(result, separators=(",", ":"))),
        )
        return result

    # ---- orders ----------------------------------------------------------------

    def _order_price(self, conn: sqlite3.Connection, inst: dict, body: OrderPreviewIn, now: int, *,
                     primary: bool = False) -> int | None:
        if not primary:
            self._require_secondary(conn, inst, now)
        if inst["status"] != "active":
            raise HTTPException(409, f"instrument is {inst['status']}")
        if body.quantity % inst["lot_size"] or not inst["min_qty"] <= body.quantity <= inst["max_qty"]:
            raise HTTPException(400, "quantity violates lot size or min/max quantity")
        reference = inst["mark_price"] if self._mark_fresh(inst, now) else (inst["last_price"] or inst["ref_price"])
        if body.type == "limit":
            price = body.price
            if price % inst["tick_size"]:
                raise HTTPException(400, "price is not a multiple of the tick size")
            if reference and abs(price - reference) * BPS > inst["price_band_bps"] * reference:
                raise HTTPException(409, "price outside the allowed band around the reference price")
        else:
            best = self._best(conn, inst["id"], "sell" if body.side == "buy" else "buy")
            if best is None:
                return None
            slip = min(body.maxSlippageBps or inst["market_slippage_bps"], inst["market_slippage_bps"])
            tick = inst["tick_size"]
            if body.side == "buy":
                price = best * (BPS + slip) // BPS // tick * tick
            else:
                price = max(tick, _ceil_div(_ceil_div(best * (BPS - slip), BPS), tick) * tick)
            price = max(1, min(price, MAX_PRICE))
        if not inst["min_notional"] <= price * body.quantity <= inst["max_notional"]:
            raise HTTPException(400, "order notional outside min/max notional")
        return price

    def _open_order_limit(self, conn: sqlite3.Connection, uuid: str) -> str | None:
        if conn.execute("SELECT COUNT(*) FROM ex_orders WHERE uuid=? AND status='open'", (uuid,)).fetchone()[0] \
                >= self.cfg.max_open_orders_per_member:
            return "open order limit reached"
        if conn.execute("SELECT COUNT(*) FROM ex_orders WHERE status='open'").fetchone()[0] >= MAX_OPEN_ORDERS_TOTAL:
            return "exchange open order limit reached"
        return None

    @staticmethod
    def _crossing_makers(conn: sqlite3.Connection, inst: dict, buying: bool, price: int, limit: int) -> list:
        comparison, direction = ("<=", "ASC") if buying else (">=", "DESC")
        return conn.execute(
            "SELECT o.* FROM ex_orders o WHERE o.instrument_id=? AND o.status='open' AND o.side=? "
            f"AND o.price{comparison}? AND NOT EXISTS (SELECT 1 FROM bans b WHERE b.uuid=o.uuid) "
            "AND NOT EXISTS (SELECT 1 FROM ex_offering_legs l WHERE l.maker_order_id=o.id) "
            f"ORDER BY o.price {direction}, o.id ASC LIMIT ?",
            (inst["id"], "sell" if buying else "buy", price, limit),
        ).fetchall()

    def preview_order(self, conn: sqlite3.Connection, uuid: str, body: OrderPreviewIn) -> dict:
        """Read the same book the pilot matcher uses without placing or reserving an order."""
        self._require_enabled()
        self._require_allowed(uuid)
        self._require_not_banned(conn, uuid)
        if not self.cfg.spot_pilot or not self._pilot_symbol(conn, body.symbol):
            raise HTTPException(409, "order preview is only available for the spot pilot")
        now = int(time.time())
        inst = self._instrument(conn, body.symbol)
        buying = body.side == "buy"
        price = self._order_price(conn, inst, body, now)
        reserve_asset = DIA if buying else body.symbol
        reserve = body.quantity
        if buying:
            reserve = reserve_for_buy(body.quantity, price, inst["taker_fee_bps"]) if price is not None else 0
        remaining, notional, fees, halted = body.quantity, 0, 0, False
        capped = False
        if price is not None:
            makers = self._crossing_makers(conn, inst, buying, price, MAX_MAKERS_PER_MATCH + 1)
            capped = len(makers) > MAX_MAKERS_PER_MATCH
            lo, hi = self._trade_window(conn, inst, now)
            for maker in makers[:MAX_MAKERS_PER_MATCH]:
                if maker["uuid"] == uuid or maker["borrowed"]:
                    continue
                take = min(remaining, maker["remaining"])
                value = take * maker["price"]
                notional += value
                paid = fee(value, inst["taker_fee_bps"])
                fees += paid if buying else min(value, paid)
                remaining -= take
                lo = min(lo, maker["price"]) if lo is not None else maker["price"]
                hi = max(hi, maker["price"]) if hi is not None else maker["price"]
                halted = self._breaker_exceeded(inst, lo, hi)
                if not remaining or halted:
                    break
        filled = body.quantity - remaining
        reason = None
        if body.type == "market" and not filled:
            reason = "no_liquidity"
        elif _balance(conn, uuid, reserve_asset)[0] < reserve:
            reason = "insufficient_balance"
        elif self._open_order_limit(conn, uuid) is not None:
            reason = "order_limit"
        return {
            "symbol": body.symbol, "side": body.side, "type": body.type, "quantity": body.quantity,
            "filledQuantity": filled, "remainingQuantity": remaining,
            "remainingAction": ("none" if not remaining else
                                "cancel" if body.type == "market" or halted or capped else "rest"),
            "averagePrice": notional // filled if filled else None,
            "estimatedNotional": notional, "estimatedFee": fees, "estimatedTotal": notional + fees if buying else notional - fees,
            "reserveRequired": reserve, "reserveAsset": reserve_asset, "executable": reason is None, "blockReason": reason,
        }

    def place_order(self, conn: sqlite3.Connection, uuid: str, body: OrderIn, *, actor: str = "player") -> dict:
        if self.cfg.spot_pilot and (body.margin or not self._pilot_symbol(conn, body.symbol)):
            raise HTTPException(409, "only unleveraged spot orders on pilot instruments are allowed")
        now = int(time.time())
        self._reconcile_offerings(conn, now)
        inst = self._instrument(conn, body.symbol)
        previous = conn.execute(
            "SELECT * FROM ex_orders WHERE uuid=? AND client_order_id=?", (uuid, body.clientOrderId),
        ).fetchone()
        if previous is not None:
            if conn.execute("SELECT 1 FROM ex_primary_orders WHERE order_id=?", (previous["id"],)).fetchone():
                raise HTTPException(409, "clientOrderId belongs to a primary buy; replay through the primary endpoint")
            same = (previous["instrument_id"], previous["side"], previous["type"], previous["quantity"],
                    bool(previous["margin"])) == (inst["id"], body.side, body.type, body.quantity, body.margin)
            if not same or (body.type == "limit" and previous["price"] != body.price):
                raise HTTPException(409, "clientOrderId already used for a different order")
            return {"order": _order_out(previous, body.symbol), "duplicate": True, "trades": []}
        self._require_enabled()
        self._require_allowed(uuid)
        self._require_not_banned(conn, uuid)
        price = self._order_price(conn, inst, body, now)
        if price is None:
            raise HTTPException(409, "no liquidity for a market order")
        if limit := self._open_order_limit(conn, uuid):
            raise HTTPException(409, limit)
        instruments = self._instruments(conn)
        before = self._account_risk(conn, uuid, instruments)
        asset = DIA if body.side == "buy" else inst["symbol"]
        fee_bps = inst["taker_fee_bps"]
        need = reserve_for_buy(body.quantity, price, fee_bps) if body.side == "buy" else body.quantity
        available = _balance(conn, uuid, asset)[0]
        borrow = max(0, need - available)
        if borrow:
            if not body.margin:
                raise HTTPException(409, "insufficient balance")
            if not self.margin_active(conn) or not inst["margin_enabled"]:
                raise HTTPException(409, "margin trading is disabled")
            for symbol in {body.symbol} | {s for s, p in before.positions.items() if p["net"]}:
                self._require_credit_market(conn, instruments[symbol], uuid, now)
        order_id = conn.execute(
            "INSERT INTO ex_orders (uuid,instrument_id,client_order_id,side,type,price,quantity,remaining,reserve,"
            "fee_cap_bps,margin,borrowed,liquidation,status,created_at,updated_at) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,0,'open',?,?)",
            (uuid, inst["id"], body.clientOrderId, body.side, body.type, price, body.quantity, body.quantity,
             need, fee_bps, int(body.margin), borrow, now, now),
        ).lastrowid
        j = Journal(conn, "order", now, actor=actor, order_id=order_id, instrument_id=inst["id"])
        if borrow:
            _borrow(j, uuid, asset, borrow, self.cfg)
        j.move(uuid, asset, -need, need)
        j.finish()
        after = self._account_risk(conn, uuid, instruments)
        if after.liabilities > 0:
            increases = after.exposure > before.exposure
            if (borrow or increases) and not self.margin_active(conn) and before.liabilities > 0 and increases:
                raise HTTPException(409, "margin disabled: orders may only reduce exposure")
            if after.below(self.cfg.initial_margin_bps) and (borrow or increases):
                raise HTTPException(409, "insufficient margin for this order")
        trades = self._match(conn, inst, order_id, now)
        order = conn.execute("SELECT * FROM ex_orders WHERE id=?", (order_id,)).fetchone()
        if order["status"] == "open":
            reason = "ioc" if body.type == "market" else self._resting_remainder_reason(conn, inst, order)
        else:
            reason = None
        if reason:
            self._cancel(conn, order, reason, now)
            order = conn.execute("SELECT * FROM ex_orders WHERE id=?", (order_id,)).fetchone()
        return {"order": _order_out(order, inst["symbol"]), "duplicate": False, "trades": trades}

    def _resting_remainder_reason(self, conn: sqlite3.Connection, inst: dict, order: sqlite3.Row) -> str | None:
        if inst["status"] != "active":
            return "instrument_halted"
        buying = order["side"] == "buy"
        best = self._best(conn, inst["id"], "sell" if buying else "buy")
        # Matching work per transaction is bounded. Never leave a crossed book
        # if the remaining makers could not all be visited.
        if best is not None and (best <= order["price"] if buying else best >= order["price"]):
            return "match_limit"
        return None

    def _cancel(self, conn: sqlite3.Connection, order: sqlite3.Row, reason: str, now: int, *,
                managed: bool = False) -> None:
        if not managed and self._managed_order(conn, order["id"]):
            raise HTTPException(409, "managed primary orders can only be cancelled with their common campaign")
        inst = conn.execute("SELECT symbol FROM ex_instruments WHERE id=?", (order["instrument_id"],)).fetchone()
        asset = DIA if order["side"] == "buy" else inst["symbol"]
        amount = order["reserve"]
        conn.execute(
            "UPDATE ex_orders SET status=?,reserve=0,cancel_reason=?,updated_at=? WHERE id=?",
            ("filled" if order["remaining"] == 0 else "cancelled", reason, max(now, order["updated_at"]), order["id"]),
        )
        j = Journal(conn, "cancel", now, order_id=order["id"], instrument_id=order["instrument_id"],
                    reference=reason)
        j.move(order["uuid"], asset, amount, -amount)
        _net(j, order["uuid"], self.cfg)
        j.finish()

    def cancel(self, conn: sqlite3.Connection, uuid: str, order_id: int, *, reason: str = "player") -> dict:
        order = conn.execute("SELECT * FROM ex_orders WHERE id=? AND uuid=?", (order_id, uuid)).fetchone()
        if order is None:
            raise HTTPException(404, "order not found")
        if self._managed_order(conn, order_id):
            raise HTTPException(409, "managed primary orders can only be cancelled with their common campaign")
        if order["status"] == "open":
            if order["liquidation"]:
                raise HTTPException(409, "liquidation orders cannot be cancelled")
            if reason == "player":
                self._require_enabled()
            self._cancel(conn, order, reason, int(time.time()))
            order = conn.execute("SELECT * FROM ex_orders WHERE id=?", (order_id,)).fetchone()
        symbol = conn.execute("SELECT symbol FROM ex_instruments WHERE id=?", (order["instrument_id"],)).fetchone()
        return _order_out(order, symbol["symbol"])

    def cancel_all(self, conn: sqlite3.Connection, uuid: str, symbol: str | None, *, reason: str = "player") -> int:
        if reason == "player":
            self._require_enabled()
        query = ("SELECT o.* FROM ex_orders o WHERE o.uuid=? AND o.status='open' AND o.liquidation=0 "
                 "AND NOT EXISTS (SELECT 1 FROM ex_offering_legs l WHERE l.maker_order_id=o.id)")
        params: list = [uuid]
        if symbol:
            query += " AND o.instrument_id=?"
            params.append(self._instrument(conn, symbol)["id"])
        orders = conn.execute(query + " ORDER BY o.id", params).fetchall()
        now = int(time.time())
        for order in orders:
            self._cancel(conn, order, reason, now)
        return len(orders)

    def _match(self, conn: sqlite3.Connection, inst: dict, taker_id: int, now: int, *,
               primary_sale_id: int | None = None) -> list[dict]:
        taker = dict(conn.execute("SELECT * FROM ex_orders WHERE id=?", (taker_id,)).fetchone())
        buying = taker["side"] == "buy"
        if primary_sale_id is None:
            self._require_secondary(conn, inst, now)
            if self._managed_order(conn, taker_id):
                raise HTTPException(409, "managed primary maker cannot act as a taker")
            makers = self._crossing_makers(conn, inst, buying, taker["price"], MAX_MAKERS_PER_MATCH)
        else:
            sale = self._sale(conn, primary_sale_id)
            self._validate_primary_buy(conn, taker["uuid"], sale, taker["remaining"], now)
            if not buying or taker["margin"] or taker["liquidation"] or taker["price"] != sale["price"] \
                    or taker["instrument_id"] != sale["instrument_id"]:
                raise HTTPException(409, "invalid primary taker")
            makers = [conn.execute("SELECT * FROM ex_orders WHERE id=?", (sale["maker_order_id"],)).fetchone()]
        symbol = inst["symbol"]
        borrowed_makers_allowed = bool(inst["margin_enabled"]) and self.margin_active(conn)
        trades: list[dict] = []
        for maker_row in makers:
            if taker["remaining"] == 0:
                break
            if maker_row["borrowed"] and not borrowed_makers_allowed:
                self._cancel(conn, maker_row, "margin_disabled", now)
                continue
            if maker_row["uuid"] == taker["uuid"]:
                self._cancel(conn, maker_row, "self_trade", now)  # self-trade prevention: expire maker
                continue
            maker = dict(maker_row)
            quantity = min(taker["remaining"], maker["remaining"])
            price = maker["price"]
            notional = price * quantity
            buy, sell = (taker, maker) if buying else (maker, taker)
            buy_fee = fee(notional, inst["taker_fee_bps"] if buy is taker else inst["maker_fee_bps"])
            sell_fee = min(notional, fee(notional, inst["taker_fee_bps"] if sell is taker else inst["maker_fee_bps"]))
            liq_fee = fee(notional, self.cfg.liquidation_fee_bps) if taker["liquidation"] and \
                not taker["uuid"].startswith("@") else 0
            if sell is taker:
                liq_fee = min(liq_fee, notional - sell_fee)  # a seller never pays more than the proceeds
            buyer_pays = notional + buy_fee + (liq_fee if buy is taker else 0)
            seller_gets = notional - sell_fee - (liq_fee if sell is taker else 0)
            trade_id = conn.execute(
                "INSERT INTO ex_trades (instrument_id,price,quantity,buy_order_id,sell_order_id,maker_order_id,"
                "taker_side,buyer,seller,buyer_fee,seller_fee,liquidation,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (inst["id"], price, quantity, buy["id"], sell["id"], maker["id"], taker["side"], buy["uuid"],
                 sell["uuid"], buy_fee + (liq_fee if buy is taker else 0),
                 sell_fee + (liq_fee if sell is taker else 0), taker["liquidation"], now),
            ).lastrowid
            j = Journal(conn, "trade", now, order_id=taker_id, trade_id=trade_id, instrument_id=inst["id"])
            buy_remaining = buy["remaining"] - quantity
            keep = reserve_for_buy(buy_remaining, buy["price"], buy["fee_cap_bps"]) if buy_remaining else 0
            release = buy["reserve"] - buyer_pays - keep
            if release < 0:
                raise RuntimeError("buy reservation underflow")
            j.move(buy["uuid"], DIA, release, -(buyer_pays + release))
            j.move(buy["uuid"], symbol, quantity, 0)
            j.move(sell["uuid"], symbol, 0, -quantity)
            j.move(sell["uuid"], DIA, seller_gets, 0)
            j.move(FEES, DIA, buy_fee + sell_fee)
            j.move(INSURANCE, DIA, liq_fee)
            for order, paid, reserve_after in (
                (buy, buyer_pays - notional, keep),
                (sell, notional - seller_gets, sell["reserve"] - quantity),
            ):
                order["remaining"] -= quantity
                order["reserve"] = reserve_after
                order["filled_notional"] += notional
                order["fees_paid"] += paid
                conn.execute(
                    "UPDATE ex_orders SET remaining=?,reserve=?,filled_notional=?,fees_paid=?,status=?,updated_at=? "
                    "WHERE id=?",
                    (order["remaining"], order["reserve"], order["filled_notional"], order["fees_paid"],
                     "open" if order["remaining"] else "filled", max(now, order["updated_at"]), order["id"]),
                )
            _net(j, buy["uuid"], self.cfg)
            _net(j, sell["uuid"], self.cfg)
            j.finish()
            conn.execute("UPDATE ex_instruments SET last_price=?,last_trade_at=? WHERE id=?", (price, now, inst["id"]))
            trades.append({"id": trade_id, "price": price, "quantity": quantity, "createdAt": now})
            if self._circuit_breaker(conn, inst, now):
                break
        return trades

    @staticmethod
    def _trade_window(conn: sqlite3.Connection, inst: dict, now: int) -> tuple[int | None, int | None]:
        row = conn.execute(
            "SELECT MIN(price) AS lo, MAX(price) AS hi FROM ex_trades WHERE instrument_id=? AND created_at>=?",
            (inst["id"], now - inst["cb_window_seconds"]),
        ).fetchone()
        lo, hi = row["lo"], row["hi"]
        reference = inst["mark_price"]
        if reference:
            lo = min(lo, reference) if lo is not None else reference
            hi = max(hi, reference) if hi is not None else reference
        return lo, hi

    @staticmethod
    def _breaker_exceeded(inst: dict, lo: int | None, hi: int | None) -> bool:
        # Range within the window measured against its high: (hi - lo) / hi > cb_move.
        return lo is not None and hi is not None and (hi - lo) * BPS > inst["cb_move_bps"] * hi

    def _circuit_breaker(self, conn: sqlite3.Connection, inst: dict, now: int) -> bool:
        lo, hi = self._trade_window(conn, inst, now)
        if self._breaker_exceeded(inst, lo, hi):
            until = now + inst["cb_cooldown_seconds"]
            conn.execute(
                "UPDATE ex_instruments SET status='halted',halt_reason='circuit_breaker',halted_until=?,updated_at=? "
                "WHERE id=? AND status='active'", (until, now, inst["id"]),
            )
            _risk_event(conn, "circuit_breaker", now, f"range {lo}..{hi} within {inst['cb_window_seconds']}s",
                        symbol=inst["symbol"])
            inst["status"] = "halted"
            return True
        return False

    # ---- lending / margin ----------------------------------------------------------

    def _asset_valid(self, conn: sqlite3.Connection, asset: str) -> None:
        if asset != DIA:
            inst = self._instrument(conn, asset)
            if inst["status"] == "delisted":
                raise HTTPException(409, "instrument is delisted")

    def lending(self, conn: sqlite3.Connection, uuid: str, body: LendingIn) -> dict:
        self._require_enabled()
        if self.cfg.spot_pilot and body.action == "supply":
            raise HTTPException(409, "lending is unavailable in the spot pilot")
        now = int(time.time())
        asset = body.asset
        lender = conn.execute("SELECT supplied FROM ex_lenders WHERE uuid=? AND asset=?", (uuid, asset)).fetchone()
        supplied = lender["supplied"] if lender else 0
        if body.action == "supply":
            self._asset_valid(conn, asset)
            self._require_allowed(uuid)
            self._require_not_banned(conn, uuid)
            if _pool(conn, asset)["written_off"]:
                raise HTTPException(409, "new lending is suspended for this impaired pool")
            if not supplied and conn.execute("SELECT COUNT(*) FROM ex_lenders WHERE asset=? AND supplied>0",
                                             (asset,)).fetchone()[0] >= MAX_LENDERS_PER_POOL:
                raise HTTPException(409, "lender limit reached")
            available = _balance(conn, uuid, asset)[0]
            amount = available if body.amount is None else body.amount
            if amount < 1 or amount > available:
                raise HTTPException(409, "insufficient balance")
            j = Journal(conn, "lend_supply", now, actor="player")
            j.move(uuid, asset, -amount)
            j.move(POOL(asset), asset, amount)
            j.finish()
            _pool_update(conn, asset, supplied=amount)
            supplied += amount
            risk = self._account_risk(conn, uuid)
            if risk.below(self.cfg.initial_margin_bps):
                raise HTTPException(409, "insufficient margin to supply this amount")
        else:
            pool = _pool(conn, asset)
            pool_balance = _balance(conn, POOL(asset), asset)[0]
            assets = pool_balance + pool["borrowed"]
            total = pool["total_supplied"]
            requested = supplied if body.amount is None else body.amount
            if requested < 1 or requested > supplied:
                raise HTTPException(409, "nothing to withdraw")
            liquid_claim = pool_balance * total // assets if assets else 0
            claim = min(requested, liquid_claim)
            payout = claim * assets // total if total else 0
            if claim < 1 or payout < 1:
                raise HTTPException(409, "lending pool liquidity is currently lent out")
            j = Journal(conn, "lend_withdraw", now, actor="player")
            j.move(POOL(asset), asset, -payout)
            j.move(uuid, asset, payout)
            _net(j, uuid, self.cfg)
            j.finish()
            _pool_update(conn, asset, supplied=-claim, written_off=-(claim - payout))
            supplied -= claim
        conn.execute(
            "INSERT INTO ex_lenders (uuid,asset,supplied) VALUES (?,?,?) "
            "ON CONFLICT(uuid,asset) DO UPDATE SET supplied=excluded.supplied", (uuid, asset, supplied),
        )
        return {"asset": asset, "supplied": supplied}

    def repay(self, conn: sqlite3.Connection, uuid: str) -> dict:
        self._require_enabled()
        now = int(time.time())
        j = Journal(conn, "repay", now, actor="player")
        _net(j, uuid, self.cfg)
        j.finish()
        return self.account(conn, uuid)

    def close_position(self, conn: sqlite3.Connection, uuid: str, symbol: str) -> dict:
        """Cancel own orders in ``symbol`` and flatten the net position with an IOC order."""
        self._require_enabled()
        inst = self._instrument(conn, symbol)
        if inst["status"] != "active":
            raise HTTPException(409, f"instrument is {inst['status']}")
        self.cancel_all(conn, uuid, symbol)
        now = int(time.time())
        risk = self._account_risk(conn, uuid)
        if not risk.liabilities:
            raise HTTPException(409, "no margin debt to close")
        pos = risk.positions.get(symbol)
        if not pos or not pos["net"]:
            return {"order": None, "trades": []}
        result = self._internal_order(conn, uuid, inst, "sell" if pos["net"] > 0 else "buy", abs(pos["net"]),
                                      inst["market_slippage_bps"], now, liquidation=False)
        if result is None:
            raise HTTPException(409, "no liquidity to close the position")
        return result

    def _internal_order(self, conn: sqlite3.Connection, account: str, inst: dict, side: str, quantity: int,
                        band_bps: int, now: int, *, liquidation: bool) -> dict | None:
        """Price-protected IOC order around the mark (or best price); remainder cancelled."""
        self._require_secondary(conn, inst, now)
        quantity = min(quantity, MAX_QTY)
        tick = inst["tick_size"]
        reference = inst["mark_price"] or self._best(conn, inst["id"], "sell" if side == "buy" else "buy")
        if not reference:
            return None
        if side == "buy":
            price = min(MAX_PRICE, reference * (BPS + band_bps) // BPS) // tick * tick
            fee_bps = inst["taker_fee_bps"] + (self.cfg.liquidation_fee_bps if liquidation and
                                               not account.startswith("@") else 0)
            cash = _balance(conn, account, DIA)[0]
            unit_cost = reserve_for_buy(1, price, fee_bps)
            quantity = min(quantity, cash // unit_cost) if unit_cost else 0
            while quantity and reserve_for_buy(quantity, price, fee_bps) > cash:
                quantity -= 1
            need = reserve_for_buy(quantity, price, fee_bps)
            asset = DIA
        else:
            price = _ceil_div(reference * (BPS - band_bps), BPS * tick) * tick
            if price > MAX_PRICE:
                return None
            fee_bps = inst["taker_fee_bps"] + (self.cfg.liquidation_fee_bps if liquidation else 0)
            quantity = min(quantity, _balance(conn, account, inst["symbol"])[0])
            need = quantity
            asset = inst["symbol"]
        if quantity <= 0 or price <= 0:
            return None
        order_id = conn.execute(
            "INSERT INTO ex_orders (uuid,instrument_id,client_order_id,side,type,price,quantity,remaining,reserve,"
            "fee_cap_bps,margin,borrowed,liquidation,status,created_at,updated_at) "
            "VALUES (?,?,NULL,?,'market',?,?,?,?,?,0,0,?,'open',?,?)",
            (account, inst["id"], side, price, quantity, quantity, need, fee_bps, int(liquidation), now, now),
        ).lastrowid
        j = Journal(conn, "liquidation_order" if liquidation else "close_order", now, order_id=order_id,
                    instrument_id=inst["id"])
        j.move(account, asset, -need, need)
        j.finish()
        trades = self._match(conn, inst, order_id, now)
        order = conn.execute("SELECT * FROM ex_orders WHERE id=?", (order_id,)).fetchone()
        if order["status"] == "open":
            self._cancel(conn, order, "ioc", now)
            order = conn.execute("SELECT * FROM ex_orders WHERE id=?", (order_id,)).fetchone()
        return {"order": _order_out(order, inst["symbol"]), "trades": trades}

    # ---- risk engine ---------------------------------------------------------------

    def risk_tick(self) -> dict:
        return self.db._tx(lambda conn: self._risk_tick(conn, int(time.time())), immediate=True)

    def _risk_tick(self, conn: sqlite3.Connection, now: int) -> dict:
        summary = {"enabled": self.cfg.enabled, "liquidations": 0, "accountsAtRisk": 0}
        self._reconcile_offerings(conn, now)
        if not self.cfg.enabled:
            return summary  # frozen: no interest, no liquidation, no matching
        conn.execute(
            "UPDATE ex_instruments SET status='active',halt_reason=NULL,halted_until=NULL,updated_at=? "
            "WHERE status='halted' AND halted_until IS NOT NULL AND halted_until<=?", (now, now),
        )
        self._reconcile_bans(conn, now)
        if not self.margin_active(conn):
            self._cancel_borrowed_orders(conn, now)
        instruments = self._instruments(conn)
        self._update_marks(conn, instruments, now)
        self._accrue_interest(conn, instruments, now)
        self._distribute_interest(conn, now)
        uuids = [row["uuid"] for row in conn.execute(
            "SELECT DISTINCT uuid FROM ex_loans WHERE principal>0 OR interest_due>0").fetchall()]
        if not uuids:
            return summary
        by_id = {inst["id"]: symbol for symbol, inst in instruments.items()}
        accounts = _load_accounts(conn, uuids, by_id)
        # Interest settles from idle diamonds without touching reservations.
        needs_net = [u for u, acc in accounts.items() if acc["dia_available"] > 0 or any(
            acc["available"].get(asset, 0) for asset in acc["loans"] if asset != DIA)]
        if needs_net:
            j = Journal(conn, "net", now)
            for uuid in needs_net:
                _net(j, uuid, self.cfg)
            j.finish()
            accounts.update(_load_accounts(conn, needs_net, by_id))
        at_risk = []
        for uuid, account in accounts.items():
            risk = _risk(account, instruments)
            if risk.below(self.cfg.maintenance_margin_bps):
                ratio = risk.worst_equity * BPS // risk.exposure if risk.exposure else -BPS
                at_risk.append((ratio, uuid))
        summary["accountsAtRisk"] = len(at_risk)
        for _, uuid in sorted(at_risk)[:MAX_LIQUIDATIONS_PER_TICK]:
            conn.execute("SAVEPOINT ex_liquidation")
            try:
                if self._liquidate(conn, uuid, now):
                    summary["liquidations"] += 1
                conn.execute("RELEASE ex_liquidation")
            except Exception:
                conn.execute("ROLLBACK TO ex_liquidation")
                conn.execute("RELEASE ex_liquidation")
                log.exception("liquidation of %s failed", uuid)
        return summary

    def _reconcile_bans(self, conn: sqlite3.Connection, now: int) -> None:
        for order in conn.execute(
            "SELECT o.* FROM ex_orders o WHERE o.status='open' AND o.liquidation=0 "
            "AND NOT EXISTS (SELECT 1 FROM ex_offering_legs l WHERE l.maker_order_id=o.id) "
            "AND EXISTS (SELECT 1 FROM bans b WHERE b.uuid=o.uuid) ORDER BY o.id",
        ).fetchall():
            self._cancel(conn, order, "banned", now)

    def _cancel_borrowed_orders(self, conn: sqlite3.Connection, now: int) -> None:
        for order in conn.execute(
            "SELECT * FROM ex_orders WHERE status='open' AND borrowed>0 ORDER BY id",
        ).fetchall():
            self._cancel(conn, order, "margin_disabled", now)

    def reconcile_bans(self) -> None:
        self.db._tx(lambda conn: self._reconcile_bans(conn, int(time.time())), immediate=True)

    def _impact(self, conn: sqlite3.Connection, inst: dict, side: str) -> int | None:
        need = inst["mark_depth"]
        for level in self._book_levels(conn, inst["id"], side, 50):
            need -= level["quantity"]
            if need <= 0:
                return level["price"]
        return None

    def compute_mark(self, conn: sqlite3.Connection, inst: dict, now: int) -> int | None:
        """Median of (fresh last trade, impact bid, impact ask); None if not determinable."""
        bid = self._impact(conn, inst, "buy")
        ask = self._impact(conn, inst, "sell")
        last = inst["last_price"] if inst["last_trade_at"] and \
            now - inst["last_trade_at"] <= self.cfg.mark_stale_seconds else None
        if bid is not None and ask is not None and bid > ask:
            bid, ask = ask, bid
        if bid is not None and ask is not None:
            return sorted((last, bid, ask))[1] if last is not None else (bid + ask) // 2
        if last is not None:
            if bid is not None:
                return max(last, bid)
            if ask is not None:
                return min(last, ask)
            return last
        return None

    def _update_marks(self, conn: sqlite3.Connection, instruments: dict[str, dict], now: int) -> None:
        for inst in instruments.values():
            if inst["status"] == "delisted":
                continue
            mark = self.compute_mark(conn, inst, now)
            if mark is not None:
                conn.execute("UPDATE ex_instruments SET mark_price=?,mark_at=? WHERE id=?", (mark, now, inst["id"]))
                inst["mark_price"], inst["mark_at"] = mark, now

    def _accrue_interest(self, conn: sqlite3.Connection, instruments: dict[str, dict], now: int) -> None:
        loans = conn.execute(
            "SELECT * FROM ex_loans WHERE principal>0 AND accrued_at<=?", (now - INTEREST_INTERVAL_SECONDS,),
        ).fetchall()
        if not loans:
            conn.execute("UPDATE ex_loans SET accrued_at=? WHERE principal=0", (now,))
            return
        j: Journal | None = None
        for loan in loans:
            whole, frac = _interest_delta(loan, now, self.cfg, instruments.get(loan["asset"]))
            conn.execute("UPDATE ex_loans SET interest_frac=?,accrued_at=? WHERE uuid=? AND asset=?",
                         (frac, now, loan["uuid"], loan["asset"]))
            if whole:
                j = j or Journal(conn, "interest_accrual", now)
                j.loan(loan["uuid"], loan["asset"], interest=whole)
        if j is not None:
            j.finish()

    def _distribute_interest(self, conn: sqlite3.Connection, now: int) -> None:
        holdings = conn.execute(
            "SELECT account,available FROM ex_balances WHERE account LIKE '@lendint:%' AND asset=? AND available>0",
            (DIA,),
        ).fetchall()
        for holding in holdings:
            asset = holding["account"].split(":", 1)[1]
            lenders = conn.execute(
                "SELECT uuid,supplied FROM ex_lenders WHERE asset=? AND supplied>0 ORDER BY uuid", (asset,),
            ).fetchall()
            total = sum(row["supplied"] for row in lenders)
            if not total:
                continue
            amount = holding["available"]
            j = Journal(conn, "interest_distribution", now, reference=asset)
            for row in lenders:
                share = amount * row["supplied"] // total
                if share:
                    j.move(holding["account"], DIA, -share)
                    j.move(row["uuid"], DIA, share)
                    _net(j, row["uuid"], self.cfg)
            j.finish()

    def _liquidate(self, conn: sqlite3.Connection, uuid: str, now: int, *, force: bool = False,
                   only: str | None = None, band_bps: int | None = None) -> bool:
        cfg = self.cfg
        band = band_bps or cfg.liquidation_band_bps
        acted = False
        cancelled = self.cancel_all(conn, uuid, None, reason="liquidation")
        acted = acted or cancelled > 0
        last_symbol = None
        stalled = set()
        target = (cfg.initial_margin_bps + cfg.maintenance_margin_bps) // 2
        for _ in range(12):
            instruments = self._instruments(conn)
            risk = self._account_risk(conn, uuid, instruments)
            if risk.liabilities <= 0 and not force:
                break
            if not force and not risk.below(cfg.maintenance_margin_bps):
                break
            candidates = sorted(
                ((abs(p["net"]) * (p["mark"] or 0), s) for s, p in risk.positions.items()
                 if p["net"] and p["mark"] and instruments[s]["status"] in (("active", "halted") if force else ("active",))
                  and s not in stalled and (only is None or s == only)),
                reverse=True,
            )
            if not candidates:
                break
            symbol = candidates[0][1]
            inst = instruments[symbol]
            pos = risk.positions[symbol]
            price = pos["mark"]
            if force:
                quantity = abs(pos["net"])
            elif risk.equity <= 0:
                quantity = abs(pos["net"])
            else:
                reduce_value = risk.exposure - risk.equity * BPS // target
                quantity = max(1, min(abs(pos["net"]), _ceil_div(max(reduce_value, 1), price)))
                lot = inst["lot_size"]
                quantity = min(abs(pos["net"]), _ceil_div(quantity, lot) * lot)
            side = "sell" if pos["net"] > 0 else "buy"
            result = self._internal_order(conn, uuid, inst, side, quantity, band, now, liquidation=True)
            filled = sum(t["quantity"] for t in result["trades"]) if result else 0
            if filled:
                acted = True
                last_symbol = symbol
                stalled.clear()
                _risk_event(conn, "liquidation", now, f"{side} {filled} at band {band}bps", symbol=symbol, uuid=uuid)
                continue
            if side == "buy" and _balance(conn, uuid, DIA)[0] < reserve_for_buy(1, price, inst["taker_fee_bps"]) \
                    and self._cover_short(conn, uuid, inst, risk, now, band):
                acted = True
                last_symbol = symbol
                stalled.clear()
                continue
            _risk_event(conn, "liquidation_stalled", now, f"no liquidity within {band}bps for {side} {quantity}",
                        symbol=symbol, uuid=uuid)
            stalled.add(symbol)
        acted = self._settle_bankruptcy(conn, uuid, now, last_symbol) or acted
        return acted

    def _cover_short(self, conn: sqlite3.Connection, uuid: str, inst: dict, risk: Risk, now: int, band: int) -> bool:
        """Bankrupt short: the account's last diamonds and then the insurance fund buy back the shares."""
        symbol = inst["symbol"]
        if any(p["net"] > 0 for p in risk.positions.values()):
            return False  # other assets must be liquidated first
        loan = conn.execute("SELECT * FROM ex_loans WHERE uuid=? AND asset=?", (uuid, symbol)).fetchone()
        owed = loan["principal"] if loan else 0
        if not owed:
            return False
        j = Journal(conn, "bankruptcy_recovery", now, instrument_id=inst["id"])
        _checkpoint_loan(j, loan, self.cfg)
        cash = _balance(conn, uuid, DIA)[0]
        if cash:
            j.move(uuid, DIA, -cash)
            j.move(INSURANCE, DIA, cash)
        j.finish()
        result = self._internal_order(conn, INSURANCE, inst, "buy", owed, band, now, liquidation=True)
        bought = _balance(conn, INSURANCE, symbol)[0]
        cover = min(bought, owed)
        if cover:
            j = Journal(conn, "insurance_cover", now, instrument_id=inst["id"])
            j.move(INSURANCE, symbol, -cover)
            j.move(POOL(symbol), symbol, cover)
            j.loan(uuid, symbol, principal=-cover)
            _pool_update(conn, symbol, borrowed=-cover)
            j.finish()
            _risk_event(conn, "insurance_cover", now, f"insurance bought back {cover} shares", symbol=symbol, uuid=uuid)
            return True
        if result is None and _balance(conn, INSURANCE, DIA)[0] < reserve_for_buy(1, inst["mark_price"] or 1,
                                                                                  inst["taker_fee_bps"]):
            self._write_off(conn, uuid, symbol, owed, now, symbol)
            return True
        _risk_event(conn, "liquidation_stalled", now, "insurance could not buy shares within the band",
                    symbol=symbol, uuid=uuid)
        return False

    def _settle_bankruptcy(self, conn: sqlite3.Connection, uuid: str, now: int, symbol: str | None) -> bool:
        """No positions left but diamonds still owed: insurance pays, the rest is explicit bad debt."""
        holdings = conn.execute(
            "SELECT 1 FROM ex_balances WHERE account=? AND asset!=? AND available+reserved>0 LIMIT 1", (uuid, DIA),
        ).fetchone()
        short = conn.execute(
            "SELECT 1 FROM ex_loans WHERE uuid=? AND asset!=? AND principal>0 LIMIT 1", (uuid, DIA),
        ).fetchone()
        if holdings or short:
            return False
        j = Journal(conn, "net", now)
        _net(j, uuid, self.cfg)
        j.finish()
        loans = conn.execute(
            "SELECT asset,principal,interest_due FROM ex_loans WHERE uuid=? AND (principal>0 OR interest_due>0)",
            (uuid,),
        ).fetchall()
        if not loans:
            return False
        for loan in loans:
            asset = loan["asset"]
            insurance = _balance(conn, INSURANCE, DIA)[0]
            j = Journal(conn, "insurance_cover", now)
            principal_paid = min(insurance, loan["principal"]) if asset == DIA else 0
            if principal_paid:
                j.move(INSURANCE, DIA, -principal_paid)
                j.move(POOL(DIA), DIA, principal_paid)
                j.loan(uuid, DIA, principal=-principal_paid)
                _pool_update(conn, DIA, borrowed=-principal_paid)
                insurance -= principal_paid
            interest_paid = min(insurance, loan["interest_due"])
            if interest_paid:
                _pay_interest(j, INSURANCE, uuid, asset, interest_paid, self.cfg)
            j.finish()
            principal_left = loan["principal"] - principal_paid if asset == DIA else 0
            interest_left = loan["interest_due"] - interest_paid
            if principal_paid or interest_paid:
                _risk_event(conn, "insurance_cover", now,
                            f"insurance paid {principal_paid} principal and {interest_paid} interest on {asset}",
                            uuid=uuid, symbol=symbol)
            if principal_left or interest_left:
                self._write_off(conn, uuid, asset, principal_left, now, symbol, interest=interest_left)
        return True

    def _write_off(self, conn: sqlite3.Connection, uuid: str, asset: str, principal: int, now: int,
                   symbol: str | None, *, interest: int = 0) -> None:
        j = Journal(conn, "bad_debt", now)
        if principal:
            j.loan(uuid, asset, principal=-principal)
            _pool_update(conn, asset, borrowed=-principal, written_off=principal)
            conn.execute("INSERT INTO ex_bad_debt (uuid,asset,kind,amount,journal_id,created_at) VALUES (?,?,?,?,?,?)",
                         (uuid, asset, "principal", principal, j.id, now))
        if interest:
            j.loan(uuid, asset, interest=-interest)
            conn.execute("INSERT INTO ex_bad_debt (uuid,asset,kind,amount,journal_id,created_at) VALUES (?,?,?,?,?,?)",
                         (uuid, asset, "interest", interest, j.id, now))
        j.finish()
        reason = f"bad debt {principal} principal / {interest} interest on {asset} for {uuid}"
        conn.execute("INSERT OR REPLACE INTO ex_state (key,value) VALUES ('margin_disabled',?)", (reason[:200],))
        if symbol:
            conn.execute(
                "UPDATE ex_instruments SET status='halted',halt_reason='bad_debt',halted_until=NULL,updated_at=? "
                "WHERE symbol=? AND status='active'", (now, symbol),
            )
        _risk_event(conn, "bad_debt", now, reason + "; margin disabled", symbol=symbol, uuid=uuid)
        log.error("EXCHANGE BAD DEBT: %s", reason)

    # ---- reads -----------------------------------------------------------------------

    def instruments(self, conn: sqlite3.Connection) -> list[dict]:
        now = int(time.time())
        result = []
        for inst in self._instruments(conn).values():
            if self.cfg.spot_pilot and not self._pilot_symbol(conn, inst["symbol"]):
                continue
            result.append({**_instrument_out(inst), "ticker": self._ticker(conn, inst, now)})
        return result

    def _ticker(self, conn: sqlite3.Connection, inst: dict, now: int) -> dict:
        day = conn.execute(
            "SELECT MIN(price) AS lo, MAX(price) AS hi, COALESCE(SUM(quantity),0) AS vol, "
            "COALESCE(SUM(price*quantity),0) AS notional, MIN(id) AS first FROM ex_trades "
            "WHERE instrument_id=? AND created_at>=?", (inst["id"], now - 86400),
        ).fetchone()
        open_price = None
        if day["first"]:
            open_price = conn.execute("SELECT price FROM ex_trades WHERE id=?", (day["first"],)).fetchone()["price"]
        last = inst["last_price"]
        return {
            "last": last, "bestBid": self._best(conn, inst["id"], "buy"), "bestAsk": self._best(conn, inst["id"], "sell"),
            "mark": inst["mark_price"], "markFresh": self._mark_fresh(inst, now),
            "open24h": open_price, "high24h": day["hi"], "low24h": day["lo"], "volume24h": day["vol"],
            "notional24h": day["notional"],
            "change24hBps": (last - open_price) * BPS // open_price if open_price and last else None,
        }

    def market(self, conn: sqlite3.Connection, symbol: str, depth: int = 20, trades: int = 50) -> dict:
        inst = self._instrument(conn, symbol)
        if self.cfg.spot_pilot and not self._pilot_symbol(conn, symbol):
            raise HTTPException(404, "instrument not found")
        now = int(time.time())
        primary = self._sale_rows(conn, "l.instrument_id=? AND f.ends_at>?", (inst["id"], now), 1)
        return {
            "serverTime": now, "unitsPerDiamond": UNITS, "exchangeEnabled": self.cfg.enabled,
            "spotPilot": self.cfg.spot_pilot,
            "marginEnabled": self.margin_active(conn),
            "instrument": _instrument_out(inst), "ticker": self._ticker(conn, inst, now),
            "primarySale": self._sale_out(conn, primary[0], now) if primary else None,
            "book": {"bids": self._book_levels(conn, inst["id"], "buy", depth),
                     "asks": self._book_levels(conn, inst["id"], "sell", depth)},
            "trades": self._trades(conn, inst["id"], trades),
        }

    @staticmethod
    def _trades(conn: sqlite3.Connection, instrument_id: int, limit: int) -> list[dict]:
        return [
            {"id": row["id"], "price": row["price"], "quantity": row["quantity"], "takerSide": row["taker_side"],
             "createdAt": row["created_at"]}
            for row in conn.execute(
                "SELECT id,price,quantity,taker_side,created_at FROM ex_trades WHERE instrument_id=? "
                "ORDER BY id DESC LIMIT ?", (instrument_id, limit),
            ).fetchall()
        ]

    CANDLE_SECONDS = {"1m": 60, "5m": 300, "1h": 3600, "1d": 86400}

    def candles(self, conn: sqlite3.Connection, symbol: str, interval: str, limit: int) -> dict:
        inst = self._instrument(conn, symbol)
        if self.cfg.spot_pilot and not self._pilot_symbol(conn, symbol):
            raise HTTPException(404, "instrument not found")
        seconds = self.CANDLE_SECONDS[interval]
        now = int(time.time())
        since = (now // seconds - limit + 1) * seconds
        rows = conn.execute(
            "SELECT created_at/? AS b, MIN(price) AS lo, MAX(price) AS hi, SUM(quantity) AS vol, "
            "MIN(id) AS first, MAX(id) AS last FROM ex_trades WHERE instrument_id=? AND created_at>=? "
            "GROUP BY b ORDER BY b", (seconds, inst["id"], since),
        ).fetchall()
        ids = [r["first"] for r in rows] + [r["last"] for r in rows]
        prices = {}
        for start in range(0, len(ids), 400):
            chunk = ids[start:start + 400]
            prices.update({r["id"]: r["price"] for r in conn.execute(
                f"SELECT id,price FROM ex_trades WHERE id IN ({','.join('?' for _ in chunk)})", chunk).fetchall()})
        return {"symbol": symbol, "interval": interval, "candles": [
            {"t": r["b"] * seconds, "o": prices[r["first"]], "h": r["hi"], "l": r["lo"], "c": prices[r["last"]],
             "v": r["vol"]} for r in rows
        ]}

    def account(self, conn: sqlite3.Connection, uuid: str, symbol: str | None = None) -> dict:
        now = int(time.time())
        instruments = self._instruments(conn)
        by_id = {inst["id"]: s for s, inst in instruments.items()}
        raw = _load_accounts(conn, [uuid], by_id)[uuid]
        risk = _risk(raw, instruments)
        dia_available, dia_reserved = _balance(conn, uuid, DIA)
        holdings = []
        for row in conn.execute(
            "SELECT asset,available,reserved FROM ex_balances WHERE account=? AND asset!=? "
            "AND available+reserved>0 ORDER BY asset", (uuid, DIA),
        ).fetchall():
            holdings.append({"symbol": row["asset"], "available": row["available"], "reserved": row["reserved"]})
        loans = [
            {"asset": row["asset"], "principal": row["principal"], "interestDue": row["interest_due"]}
            for row in conn.execute(
                "SELECT asset,principal,interest_due FROM ex_loans WHERE uuid=? AND (principal>0 OR interest_due>0) "
                "ORDER BY asset", (uuid,),
            ).fetchall()
        ]
        positions = []
        for s, p in risk.positions.items():
            if not p["net"] and not p["borrowed"]:
                continue
            positions.append({
                "symbol": s, "net": p["net"], "held": p["held"], "borrowed": p["borrowed"], "mark": p["mark"],
                "value": p["net"] * (p["mark"] or 0),
                "liquidationPrice": _liquidation_price(risk, s, self.cfg.maintenance_margin_bps),
            })
        lending = [
            {"asset": row["asset"], "supplied": row["supplied"]}
            for row in conn.execute(
                "SELECT asset,supplied FROM ex_lenders WHERE uuid=? AND supplied>0 ORDER BY asset", (uuid,),
            ).fetchall()
        ]
        query = "SELECT * FROM ex_orders WHERE uuid=? AND status='open'"
        params: list = [uuid]
        if symbol:
            query += " AND instrument_id=?"
            params.append(instruments[symbol]["id"] if symbol in instruments else -1)
        orders = [_order_out(row, by_id[row["instrument_id"]]) for row in conn.execute(
            query + " ORDER BY id DESC LIMIT 200", params).fetchall()]
        withdrawable = dia_available
        if risk.liabilities > 0:
            spare = risk.worst_equity - self.cfg.initial_margin_bps * risk.exposure // BPS
            withdrawable = max(0, min(dia_available, spare))
        return {
            "uuid": uuid, "serverTime": now, "unitsPerDiamond": UNITS,
            "allowed": self.cfg.allowed(uuid), "exchangeEnabled": self.cfg.enabled,
            "marginEnabled": self.margin_active(conn),
            "diamonds": {"available": dia_available, "reserved": dia_reserved,
                         "availableDisplay": diamonds(dia_available), "reservedDisplay": diamonds(dia_reserved),
                         "withdrawableDiamonds": withdrawable // UNITS},
            "holdings": holdings, "loans": loans, "positions": positions, "lending": lending,
            "margin": {
                "equity": risk.equity, "equityDisplay": diamonds(risk.equity), "exposure": risk.exposure,
                "liabilities": risk.liabilities,
                "marginLevelBps": risk.worst_equity * BPS // risk.exposure if risk.exposure else None,
                "initialMarginBps": self.cfg.initial_margin_bps,
                "maintenanceMarginBps": self.cfg.maintenance_margin_bps,
                "maxLeverageX100": BPS * 100 // self.cfg.initial_margin_bps,
            },
            "openOrders": orders,
        }

    def history(self, conn: sqlite3.Connection, uuid: str, before: int | None, limit: int) -> dict:
        cursor = before or 2 ** 62
        ids = [row["journal_id"] for row in conn.execute(
            "SELECT journal_id FROM (SELECT journal_id FROM ex_journal_lines WHERE account=? AND journal_id<? "
            "UNION SELECT journal_id FROM ex_loan_lines WHERE uuid=? AND journal_id<?) "
            "ORDER BY journal_id DESC LIMIT ?", (uuid, cursor, uuid, cursor, limit),
        ).fetchall()]
        if not ids:
            return {"entries": [], "nextBefore": None}
        marks = ",".join("?" for _ in ids)
        entries = {row["id"]: {"id": row["id"], "kind": row["kind"], "createdAt": row["created_at"],
                               "orderId": row["order_id"], "tradeId": row["trade_id"],
                               "reference": row["reference"], "lines": [], "loans": []}
                   for row in conn.execute(f"SELECT * FROM ex_journal WHERE id IN ({marks})", ids).fetchall()}
        for row in conn.execute(
            f"SELECT * FROM ex_journal_lines WHERE journal_id IN ({marks}) AND account=?", (*ids, uuid),
        ).fetchall():
            entries[row["journal_id"]]["lines"].append(
                {"asset": row["asset"], "available": row["available_delta"], "reserved": row["reserved_delta"]})
        for row in conn.execute(
            f"SELECT * FROM ex_loan_lines WHERE journal_id IN ({marks}) AND uuid=?", (*ids, uuid),
        ).fetchall():
            entries[row["journal_id"]]["loans"].append(
                {"asset": row["asset"], "principal": row["principal_delta"], "interest": row["interest_delta"]})
        ordered = [entries[i] for i in ids]
        return {"entries": ordered, "nextBefore": ids[-1] if len(ids) == limit else None}

    def order_history(self, conn: sqlite3.Connection, uuid: str, before: int | None, limit: int) -> list[dict]:
        by_id = {row["id"]: row["symbol"] for row in conn.execute("SELECT id,symbol FROM ex_instruments").fetchall()}
        return [_order_out(row, by_id[row["instrument_id"]]) for row in conn.execute(
            "SELECT * FROM ex_orders WHERE uuid=? AND id<? ORDER BY id DESC LIMIT ?",
            (uuid, before or 2 ** 62, limit)).fetchall()]

    # ---- admin -----------------------------------------------------------------------

    def admin_create_instrument(self, body: InstrumentCreateIn) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            if conn.execute("SELECT 1 FROM ex_instruments WHERE symbol=?", (body.symbol,)).fetchone():
                raise HTTPException(409, "instrument already exists")
            params = {PARAM_COLUMNS[k]: (int(v) if isinstance(v, bool) else v)
                      for k, v in body.model_dump(exclude={"symbol", "name", "nameEn", "authorizedShares", "sortOrder"},
                                                  exclude_none=True).items()}
            if self.cfg.spot_pilot:
                if body.marginEnabled:
                    raise HTTPException(409, "company instruments must be unleveraged in the spot pilot")
                params["margin_enabled"] = 0
            self._check_params({**INSTRUMENT_DEFAULTS, **params})
            self._insert_instrument(conn, body.symbol, body.name, body.nameEn, body.authorizedShares,
                                    body.sortOrder or 0, int(time.time()), params=params)
            return _instrument_out(self._instrument(conn, body.symbol))

        return self._admin_tx(write)

    @staticmethod
    def _check_params(values: dict) -> None:
        if values["max_qty"] < values["min_qty"] or values["max_notional"] < values["min_notional"]:
            raise HTTPException(400, "max must be >= min")
        if values["taker_fee_bps"] < values["maker_fee_bps"]:
            raise HTTPException(400, "taker fee must be >= maker fee")

    def admin_update_instrument(self, symbol: str, body: InstrumentParams) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            inst = self._instrument(conn, symbol)
            changes = {PARAM_COLUMNS[k]: (int(v) if isinstance(v, bool) else v)
                       for k, v in body.model_dump(exclude_none=True).items()}
            if not changes:
                return _instrument_out(inst)
            now = int(time.time())
            if self._offering_lock(conn, inst["id"], now) and any(
                value != inst[key] for key, value in changes.items() if key not in ("name", "name_en", "sort_order")
            ):
                raise HTTPException(409, "instrument financial rules are pinned until the common offering end")
            if self.cfg.spot_pilot and changes.get("margin_enabled"):
                raise HTTPException(409, "margin is unavailable in the spot pilot")
            self._reconcile_offerings(conn, now)
            self._check_params({**inst, **changes})
            if "authorized_shares" in changes:
                supply = conn.execute("SELECT total FROM ex_supply WHERE asset=?", (symbol,)).fetchone()
                if supply and supply["total"] > changes["authorized_shares"]:
                    raise HTTPException(409, "authorized shares below issued supply")
            if any(k in changes and changes[k] != inst[k] for k in (
                "maker_fee_bps", "taker_fee_bps", "tick_size", "lot_size", "min_qty", "max_qty",
                "min_notional", "max_notional", "margin_enabled",
            )):
                for order in conn.execute(
                    "SELECT * FROM ex_orders WHERE instrument_id=? AND status='open' ORDER BY id", (inst["id"],),
                ).fetchall():
                    self._cancel(conn, order, "instrument_rules_changed", now)
            sets = ",".join(f"{c}=?" for c in changes)
            conn.execute(f"UPDATE ex_instruments SET {sets},updated_at=? WHERE id=?",
                         (*changes.values(), now, inst["id"]))
            return _instrument_out(self._instrument(conn, symbol))

        return self._admin_tx(write)

    def admin_status(self, symbol: str, action: str, reason: str | None) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            inst = self._instrument(conn, symbol)
            now = int(time.time())
            if action == "delist" and self._offering_lock(conn, inst["id"], now):
                raise HTTPException(409, "instrument cannot be delisted before the common offering end")
            self._reconcile_offerings(conn, now)
            if inst["status"] == "delisted":
                raise HTTPException(409, "instrument is delisted")
            if action == "halt":
                conn.execute("UPDATE ex_instruments SET status='halted',halt_reason=?,halted_until=NULL,updated_at=? "
                             "WHERE id=?", (reason or "admin", now, inst["id"]))
            elif action == "resume":
                conn.execute("UPDATE ex_instruments SET status='active',halt_reason=NULL,halted_until=NULL,"
                             "updated_at=? WHERE id=?", (now, inst["id"]))
            else:  # delist
                if conn.execute("SELECT 1 FROM ex_loans WHERE asset=? AND principal>0 LIMIT 1", (symbol,)).fetchone():
                    raise HTTPException(409, "close all short loans before delisting")
                if conn.execute(
                    "SELECT 1 FROM ex_balances b JOIN ex_loans l ON l.uuid=b.account "
                    "WHERE b.asset=? AND b.available+b.reserved>0 "
                    "AND (l.principal>0 OR l.interest_due>0) LIMIT 1", (symbol,),
                ).fetchone():
                    raise HTTPException(409, "close all margin accounts holding this instrument before delisting")
                for order in conn.execute("SELECT * FROM ex_orders WHERE instrument_id=? AND status='open'",
                                          (inst["id"],)).fetchall():
                    self._cancel(conn, order, "delisted", now)
                conn.execute("UPDATE ex_instruments SET status='delisted',halt_reason=?,halted_until=NULL,"
                             "updated_at=? WHERE id=?", (reason or "delisted", now, inst["id"]))
            _risk_event(conn, f"admin_{action}", now, reason or action, symbol=symbol)
            return _instrument_out(self._instrument(conn, symbol))

        return self._admin_tx(write)

    def admin_custody(self, body: CustodyIn) -> dict:
        return self._admin_tx(self._custody_action(body, "admin"))

    def admin_office_deposit(self, body: OfficeDepositIn) -> dict:
        """Record a physical receipt and credit its owner in a single transaction."""
        uuid, diamonds, reference = body.uuid, body.diamonds, body.reference

        def write(conn: sqlite3.Connection) -> dict:
            now = int(time.time())
            self._require_not_banned(conn, uuid)
            identity = VaultStore.active_identity(conn, body.nickname, now)
            if identity["uuid"] != uuid:
                raise HTTPException(409, "verified nickname does not match uuid")
            receipt = conn.execute(
                "SELECT c.account,c.amount FROM ex_office_deposits o "
                "JOIN ex_custody c ON c.id=o.custody_id WHERE o.reference=?",
                (reference,),
            ).fetchone()
            if receipt is not None:
                if (receipt["account"], receipt["amount"]) != (uuid, diamonds * UNITS):
                    raise HTTPException(409, "reference already used for a different office deposit")
            else:
                # Legacy admin operations do not prove an office receipt and must
                # never be adopted, even if they happen to match both owner and amount.
                if conn.execute(
                    "SELECT 1 FROM vault_operations WHERE reference=? "
                    "UNION ALL SELECT 1 FROM ex_custody WHERE reference=? LIMIT 1", (reference, reference),
                ).fetchone():
                    raise HTTPException(409, "reference already used for a different operation")
                VaultStore.ensure_office_member(conn, uuid, identity["nickname"], now)
                operation = VaultStore._create_operation(
                    conn, uuid, reference, [LineIn(assetId="diamond", quantity=diamonds)], "deposit", "admin",
                )
                custody = self._custody_action(CustodyIn(account=uuid, kind="deposit", diamonds=diamonds,
                                                        reference=reference), "admin")(conn)
                conn.execute(
                    "INSERT INTO ex_office_deposits (reference,operation_id,custody_id) VALUES (?,?,?)",
                    (reference, operation["id"], custody["custodyId"]),
                )
            return {"ok": True, "uuid": uuid, "diamonds": diamonds, "reference": reference,
                    "duplicate": receipt is not None, "availableUnits": _balance(conn, uuid, DIA)[0]}

        return self._admin_tx(write)

    @staticmethod
    def office_requests(conn: sqlite3.Connection, uuid: str) -> list[dict]:
        rows = conn.execute(
            "SELECT o.id,o.status,o.reference,l.quantity FROM vault_operations o "
            "JOIN vault_operation_lines l ON o.id=l.operation_id AND l.asset_id='diamond' "
            "WHERE o.uuid=? AND o.kind='withdrawal' AND o.reference LIKE 'office-%' "
            "ORDER BY (o.status IN ('reserved','ready')) DESC,o.id DESC LIMIT 10", (uuid,),
        )
        return [{"id": row["id"], "status": row["status"], "requestId": row["reference"][7:],
                 "diamonds": row["quantity"]} for row in rows]

    def office_withdraw(self, conn: sqlite3.Connection, uuid: str, body: OfficeWithdrawalIn) -> dict:
        """One authenticated player's funds only. Transfer and physical reservation commit together."""
        self._require_not_banned(conn, uuid)
        reference = "office-" + body.requestId
        previous = conn.execute(
            "SELECT id FROM vault_operations WHERE uuid=? AND reference=?", (uuid, reference),
        ).fetchone()
        if not previous:
            current = self.office_requests(conn, uuid)
            if current and current[0]["status"] in {"reserved", "ready"}:
                raise HTTPException(409, "an office withdrawal is already pending")
        movement = self._custody_action(CustodyIn(account=uuid, kind="withdraw", diamonds=body.diamonds,
                                                 reference=reference), "player")(conn)
        if movement["duplicate"] != bool(previous):
            raise HTTPException(409, "office reference conflict")
        operation = VaultStore._create_operation(
            conn, uuid, reference, [LineIn(assetId="diamond", quantity=body.diamonds)], "withdrawal", "player",
        )
        return {"id": operation["id"], "status": operation["status"],
                "requestId": body.requestId, "diamonds": body.diamonds}

    @staticmethod
    def office_deposit_notice(
        conn: sqlite3.Connection, uuid: str, nickname: str, body: OfficeWithdrawalIn,
    ) -> dict:
        """Queue a server-identified, uncredited deposit claim for office review."""
        existing = conn.execute(
            "SELECT diamonds FROM ex_office_deposit_notices WHERE uuid=? AND request_id=?",
            (uuid, body.requestId),
        ).fetchone()
        if existing is not None:
            if existing["diamonds"] != body.diamonds:
                raise HTTPException(409, "requestId already used for a different amount")
            return {"requestId": body.requestId, "diamonds": body.diamonds, "ok": True}

        now = int(time.time())
        recent = conn.execute(
            "SELECT 1 FROM ex_office_deposit_notices WHERE uuid=? AND created_at>? LIMIT 1",
            (uuid, now - 300),
        ).fetchone()
        if recent is not None:
            raise HTTPException(429, "another deposit notice was submitted within five minutes")
        conn.execute(
            "INSERT INTO ex_office_deposit_notices "
            "(uuid,request_id,nickname,diamonds,created_at) VALUES (?,?,?,?,?)",
            (uuid, body.requestId, nickname, body.diamonds, now),
        )
        return {"requestId": body.requestId, "diamonds": body.diamonds, "ok": True}

    def _custody_action(self, body: CustodyIn, actor: str):
        def write(conn: sqlite3.Connection) -> dict:
            if self._unlinked_custody(conn):
                raise HTTPException(409, "legacy exchange custody must be reconciled with the vault")
            units = body.diamonds * UNITS
            vault_uuid = body.vaultUuid or body.account
            existing = conn.execute(
                "SELECT c.*,v.uuid AS vault_uuid FROM ex_custody c "
                "LEFT JOIN vault_exchange_transfers v ON v.custody_id=c.id "
                "WHERE c.account=? AND c.reference=?",
                (body.account, body.reference),
            ).fetchone()
            if existing:
                if (existing["kind"], existing["asset"], existing["amount"], existing["vault_uuid"]) != (
                    body.kind, DIA, units, vault_uuid
                ):
                    raise HTTPException(409, "reference already used for a different operation")
                return {"custodyId": existing["id"], "duplicate": True}
            now = int(time.time())
            if body.kind == "deposit":
                self._require_not_banned_soft(conn, vault_uuid)
            j = Journal(conn, body.kind, now, actor=actor, reference=body.reference)
            if body.kind == "deposit":
                j.move(body.account, DIA, units)
                if not body.account.startswith("@"):
                    _net(j, body.account, self.cfg)
                j.finish({DIA: units})
            else:
                if _balance(conn, body.account, DIA)[0] < units:
                    raise HTTPException(409, "insufficient available diamonds")
                j.move(body.account, DIA, -units)
                j.finish({DIA: -units})
                if not body.account.startswith("@"):
                    instruments = self._instruments(conn)
                    risk = self._account_risk(conn, body.account, instruments)
                    if risk.liabilities:
                        for symbol, pos in risk.positions.items():
                            if pos["net"]:
                                self._require_credit_market(conn, instruments[symbol], body.account, now)
                    if risk.below(self.cfg.initial_margin_bps):
                        raise HTTPException(409, "withdrawal would breach initial margin")
            cid = conn.execute(
                "INSERT INTO ex_custody (account,kind,asset,amount,reference,journal_id,created_at) "
                "VALUES (?,?,?,?,?,?,?)", (body.account, body.kind, DIA, units, body.reference, j.id, now),
            ).lastrowid
            VaultStore.record_exchange_transfer(
                conn, cid, vault_uuid, -body.diamonds if body.kind == "deposit" else body.diamonds,
            )
            return {"custodyId": cid, "duplicate": False}

        return write

    @staticmethod
    def _require_not_banned_soft(conn: sqlite3.Connection, uuid: str) -> None:
        if conn.execute("SELECT 1 FROM bans WHERE uuid=?", (uuid,)).fetchone():
            raise HTTPException(403, "banned")

    def admin_shares(self, body: SharesIn) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            inst = self._instrument(conn, body.symbol)
            existing = conn.execute("SELECT * FROM ex_custody WHERE account=? AND reference=?",
                                    (body.uuid, body.reference)).fetchone()
            if existing:
                if (existing["kind"], existing["asset"], existing["amount"]) != (body.kind, body.symbol, body.quantity):
                    raise HTTPException(409, "reference already used for a different operation")
                return {"custodyId": existing["id"], "duplicate": True}
            now = int(time.time())
            j = Journal(conn, body.kind, now, actor="admin", reference=body.reference, instrument_id=inst["id"])
            if body.kind == "issue":
                supply = conn.execute("SELECT total FROM ex_supply WHERE asset=?", (body.symbol,)).fetchone()
                if (supply["total"] if supply else 0) + body.quantity > inst["authorized_shares"]:
                    raise HTTPException(409, "issue exceeds authorized shares")
                j.move(body.uuid, body.symbol, body.quantity)
                _net(j, body.uuid, self.cfg)
                j.finish({body.symbol: body.quantity})
            else:
                if _balance(conn, body.uuid, body.symbol)[0] < body.quantity:
                    raise HTTPException(409, "insufficient available shares")
                j.move(body.uuid, body.symbol, -body.quantity)
                j.finish({body.symbol: -body.quantity})
                risk = self._account_risk(conn, body.uuid)
                if risk.below(self.cfg.initial_margin_bps):
                    raise HTTPException(409, "burn would breach initial margin")
            cid = conn.execute(
                "INSERT INTO ex_custody (account,kind,asset,amount,reference,journal_id,created_at) "
                "VALUES (?,?,?,?,?,?,?)", (body.uuid, body.kind, body.symbol, body.quantity, body.reference, j.id, now),
            ).lastrowid
            return {"custodyId": cid, "duplicate": False}

        return self._admin_tx(write)

    def admin_transfer(self, body: TransferIn) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            if body.source == body.target:
                raise HTTPException(400, "source and target must differ")
            existing = conn.execute("SELECT * FROM ex_custody WHERE account=? AND reference=?",
                                    (body.source, body.reference)).fetchone()
            if existing:
                return {"custodyId": existing["id"], "duplicate": True}
            now = int(time.time())
            j = Journal(conn, "transfer", now, actor="admin", reference=body.reference)
            j.move(body.source, DIA, -body.units)
            j.move(body.target, DIA, body.units)
            j.finish()
            cid = conn.execute(
                "INSERT INTO ex_custody (account,kind,asset,amount,reference,journal_id,created_at) "
                "VALUES (?,?,?,?,?,?,?)", (body.source, "transfer", DIA, body.units, body.reference, j.id, now),
            ).lastrowid
            return {"custodyId": cid, "duplicate": False}

        return self._admin_tx(write)

    def admin_margin(self, enabled: bool) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            now = int(time.time())
            if enabled:
                conn.execute("DELETE FROM ex_state WHERE key='margin_disabled'")
            else:
                conn.execute("INSERT OR REPLACE INTO ex_state (key,value) VALUES ('margin_disabled','admin')")
                if self.cfg.enabled:
                    self._cancel_borrowed_orders(conn, now)
            _risk_event(conn, "admin_margin", now, f"margin switch {'on' if enabled else 'off'}")
            return {"marginAutoDisabled": self.margin_auto_disabled(conn), "marginActive": self.margin_active(conn)}

        return self._admin_tx(write)

    def admin_cancel_order(self, order_id: int) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            order = conn.execute("SELECT * FROM ex_orders WHERE id=?", (order_id,)).fetchone()
            if order is None:
                raise HTTPException(404, "order not found")
            if self._managed_order(conn, order_id):
                raise HTTPException(409, "managed primary orders can only be cancelled with their common campaign")
            if order["status"] == "open":
                self._cancel(conn, order, "admin", int(time.time()))
            order = conn.execute("SELECT * FROM ex_orders WHERE id=?", (order_id,)).fetchone()
            symbol = conn.execute("SELECT symbol FROM ex_instruments WHERE id=?", (order["instrument_id"],)).fetchone()
            return _order_out(order, symbol["symbol"])

        return self._admin_tx(write)

    def admin_cancel_all(self, uuid: str) -> dict:
        return self._admin_tx(lambda conn: {"cancelled": self.cancel_all(conn, uuid, None, reason="admin")})

    def admin_liquidate(self, uuid: str, body: ForceLiquidateIn) -> dict:
        def write(conn: sqlite3.Connection) -> dict:
            if body.symbol:
                self._instrument(conn, body.symbol)
            acted = self._liquidate(conn, uuid, int(time.time()), force=True, only=body.symbol, band_bps=body.bandBps)
            return {"acted": acted, "account": self.account(conn, uuid)}

        return self._admin_tx(write)

    def _admin_tx(self, action):
        try:
            return self.db._tx(action, immediate=True)
        except sqlite3.IntegrityError:
            raise HTTPException(409, "exchange constraint conflict") from None

    def admin_dashboard(self) -> dict:
        def read(conn: sqlite3.Connection) -> dict:
            instruments = self._instruments(conn)
            by_id = {inst["id"]: s for s, inst in instruments.items()}
            uuids = [row["uuid"] for row in conn.execute(
                "SELECT DISTINCT uuid FROM ex_loans WHERE principal>0 OR interest_due>0").fetchall()]
            accounts = _load_accounts(conn, uuids, by_id)
            risky = []
            for uuid, account in accounts.items():
                risk = _risk(account, instruments)
                risky.append({"uuid": uuid, "equity": risk.equity, "exposure": risk.exposure,
                              "liabilities": risk.liabilities,
                              "marginLevelBps": risk.worst_equity * BPS // risk.exposure if risk.exposure else None})
            risky.sort(key=lambda r: r["marginLevelBps"] if r["marginLevelBps"] is not None else 10 ** 9)
            return {
                "config": {
                    "enabled": self.cfg.enabled, "marginEnabledEnv": self.cfg.margin_enabled,
                    "allowlist": sorted(self.cfg.allowed_uuids), "publicSpot": self.cfg.public_spot,
                    "initialMarginBps": self.cfg.initial_margin_bps,
                    "maintenanceMarginBps": self.cfg.maintenance_margin_bps,
                    "liquidationFeeBps": self.cfg.liquidation_fee_bps,
                    "liquidationBandBps": self.cfg.liquidation_band_bps,
                    "diaBorrowRateBpsDay": self.cfg.dia_borrow_rate_bps_day,
                },
                "marginAutoDisabled": self.margin_auto_disabled(conn), "marginActive": self.margin_active(conn),
                "instruments": [_instrument_out(i) for i in instruments.values()],
                "systemAccounts": [
                    {"account": r["account"], "asset": r["asset"], "available": r["available"], "reserved": r["reserved"]}
                    for r in conn.execute("SELECT * FROM ex_balances WHERE account LIKE '@%' ORDER BY account,asset")
                ],
                "pools": [dict(r) for r in conn.execute("SELECT * FROM ex_pools ORDER BY asset")],
                "conservation": self.conservation(conn),
                "accounts": risky[:200],
                "riskEvents": [dict(r) for r in conn.execute(
                    "SELECT * FROM ex_risk_events ORDER BY id DESC LIMIT 100")],
                "badDebt": [dict(r) for r in conn.execute("SELECT * FROM ex_bad_debt ORDER BY id DESC LIMIT 100")],
            }

        return self.db._tx(read)

    @staticmethod
    def conservation(conn: sqlite3.Connection) -> dict:
        """Ledger self-check: balances equal supply; pools and loans reconcile."""
        balances = {r["asset"]: r["total"] for r in conn.execute(
            "SELECT asset, SUM(available+reserved) AS total FROM ex_balances GROUP BY asset")}
        supply = {r["asset"]: r["total"] for r in conn.execute("SELECT asset,total FROM ex_supply")}
        problems = []
        for asset in set(balances) | set(supply):
            if balances.get(asset, 0) != supply.get(asset, 0):
                problems.append(f"{asset}: balances {balances.get(asset, 0)} != supply {supply.get(asset, 0)}")
        backed = 0
        mismatch = False
        for r in conn.execute(
            "SELECT c.kind,c.amount,v.diamond_delta FROM ex_custody c "
            "LEFT JOIN vault_exchange_transfers v ON v.custody_id=c.id WHERE c.kind IN ('deposit','withdraw')"
        ):
            expected_delta = -r["amount"] if r["kind"] == "deposit" else r["amount"]
            if r["diamond_delta"] is None or r["diamond_delta"] * UNITS != expected_delta:
                mismatch = True
            backed -= (r["diamond_delta"] or 0) * UNITS
        if mismatch or backed != supply.get(DIA, 0):
            problems.append("exchange diamond supply does not reconcile with vault transfers")
        loans = {r["asset"]: r["p"] for r in conn.execute(
            "SELECT asset, SUM(principal) AS p FROM ex_loans GROUP BY asset")}
        for pool in conn.execute("SELECT * FROM ex_pools").fetchall():
            asset = pool["asset"]
            held = conn.execute("SELECT available+reserved AS t FROM ex_balances WHERE account=? AND asset=?",
                                (POOL(asset), asset)).fetchone()
            held = held["t"] if held else 0
            if loans.get(asset, 0) != pool["borrowed"]:
                problems.append(f"{asset}: loans {loans.get(asset, 0)} != pool borrowed {pool['borrowed']}")
            if held + pool["borrowed"] + pool["written_off"] != pool["total_supplied"]:
                problems.append(f"{asset}: pool assets do not reconcile with supplied claims")
        supplied = {r["asset"]: r["s"] for r in conn.execute(
            "SELECT asset, SUM(supplied) AS s FROM ex_lenders GROUP BY asset")}
        for pool in conn.execute("SELECT asset,total_supplied FROM ex_pools").fetchall():
            if supplied.get(pool["asset"], 0) != pool["total_supplied"]:
                problems.append(f"{pool['asset']}: lender claims != pool total")
        negative = conn.execute("SELECT COUNT(*) FROM ex_balances WHERE available<0 OR reserved<0").fetchone()[0]
        if negative:
            problems.append("negative balances present")
        reserved = conn.execute(
            "SELECT o.uuid, CASE WHEN o.side='buy' THEN 'DIA' ELSE i.symbol END AS asset, SUM(o.reserve) AS r "
            "FROM ex_orders o JOIN ex_instruments i ON i.id=o.instrument_id WHERE o.status='open' GROUP BY 1,2",
        ).fetchall()
        expected = {(r["uuid"], r["asset"]): r["r"] for r in reserved}
        actual = {(r["account"], r["asset"]): r["reserved"] for r in conn.execute(
            "SELECT account,asset,reserved FROM ex_balances WHERE reserved>0")}
        if expected != {k: v for k, v in actual.items() if v}:
            problems.append("reserved balances do not match open order reservations")
        return {"ok": not problems, "problems": problems, "supply": supply}
