import time
from decimal import Decimal, localcontext

import pytest
from fastapi.testclient import TestClient

from app import config
from app.auth import issue_token
from app.config import Settings
from app.main import create_app

SECRET = "portfolio-test-secret-0123456789"
ADMIN = {"X-Admin-Token": "portfolio-test-admin"}
ORIGIN = config.SITE_LOGIN_ORIGIN
ACCOUNT = "0123456789abcdef0123456789abcdef"
OTHER = "fedcba9876543210fedcba9876543210"
SITE_HEADERS = {"Origin": ORIGIN, "Sec-Fetch-Site": "same-origin"}
PORTFOLIO = "/v1/portfolio"
ASSETS = "/v1/admin/portfolio/assets"


@pytest.fixture
def settings(tmp_path, monkeypatch):
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE", raising=False)
    return Settings(secret=SECRET, admin_token=ADMIN["X-Admin-Token"],
                    db_path=str(tmp_path / "portfolio.sqlite3"), retention_days=0,
                    prices_cache_seconds=0, trust_proxy_headers=False)


@pytest.fixture
def client(settings):
    with TestClient(create_app(settings), base_url=ORIGIN) as browser:
        yield browser


def bearer(uuid=ACCOUNT, name="Steve", *, scope="standard"):
    return {"Authorization": f"Bearer {issue_token(
        SECRET, uuid, name, int(time.time()) + 3600, scope=scope,
    )}"}


def login(browser, uuid=ACCOUNT, name="Steve"):
    start = browser.post("/v1/site-login/start", headers=SITE_HEADERS, json={"nickname": name})
    assert start.status_code == 200, start.text
    approve = browser.post("/v1/site-login/approve", headers=bearer(uuid, name, scope="financial"),
                           json={"code": start.json()["code"]})
    assert approve.status_code == 200, approve.text
    status = browser.post("/v1/site-login/status", headers=SITE_HEADERS, json={})
    assert status.json() == {"status": "authenticated", "account": {"uuid": uuid, "nickname": name}}
    return browser.cookies["__Host-ppltrades_site"]


def position(browser, asset, quantity, **kwargs):
    return browser.put(f"{PORTFOLIO}/positions/{asset}", json={"quantity": quantity},
                       headers=kwargs.pop("headers", SITE_HEADERS), **kwargs)


def test_site_shop_is_private_and_shows_sellouts_even_after_mod_ack(client):
    endpoint = "/v1/site-shop"
    assert client.get(endpoint, headers=bearer()).status_code == 401
    with client.app.state.db._conn as conn:
        for uuid, x in [(ACCOUNT, 10), (OTHER, 20)]:
            conn.execute(
                "INSERT INTO shop_barrels (world,dimension,x,y,z,owner_uuid,owner_name,item,variant,count,signs_json,created_at,last_seen)"
                " VALUES ('','overworld',?,0,0,?,'Steve','white_wool','',0,'[]',1,2)", (x, uuid),
            )
            conn.execute(
                "INSERT INTO shop_events (owner_uuid,ts,kind,world,dimension,x,y,z,item,delivered)"
                " VALUES (?,2,'sold_out','','overworld',?,0,0,'wool',1)", (uuid, x),
            )
    login(client)
    response = client.get(endpoint)
    assert response.headers["cache-control"] == "no-store"
    assert [r["x"] for r in response.json()["barrels"]] == [10]
    assert response.json()["barrels"][0]["soldOut"] is True
    assert [r["x"] for r in response.json()["sellouts"]] == [10]
    assert client.get(endpoint, headers={"Sec-Fetch-Site": "cross-site"}).status_code == 403


def asset(browser, code, **overrides):
    body = {"name": "Example share", "kind": "stock", "priceDiamonds": "12.5", **overrides}
    return browser.put(f"{ASSETS}/{code}", headers=ADMIN, json=body)


