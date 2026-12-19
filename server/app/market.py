"""Market-wide statistics for the website (/v1/stats, /v1/analysis). Pure functions over report rows."""

from __future__ import annotations

import bisect
import math
import statistics
from collections import defaultdict
from datetime import datetime, timezone
from typing import Iterable, NamedTuple

from .matching import EMPTY_ITEM, SOLD_OUT_VARIANT
from .stats import (CURRENCY_ITEMS, HISTORY_RANGES, NICK_RE as NICK_RE, PriceRow, current_state, history,
                    round_sig, seller_from_signs as seller_from_signs, seller_of, window_stats)

DAY = 86400
ANALYSIS_MAX_SALES = 5000  # newest raw sales sent by /v1/analysis
WEEK = 7 * DAY
# A stack of diamond blocks. Above this, don't rank a barrel on stock changes alone.
UNSUPPORTED_RANK_LIMIT = 64 * 9
SOLD_OUT_GLITCH_SECONDS = 5
SAME_MOMENT_SECONDS = 1  # goods then "sold out" from one player: a real purchase takes longer
SOLD_OUT_RESTORED_SECONDS = 30 * 60
MSK_OFFSET = 3 * 3600  # Moscow time: UTC+3, no DST
# weekly revenue per seller (diamonds), highest tier first; max is exclusive
REVENUE_TIERS: list[tuple[float, float | None]] = [(450, None), (90, 450), (9, 90), (0, 9)]


class MarketRow(NamedTuple):
    ts: int
    uuid: str
    place: str  # dimension#world
    x: int
    y: int
    z: int
    key: str  # item or item@variant (the price key)
    item: str
    variant: str
    price: float | None
    count: int
    signs: str  # signs_json: the barrel's state together with the key
    phase: str = "legacy"
    payment: int | None = None
    observation_order: int = 0
    verified_close: bool = False
    generation: int = 0


class Sale(NamedTuple):
    ts: int
    seller: str | None
    key: str
    items: int
    revenue: float
    payment_delta: int | None = None
    independent: bool = False
    location: tuple[str, int, int, int] | None = None


Barrel = tuple[str, int, int, int]


def barrel(row: MarketRow) -> Barrel:
    return row.place, row.x, row.y, row.z


def is_hidden_market_item(item: str, variant: str = "") -> bool:
    """Hide bundle listings except the client's canonical map-art bundle variant."""
    if item == "bundle" and variant == "map_art":
        return False
    return item in {"bundle", "shulker_box"} or item.endswith(("_bundle", "_shulker_box"))


def is_gallery_item(row: MarketRow) -> bool:
    return row.item == "filled_map" or (row.item == "bundle" and row.variant == "map_art")


def is_goods(row: MarketRow) -> bool:
    """A priced listing of something other than the currency."""
    return (row.price is not None and row.item not in CURRENCY_ITEMS and row.item != EMPTY_ITEM
            and not is_hidden_market_item(row.item, row.variant))


def is_sold_out(row: MarketRow) -> bool:
    return row.variant == SOLD_OUT_VARIANT


def to_price_row(row: MarketRow) -> PriceRow:
    price = None if is_hidden_market_item(row.item, row.variant) else row.price
    return PriceRow(row.ts, row.uuid, row.place, row.x, row.y, row.z, row.key, price, row.signs, row.phase != "close", row.price, row.generation)


# --- building blocks ---------------------------------------------------------------


def _supported_close(before: MarketRow, after: MarketRow) -> bool:
    if after.phase != "close" or not is_goods(before) or not is_sold_out(after) or before.signs != after.signs:
        return False
    return after.verified_close or (before.payment is not None and after.payment is not None
                                    and after.payment > before.payment)


