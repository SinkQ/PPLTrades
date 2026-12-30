import json
import time
from calendar import timegm

import pytest
from fastapi.testclient import TestClient

from app.market import (
    MarketRow, Sale, activity, estimate_sales, gini, key_analysis, market_stats, revenue_tiers,
    seller_changes, seller_from_signs, seller_of, top_earners, top_share,
)
from tests.test_api import ADMIN, UUID, body, empty_report, report, token
from tests.test_api import client, joined, settings  # noqa: F401  (pytest fixtures)

SIGN = ["Редстоун", "2 ст - 1 алм", "", "MrGrand434"]


def row(ts: int, *, x: int = 0, key: str = "redstone", price: float | None = 0.5, count: int = 64,
        sign: list[str] | None = None, variant: str = "", uuid: str = UUID) -> MarketRow:
    item = key.split("@", 1)[0]
    if variant:
        key = f"{item}@{variant}"
    return MarketRow(ts, uuid, "minecraft:overworld#", x, 64, 0, key, item, variant, price, count,
                     json.dumps([sign or SIGN], ensure_ascii=False))


def sold_out(ts: int, *, x: int = 0, sign: list[str] | None = None) -> MarketRow:
    return row(ts, x=x, key="air", price=None, count=0, sign=sign, variant="sold_out")


# --- unit ----------------------------------------------------------------------------


def test_seller_is_last_nickname_line() -> None:
    assert seller_from_signs([SIGN]) == "MrGrand434"
    assert seller_from_signs([["Shop_One", "1 ст - 2 алм"], ["===============", "  Kiozort  "]]) == "Kiozort"
    assert seller_from_signs([["Редстоун", "1 ст - 2 алм", "pw", "==============="]]) is None
    assert seller_from_signs([["a" * 17]]) is None
    assert seller_of(json.dumps([["x", "", "", "Steve_1"]])) == "Steve_1"
    assert seller_of("not json") is None


def test_sales_decrease_restock_and_sold_out() -> None:
    rows = [
        row(100, count=64), row(200, count=40),     # 24 sold at 0.5
        row(300, count=64),                          # restock: ignored
        sold_out(400),                               # whole stock (64) sold
        row(500, count=10), row(600, count=5, price=1.0, sign=["other", "1 - 1", "", "Kiozort"]),  # new state
        row(700, count=5, x=1), row(800, count=2, x=1, key="redstone_block"),  # key changed
    ]
    sales = estimate_sales(rows)
    assert [(s.ts, s.items, s.revenue, s.seller) for s in sales] == [
        (200, 24, 12.0, "MrGrand434"), (400, 64, 32.0, "MrGrand434")]


def test_sold_out_after_unpriced_is_not_a_sale() -> None:
    assert estimate_sales([row(100, price=None), sold_out(200)]) == []
    assert estimate_sales([row(100, key="diamond", price=1.0), sold_out(200)]) == []


def test_sold_out_glitch_followed_by_same_stock_is_not_a_sale() -> None:
    rows = [row(100, count=145), sold_out(200), row(200, count=145), row(300, count=100)]
    assert [(s.ts, s.items) for s in estimate_sales(rows)] == [(300, 45)]
    # another player's report a bit later does not cancel a real sell-out
    rows = [row(100, count=10), sold_out(200), row(201, count=64, uuid="other")]
    assert [(s.ts, s.items) for s in estimate_sales(rows)] == [(200, 10)]


def test_goods_and_sold_out_in_the_same_second_is_not_a_sale() -> None:
    # empty barrel, then one player's client sends a stale "11 left" and "sold out" at once
    rows = [row(100, count=20), sold_out(200), row(5000, count=11), sold_out(5000)]
    assert [(s.ts, s.items) for s in estimate_sales(rows)] == [(200, 20)]
    # a buyer with the mod: sees the barrel, buys it out half a minute later -> a sale
    rows = [row(100, count=1), sold_out(130)]
    assert [(s.ts, s.items) for s in estimate_sales(rows)] == [(130, 1)]


def test_sold_out_with_the_same_stock_back_soon_is_not_a_sale() -> None:
    rows = [row(100, count=7), sold_out(200), row(560, count=7, uuid="other")]
    assert estimate_sales(rows) == []
    # a different amount (a real restock) or a long pause keeps the sell-out
    rows = [row(100, count=7), sold_out(200), row(560, count=27, uuid="other")]
    assert [(s.ts, s.items) for s in estimate_sales(rows)] == [(200, 7)]
    rows = [row(100, count=7), sold_out(200), row(200 + 3 * 3600, count=7, uuid="other")]
    assert [(s.ts, s.items) for s in estimate_sales(rows)] == [(200, 7)]


