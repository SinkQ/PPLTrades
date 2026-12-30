"""Aggregated price statistics. Pure functions over report rows."""

from __future__ import annotations

import json
import re
import statistics
from collections import defaultdict
from dataclasses import dataclass
from functools import lru_cache
from typing import Iterable, NamedTuple

MAX_UPDATE_ROWS = 50_000
MAX_UPDATE_POINTS = 2_000
MAX_UPDATE_WORK = 1_000_000


class HistoryLimit(ValueError):
    """An exact event series exceeded its resource budget; do not return a partial series."""


WINDOWS: dict[str, int] = {"hour": 3600, "day": 86400, "week": 604800}

# Валюта сервера: в бочках-магазинах это оплата покупателей, а не товар — в статистику не идёт.
CURRENCY_ITEMS = frozenset({"diamond", "diamond_block"})
NICK_RE = re.compile(r"[A-Za-z0-9_]{3,16}")


def seller_from_signs(signs: Iterable[Iterable[str]]) -> str | None:
    """The LAST sign line that is entirely a Minecraft username."""
    found = None
    for sign in signs:
        for line in sign:
            text = str(line).strip()
            if NICK_RE.fullmatch(text):
                found = text
    return found


@lru_cache(maxsize=65536)
def seller_of(signs_json: str) -> str | None:
    try:
        signs = json.loads(signs_json)
    except (TypeError, ValueError):
        return None
    if not isinstance(signs, list):
        return None
    return seller_from_signs(s for s in signs if isinstance(s, list))


class PriceRow(NamedTuple):
    ts: int
    uuid: str
    dimension: str
    x: int
    y: int
    z: int
    item: str
    price: float | None
    state: str = ""  # sign texts (signs_json): changes when the price or the owner changes
    sample: bool = True  # close observations affect current state, not independent price witnesses
    terms_price: float | None = None  # resolved terms can change without a sign edit (e.g. "slot")
    generation: int = 0


def _state(row: PriceRow) -> tuple[str, str, float | None, int]:
    return row.item, row.state, row.terms_price, row.generation


def current_state(rows: Iterable[PriceRow]) -> list[PriceRow]:
    """Keep only observations of each barrel's CURRENT state.

    A barrel can get a new owner who sells something else, or the owner can change the price.
    Both change what the barrel holds and/or its sign, so the barrel's state is defined by its latest
    observation (item key + sign text); older observations of a different state are dropped.
    Rows must include unparsed observations (price None) so that an unreadable new sign also
    supersedes the old listing.
    """
    current: dict[tuple, tuple[str, str, float | None, int]] = {}
    ended: set[tuple] = set()
    kept = []
    for row in reversed(sorted(rows, key=lambda r: r.ts)):
        place = row.dimension, row.x, row.y, row.z
        if place in ended:
            continue
        state = _state(row)
        if current.setdefault(place, state) == state:
            kept.append(row)
        else:
            ended.add(place)  # a return to the same sign is a new offer generation
    return kept[::-1]


@dataclass
class _Listing:
    item: str
    price: float
    reporters: set[str]
    last_ts: int
    seller: str | None


def round_sig(value: float, digits: int = 6) -> float:
    return float(f"{value:.{digits}g}")


def _listings(rows: list[PriceRow]) -> list[_Listing]:
    # Latest price per (listing, reporter); rows are processed in ts order.
    latest: dict[tuple, dict[str, tuple[int, float]]] = defaultdict(dict)
    states = {}
    for row in sorted(rows, key=lambda r: r.ts):
        if not row.sample:
            continue
        key = (row.dimension, row.x, row.y, row.z, row.item)
        states[key] = row.state
        latest[key][row.uuid] = (row.ts, row.price)  # type: ignore[assignment]
    result = []
    for key, per_reporter in latest.items():
        prices = [price for _, price in per_reporter.values()]
        result.append(
            _Listing(
                item=key[4],
                price=statistics.median(prices),
                reporters=set(per_reporter),
                last_ts=max(ts for ts, _ in per_reporter.values()),
                seller=seller_of(states[key]),
            )
        )
    return result


