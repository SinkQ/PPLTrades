import json
import time

from fastapi.testclient import TestClient

from app.config import SITE_LOGIN_LOCAL_ORIGIN, Settings
from app.main import create_app
from app.market import DAY, MarketRow
from app.players import LISTING_LIMIT, PRODUCT_LIMIT, build_profiles, profile_details


def observation(ts, nick="Alice", *, x=0, item="oak_log", count=10, price=2):
    return MarketRow(ts, "private-reporter-id", "overworld#trade", x, 64, 0,
                     item, item, "", price, count, json.dumps([["Logs!", "", "", nick]]))


def test_template_profit_subtracts_copy_cost_without_changing_revenue():
    now = 40 * DAY
    item = "netherite_upgrade_smithing_template"
    rows = [observation(now - DAY, x=x, item=item, count=10, price=price)
            for x, price in enumerate((9, 7, 5))]
    rows += [observation(now, x=x, item=item, count=8, price=price)
             for x, price in enumerate((9, 7, 5))]
    player = build_profiles(rows, now=now)["alice"]
    assert player["sales30d"]["revenue"] == 42
    assert player["products"][0]["templateProfit"] == 4
    assert player["products"][0]["lowestPrice"] == 5


def test_profiles_separate_windows_and_use_current_barrel_state():
    now = 40 * DAY
    rows = [
        observation(now - 31 * DAY, count=20),
        observation(now - 30 * DAY, count=16),
        observation(now - 8 * DAY, count=12),
        observation(now - 7 * DAY, count=10),
        observation(now - 2 * DAY, x=1, count=9),
        observation(now - DAY, x=1, nick="Bob", count=4),  # changed sign, not an Alice sale
        observation(now, x=2, nick="ALICE", count=3),
        observation(now, x=3, nick="Alice", item="filled_map"),  # gallery is excluded
        observation(now + 1, x=3, nick="Future"),
    ]
    profiles = build_profiles(rows, now=now)
    assert set(profiles) == {"alice", "bob"}
    alice = profiles["alice"]
    assert alice["name"] == "ALICE"
    assert alice["sales7d"] == {"events": 1, "items": 2, "revenue": 4}
    assert alice["sales30d"] == {"events": 3, "items": 10, "revenue": 20}
    assert alice["totalListings"] == alice["activeListings"] == 2
    assert [r["count"] for r in alice["listings"]] == [3, 10]
    assert profiles["bob"]["sales30d"]["events"] == 0
    assert alice["lastObservedAt"] == now
    assert alice["products"] == [
        {"key": "oak_log", "activeListings": 2, "stock": 13, "lowestPrice": 2,
         "itemsSold": 10, "events": 3, "revenue": 20},
    ]
    history = profile_details(alice)["history"]
    assert [point["day"] for point in history] == list(range(now - 29 * DAY, now + DAY, DAY))
    assert history[-1] == {"day": now, "events": 0, "items": 0, "revenue": 0, "observations": 1}
    assert history[-8] == {"day": now - 7 * DAY, "events": 1, "items": 2, "revenue": 4, "observations": 1}
    # Rolling totals may include an extra partial date; the chart covers calendar dates.
    assert sum(point["revenue"] for point in history) == 12


def test_products_keep_sold_items_after_a_barrel_changes_and_find_cheapest_active_price():
    now = 40 * DAY + 3600
    rows = [
        observation(now - 9 * DAY, x=3, item="string", count=3),
        observation(now - 4 * DAY, item="stick", count=10),
        observation(now - 3 * DAY, item="stick", count=7),
        observation(now - 2 * DAY, count=4, price=3),
        observation(now - DAY, x=1, count=6, price=0.25),
    ]
    player = build_profiles(rows, now=now)["alice"]
    assert player["totalProducts"] == 3
    assert player["lastObservedAt"] == now - DAY
    assert player["products"] == [
        {"key": "oak_log", "activeListings": 2, "stock": 10, "lowestPrice": 0.25,
         "itemsSold": 0, "events": 0, "revenue": 0},
        {"key": "stick", "activeListings": 0, "stock": 0, "lowestPrice": None,
         "itemsSold": 3, "events": 1, "revenue": 6},
        {"key": "string", "activeListings": 0, "stock": 0, "lowestPrice": None,
         "itemsSold": 0, "events": 0, "revenue": 0},
    ]