def portfolio(browser):
    response = browser.get(PORTFOLIO)
    assert response.status_code == 200, response.text
    assert response.headers["cache-control"] == "no-store"
    data = response.json()
    assert data["unit"] == "diamond"
    return data, {a["id"]: a for a in data["assets"]}


def test_only_site_session_can_read_or_write_personal_portfolio(client):
    for headers in ({}, bearer()):
        response = client.get(PORTFOLIO, headers=headers)
        assert response.status_code == 401
        assert response.headers["cache-control"] == "no-store"
    assert position(client, "diamond", "2", headers={**SITE_HEADERS, **bearer()}).status_code == 401
    cookie = login(client)
    assert position(client, "diamond", "2").json() == {"ok": True}
    assert client.post("/v1/site-login/logout", headers=SITE_HEADERS, json={}).status_code == 200
    stale = {"Cookie": f"__Host-ppltrades_site={cookie}"}
    assert client.get(PORTFOLIO, headers=stale).status_code == 401
    assert position(client, "diamond", "9", headers={**SITE_HEADERS, **stale}).status_code == 401
    # Ban revokes an existing session, and unban does not reactivate it.
    cookie = login(client)
    assert client.post("/v1/admin/bans", headers=ADMIN, json={"uuid": ACCOUNT}).status_code == 200
    assert client.get(PORTFOLIO).status_code == 401
    assert client.delete(f"/v1/admin/bans/{ACCOUNT}", headers=ADMIN).status_code == 200
    assert position(client, "diamond", "9", headers={
        **SITE_HEADERS, "Cookie": f"__Host-ppltrades_site={cookie}",
    }).status_code == 401


def test_portfolio_rejects_cross_origin_and_other_user_fields(client):
    login(client)
    for headers in (
        [],
        [("Origin", "null")],
        [("Origin", "https://foreign.example")],
        [("Origin", ORIGIN), ("Sec-Fetch-Site", "same-site")],
        [("Origin", ORIGIN), ("Origin", ORIGIN)],
    ):
        response = position(client, "diamond", "1", headers=headers)
        assert response.status_code == 403
        assert response.headers["cache-control"] == "no-store"
    assert client.get(PORTFOLIO, headers={"Origin": "https://foreign.example"}).status_code == 403
    url = f"{PORTFOLIO}/positions/diamond"
    assert client.put(url, data={"quantity": "3"}, headers=SITE_HEADERS).status_code == 415
    response = client.put(url, json={"quantity": "2", "uuid": OTHER}, headers=SITE_HEADERS)
    assert response.status_code == 400
    assert response.headers["cache-control"] == "no-store"
    assert portfolio(client)[0]["positions"] == []


def test_catalog_and_holdings_survive_restart_but_are_isolated(settings):
    with TestClient(create_app(settings), base_url=ORIGIN) as first:
        secret = login(first)
        assert asset(first, "share").status_code == 200
        assert position(first, "share", "2").status_code == 200
    with TestClient(create_app(settings), base_url=ORIGIN) as first:
        first.cookies.set("__Host-ppltrades_site", secret, domain="ppltrades.pages.dev", path="/")
        data, catalog = portfolio(first)
        assert data["positions"] == [{"assetId": "share", "quantity": "2", "valueDiamonds": "25"}]
        assert catalog["share"]["kind"] == "stock"
        with TestClient(create_app(settings), base_url=ORIGIN) as other:
            login(other, OTHER, "Alex")
            assert portfolio(other)[0]["positions"] == []
            assert position(other, "share", "5").status_code == 200
            assert portfolio(other)[0]["summary"] == {"totalDiamonds": "62.5", "unpricedCount": 0}
        assert portfolio(first)[0]["summary"] == {"totalDiamonds": "25", "unpricedCount": 0}


@pytest.mark.parametrize("quantity", ["", "2e1", "-1", "1.000000001", "1000000000000", "NaN", "1,5", 2, True, None])
def test_quantity_is_a_bounded_plain_decimal_string(client, quantity):
    login(client)
    assert position(client, "diamond", quantity).status_code == 400