def test_sold_out_after_owner_change_is_not_a_sale() -> None:
    assert estimate_sales([row(100), sold_out(200, sign=["Трезубец", "", "", "stavzdev"])]) == []
    assert estimate_sales([row(100), sold_out(200, sign=["Трезубец", "", "", ""])]) == []


def test_seller_changes() -> None:
    other = ["Редстоун", "2 ст - 1 алм", "", "Kiozort"]
    rows = [row(1), row(2, price=None, sign=["???"]), row(3, sign=other), row(4, sign=other), row(5, x=9)]
    assert seller_changes(rows) == [(3, ("minecraft:overworld#", 0, 64, 0))]


def test_gini_and_top_share() -> None:
    assert gini([5, 5, 5]) == 0.0
    assert gini([7]) is None
    assert gini([0, 0, 0, 10]) == pytest.approx(0.75)
    assert gini([0, 0]) == 0.0
    assert top_share([10, 30, 60]) == pytest.approx(60.0)  # ceil(0.3) = 1 seller
    assert top_share([1.0] * 11) == pytest.approx(200 / 11)  # ceil(1.1) = 2 sellers
    assert top_share([]) is None and top_share([0, 0]) is None


def test_revenue_tiers() -> None:
    tiers = revenue_tiers({"a": 500, "b": 450, "c": 100, "d": 9, "e": 8.99, "f": 0})
    assert [(t["min"], t["max"], t["sellers"], t["revenue"]) for t in tiers] == [
        (450, None, 2, 950), (90, 450, 1, 100), (9, 90, 1, 9), (0, 9, 2, 8.99)]


def test_activity_in_moscow_time() -> None:
    now = timegm((2026, 11, 28, 12, 0, 0))  # Saturday
    monday_2130_utc = timegm((2026, 11, 23, 21, 30, 0))  # = Tuesday 00:30 MSK
    rows = [row(monday_2130_utc), row(monday_2130_utc + 60), row(now - 40 * 86400)]
    grid, weeks = activity(rows, now, first_ts=now - 10 * 86400)
    assert weeks == pytest.approx(10 / 7, abs=0.01)
    assert grid[1][0] == round(2 / (10 / 7))  # 1.4 -> 1
    assert sum(map(sum, grid)) == 1
    grid, weeks = activity(rows, now, first_ts=now - 100 * 86400)
    assert weeks == 4.0 and grid[1][0] == 0  # 2 / 4 rounds to 0
    assert activity([], now, None) == ([[0] * 24 for _ in range(7)], 1.0)


def test_market_stats_kpis_and_revenue() -> None:
    now = int(time.time())
    week = 7 * 86400
    kio = ["Алмазка", "1 ст - 1 алм", "", "Kiozort"]
    rows = [
        # previous week: barrel 0 listed by MrGrand434
        row(now - week - 5000, count=64),
        # this week: barrel 0 sells 24, then sells out; barrel 1 listed by Kiozort, barrel 2 changes owner
        row(now - 4000, count=64), row(now - 3000, count=40), sold_out(now - 2000),
        row(now - 3500, x=1, key="glass", price=0.25, count=100, sign=kio),
        row(now - 3400, x=2, count=10), row(now - 1000, x=2, count=10, sign=kio),
    ]
    rows.sort(key=lambda r: r.ts)
    stats = market_stats(rows, now=now)
    kpi = stats["kpi"]
    assert (kpi["listings"], kpi["listingsPrev"]) == (2, 1)
    assert (kpi["sellers"], kpi["sellersPrev"]) == (1, 1)  # only Kiozort's barrels are listed now
    assert (kpi["soldOutPct"], kpi["soldOutPctPrev"]) == (pytest.approx(33.3), 0.0)
    assert (kpi["shopsChanged"], kpi["shopsChangedPrev"]) == (1, 0)
    assert stats["stock"] == {"glass": 100, "redstone": 10}
    week_rev = stats["revenue"]["week"]
    assert week_rev["total"] == 32.0 and week_rev["sellers"] == 2  # 12 + 20 (40 left sold out)
    assert week_rev["top10Share"] == 100.0 and week_rev["gini"] == 0.5
    # no sales in the previous week: the median of sellers with sales is unknown, not 0
    assert stats["revenue"]["prev"] == {"total": 0.0, "median": None, "gini": None}
    tiers = stats["revenue"]["tiers"]
    assert [t["sellers"] for t in tiers] == [0, 0, 1, 1]
    days = stats["revenue"]["days"]
    assert len(days) == 30 and days[-1]["t"] == now // 86400 * 86400
    assert sum(d["total"] for d in days) == 32.0
    # same points as /v1/history?range=month: every UTC midnight of the last 30 days, then now
    assert len(stats["days"]) == (30 if now % 86400 == 0 else 31) and stats["days"][-1]["t"] == now
    assert all(p["t"] % 86400 == 0 for p in stats["days"][:-1])
    assert stats["days"][-1]["medians"] == {"glass": 0.25, "redstone": 0.5}
    assert len(stats["activity"]) == 7 and all(len(h) == 24 for h in stats["activity"])
    # Kiozort sold nothing: only sellers with revenue make the top
    assert stats["revenue"]["top"] == [
        {"nick": "MrGrand434", "revenue": 32.0, "sales": 2, "topItem": "redstone", "topItemShare": 100.0,
         "topItemCount": 64, "topItemPrice": 0.5}]