def _glitch_rows(rows: list[MarketRow]) -> set[int]:
    """Indexes of observations that are client glitches around a "sold out", not real states:

    * "sold out" and the same player's report with goods within a few seconds (either order: the
      client sometimes sends both at once) - nobody buys a barrel out in the same second;
    * "sold out" after which the very same stock (key, sign, count) is back within half an hour -
      a sell-out followed by a restock of exactly the same odd amount is not plausible.
    """
    seqs: dict[Barrel, list[int]] = defaultdict(list)
    for i, row in enumerate(rows):
        seqs[barrel(row)].append(i)
    glitch: set[int] = set()
    for seq in seqs.values():
        for n in range(len(seq) - 1):
            cur, nxt = rows[seq[n]], rows[seq[n + 1]]
            same_player = cur.uuid == nxt.uuid
            if is_sold_out(cur) and not is_sold_out(nxt):
                if n > 0 and _supported_close(rows[seq[n - 1]], cur):
                    continue
                if same_player and nxt.ts - cur.ts <= SOLD_OUT_GLITCH_SECONDS:
                    glitch.add(seq[n])
                elif n > 0 and nxt.ts - cur.ts <= SOLD_OUT_RESTORED_SECONDS:
                    before = rows[seq[n - 1]]
                    if (not is_sold_out(before) and before.count > 0 and (nxt.key, nxt.signs, nxt.count)
                            == (before.key, before.signs, before.count)):
                        glitch.add(seq[n])
            elif (not is_sold_out(cur) and is_sold_out(nxt) and same_player
                  and nxt.ts - cur.ts <= SAME_MOMENT_SECONDS and not _supported_close(cur, nxt)):
                glitch.add(seq[n])
    return glitch


def estimate_sales(rows: Iterable[MarketRow]) -> list[Sale]:
    """Items sold, inferred from consecutive observations of each barrel (rows in ts, id order).

    Same state (key + sign text) and the count went down -> the difference was sold at that price.
    A sold-out observation right after a priced one, with the same owner on the sign -> the whole
    previous stock was sold.
    Restocks (count up) and state changes are ignored. A sale is dated by the later observation and
    attributed to the seller on the sign of the earlier (priced) one.
    """
    rows = list(rows)
    glitch = _glitch_rows(rows)
    prev_of: dict[Barrel, MarketRow] = {}
    # Last different observer of the same uninterrupted pre-sale state.
    witnessed_at: dict[Barrel, int] = {}
    sales: list[Sale] = []
    for i, cur in enumerate(rows):
        if i in glitch:
            continue
        b = barrel(cur)
        prev = prev_of.get(b)
        prev_of[b] = cur
        if (prev is not None and prev.key == cur.key and prev.signs == cur.signs
                and prev.generation == cur.generation and prev.price == cur.price
                and prev.count == cur.count and prev.payment == cur.payment):
            if prev.uuid != cur.uuid:
                witnessed_at[b] = prev.ts
            continue
        witness = witnessed_at.pop(b, None)
        if prev is None or not is_goods(prev) or is_hidden_market_item(cur.item, cur.variant):
            continue
        if is_sold_out(cur):
            # the barrel changed hands (or lost its owner sign) -> the old stock was moved, not sold
            if seller_of(cur.signs) != seller_of(prev.signs):
                continue
            sold = prev.count
        elif cur.key == prev.key and cur.signs == prev.signs and cur.count < prev.count:
            sold = prev.count - cur.count
        else:
            continue
        if sold > 0:
            delta = (cur.payment - prev.payment
                     if cur.payment is not None and prev.payment is not None else None)
            independent = prev.uuid != cur.uuid or (
                witness is not None and 0 <= cur.ts - witness <= DAY
                and prev.generation == cur.generation and prev.signs == cur.signs
            )
            sales.append(Sale(cur.ts, seller_of(prev.signs), prev.key, sold, sold * prev.price,
                              delta, independent, b))  # type: ignore[operator]
    return sales


def latest_states(rows: Iterable[MarketRow], start: int, end: int) -> dict[Barrel, MarketRow]:
    """Each barrel's last observation with start <= ts < end (rows in ts, id order)."""
    latest: dict[Barrel, MarketRow] = {}
    for row in rows:
        if start <= row.ts < end:
            latest[barrel(row)] = row
    return latest


