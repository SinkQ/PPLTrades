"""Aggregated price statistics. Pure functions over report rows."""

from __future__ import annotations

import statistics
from collections import defaultdict
from dataclasses import dataclass
from typing import Iterable, NamedTuple

WINDOWS: dict[str, int] = {"hour": 3600, "day": 86400, "week": 604800}

# Валюта сервера: в бочках-магазинах это оплата покупателей, а не товар — в статистику не идёт.
CURRENCY_ITEMS = frozenset({"diamond", "diamond_block"})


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


def current_state(rows: Iterable[PriceRow]) -> list[PriceRow]:
    """Keep only observations of each barrel's CURRENT state.

    A barrel can get a new owner who sells something else, or the owner can change the price.
    Both change what the barrel holds and/or its sign, so the barrel's state is defined by its latest
    observation (item key + sign text); older observations of a different state are dropped.
    Rows must include unparsed observations (price None) so that an unreadable new sign also
    supersedes the old listing.
    """
    rows = list(rows)
    latest: dict[tuple, PriceRow] = {}
    for row in sorted(rows, key=lambda r: r.ts):
        latest[(row.dimension, row.x, row.y, row.z)] = row
    return [r for r in rows
            if (last := latest[(r.dimension, r.x, r.y, r.z)]).item == r.item and last.state == r.state]


@dataclass
class _Listing:
    item: str
    price: float
    reporters: set[str]
    last_ts: int


def round_sig(value: float, digits: int = 6) -> float:
    return float(f"{value:.{digits}g}")


def _listings(rows: list[PriceRow]) -> list[_Listing]:
    # Latest price per (listing, reporter); rows are processed in ts order.
    latest: dict[tuple, dict[str, tuple[int, float]]] = defaultdict(dict)
    for row in sorted(rows, key=lambda r: r.ts):
        key = (row.dimension, row.x, row.y, row.z, row.item)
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


def _summarize(samples: list[float], outlier_factor: float) -> dict | None:
    if len(samples) >= 3:
        m = statistics.median(samples)
        samples = [p for p in samples if m / outlier_factor <= p <= m * outlier_factor]
    if not samples:
        return None
    return {
        "min": round_sig(min(samples)),
        "avg": round_sig(statistics.fmean(samples)),
        "median": round_sig(statistics.median(samples)),
        "n": len(samples),
    }


def window_stats(
    rows: list[PriceRow],
    *,
    min_reporters: int,
    max_solo: int,
    outlier_factor: float,
) -> dict[str, dict]:
    listings = [lst for lst in _listings(rows) if len(lst.reporters) >= min_reporters]
    listings = _apply_solo_cap(listings, max_solo)
    by_item: dict[str, list[float]] = defaultdict(list)
    for listing in listings:
        by_item[listing.item].append(listing.price)
    out = {}
    for item, samples in by_item.items():
        summary = _summarize(samples, outlier_factor)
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
        active_rows = list(bucket.values())
        state_rows = current_state(active_rows)
        target_rows = [
            row for row in state_rows
            if row.item == key and row.item not in CURRENCY_ITEMS and row.price is not None
        ]
        listings = [listing for listing in _listings(target_rows)
                    if len(listing.reporters) >= min_reporters]
        if not listings:
            return None, None

        # _listings keeps insertion order from its ts-stable input. Reproduce that order across
        # per-barrel caches with the first currently eligible observation's timestamp and DB row
        # order (the input index preserves the query's ORDER BY ts, id tie-break).
        latest_id = next(reversed(bucket))
        latest = row_by_id[latest_id]
        first_observation = min(
            (row.ts, row_id)
            for row_id, row in bucket.items()
            if row.item == latest.item and row.state == latest.state
            and row.item == key and row.price is not None and row.item not in CURRENCY_ITEMS
        )
        return listings[0], first_observation

    def contribution_key(listing: _Listing | None) -> tuple | None:
        if listing is None:
            return None
        return listing.item, listing.price, frozenset(listing.reporters), listing.last_ts

    def summarize() -> dict | None:
        ordered_listings = [
            per_barrel[barrel]
            for barrel in sorted(per_barrel, key=per_barrel_order.__getitem__)
        ]
        listings = _apply_solo_cap(ordered_listings, max_solo)
        return _summarize([listing.price for listing in listings], outlier_factor)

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
            )
            for item, summary in per_item.items():
                items[item][key] = summary
    return dict(sorted(items.items()))