def test_daily_top_excludes_sales_older_than_24_hours() -> None:
    now = int(time.time())
    stats = market_stats([
        row(now - 90010, count=64), row(now - 90000, count=40),
        row(now - 86410, count=40), row(now - 86400, count=38),
        row(now, count=34),
    ], now=now)
    assert stats["revenue"]["top"][0]["revenue"] == 15
    entry = stats["revenue"]["topDay"][0]
    assert (entry["revenue"], entry["sales"], entry["topItemCount"]) == (3, 2, 6)


def test_long_term_tops_use_available_history_and_exclude_maps_and_inflated_sales() -> None:
    now = int(time.time())
    day = 86400
    old_sign = ["", "", "", "OldSeller"]
    recent_sign = ["", "", "", "Kiozort"]
    inflated_sign = ["", "", "", "InflatedGuy"]
    map_sign = ["", "", "", "MapSeller"]
    rows = [
        row(now - 40 * day, x=0, count=10, price=1, sign=old_sign),
        row(now - 40 * day + 60, x=0, count=9, price=1, sign=old_sign),
        row(now - 10 * day, x=1, key="player_head", count=50, price=432, sign=inflated_sign),
        sold_out(now - 10 * day + 60, x=1, sign=inflated_sign),
        row(now - 5 * day, x=2, count=10, price=5, sign=recent_sign),
        row(now - 5 * day + 60, x=2, count=9, price=5, sign=recent_sign),
        row(now - 4 * day, x=3, key="filled_map", count=5, price=100, sign=map_sign),
        sold_out(now - 4 * day + 60, x=3, sign=map_sign),
    ]
    rows.sort(key=lambda r: r.ts)
    stats = market_stats(
        [r for r in rows if r.ts >= now - 34 * day], now=now, ranking_rows=rows,
    )
    assert stats["revenue"]["observedSince"] == rows[0].ts
    assert [entry["nick"] for entry in stats["revenue"]["top30"]] == ["Kiozort"]
    assert [entry["nick"] for entry in stats["revenue"]["topAll"]] == ["Kiozort", "OldSeller"]
    assert stats["revenue"]["topAll"][0]["revenue"] == 5

    # When retention has removed older data, "all time" starts at the first
    # retained observation instead of suggesting that the older records exist.
    retained = [r for r in rows if r.ts >= now - 30 * day]
    retained_stats = market_stats(
        [r for r in retained if r.ts >= now - 34 * day], now=now, ranking_rows=retained,
    )
    assert retained_stats["revenue"]["observedSince"] == retained[0].ts
    assert [entry["nick"] for entry in retained_stats["revenue"]["topAll"]] == ["Kiozort"]


def test_leaderboard_filters_inflated_sales_without_rewriting_estimates() -> None:
    now = int(time.time())
    heads = row(now - 100, key="player_head", count=50, price=432)
    rows = [heads, sold_out(now), row(now - 80, x=1), row(now, x=1, count=60)]
    stats = market_stats(sorted(rows, key=lambda r: r.ts), now=now)
    assert stats["revenue"]["week"]["total"] == 21602
    for key in ("top", "topDay"):
        assert stats["revenue"][key][0]["revenue"] == 2