def _apply_solo_cap(listings: list[_Listing], max_solo: int) -> list[_Listing]:
    kept: list[_Listing] = []
    solo: dict[tuple[str, str], list[_Listing]] = defaultdict(list)
    for listing in listings:
        if len(listing.reporters) == 1:
            solo[(listing.item, next(iter(listing.reporters)))].append(listing)
        else:
            kept.append(listing)
    for group in solo.values():
        group.sort(key=lambda lst: lst.last_ts, reverse=True)
        kept.extend(group[:max_solo])
    return kept


def _price_votes(listings: list[_Listing]) -> list[float]:
    """One typical price per seller. Collapse groups seen solely by the same account."""
    sellers: dict[str | int, list[_Listing]] = defaultdict(list)
    for index, lot in enumerate(listings):
        sellers[lot.seller.casefold() if lot.seller else index].append(lot)
    votes = []
    solo: dict[str, list[float]] = defaultdict(list)
    for group in sellers.values():
        price = statistics.median(lot.price for lot in group)
        witnesses = {uuid for lot in group for uuid in lot.reporters}
        if len(witnesses) == 1:
            solo[next(iter(witnesses))].append(price)
        else:
            votes.append(price)
    votes.extend(statistics.median(prices) for prices in solo.values())
    return votes


def _summarize(listings: list[_Listing], outlier_factor: float, *, include_sources: bool = False) -> dict | None:
    if not listings:
        return None
    votes = _price_votes(listings)
    # Two independent prices cannot establish which side is the outlier.
    # Repeating one of them must not turn a two-way split into a majority.
    if len(listings) >= 3 and len(votes) != 2:
        m = statistics.median(votes)
        kept = [lot for lot in listings if m / outlier_factor <= lot.price <= m * outlier_factor]
        if not kept:
            return None
        if len(kept) != len(listings):
            votes = _price_votes(kept)
            listings = kept
    # Counts, arithmetic mean and minimum still describe the surviving physical lots.
    samples = [lot.price for lot in listings]
    return {
        "min": round_sig(min(samples)),
        "avg": round_sig(statistics.fmean(samples)),
        "median": round_sig(statistics.median(votes)),
        "n": len(samples),
        **({"sources": len(votes)} if include_sources else {}),
    }


def window_stats(
    rows: list[PriceRow],
    *,
    min_reporters: int,
    max_solo: int,
    outlier_factor: float,
    include_sources: bool = False,
) -> dict[str, dict]:
    listings = [lst for lst in _listings(rows) if len(lst.reporters) >= min_reporters]
    listings = _apply_solo_cap(listings, max_solo)
    by_item: dict[str, list[_Listing]] = defaultdict(list)
    for listing in listings:
        by_item[listing.item].append(listing)
    out = {}
    for item, samples in by_item.items():
        summary = _summarize(samples, outlier_factor, include_sources=include_sources)
        if summary is not None:
            out[item] = summary
    return out


# range -> (span, step, lookback) in seconds. A point at time t summarizes listings observed in (t - lookback, t]:
# barrels are seen irregularly, so a rolling window gives a much smoother and more honest chart than
# independent buckets.
HISTORY_RANGES: dict[str, tuple[int, int, int]] = {
    "day": (86400, 3600, 6 * 3600),
    "week": (604800, 6 * 3600, 86400),
    "month": (30 * 86400, 86400, 3 * 86400),
}


def history(
    rows: list[PriceRow],
    *,
    key: str,
    now: int,
    range_name: str,
    banned: set[str] | frozenset[str] = frozenset(),
    min_reporters: int = 1,
    max_solo: int = 25,
    outlier_factor: float = 8.0,
) -> dict:
    """Price history of one key: {"bucketSeconds", "lookbackSeconds", "points": [{t, min, avg, median, n}]}."""
    span, step, lookback = HISTORY_RANGES[range_name]
    valid = [r for r in rows if r.uuid not in banned]  # all keys at the barrels: needed for current_state
    points = []
    first = (now - span) // step * step + step
    for t in range(first, now + step, step):
        end = min(t, now)
        in_window = [r for r in current_state(r for r in valid if end - lookback < r.ts <= end)
                     if r.item == key and r.price is not None and r.item not in CURRENCY_ITEMS]
        summary = window_stats(in_window, min_reporters=min_reporters, max_solo=max_solo,
                               outlier_factor=outlier_factor).get(key)
        if summary:
            points.append({"t": end, **summary})
    return {"bucketSeconds": step, "lookbackSeconds": lookback, "points": points}


