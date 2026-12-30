"""Loopback-only derivatives simulator. Credits never touch vault or spot ledgers."""

from collections import OrderedDict, deque
from dataclasses import dataclass, field
from math import sin
from random import Random
from secrets import token_urlsafe
from threading import Lock
from typing import Annotated, Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator

MAX_PRICE = 1_000_000
Price = Annotated[int, Field(strict=True, ge=1, le=MAX_PRICE)]
Side = Literal["long", "short"]
HISTORY_LENGTH = 96
DEFAULT_MARK = 100


@dataclass(frozen=True, slots=True)
class Candle:
    open: int
    high: int
    low: int
    close: int
    volume: int

    def payload(self) -> dict[str, int]:
        return {"open": self.open, "high": self.high, "low": self.low, "close": self.close, "volume": self.volume}


def demo_candles() -> deque[Candle]:
    """Reproducible, coherent OHLC history; pre-session wicks do not execute orders."""
    rng = Random(144)
    history: deque[Candle] = deque(maxlen=HISTORY_LENGTH)
    previous = 91
    momentum = 0.0
    for i in range(HISTORY_LENGTH):
        momentum = momentum * 0.67 + rng.uniform(-2.5, 2.5)
        close = round(91 + i * 0.10 + sin(i / 5.4) * 7 + sin(i / 2.6) * 2 + momentum)
        if i == HISTORY_LENGTH - 1:
            close = DEFAULT_MARK
        high = max(previous, close) + rng.randrange(1, 5)
        low = min(previous, close) - rng.randrange(1, 5)
        volume = rng.randrange(40, 350) + abs(close - previous) * 52
        history.append(Candle(previous, high, low, close, volume))
        previous = close
    return history


class Action(BaseModel):
    model_config = ConfigDict(extra="forbid")
    action: Literal["open", "close", "cancel", "tick", "reset"]
    side: Side | None = None
    quantity: Annotated[int, Field(strict=True, ge=1, le=1000)] | None = None
    leverage: Annotated[int, Field(strict=True)] | None = None
    limitPrice: Price | None = None
    stopLoss: Price | None = None
    takeProfit: Price | None = None
    price: Price | None = None
    orderId: Annotated[int, Field(strict=True, ge=1)] | None = None

    @field_validator("leverage")
    @classmethod
    def supported_leverage(cls, value: int | None) -> int | None:
        if value is not None and value not in (1, 2, 3, 5):
            raise ValueError("Leverage must be 1, 2, 3 or 5")
        return value


@dataclass
class Position:
    side: Side
    quantity: int
    leverage: int
    entry: int
    margin: int
    stop: int | None
    target: int | None

    def pnl(self, mark: int) -> int:
        return (mark - self.entry) * self.quantity * (1 if self.side == "long" else -1)

    def liquidation_price(self) -> int | None:
        distance = (self.margin + self.quantity - 1) // self.quantity
        price = self.entry - distance if self.side == "long" else self.entry + distance
        return price if 1 <= price <= MAX_PRICE else None