def test_rank_requires_consistent_payment_and_catches_split_claims() -> None:
    before = row(100, count=10, price=100)._replace(payment=0)
    after = row(200, count=4, price=100)._replace(payment=600)
    assert not top_earners(estimate_sales([before, after]), 0, 300)
    independent = after._replace(uuid="b" * 32)
    assert top_earners(estimate_sales([before, independent]), 0, 300)[0]["revenue"] == 600
    for delta in (0, 99, 101):
        wrong = independent._replace(count=9, payment=delta)
        assert not top_earners(estimate_sales([before, wrong]), 0, 300)
    split = [row(t, count=10 - t, price=100) for t in range(7)]
    assert not top_earners(estimate_sales(split), 0, 10)
    assert top_earners(estimate_sales(split), 2, 10)[0]["revenue"] == 500


def test_repeated_checks_preserve_independent_stock_witness_only_until_state_changes() -> None:
    before = row(100, count=27, price=72)._replace(payment=0)
    witness = before._replace(ts=50, uuid="b" * 32)
    after = before._replace(ts=200, count=11, payment=1152)
    checks = [before, before._replace(ts=150)]
    sales = estimate_sales([witness, *checks, after])
    assert top_earners(sales, 0, 300)[0]["revenue"] == 1152
    for other in (witness._replace(count=26), witness._replace(payment=72),
                  witness._replace(price=70), witness._replace(generation=1),
                  witness._replace(x=2), witness._replace(signs="[]")):
        assert not top_earners(estimate_sales([other, *checks, after]), 151, 300)
    for end in (after._replace(ts=86500), after._replace(payment=0), after._replace(payment=None)):
        assert not top_earners(estimate_sales([witness, *checks, end]), 151, 90000)
    # Replenishing the barrel cannot reuse a witness from the previous sale.
    again = estimate_sales([witness, before, after, before._replace(ts=300), after._replace(ts=400)])
    assert not top_earners(again, 301, 500)


def test_top_earners() -> None:
    def sale(ts: int, seller: str | None, key: str, revenue: float) -> Sale:
        return Sale(ts, seller, key, 1, revenue)

    sales = [
        sale(5, "Kiozort", "trident", 90.0), sale(6, "Kiozort", "enchanted_book@swift_sneak=3", 10.0),
        sale(7, "Kiozort", "trident", 20.0),
        sale(8, "Steve_1", "glass", 30.0), sale(9, None, "glass", 999.0),  # no nickname: skipped
        sale(1, "Alex_2", "diamond_block", 500.0),  # before the window
        sale(10, "Alex_2", "torch", 0.0),  # no revenue
        *[sale(5, f"Seller{i}", "dirt", float(i)) for i in range(1, 6)],
    ]
    top = top_earners(sales, 2, 11)
    assert [t["nick"] for t in top] == ["Kiozort", "Steve_1", "Seller5", "Seller4", "Seller3"]
    assert top[0] == {"nick": "Kiozort", "revenue": 120.0, "sales": 3, "topItem": "trident",
                      "topItemShare": 91.7, "topItemCount": 2, "topItemPrice": 55.0}
    assert top_earners([], 0, 10) == []


def test_key_analysis() -> None:
    now = int(time.time())
    day = 86400
    rows = []
    for i, price in enumerate([1.0, 1.0, 2.0, 1.0, 1.0]):  # daily medians over 5 days
        rows.append(row(now - (4 - i) * day - 60, x=0, price=price, count=100 - 10 * i))
    rows.append(row(now - 30, x=1, price=0.5, count=50, sign=["", "", "", "Kiozort"]))
    rows.sort(key=lambda r: r.ts)
    a = key_analysis(rows, key="redstone", now=now)
    assert a["days"] >= 4 and a["volatility"] is not None
    assert a["stock"] == 110 and a["sellers"] == 2
    assert a["spread"] == pytest.approx(33.3, abs=0.1)  # median 0.75, min 0.5
    assert a["top3"] == 100.0
    assert a["soldPerDay"] is not None and a["supplyDays"] is not None
    # raw sales: 10 items a day, each at the price the barrel had before the sale
    assert [(s["items"], s["price"]) for s in a["sales"]] == [(10, 1.0), (10, 1.0), (10, 2.0), (10, 1.0)]
    assert all(s["seller"] == "MrGrand434" for s in a["sales"]) and not a["salesTruncated"]
    assert a["observedSince"] == rows[0].ts
    assert [(x["seller"], x["first"], x["last"]) for x in a["sellerActivity"]] == [
        ("Kiozort", now - 30, now - 30), ("MrGrand434", rows[0].ts, rows[4].ts)]
    empty = key_analysis([], key="nothing", now=now)
    assert empty == {"key": "nothing", "observedSince": None, "sales": [], "salesTruncated": False,
                     "sellerActivity": [], "vsAvg": None, "spread": None, "volatility": None, "stock": 0,
                     "soldPerDay": None, "supplyDays": None, "sellers": 0, "top3": None, "days": 0}