def history_updates(
    rows: list[PriceRow],
    *,
    key: str,
    now: int,
    range_name: str,
    min_reporters: int = 1,
    max_solo: int = 25,
    outlier_factor: float = 8.0,
) -> dict:
    """Return event-driven history points, including empty markers and listing update counts.

    Rows are the observations for barrels which have sold `key` during the requested range. The
    rolling window is maintained per barrel so each event only rebuilds the contribution of
    barrels whose active rows changed; the existing listing and summary rules remain authoritative.
    """
    if len(rows) > MAX_UPDATE_ROWS:
        raise HistoryLimit("too many observations")
    work = 0

    def spend(rows_touched: int) -> None:
        nonlocal work
        work += rows_touched
        if work > MAX_UPDATE_WORK:
            raise HistoryLimit("too much work for exact event history")

    span, _, lookback = HISTORY_RANGES[range_name]
    start = now - span
    ordered = sorted(
        ((index, row) for index, row in enumerate(rows) if start - lookback < row.ts <= now),
        key=lambda pair: pair[1].ts,
    )

    def place(row: PriceRow) -> tuple[str, int, int, int]:
        return row.dimension, row.x, row.y, row.z

    # Keep each row's identity separate: a reporter may submit equivalent observations that are
    # independently accepted, and each one has its own expiration time.
    row_by_id = dict(ordered)
    active: dict[tuple[str, int, int, int], dict[int, PriceRow]] = defaultdict(dict)
    expirations: dict[int, list[int]] = defaultdict(list)
    arrivals: dict[int, list[int]] = defaultdict(list)

    for row_id, row in ordered:
        expires_at = row.ts + lookback
        if expires_at > start and expires_at <= now:
            expirations[expires_at].append(row_id)
        if row.ts < start:
            active[place(row)][row_id] = row
        elif row.ts <= now:
            arrivals[row.ts].append(row_id)

    # Per-barrel target listing cache; the global filters are applied to these bounded summaries.
    per_barrel: dict[tuple[str, int, int, int], _Listing] = {}
    per_barrel_order: dict[tuple[str, int, int, int], tuple[int, int]] = {}

    def listing_for(
        barrel: tuple[str, int, int, int],
    ) -> tuple[_Listing | None, tuple[int, int] | None]:
        bucket = active.get(barrel, {})
        if not bucket:
            return None, None
        latest = next(reversed(bucket.values()))
        if latest.item != key or key in CURRENCY_ITEMS:
            return None, None
        # A re-created offer cannot inherit the prior generation's witnesses.
        targets = []
        state = _state(latest)
        first_id = -1
        for row_id, row in reversed(bucket.items()):
            spend(1)
            if _state(row) != state:
                break
            if row.price is not None and row.sample:
                first_id = row_id
                targets.append(row)
        if not targets:
            return None, None
        listings = _listings(targets[::-1])
        if not listings or len(listings[0].reporters) < min_reporters:
            return None, None
        return listings[0], (row_by_id[first_id].ts, first_id)

    def contribution_key(listing: _Listing | None) -> tuple | None:
        if listing is None:
            return None
        return listing.item, listing.price, frozenset(listing.reporters), listing.last_ts, listing.seller

    def summarize() -> dict | None:
        spend(len(per_barrel))
        ordered_listings = [
            per_barrel[barrel]
            for barrel in sorted(per_barrel, key=per_barrel_order.__getitem__)
        ]
        listings = _apply_solo_cap(ordered_listings, max_solo)
        return _summarize(listings, outlier_factor)

    # Seed from observations already active at the left boundary. Without this, a history with no
    # arrival exactly at `start` would incorrectly show an empty boundary point.
    for barrel in active:
        listing, order = listing_for(barrel)
        if listing is not None and order is not None:
            per_barrel[barrel] = listing
            per_barrel_order[barrel] = order

    points: list[dict] = []
    event_times = {start, now, *arrivals.keys(), *expirations.keys()}
    last_summary: dict | None = None
    for t in sorted(event_times):
        changed_barrels: set[tuple[str, int, int, int]] = set()
        expired_any = False

        # The window is (t - lookback, t], so rows expire before arrivals at the cutoff second.
        for row_id in expirations.get(t, ()):
            row = row_by_id[row_id]
            barrel = place(row)
            bucket = active.get(barrel)
            if bucket is not None and bucket.pop(row_id, None) is not None:
                changed_barrels.add(barrel)
                expired_any = True
                if not bucket:
                    active.pop(barrel, None)

        updates = 0
        for row_id in arrivals.get(t, ()):
            row = row_by_id[row_id]
            barrel = place(row)
            bucket = active[barrel]
            latest_id = next(reversed(bucket), None)
            target_was_current = latest_id is not None and row_by_id[latest_id].item == key
            if row.item == key or target_was_current:
                updates += 1
            bucket[row_id] = row
            changed_barrels.add(barrel)

        previous = {
            barrel: (contribution_key(per_barrel.get(barrel)), per_barrel_order.get(barrel))
            for barrel in changed_barrels
        }
        for barrel in changed_barrels:
            listing, order = listing_for(barrel)
            if listing is None or order is None:
                per_barrel.pop(barrel, None)
                per_barrel_order.pop(barrel, None)
            else:
                per_barrel[barrel] = listing
                per_barrel_order[barrel] = order
        contribution_changed = any(
            previous[barrel] != (
                contribution_key(per_barrel.get(barrel)),
                per_barrel_order.get(barrel),
            )
            for barrel in changed_barrels
        )

        # Always include the range boundaries. Relevant accepted reports are emitted even when
        # filtering leaves the displayed statistics unchanged; expiry-only no-op events are omitted.
        boundary = t in (start, now)
        if boundary or updates or (expired_any and contribution_changed):
            summary = summarize()
            if boundary or updates or summary != last_summary:
                if len(points) >= MAX_UPDATE_POINTS:
                    raise HistoryLimit("too many points")
                if summary is None:
                    points.append({"t": t, "min": None, "avg": None, "median": None, "n": 0,
                                   "updates": updates})
                else:
                    points.append({"t": t, **summary, "updates": updates})
            last_summary = summary

    return {"generatedAt": now, "lookbackSeconds": lookback, "points": points}