def test_profile_limits_listing_details_without_losing_total():
    now = int(time.time())
    profiles = build_profiles([observation(now, x=i) for i in range(LISTING_LIMIT + 1)], now=now)
    profile = profiles["alice"]
    assert len(profile["listings"]) == LISTING_LIMIT
    assert profile["activeListings"] == profile["totalListings"] == LISTING_LIMIT + 1
    assert set(profile["listings"][0]) == {"key", "count", "price", "seenAt"}
    assert profile["totalProducts"] == 1
    assert profile["products"][0]["activeListings"] == LISTING_LIMIT + 1


def test_profile_limits_product_details_without_losing_total():
    now = 40 * DAY
    rows = [observation(now, x=i, item=f"item_{i:03d}") for i in range(PRODUCT_LIMIT + 1)]
    profile = build_profiles(rows, now=now)["alice"]
    assert profile["totalProducts"] == PRODUCT_LIMIT + 1
    assert len(profile["products"]) == PRODUCT_LIMIT


def test_preview_profiles_api_and_origin_guard(tmp_path, monkeypatch):
    settings = Settings(secret="profiles-test-secret", db_path=str(tmp_path / "profiles.sqlite3"),
                        trust_proxy_headers=False, retention_days=0)
    local = SITE_LOGIN_LOCAL_ORIGIN
    monkeypatch.setenv("PPLTRADES_LOCAL_SITE", "1")
    app = create_app(settings)
    with TestClient(app, base_url=local, client=("127.0.0.1", 50000)) as client:
        now = int(time.time())
        app.state.db.insert_reports([
            {"ts": now - age, "uuid": reporter, "name": "PreviewReporter",
             "server": "test", "dimension": "minecraft:overworld", "x": x, "y": 64, "z": 0,
             "item": "oak_log", "count": count, "max_stack": 64, "distinct_items": 1,
             "signs_json": json.dumps([["Logs!", "", "", nick]]), "price_per_item": 2,
             "parse_error": None, "mod_version": "test"}
            for x, nick, reports in ((0, "DemoTrader", ((8 * DAY, 10), (7 * DAY + 10, 8), (0, 3))),
                                      (1, "DemoBuilder", ((0, 8),)))
            for age, count in reports
            for reporter in ("0123456789abcdef0123456789abcdef",)
        ], duplicate_window=0)
        response = client.get("/v1/players")
        assert response.status_code == 200 and response.headers["cache-control"] == "no-store"
        directory = response.json()
        assert [p["name"] for p in directory["players"]] == ["DemoBuilder", "DemoTrader"]
        assert all(set(p) == {"name", "activeListings", "sales7d", "sales30d"} for p in directory["players"])
        detail = client.get("/v1/players/demotrader").json()
        assert detail["asOf"] == directory["asOf"]
        assert detail["sales7d"]["events"] == 1 and detail["sales30d"]["events"] == 2
        assert detail["activeListings"] == 1
        assert len(detail["history"]) == 30
        assert sum(point["revenue"] for point in detail["history"]) == 14
        assert detail["products"][0]["key"] == "oak_log"
        assert client.get("/v1/players/Unknown").status_code == 404
        assert client.get("/v1/players/no!").status_code == 404
        assert client.get("/v1/players", headers={"Origin": "https://example.test"}).status_code == 403
        assert client.get("/v1/players", headers={"Host": "localhost:8788"}).status_code == 404
        remote = TestClient(app, base_url=local, client=("192.0.2.10", 50000))
        assert remote.get("/v1/players", headers={"X-Forwarded-For": "127.0.0.1"}).status_code == 404
        remote.close()
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE")
    with TestClient(create_app(settings), base_url=local, client=("127.0.0.1", 50000)) as disabled:
        assert disabled.get("/v1/players").status_code == 404
        assert disabled.get("/v1/players/DemoTrader").status_code == 404