def live_states(rows: Iterable[MarketRow], start: int, end: int,
                sign_generations: dict[Barrel, tuple[int, int, int]] | None) -> dict[Barrel, MarketRow]:
    latest = latest_states(rows, start, end)
    if sign_generations:
        for place, (ts, order, generation) in sign_generations.items():
            previous = latest.get(place)
            if previous is not None and ts < end and (previous.ts, previous.observation_order) < (ts, order) and previous.generation != generation:
                del latest[place]
    return latest


def seller_changes(rows: Iterable[MarketRow], *, exclude_gallery: bool = False) -> list[tuple[int, Barrel]]:
    """(ts, barrel) whenever the nickname on a barrel's sign differs from the previous known one.
    Observations without a nickname are skipped, so an unreadable sign in between doesn't hide a change."""
    last: dict[Barrel, str] = {}
    changes = []
    for row in rows:
        if is_hidden_market_item(row.item, row.variant) or (exclude_gallery and is_gallery_item(row)):
            last.pop(barrel(row), None)
            continue
        seller = seller_of(row.signs)
        if seller is None:
            continue
        b = barrel(row)
        if b in last and last[b] != seller:
            changes.append((row.ts, b))
        last[b] = seller
    return changes


def gini(values: list[float]) -> float | None:
    """Gini coefficient (0 = everyone equal, ->1 = one takes all); None for fewer than 2 values."""
    n = len(values)
    if n < 2:
        return None
    xs = sorted(values)
    total = sum(xs)
    if total <= 0:
        return 0.0
    weighted = sum(i * x for i, x in enumerate(xs, start=1))
    return max(0.0, 2 * weighted / (n * total) - (n + 1) / n)


def top_share(values: list[float], fraction: float = 0.1) -> float | None:
    """% of the total held by the top ceil(fraction * n) values."""
    total = sum(values)
    if not values or total <= 0:
        return None
    k = math.ceil(len(values) * fraction)
    return 100 * sum(sorted(values, reverse=True)[:k]) / total


def revenue_tiers(per_seller: dict[str, float]) -> list[dict]:
    tiers = []
    for lo, hi in REVENUE_TIERS:
        inside = [v for v in per_seller.values() if v >= lo and (hi is None or v < hi)]
        tiers.append({"min": lo, "max": hi, "sellers": len(inside), "revenue": round(sum(inside), 2)})
    return tiers


def activity(rows: Iterable[MarketRow], now: int, first_ts: int | None) -> tuple[list[list[int]], float]:
    """Average reports per week by weekday (Mon..Sun) and hour in Moscow time over the last 28 days."""
    grid = [[0] * 24 for _ in range(7)]
    start = now - 4 * WEEK
    for row in rows:
        if start < row.ts <= now:
            moment = datetime.fromtimestamp(row.ts + MSK_OFFSET, timezone.utc)
            grid[moment.weekday()][moment.hour] += 1
    weeks = 1.0 if first_ts is None else max(1.0, min(4.0, (now - first_ts) / WEEK))
    return [[round(c / weeks) for c in day] for day in grid], round(weeks, 2)


def _pct(value: float | None, digits: int = 1) -> float | None:
    return None if value is None else round(value, digits)


def _median(values: list[float]) -> float | None:
    return statistics.median(values) if values else None


# --- /v1/stats -----------------------------------------------------------------------


def daily_medians(
    rows: list[MarketRow], *, now: int, min_reporters: int, max_solo: int, outlier_factor: float,
) -> list[dict]:
    """Median price of every key per day over the last 30 days, computed like history(range="month")."""
    span, step, lookback = HISTORY_RANGES["month"]
    price_rows = [to_price_row(r) for r in rows]
    times = [r.ts for r in price_rows]
    points = []
    first = (now - span) // step * step + step
    for t in range(first, now + step, step):
        end = min(t, now)
        lo, hi = bisect.bisect_right(times, end - lookback), bisect.bisect_right(times, end)
        in_window = [r for r in current_state(price_rows[lo:hi])
                     if r.price is not None and r.item.split("@", 1)[0] not in CURRENCY_ITEMS]
        summary = window_stats(in_window, min_reporters=min_reporters, max_solo=max_solo,
                               outlier_factor=outlier_factor)
        medians = {k: round_sig(s["median"], 4) for k, s in sorted(summary.items())}
        points.append({"t": end, "medians": medians})
    return points