def test_analysis_truncates_only_raw_sales(monkeypatch) -> None:
    now = int(time.time())
    rows = [row(now - 1000 + i * 60, x=5, count=10 - i) for i in range(5)]
    full = key_analysis(rows, key="redstone", now=now)
    monkeypatch.setattr("app.market.ANALYSIS_MAX_SALES", 2)
    short = key_analysis(rows, key="redstone", now=now)
    assert len(full["sales"]) == 4 and short["sales"] == full["sales"][-2:]
    assert short["salesTruncated"] is True
    assert short["soldPerDay"] == full["soldPerDay"] and short["sellerActivity"] == full["sellerActivity"]


# --- API -----------------------------------------------------------------------------


STATS_KEYS = {"generatedAt", "days", "kpi", "stock", "revenue", "activity", "activityWeeks"}


def test_stats_endpoint(client: TestClient) -> None:
    other = "e" * 32
    client.post("/v1/reports", headers=token(), json=body(report(x=1)))
    # sold out seen by another player (one player's goods + "sold out" in the same second is a glitch)
    client.post("/v1/reports", headers=token(uuid="d" * 32), json=body(empty_report(1)))
    client.post("/v1/reports", headers=token(uuid=other), json=body(report(x=2, item="glass")))
    prices_before = client.get("/v1/prices").json()["items"]

    r = client.get("/v1/stats")
    assert r.status_code == 200
    stats = r.json()
    assert set(stats) == STATS_KEYS
    assert stats["kpi"]["listings"] == 1 and stats["stock"] == {"glass": 1280}
    assert stats["revenue"]["week"]["total"] == 10.0  # 1280 redstone at 2 stacks per diamond sold out
    assert set(stats["revenue"]) == {
        "tiers", "days", "week", "prev", "top", "topDay", "top30", "topAll", "observedSince",
    }
    assert stats["revenue"]["observedSince"] <= stats["generatedAt"]
    assert stats["revenue"]["topAll"] == stats["revenue"]["top30"] == stats["revenue"]["top"]
    assert all(set(t) == {"nick", "revenue", "sales", "topItem", "topItemShare",
                                      "topItemCount", "topItemPrice"} for t in stats["revenue"]["top"])
    assert client.get("/v1/stats").json() == stats  # cached

    # a ban drops the caches and the banned account's reports
    client.post("/v1/admin/bans", headers={"X-Admin-Token": ADMIN}, json={"uuid": other})
    stats = client.get("/v1/stats").json()
    assert stats["stock"] == {} and stats["kpi"]["listings"] == 0
    # existing endpoints are unaffected
    assert client.get("/v1/prices").json()["items"] == {k: v for k, v in prices_before.items() if k != "glass"}


def test_analysis_endpoint(client: TestClient) -> None:
    client.post("/v1/reports", headers=token(), json=body(report(x=1), report(x=2, sign=SIGN[:3] + ["Kiozort"])))
    a = client.get("/v1/analysis", params={"key": "redstone"}).json()
    assert set(a) == {"key", "vsAvg", "spread", "volatility", "stock", "soldPerDay", "supplyDays",
                      "sellers", "top3", "days", "observedSince", "sales", "salesTruncated", "sellerActivity"}
    assert a["key"] == "redstone" and a["stock"] == 2560 and a["sellers"] == 2 and a["days"] == 1
    assert a["spread"] == 0.0 and a["soldPerDay"] is None
    assert a["sales"] == [] and {x["seller"] for x in a["sellerActivity"]} == {"MrGrand434", "Kiozort"}
    assert client.get("/v1/analysis", params={"key": "redstone"}).json() == a

    unknown = client.get("/v1/analysis", params={"key": "enchanted_book@mending=1"})
    assert unknown.status_code == 200 and unknown.json()["stock"] == 0 and unknown.json()["days"] == 0
    assert client.get("/v1/analysis", params={"key": "BAD KEY"}).status_code == 400
    assert client.get("/v1/analysis").status_code == 400
    # the existing per-key endpoints still answer the same way
    assert len(client.get("/v1/listings", params={"key": "redstone"}).json()["listings"]) == 2
    assert client.get("/v1/history", params={"key": "redstone"}).json()["points"]
