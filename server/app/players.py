"""Local preview profiles, grouped by the unverified nickname on a shop sign."""

from collections import defaultdict

from .market import (
    DAY, WEEK, MarketRow, Sale, estimate_sales, is_gallery_item, is_goods, is_sold_out, latest_states, seller_of,
)

PROFILE_DAYS = 30
PROFILE_WINDOW = PROFILE_DAYS * DAY
PROFILE_LOOKBACK = PROFILE_WINDOW + 3 * DAY  # context for decreases at the window boundary
LISTING_LIMIT = 50
PRODUCT_LIMIT = 50
NETHERITE_TEMPLATE = "netherite_upgrade_smithing_template"
TEMPLATE_COPY_DIAMONDS = 7


def _totals() -> dict:
    return {"events": 0, "items": 0, "revenue": 0.0}


def _record_sale(totals: dict, sale: Sale, *, quantity_key: str = "items") -> None:
    totals["events"] += 1
    totals[quantity_key] += sale.items
    totals["revenue"] += sale.revenue


def _product() -> dict:
    return {"activeListings": 0, "stock": 0, "lowestPrice": None, "itemsSold": 0, "events": 0, "revenue": 0.0}


def _day(p: dict, ts: int) -> dict:
    key = ts // DAY * DAY
    if key not in p["history"]:
        p["history"][key] = {**_totals(), "observations": 0}
    return p["history"][key]


def profile_details(p: dict) -> dict:
    """Expand sparse history to 30 UTC calendar dates, including the current partial day."""
    today = p["asOf"] // DAY * DAY
    first = today - (PROFILE_DAYS - 1) * DAY
    empty = {**_totals(), "observations": 0}
    return {**p, "history": [
        {"day": day, **p["history"].get(day, empty)} for day in range(first, today + DAY, DAY)
    ]}


def build_profiles(rows: list[MarketRow], *, now: int) -> dict[str, dict]:
    """Aggregate market observations in database (timestamp, id) order by sign nickname."""
    # Keep non-market observations as transitions so they can close stale listings.
    rows = [r._replace(price=None, variant="") if is_gallery_item(r) else r for r in rows if r.ts <= now]
    month = now - PROFILE_WINDOW
    week = now - WEEK
    profiles: dict[str, dict] = {}

    def profile(nick: str) -> dict:
        key = nick.lower()
        if key not in profiles:
            profiles[key] = {
                "name": nick, "asOf": now, "activeListings": 0, "totalListings": 0, "listings": [],
                "lastObservedAt": None, "sales7d": _totals(), "sales30d": _totals(),
                "history": {}, "products": defaultdict(_product),
            }
        return profiles[key]

    # Latest matching observation determines the display case, not the reporter's account.
    for row in reversed(rows):
        if row.ts < month:
            break
        if is_goods(row) and row.count > 0 and (nick := seller_of(row.signs)):
            profile(nick)

    latest = latest_states(rows, week, now + 1)
    for row in sorted(latest.values(), key=lambda r: (-r.ts, r.key, r.place, r.x, r.y, r.z)):
        if not is_goods(row) or row.count <= 0 or not (nick := seller_of(row.signs)):
            continue
        p = profile(nick)
        p["activeListings"] += 1
        p["totalListings"] += 1
        if len(p["listings"]) < LISTING_LIMIT:
            p["listings"].append({"key": row.key, "count": row.count, "price": row.price, "seenAt": row.ts})
        product = p["products"][row.key]
        product["activeListings"] += 1
        product["stock"] += row.count
        best = product["lowestPrice"]
        if best is None or row.price < best:
            product["lowestPrice"] = row.price

    for sale in estimate_sales(rows):
        if sale.ts < month or not sale.seller:
            continue
        p = profile(sale.seller)
        _record_sale(p["sales30d"], sale)
        if sale.ts >= week:
            _record_sale(p["sales7d"], sale)
        _record_sale(_day(p, sale.ts), sale)
        product = p["products"][sale.key]
        _record_sale(product, sale, quantity_key="itemsSold")
        if sale.key == NETHERITE_TEMPLATE:
            product["templateProfit"] = product.get("templateProfit", 0.0) + max(
                0, sale.revenue - TEMPLATE_COPY_DIAMONDS * sale.items)

    for row in rows:
        if row.ts < month:
            continue
        has_stock = is_goods(row) and row.count > 0
        if not has_stock and not is_sold_out(row):
            continue
        nick = seller_of(row.signs)
        p = profiles.get(nick.lower()) if nick else None
        if p is not None:
            p["lastObservedAt"] = row.ts
            _day(p, row.ts)["observations"] += 1
            if has_stock and row.key not in p["products"]:
                p["products"][row.key] = _product()

    for p in profiles.values():
        for bucket in (p["sales7d"], p["sales30d"], *p["history"].values()):
            bucket["revenue"] = round(bucket["revenue"], 4)
        ranked = sorted(p["products"].items(), key=lambda kv: (not kv[1]["activeListings"], -kv[1]["revenue"], kv[0]))
        p["totalProducts"] = len(ranked)
        p["products"] = [
            {"key": key, **product, "revenue": round(product["revenue"], 4),
             **({"templateProfit": round(product["templateProfit"], 4)} if "templateProfit" in product else {})}
            for key, product in ranked[:PRODUCT_LIMIT]
        ]
    return profiles
