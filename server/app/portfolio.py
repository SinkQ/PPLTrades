"""Private, manually recorded holdings, valued in diamonds (not a trading API)."""

from __future__ import annotations

import re
import sqlite3
import unicodedata
from decimal import Decimal, InvalidOperation, localcontext
from typing import Any

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator

from .db import Database

ASSET_ID_RE = re.compile(r"[a-z0-9][a-z0-9_-]{0,63}")
MARKET_KEY_RE = re.compile(r"[a-z0-9_./-]{1,64}(?:@[a-z0-9_./:=,-]{1,160})?")
DECIMAL_RE = re.compile(r"[0-9]{1,12}(?:\.[0-9]{1,8})?")
MAX_ASSETS = 500
MAX_POSITIONS = 100
# Input coefficients have at most 20 digits. Market quotes come from finite
# numeric statistics (via str, not Decimal(float)); even float extremes plus
# 100 products fit exactly, including widely separated decimal exponents.
CALCULATION_PRECISION = 1024


def decimal_string(value: Decimal) -> str:
    """Canonical plain decimal, without exponent, insignificant zeros or -0."""
    if value == 0:
        return "0"
    text = format(value, "f")
    return text.rstrip("0").rstrip(".") if "." in text else text


def input_decimal(value: str) -> str:
    if len(value) > 21 or not DECIMAL_RE.fullmatch(value):
        raise ValueError("expected a nonnegative decimal with at most 12 integer and 8 fraction digits")
    return decimal_string(Decimal(value))


def validate_asset_id(value: str) -> str:
    if not ASSET_ID_RE.fullmatch(value):
        raise HTTPException(400, "invalid asset id")
    return value