@dataclass
class Demo:
    mark: int = DEFAULT_MARK
    balance: int = 10_000
    position: Position | None = None
    pending: dict | None = None
    candles: deque[Candle] = field(default_factory=demo_candles)
    events: deque[dict] = field(default_factory=lambda: deque(maxlen=32))
    next_id: int = 1
    ticks: int = 0

    def market_snapshot(self) -> dict:
        # The book illustrates depth only: the simulator never routes orders into it.
        rng = Random((self.mark << 32) + self.ticks)

        def levels(direction: int) -> list[dict[str, int]]:
            return [
                {"price": price, "quantity": rng.randrange(24, 320) + step * 19}
                for step in range(1, 9)
                if 1 <= (price := self.mark + direction * step) <= MAX_PRICE
            ]

        history = list(self.candles)
        return {
            # Keep the older representation available to local clients built before OHLC.
            "prices": [c.close for c in history],
            "candles": [c.payload() for c in history],
            "depth": {"bids": levels(-1), "asks": levels(1)},
            "tape": [
                {"price": c.close, "quantity": c.volume, "side": "buy" if c.close >= c.open else "sell"}
                for c in reversed(history[-12:])
            ],
        }

    def snapshot(self) -> dict:
        p = self.position
        locked = self.pending["margin"] if self.pending else 0
        equity = self.balance + locked + (max(0, p.margin + p.pnl(self.mark)) if p else 0)
        return {"mark": self.mark, "ticks": self.ticks, "balance": self.balance, "equity": equity, **self.market_snapshot(),
                "orders": [dict(self.pending)] if self.pending else [], "events": [dict(e) for e in self.events],
                "position": None if not p else {
                    "side": p.side, "quantity": p.quantity, "leverage": p.leverage, "entry": p.entry,
                    "margin": p.margin, "pnl": p.pnl(self.mark), "liquidation": p.liquidation_price(),
                    "stopLoss": p.stop, "takeProfit": p.target,
                }}

    def finish(self, kind: str) -> None:
        p = self.position
        assert p is not None
        pnl = max(-p.margin, p.pnl(self.mark))  # isolated margin: no negative wallet
        self.balance += p.margin + pnl
        self.events.appendleft({"kind": kind, "side": p.side, "quantity": p.quantity, "price": self.mark, "pnl": pnl})
        self.position = None

    def fill(self, order: dict) -> None:
        margin = self.margin_at(order["quantity"], self.mark, order["leverage"])
        available = self.balance + order["margin"]
        if margin > available:
            self.balance = available
            self.events.appendleft({"kind": "rejected", "side": order["side"], "quantity": order["quantity"],
                                    "price": self.mark, "pnl": 0})
            return
        self.balance = available - margin
        self.position = Position(order["side"], order["quantity"], order["leverage"], self.mark, margin,
                                 order["stopLoss"], order["takeProfit"])
        self.events.appendleft({"kind": "opened", "side": order["side"], "quantity": order["quantity"],
                                "price": self.mark, "pnl": 0})

    @staticmethod
    def margin_at(qty: int, price: int, leverage: int) -> int:
        return (qty * price + leverage - 1) // leverage

    def tick(self, price: int) -> None:
        previous = self.mark
        self.ticks += 1
        rng = Random((price << 32) + self.ticks)
        # A manual tick sets one new observed close; don't invent a wick beyond that move.
        volume = rng.randrange(40, 350) + min(abs(price - previous), 20) * 52
        self.candles.append(Candle(previous, max(previous, price), min(previous, price), price, volume))
        self.mark = price
        if self.pending:
            o = self.pending
            executable = price <= o["limitPrice"] if o["side"] == "long" else price >= o["limitPrice"]
            if executable:
                self.pending = None
                self.fill(o)
        if (p := self.position) is not None:
            if p.pnl(price) <= -p.margin:
                self.finish("liquidated")
            elif p.stop is not None and (price <= p.stop if p.side == "long" else price >= p.stop):
                self.finish("stop_loss")
            elif p.target is not None and (price >= p.target if p.side == "long" else price <= p.target):
                self.finish("take_profit")

    def apply(self, body: Action) -> None:
        fields = {
            "open": {"side", "quantity", "leverage", "limitPrice", "stopLoss", "takeProfit"},
            "close": set(), "cancel": {"orderId"}, "tick": {"price"}, "reset": set(),
        }
        if body.model_fields_set - fields[body.action] - {"action"}:
            raise HTTPException(422, "Unexpected action fields")
        if body.action == "reset":
            self.__dict__.update(Demo(next_id=self.next_id).__dict__)
        elif body.action == "tick":
            if body.price is None:
                raise HTTPException(422, "Price required")
            self.tick(body.price)
        elif body.action == "close":
            if not self.position:
                raise HTTPException(409, "No open position")
            self.finish("closed")
        elif body.action == "cancel":
            if body.orderId is None:
                raise HTTPException(422, "Order ID required")
            if not self.pending or self.pending["id"] != body.orderId:
                raise HTTPException(404, "Order not found")
            order = self.pending
            self.balance += order["margin"]
            self.pending = None
            self.events.appendleft({"kind": "cancelled", "side": order["side"], "quantity": order["quantity"],
                                    "price": order["limitPrice"], "pnl": 0})
        else:
            if not (body.side and body.quantity and body.leverage):
                raise HTTPException(422, "Side, quantity and leverage required")
            if self.position or self.pending:
                raise HTTPException(409, "Close the position or cancel the order first")
            long = body.side == "long"
            limit = body.limitPrice
            pending = limit is not None and (limit < self.mark if long else limit > self.mark)
            entry = limit if pending else self.mark
            if (body.stopLoss is not None and not (body.stopLoss < entry if long else body.stopLoss > entry)
                    or body.takeProfit is not None and not (body.takeProfit > entry if long else body.takeProfit < entry)):
                raise HTTPException(422, "Stop loss and take profit must be on opposite sides of entry")
            margin = self.margin_at(body.quantity, entry, body.leverage)
            if margin > self.balance:
                raise HTTPException(409, "Insufficient demo credits")
            order = {"id": self.next_id, "side": body.side, "quantity": body.quantity, "leverage": body.leverage,
                     "limitPrice": limit, "margin": margin if pending else 0, "status": "pending",
                     "stopLoss": body.stopLoss, "takeProfit": body.takeProfit}
            self.next_id += 1
            if pending:
                self.balance -= margin
                self.pending = order
            else:
                self.fill(order)


class PaperStore:
    """Bounded process-local sessions; no data survive restart."""

    def __init__(self) -> None:
        self.lock = Lock()
        self.sessions: OrderedDict[str, Demo] = OrderedDict()
        self.symbol_sessions: OrderedDict[tuple[str, str], Demo] = OrderedDict()

    def snapshot(
        self, token: str | None, body: Action | None = None, *,
        symbol: str | None = None, mark: int | None = None,
    ) -> tuple[str, dict]:
        with self.lock:
            if symbol is not None and (
                type(mark) is not int or not 1 <= mark <= MAX_PRICE
            ):
                raise HTTPException(409, "Symbol has no supported last trade price")
            if token not in self.sessions:
                if body is not None:
                    raise HTTPException(409, "Open the simulator before trading")
                token = token_urlsafe(24)
                self.sessions[token] = Demo()
                if len(self.sessions) > 128:
                    expired, _ = self.sessions.popitem(last=False)
                    for key in [key for key in self.symbol_sessions if key[0] == expired]:
                        del self.symbol_sessions[key]
            assert token is not None
            self.sessions.move_to_end(token)
            if symbol is None:
                demo = self.sessions[token]
                if body:
                    demo.apply(body)
            else:
                if body is not None and body.action == "tick":
                    raise HTTPException(422, "Client ticks are not allowed for symbol paper")
                key = (token, symbol)
                demo = self.symbol_sessions.get(key)
                if demo is None:
                    demo = self.symbol_sessions[key] = Demo(balance=64_000)
                else:
                    self.symbol_sessions.move_to_end(key)
                if body is not None and body.action == "reset":
                    demo.apply(body)
                    demo.balance = 64_000
                    if demo.mark != mark:
                        demo.tick(mark)
                else:
                    if demo.mark != mark:
                        demo.tick(mark)
                    if body:
                        demo.apply(body)
            return token, demo.snapshot()