def _kpi(rows: list[MarketRow], start: int, end: int, changes: list[tuple[int, Barrel]],
         sign_generations: dict[Barrel, tuple[int, int, int]] | None = None) -> dict:
    latest = {b: r for b, r in live_states(rows, start, end, sign_generations).items()
              if r.item not in CURRENCY_ITEMS and not is_hidden_market_item(r.item, r.variant)
              and not is_gallery_item(r)}
    priced = [r for r in latest.values() if is_goods(r)]
    sold_out = sum(1 for r in latest.values() if is_sold_out(r))
    return {
        "listings": len(priced),
        "sellers": len({s for r in priced if (s := seller_of(r.signs))}),
        "soldOutPct": _pct(100 * sold_out / len(latest)) if latest else None,
        "shopsChanged": len({b for ts, b in changes if start <= ts < end}),
    }


def _week_revenue(rows: list[MarketRow], sales: list[Sale], start: int, end: int) -> tuple[dict[str, float], float]:
    """Revenue per seller in [start, end): sellers with a priced observation but no sales count as 0.
    The total also includes sales whose sign has no recognizable nickname."""
    per_seller: dict[str, float] = {}
    for row in rows:
        if start <= row.ts < end and is_goods(row) and (s := seller_of(row.signs)):
            per_seller.setdefault(s, 0.0)
    total = 0.0
    for sale in sales:
        if start <= sale.ts < end:
            total += sale.revenue
            if sale.seller:
                per_seller[sale.seller] = per_seller.get(sale.seller, 0.0) + sale.revenue
    return per_seller, total


def top_earners(sales: list[Sale], start: int, end: int, limit: int = 5) -> list[dict]:
    """Sellers with the most revenue in [start, end) and the item that earned each of them the most."""
    revenue: dict[str, float] = defaultdict(float)
    count: dict[str, int] = defaultdict(int)
    by_item: dict[str, dict[str, float]] = defaultdict(lambda: defaultdict(float))
    items: dict[str, dict[str, int]] = defaultdict(lambda: defaultdict(int))
    # Keep estimated turnover for market analysis, but not every stock decrease
    # belongs in the leaderboard. Group weak evidence before ranking so splitting
    # one expensive withdrawal into small observations cannot evade the limit.
    unsupported: dict[tuple[str, Barrel | None], float] = defaultdict(float)
    candidates = []
    for sale in sales:
        if start <= sale.ts < end and sale.seller and sale.revenue > 0:
            if sale.payment_delta is not None and not math.isclose(
                sale.payment_delta, sale.revenue, abs_tol=1e-6
            ):
                continue
            if sale.payment_delta is None or not sale.independent:
                unsupported[sale.seller.casefold(), sale.location] += sale.revenue
            candidates.append(sale)
    for sale in candidates:
        if sale.seller and ((sale.independent and sale.payment_delta is not None)
                            or unsupported[sale.seller.casefold(), sale.location] <= UNSUPPORTED_RANK_LIMIT):
            revenue[sale.seller] += sale.revenue
            count[sale.seller] += 1
            by_item[sale.seller][sale.key] += sale.revenue
            items[sale.seller][sale.key] += sale.items
    top = sorted(revenue.items(), key=lambda kv: (-kv[1], kv[0].lower()))[:limit]
    result = []
    for nick, total in top:
        key, item_revenue = min(by_item[nick].items(), key=lambda kv: (-kv[1], kv[0]))
        # "sales" are observed stock decreases, each may cover several items: show items and price too
        sold = items[nick][key]
        result.append({"nick": nick, "revenue": round(total, 2), "sales": count[nick],
                       "topItem": key, "topItemShare": round(100 * item_revenue / total, 1),
                       "topItemCount": sold, "topItemPrice": round(item_revenue / sold, 4) if sold else None})
    return result