class PositionIn(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    quantity: str = Field(min_length=1, max_length=21)

    @field_validator("quantity")
    @classmethod
    def _quantity(cls, value: str) -> str:
        return input_decimal(value)


class AssetIn(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    name: str = Field(min_length=1, max_length=120)
    nameEn: str | None = Field(default=None, min_length=1, max_length=120)
    kind: str = Field(min_length=1, max_length=64)
    marketKey: str | None = Field(default=None, min_length=1, max_length=230)
    priceDiamonds: str | None = Field(default=None, min_length=1, max_length=21)
    active: bool = True

    @field_validator("name", "nameEn")
    @classmethod
    def _name(cls, value: str | None) -> str | None:
        if value is None:
            return None
        value = unicodedata.normalize("NFC", value).strip()
        if not value or any(unicodedata.category(c) in {"Cc", "Cs", "Zl", "Zp"} for c in value):
            raise ValueError("expected a nonempty single-line name without control characters")
        return value

    @field_validator("kind")
    @classmethod
    def _kind(cls, value: str) -> str:
        if not ASSET_ID_RE.fullmatch(value):
            raise ValueError("invalid kind slug")
        return value

    @field_validator("marketKey")
    @classmethod
    def _market_key(cls, value: str | None) -> str | None:
        if value is not None and not MARKET_KEY_RE.fullmatch(value):
            raise ValueError("invalid market key")
        return value

    @field_validator("priceDiamonds")
    @classmethod
    def _price(cls, value: str | None) -> str | None:
        return input_decimal(value) if value is not None else None


def _asset(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "id": row["id"], "name": row["name"], "nameEn": row["name_en"],
        "kind": row["kind"], "marketKey": row["market_key"],
        "active": bool(row["active"]), "priceDiamonds": row["price_diamonds"],
    }


def _market_price(items: dict, key: str | None) -> Decimal | None:
    """A missing/malformed quote only leaves this particular asset unpriced."""
    if key is None:
        return None
    windows = items.get(key)
    week = windows.get("week") if isinstance(windows, dict) else None
    value = week.get("median") if isinstance(week, dict) else None
    if type(value) not in {int, float}:
        return None
    text = str(value)
    if len(text) > 64:
        return None
    try:
        quote = Decimal(text)
    except InvalidOperation:
        return None
    if not quote.is_finite() or quote < 0:
        return None
    # Bound rendering/arithmetic even if future statistics stop using floats.
    if quote != 0 and not -324 <= quote.adjusted() <= 308:
        return None
    return quote


def value_portfolio(snapshot: dict, items: dict) -> dict:
    prices: dict[str, Decimal | None] = {}
    assets = []
    for configured in snapshot["assets"]:
        asset = dict(configured)
        if asset["id"] == "diamond":
            price, source = Decimal(1), "base"
        else:
            price = _market_price(items, asset["marketKey"])
            source = "market" if price is not None else None
            if price is None and asset["priceDiamonds"] is not None:
                price, source = Decimal(asset["priceDiamonds"]), "manual"
        prices[asset["id"]] = price
        asset["priceDiamonds"] = decimal_string(price) if price is not None else None
        asset["priceSource"] = source
        assets.append(asset)

    positions = []
    unpriced = 0
    with localcontext() as context:
        context.prec = CALCULATION_PRECISION
        total = Decimal(0)
        for position in snapshot["positions"]:
            quantity = Decimal(position["quantity"])
            price = prices[position["assetId"]]
            value = quantity * price if price is not None else None
            if value is None:
                unpriced += 1
            else:
                total += value
            positions.append({
                "assetId": position["assetId"], "quantity": decimal_string(quantity),
                "valueDiamonds": decimal_string(value) if value is not None else None,
            })
    return {
        "unit": "diamond", "assets": assets, "positions": positions,
        "summary": {"totalDiamonds": decimal_string(total), "unpricedCount": unpriced},
    }


class PortfolioStore:
    def __init__(self, db: Database) -> None:
        self.db = db

    @staticmethod
    def snapshot(conn: sqlite3.Connection, uuid: str) -> dict:
        assets = conn.execute(
            "SELECT a.* FROM portfolio_assets a WHERE a.active=1 OR EXISTS "
            "(SELECT 1 FROM portfolio_positions p WHERE p.uuid=? AND p.asset_id=a.id) ORDER BY a.id",
            (uuid,),
        ).fetchall()
        positions = conn.execute(
            "SELECT asset_id,quantity FROM portfolio_positions WHERE uuid=? ORDER BY asset_id", (uuid,),
        ).fetchall()
        return {
            "assets": [_asset(row) for row in assets],
            "positions": [{"assetId": row["asset_id"], "quantity": row["quantity"]} for row in positions],
        }

    @staticmethod
    def put_position(conn: sqlite3.Connection, uuid: str, asset_id: str, quantity: str) -> dict:
        """Called only inside SiteLoginStore.with_session's authenticated transaction."""
        asset = conn.execute("SELECT active FROM portfolio_assets WHERE id=?", (asset_id,)).fetchone()
        if asset is None:
            raise HTTPException(404, "asset not found")
        previous = conn.execute(
            "SELECT quantity FROM portfolio_positions WHERE uuid=? AND asset_id=?", (uuid, asset_id),
        ).fetchone()
        amount = Decimal(quantity)
        if amount == 0:
            conn.execute("DELETE FROM portfolio_positions WHERE uuid=? AND asset_id=?", (uuid, asset_id))
            return {"ok": True}
        if not asset["active"] and (previous is None or amount > Decimal(previous["quantity"])):
            raise HTTPException(409, "asset is archived")
        if previous is None and conn.execute(
            "SELECT COUNT(*) FROM portfolio_positions WHERE uuid=?", (uuid,),
        ).fetchone()[0] >= MAX_POSITIONS:
            raise HTTPException(409, "position limit reached")
        conn.execute(
            "INSERT INTO portfolio_positions (uuid,asset_id,quantity) VALUES (?,?,?) "
            "ON CONFLICT(uuid,asset_id) DO UPDATE SET quantity=excluded.quantity",
            (uuid, asset_id, quantity),
        )
        return {"ok": True}

    def list_assets(self) -> list[dict]:
        return self.db._tx(lambda conn: [
            _asset(row) for row in conn.execute("SELECT * FROM portfolio_assets ORDER BY id").fetchall()
        ])

    def put_asset(self, asset_id: str, body: AssetIn) -> dict:
        if asset_id == "diamond":
            raise HTTPException(409, "diamond is a locked base asset")

        def run(conn: sqlite3.Connection) -> dict:
            exists = conn.execute("SELECT 1 FROM portfolio_assets WHERE id=?", (asset_id,)).fetchone()
            if exists is None and conn.execute(
                "SELECT COUNT(*) FROM portfolio_assets",
            ).fetchone()[0] >= MAX_ASSETS:
                raise HTTPException(409, "asset limit reached")
            conn.execute(
                "INSERT INTO portfolio_assets (id,name,name_en,kind,market_key,price_diamonds,active) "
                "VALUES (?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
                "name=excluded.name,name_en=excluded.name_en,kind=excluded.kind,"
                "market_key=excluded.market_key,price_diamonds=excluded.price_diamonds,active=excluded.active",
                (asset_id, body.name, body.nameEn, body.kind, body.marketKey, body.priceDiamonds, int(body.active)),
            )
            return {"ok": True}

        return self.db._tx(run, immediate=True)
