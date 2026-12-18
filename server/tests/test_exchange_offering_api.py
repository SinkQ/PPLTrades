"""Website code login, owner rights, and operator/placement API integration."""

import time
from types import SimpleNamespace

import httpx
from fastapi.testclient import TestClient

from app import config, exchange as ex
from app.main import create_app
from app.auth import issue_token
from test_exchange_api import ADMIN, admin, fund
from test_site_login_mc import FakeMcOAuth, make_settings


def test_offering_from_owner_draft_through_settlement(tmp_path, monkeypatch):
    origin = "https://primary-test.example"
    owners = dict(zip(("RED", "YLW", "BLU", "GRN"), [digit * 32 for digit in "abcd"], strict=True))
    buyer_uuid = "e" * 32
    settings = make_settings(tmp_path, admin_token=ADMIN["X-Admin-Token"], exchange=ex.ExchangeConfig(
        enabled=True, spot_pilot=True, pilot_origin=origin, allowed_uuids=frozenset((*owners.values(), buyer_uuid)),
    ))
    upstream = FakeMcOAuth()
    upstream.issue("100001", "CompanyRed", owners["RED"])
    upstream.issue("100002", "Buyer", buyer_uuid)
    clock = [int(time.time())]
    monkeypatch.setattr(ex, "time", SimpleNamespace(time=lambda: clock[0]))
    app = create_app(settings, http_transport=httpx.MockTransport(upstream))
    common = {"Origin": origin, "Sec-Fetch-Site": "same-origin", "X-Exchange-Mode": "spot-pilot"}
    with (
        TestClient(app, base_url=origin, headers=common) as owner,
        TestClient(app, base_url=origin, headers=common) as buyer,
        TestClient(app, base_url=config.SITE_LOGIN_LOCAL_ORIGIN, client=("127.0.0.1", 50000),
                   headers={"Origin": config.SITE_LOGIN_LOCAL_ORIGIN}) as operator,
    ):
        for browser, code, ident in ((owner, "100001", owners["RED"]), (buyer, "100002", buyer_uuid)):
            login = browser.post("/v1/site-login/mc-code", json={"code": code})
            assert login.status_code == 200 and login.json()["account"]["uuid"] == ident
            browser.headers.update({"X-Exchange-Account": ident})
        assert buyer.get("/v1/admin/exchange/companies").status_code == 404
        fund(operator, buyer_uuid, 100, "primary-fund")
        for symbol, uuid in owners.items():
            admin(operator, "/companies", {"symbol": symbol, "ownerUuid": uuid})
            admin(operator, "/shares", {"symbol": symbol, "uuid": uuid, "kind": "issue", "quantity": 10,
                                        "reference": f"primary-{symbol.lower()}"})
        leg = {"price": 500, "quantity": 10, "perPlayerLimit": 2}
        assert owner.post("/v1/exchange/companies/RED/draft", json=leg).status_code == 200
        assert owner.post("/v1/exchange/companies/BLU/draft", json=leg).status_code in (403, 404)
        assert buyer.get("/v1/exchange/companies/mine").json()["companies"] == []
        dashboard = owner.get("/v1/exchange/companies/mine")
        assert dashboard.headers["Cache-Control"] == "no-store"
        assert [row["symbol"] for row in dashboard.json()["companies"]] == ["RED"]
        assert dashboard.json()["companies"][0]["draft"]["price"] == 500

        starts = clock[0] + 60
        rows = admin(operator, "/offerings", {"startsAt": starts, "reference": "http-pilot",
                                             "legs": [{"symbol": symbol, **leg} for symbol in owners]})["sales"]
        assert len({row["campaignId"] for row in rows}) == 1
        assert {row["symbol"] for row in rows} == set(owners)
        assert {row["startsAt"] for row in rows} == {starts}
        assert {row["endsAt"] for row in rows} == {starts + 3600}
        sale_id = next(row["id"] for row in rows if row["symbol"] == "RED")
        sale = f"/v1/exchange/offerings/{sale_id}"
        ordinary = "/v1/exchange/orders"
        resale = {"clientOrderId": "regular-sale", "symbol": "RED", "side": "sell",
                  "type": "limit", "quantity": 1, "price": 500}
        assert owner.post(ordinary, json=resale).status_code == 409
        assert buyer.post(f"{sale}/preview", json={"quantity": 2}).status_code == 409
        assert buyer.get("/v1/exchange/market?symbol=RED").json()["book"]["asks"] == []
        clock[0] = starts
        public = buyer.get("/v1/exchange/offerings")
        assert public.headers["Cache-Control"] == "no-store"
        assert public.json()["serverTime"] == starts
        assert {row["status"] for row in public.json()["sales"]} == {"open"}
        preview = buyer.post(f"{sale}/preview", json={"quantity": 2})
        assert preview.status_code == 200 and preview.json()["total"] == 1002
        assert buyer.get("/v1/exchange/account").json()["diamonds"]["reserved"] == 0
        ticket = {"quantity": 2, "clientOrderId": "primary-buy-two"}
        mod = TestClient(app, base_url=origin)
        auth = {"Authorization": "Bearer " + issue_token(
                    settings.secret, buyer_uuid, "Buyer", starts + 600, scope="financial",
                ),
                "X-Exchange-Account": buyer_uuid, "X-Exchange-Mode": "spot-pilot"}
        assert mod.get("/v1/exchange/companies/mine", headers=auth).status_code == 401
        assert mod.post(f"{sale}/buy", headers={**auth, "X-Exchange-Account": owners["RED"]},
                        json=ticket).status_code == 409
        assert mod.post(f"{sale}/buy", headers={**auth, "Origin": origin}, json=ticket).status_code == 401
        assert mod.post(f"{sale}/preview", headers=auth, json={"quantity": 2}).json() == preview.json()
        fill = mod.post(f"{sale}/buy", headers=auth, json=ticket)
        assert fill.status_code == 200, fill.text
        assert fill.json()["order"]["filled"] == 2
        assert buyer.post(f"{sale}/buy", json={"quantity": 1, "clientOrderId": "above-cap"}).status_code == 409
        assert buyer.post(ordinary, json=resale).status_code == 409
        launch = owner.get("/v1/exchange/companies/mine").json()["companies"][0]["launches"][0]
        assert (launch["sold"], launch["proceeds"]) == (2, 999)

        clock[0] = starts + 3600
        replay = buyer.post(f"{sale}/buy", json=ticket)
        assert replay.status_code == 200 and replay.json()["duplicate"]
        assert replay.json()["order"]["id"] == fill.json()["order"]["id"]
        assert owner.post(ordinary, json=resale).json()["order"]["status"] == "open"
        assert owner.get("/v1/exchange/account").json()["holdings"] == [
            {"symbol": "RED", "available": 7, "reserved": 1},
        ]
        assert operator.get("/v1/admin/exchange", headers=ADMIN).json()["conservation"]["ok"]