def _revenue_summary(per_seller: dict[str, float], total: float) -> dict:
    values = list(per_seller.values())
    # median among sellers who actually sold something: most listed shops sell nothing in a week,
    # so over everyone it is almost always 0 and says nothing; Gini keeps the zeros (that IS inequality)
    med, g = _median([v for v in values if v > 0]), gini(values)
    return {"total": round(total, 2), "median": None if med is None else round(med, 2),
            "gini": None if g is None else round(g, 3)}


def market_stats(
    rows: list[MarketRow], *, now: int, min_reporters: int = 1, max_solo: int = 25, outlier_factor: float = 8.0,
    sign_generations: dict[Barrel, tuple[int, int, int]] | None = None,
    ranking_rows: list[MarketRow] | None = None,
) -> dict:
    """Everything /v1/stats returns.

    `rows` keeps existing metrics bounded to the last ~34 days. Optional `ranking_rows`
    supplies the full retention-bounded observation history for long-term leaderboards.
    """
    week_start, prev_start = now - WEEK, now - 2 * WEEK
    end = now + 1  # windows are [start, end): include reports of this very second
    has_ranking_rows = ranking_rows is not None
    ranking_rows = rows if ranking_rows is None else ranking_rows
    changes = seller_changes(rows, exclude_gallery=True)
    # Keep gallery observations as transitions: they still replace whatever the
    # barrel used to sell, but cannot count as stock, sales, or a sellout.
    rows = [r._replace(price=None, variant="" if r.variant == SOLD_OUT_VARIANT else r.variant)
            if is_gallery_item(r) else r for r in rows]
    sales = estimate_sales(rows)
    if has_ranking_rows:
        ranking_rows = [r._replace(price=None, variant="" if r.variant == SOLD_OUT_VARIANT else r.variant)
                        if is_gallery_item(r) else r for r in ranking_rows]
        ranking_sales = estimate_sales(ranking_rows)
    else:
        ranking_sales = sales
    observed_since = ranking_rows[0].ts if ranking_rows else None

    cur = _kpi(rows, week_start, end, changes, sign_generations)
    prev = _kpi(rows, prev_start, week_start, changes)
    kpi = {}
    for name in ("listings", "sellers", "soldOutPct", "shopsChanged"):
        kpi[name], kpi[name + "Prev"] = cur[name], prev[name]

    stock: dict[str, int] = defaultdict(int)
    for row in live_states(rows, week_start, end, sign_generations).values():
        if is_goods(row):
            stock[row.key] += row.count

    # revenue per UTC calendar day; t = the day's start (the last day is today, still in progress)
    today = now // DAY * DAY
    day_starts = [today - i * DAY for i in range(29, -1, -1)]
    first_day = day_starts[0]
    day_total = [0.0] * 30
    day_active: list[set[str]] = [set() for _ in range(30)]
    for sale in sales:
        if first_day <= sale.ts < today + DAY:
            day_total[(sale.ts - first_day) // DAY] += sale.revenue
    for row in rows:
        if first_day <= row.ts < today + DAY and is_goods(row) and (s := seller_of(row.signs)):
            day_active[(row.ts - first_day) // DAY].add(s)
    days = [{"t": t, "total": round(total, 2), "active": len(active),
             "perSeller": round(total / len(active), 2) if active else None}
            for t, total, active in zip(day_starts, day_total, day_active)]

    week_sellers, week_total = _week_revenue(rows, sales, week_start, end)
    prev_sellers, prev_total = _week_revenue(rows, sales, prev_start, week_start)
    week = _revenue_summary(week_sellers, week_total)
    share = top_share(list(week_sellers.values()))
    week.update({"top10Share": _pct(share), "sellers": len(week_sellers)})

    visible_rows = [r for r in rows if not is_hidden_market_item(r.item, r.variant) and not is_gallery_item(r)]
    grid, weeks = activity(visible_rows, now, visible_rows[0].ts if visible_rows else None)
    return {
        "generatedAt": now,
        "days": daily_medians(rows, now=now, min_reporters=min_reporters, max_solo=max_solo,
                              outlier_factor=outlier_factor),
        "kpi": kpi,
        "stock": dict(sorted(stock.items())),
        "revenue": {
            "tiers": revenue_tiers(week_sellers),
            "days": days,
            "week": week,
            "prev": _revenue_summary(prev_sellers, prev_total),
            "top": top_earners(sales, week_start, end),
            "topDay": top_earners(sales, now - DAY, end),
            "top30": top_earners(
                ranking_sales, max(now - 30 * DAY, observed_since if observed_since is not None else now), end,
            ),
            "topAll": top_earners(ranking_sales, observed_since if observed_since is not None else now, end),
            "observedSince": observed_since,
        },
        "activity": grid,
        "activityWeeks": weeks,
    }


# --- /v1/analysis --------------------------------------------------------------------


def key_analysis(
    rows: list[MarketRow], *, key: str, now: int,
    min_reporters: int = 1, max_solo: int = 25, outlier_factor: float = 8.0,
    sign_generations: dict[Barrel, tuple[int, int, int]] | None = None,
) -> dict:
    """Market indicators of one key. Rows: all observations (any key) at barrels that sold the key,
    covering the last ~34 days, in (ts, id) order."""
    points = history([to_price_row(r) for r in rows], key=key, now=now, range_name="month",
                     min_reporters=min_reporters, max_solo=max_solo, outlier_factor=outlier_factor)["points"]
    medians = [p["median"] for p in points]

    vs_avg = None
    if len(medians) >= 2 and (mean := statistics.fmean(medians)) > 0:
        vs_avg = 100 * (medians[-1] / mean - 1)
    changes = [100 * (b / a - 1) for a, b in zip(medians, medians[1:]) if a > 0]
    volatility = statistics.pstdev(changes) if len(changes) >= 3 else None

    listings = [r for r in live_states(rows, now - WEEK, now + 1, sign_generations).values()
                if is_goods(r) and r.key == key]
    prices = [r.price for r in listings if r.price is not None]
    spread = None
    if prices and (med := statistics.median(prices)) > 0:
        spread = 100 * (med - min(prices)) / med
    stock = sum(r.count for r in listings)
    by_seller: dict[str, int] = defaultdict(int)
    for r in listings:
        if s := seller_of(r.signs):
            by_seller[s] += r.count
    top3 = 100 * sum(sorted(by_seller.values(), reverse=True)[:3]) / stock if stock and by_seller else None

    # items sold per day over the last 14 days (or since the first observation, if more recent)
    since = now - 2 * WEEK
    key_sales = [s for s in estimate_sales(rows) if s.key == key and s.ts <= now]
    sold = sum(s.items for s in key_sales if since <= s.ts)
    covered = max(1.0, min(14.0, (now - rows[0].ts) / DAY)) if rows else 14.0
    sold_per_day = sold / covered if sold else None

    # Raw material for the client, which derives its own figures (sales and revenue per day, per seller,
    # any window) without a backend update: every estimated sale and when each seller listed the key.
    activity: dict[str, list[int]] = {}
    for r in rows:
        if r.ts <= now and is_goods(r) and r.key == key and (s := seller_of(r.signs)):
            seen = activity.setdefault(s, [r.ts, r.ts])
            seen[1] = r.ts
    raw_sales = [{"t": s.ts, "seller": s.seller, "items": s.items, "price": round_sig(s.revenue / s.items, 6)}
                 for s in key_sales[-ANALYSIS_MAX_SALES:]]

    return {
        "key": key,
        "observedSince": rows[0].ts if rows else None,
        "sales": raw_sales,
        "salesTruncated": len(key_sales) > ANALYSIS_MAX_SALES,
        "sellerActivity": [{"seller": nick, "first": first, "last": last}
                           for nick, (first, last) in sorted(activity.items())],
        "vsAvg": _pct(vs_avg),
        "spread": _pct(spread),
        "volatility": _pct(volatility),
        "stock": stock,
        "soldPerDay": None if sold_per_day is None else round_sig(sold_per_day, 3),
        "supplyDays": round(stock / sold_per_day, 1) if sold_per_day else None,
        "sellers": len(by_seller),
        "top3": _pct(top3),
        "days": len(medians),
    }