def compute_stats(
    rows: Iterable[PriceRow],
    *,
    now: int,
    banned: set[str] | frozenset[str] = frozenset(),
    min_reporters: int = 1,
    max_solo: int = 25,
    outlier_factor: float = 8.0,
) -> dict[str, dict[str, dict]]:
    """Return {item: {window: {min, avg, median, n}}}; empty windows/items omitted.

    Besides the current windows ("hour", "day", "week" = last N seconds) the result has the
    previous period of the same length under "<window>_prev" (e.g. "day_prev" = from 2 days ago
    to 1 day ago), so clients can show the price trend. Rows must cover 2 * the longest window.
    """
    valid = [r for r in rows if r.uuid not in banned]
    items: dict[str, dict[str, dict]] = defaultdict(dict)
    for name, seconds in WINDOWS.items():
        periods = {
            name: (now - seconds, None),
            f"{name}_prev": (now - 2 * seconds, now - seconds),
        }
        for key, (start, end) in periods.items():
            # the barrel's state as of the end of this period, then only priced goods
            in_window = [r for r in current_state(r for r in valid
                                                  if r.ts >= start and (end is None or r.ts < end))
                         if r.price is not None and r.item not in CURRENCY_ITEMS]
            per_item = window_stats(
                in_window,
                min_reporters=min_reporters,
                max_solo=max_solo,
                outlier_factor=outlier_factor,
                include_sources=True,
            )
            for item, summary in per_item.items():
                items[item][key] = summary
    return dict(sorted(items.items()))