def test_values_in_diamonds_are_exact_and_unpriced_is_not_zero(client):
    login(client)
    qty = "999999999999.99999999"
    unit = "888888888888.88888888"
    assert asset(client, "share", priceDiamonds=unit).status_code == 200
    assert asset(client, "worthless", priceDiamonds="0").status_code == 200
    assert position(client, "diamond", "0.00000001").status_code == 200
    assert position(client, "share", qty).status_code == 200
    assert position(client, "worthless", "1").status_code == 200
    assert position(client, "netherite_ingot", "3").status_code == 200
    data, catalog = portfolio(client)
    assert catalog["diamond"]["priceDiamonds"] == "1"
    assert catalog["diamond"]["priceSource"] == "base"
    assert catalog["share"]["priceDiamonds"] == unit
    assert catalog["share"]["priceSource"] == "manual"
    assert catalog["netherite_ingot"]["priceDiamonds"] is None
    assert data["summary"]["unpricedCount"] == 1
    values = {p["assetId"]: p["valueDiamonds"] for p in data["positions"]}
    assert values["worthless"] == "0"
    assert values["netherite_ingot"] is None
    with localcontext() as context:
        context.prec = 60
        value = Decimal(qty) * Decimal(unit)
        assert values["share"] == format(value, "f")
        assert Decimal(data["summary"]["totalDiamonds"]) == value + Decimal("0.00000001")


def test_weekly_median_updates_valuation_and_manual_quote_is_fallback(client):
    login(client)
    assert asset(client, "ingot", kind="item", marketKey="netherite_ingot",
                 priceDiamonds="20").status_code == 200
    assert position(client, "ingot", "2").status_code == 200
    assert portfolio(client)[0]["summary"]["totalDiamonds"] == "40"
    db = client.app.state.db
    db.insert_reports([{
        "ts": int(time.time()), "uuid": OTHER, "name": "Alex", "server": "pepeland",
        "dimension": "minecraft:overworld", "x": 10, "y": 64, "z": 10,
        "item": "netherite_ingot", "count": 12, "max_stack": 64, "distinct_items": 1,
        "signs_json": "[]", "price_per_item": 14.75, "parse_error": None, "mod_version": "test",
    }], duplicate_window=0)
    expected = client.get("/v1/prices").json()["items"]["netherite_ingot"]["week"]["median"]
    data, catalog = portfolio(client)
    assert catalog["ingot"]["priceSource"] == "market"
    assert Decimal(catalog["ingot"]["priceDiamonds"]) == Decimal(str(expected))
    assert catalog["netherite_ingot"]["priceDiamonds"] == "14.75"
    assert data["summary"] == {"totalDiamonds": "29.5", "unpricedCount": 0}


def test_admin_catalog_and_archive_keep_existing_holdings_manageable(client):
    login(client)
    assert client.get(ASSETS).status_code == 401
    assert client.put(f"{ASSETS}/share", json={"name": "Share", "kind": "stock"}).status_code == 401
    assert asset(client, "diamond").status_code in (400, 403, 409)
    assert asset(client, "share", kind="custom_kind").status_code == 200
    assert position(client, "nonexistent", "1").status_code == 404
    assert position(client, "share", "2").status_code == 200
    assert asset(client, "share", priceDiamonds="10", active=False).status_code == 200
    data, catalog = portfolio(client)
    assert catalog["share"]["active"] is False
    assert data["summary"]["totalDiamonds"] == "20"
    assert position(client, "share", "3").status_code == 409
    assert position(client, "share", "1").status_code == 200
    assert position(client, "share", "0").status_code == 200
    assert "share" not in portfolio(client)[1]
    assert position(client, "share", "1").status_code == 409
    assert client.get(ASSETS, headers=ADMIN).status_code == 200
    assert portfolio(client)[1]["diamond"]["priceDiamonds"] == "1"
