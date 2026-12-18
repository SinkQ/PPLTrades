"""Signs read from outside the barrel: a price without stock, shown only as signListings."""

import json
import time
from collections.abc import Iterator
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.auth import issue_token
from app.config import Settings
from app.main import create_app
from app.sign_scan import resolve_scan

SECRET = "test-secret-0123456789"
UUID = "0123456789abcdef0123456789abcdef"
OTHER = "fedcba9876543210fedcba9876543210"
SIGN = ["Редстоун", "2 ст - 1 алм", "", "MrGrand434"]


@pytest.fixture
def client(tmp_path: Path) -> Iterator[TestClient]:
    settings = Settings(secret=SECRET, admin_token="admin", db_path=str(tmp_path / "t.db"),
                        mojang_has_joined_url="https://mojang.test", prices_cache_seconds=0)
    app = create_app(settings, http_transport=httpx.MockTransport(lambda r: httpx.Response(204)))
    with TestClient(app) as c:
        yield c


def token(uuid: str = UUID) -> dict[str, str]:
    return {"Authorization": f"Bearer {issue_token(SECRET, uuid, 'Steve', int(time.time()) + 3600)}"}


def scan(x: int = 10, sign: list[str] | None = None, item: str = "redstone") -> dict:
    return {"x": x, "y": 64, "z": -5, "item": item, "maxStack": 64, "signs": [sign or SIGN]}


def scans(*items: dict) -> dict:
    return {"modVersion": "1", "server": "mc.pepeland.net", "dimension": "minecraft:overworld",
            "scans": list(items)}


def report(x: int = 10, sign: list[str] | None = None, count: int = 1280) -> dict:
    return {"modVersion": "1", "server": "mc.pepeland.net", "reports": [{
        "dimension": "minecraft:overworld", "x": x, "y": 64, "z": -5, "item": "redstone", "count": count,
        "maxStack": 64, "distinctItems": 1, "signs": [sign or SIGN]}]}


def listings(client: TestClient) -> dict:
    r = client.get("/v1/listings", params={"key": "redstone"})
    assert r.status_code == 200
    return r.json()


def test_reparse_removes_old_rental_scans_without_losing_normal_sales(client: TestClient) -> None:
    client.post("/v1/sign-scans", json=scans(scan(), scan(x=11)), headers=token()).raise_for_status()
    rental = [SIGN[0], "Аренда", "1 час = 1 алм", "Seller"]
    client.app.state.db._tx(lambda conn: conn.execute(
        "UPDATE sign_scans SET signs_json=? WHERE x=10", (json.dumps([rental]),)))
    def stored_price():
        return client.app.state.db._tx(lambda conn: conn.execute(
            "SELECT price_per_item FROM sign_scans WHERE x=10").fetchone()[0])

    assert stored_price() > 0
    assert [r["x"] for r in listings(client)["signListings"]] == [11]
    client.post("/v1/admin/reparse", headers={"X-Admin-Token": "admin"}).raise_for_status()
    assert stored_price() == 0
    assert [r["x"] for r in listings(client)["signListings"]] == [11]


def test_resolve_scan_checks_the_name_and_price() -> None:
    assert resolve_scan("redstone", "", 64, [SIGN]) == pytest.approx(1 / 128)
    # the heading names another product: the mod's guess is not trusted
    assert resolve_scan("redstone", "", 64, [["Алмазная кирка", "1 шт - 5 алм", "", "Steve"]]) is None
    # no price on the sign
    assert resolve_scan("redstone", "", 64, [["Редстоун", "", "", "Steve"]]) is None


def test_sign_scan_is_listed_without_stock_and_kept_out_of_statistics(client: TestClient) -> None:
    r = client.post("/v1/sign-scans", json=scans(scan(), scan(x=11, sign=["Алмазная кирка", "1 шт - 5 алм"])),
                    headers=token())
    assert r.status_code == 200
    assert r.json() == {"accepted": 1, "changed": 1, "ignored": 1}

    data = listings(client)
    assert data["listings"] == []
    [lot] = data["signListings"]
    assert lot["stockUnknown"] is True and "count" not in lot
    assert lot["x"] == 10 and lot["price"] == pytest.approx(1 / 128)
    assert (lot["packSize"], lot["packPrice"]) == (128, 1)
    # statistics and the price snapshot never see sign-only observations
    assert "redstone" not in client.get("/v1/prices").json()["items"]


def test_same_text_again_only_refreshes(client: TestClient) -> None:
    assert client.post("/v1/sign-scans", json=scans(scan()), headers=token()).json()["changed"] == 1
    assert client.post("/v1/sign-scans", json=scans(scan()), headers=token(OTHER)).json()["changed"] == 0
    assert len(listings(client)["signListings"]) == 1


def test_opened_barrel_replaces_the_sign_scan(client: TestClient) -> None:
    client.post("/v1/sign-scans", json=scans(scan()), headers=token())
    assert client.post("/v1/reports", json=report(), headers=token()).status_code == 200
    data = listings(client)
    assert len(data["listings"]) == 1 and data["listings"][0]["count"] == 1280
    assert "signListings" not in data


def test_new_sign_after_the_last_opening_is_shown(client: TestClient) -> None:
    client.post("/v1/reports", json=report(), headers=token())
    client.post("/v1/sign-scans", json=scans(scan(sign=["Редстоун", "1 ст - 1 алм", "", "MrGrand434"])),
                headers=token())
    data = listings(client)
    [lot] = data["signListings"]
    assert lot["price"] == pytest.approx(1 / 64)
    assert data["listings"] == []
    db = client.app.state.db
    with db._lock:
        assert db._conn.execute("SELECT COUNT(*) FROM reports").fetchone()[0] == 1
    # Returning to the original text starts a new offer generation, without old stock.
    client.post("/v1/sign-scans", json=scans(scan()), headers=token())
    data = listings(client)
    assert data["listings"] == [] and data["signListings"][0]["stockUnknown"]
    client.post("/v1/reports", json=report(), headers=token())
    assert listings(client)["listings"][0]["count"] == 1280


def test_stale_report_is_filtered_before_pagination_even_after_product_changes(client: TestClient) -> None:
    for x in (10, 11, 12):
        assert client.post("/v1/reports", json=report(x=x), headers=token()).status_code == 200
    db = client.app.state.db
    with db._lock:
        db._conn.execute("UPDATE reports SET ts=ts-60")
    other_item = scan(sign=["Алмазная кирка", "1 шт - 5 алм"], item="diamond_pickaxe")
    r = client.post("/v1/sign-scans", json=scans(other_item), headers=token(OTHER))
    assert r.status_code == 200 and r.json()["accepted"] == 1
    params = {"key": "redstone", "limit": 1}
    page = client.get("/v1/listings", params=params).json()
    assert [row["x"] for row in page["listings"]] == [11]
    assert "signListings" not in page
    assert page["nextCursor"] is not None
    second = client.get("/v1/listings", params=params | {"cursor": page["nextCursor"]}).json()
    assert [row["x"] for row in second["listings"]] == [12]
    assert second["nextCursor"] is None
    assert client.get("/v1/listings", params={"key": "diamond_pickaxe"}).json()["signListings"][0]["x"] == 10
    # When the scan is removed by a ban, the last real report is visible again.
    client.post("/v1/admin/bans", json={"uuid": OTHER}, headers={"X-Admin-Token": "admin"}).raise_for_status()
    assert [row["x"] for row in listings(client)["listings"]] == [10, 11, 12]


def test_sign_scans_require_a_token_and_an_allowed_server(client: TestClient) -> None:
    assert client.post("/v1/sign-scans", json=scans(scan())).status_code == 401
    body = scans(scan())
    body["server"] = "example.com"
    assert client.post("/v1/sign-scans", json=body, headers=token()).status_code == 400


def test_scans_outside_trading_world_are_ignored(tmp_path: Path) -> None:
    settings = Settings(secret=SECRET, admin_token="admin", db_path=str(tmp_path / "w.db"),
                        mojang_has_joined_url="https://mojang.test", prices_cache_seconds=0,
                        trading_worlds=("abc",))
    app = create_app(settings, http_transport=httpx.MockTransport(lambda r: httpx.Response(204)))
    with TestClient(app) as c:
        body = scans(scan())
        body["world"] = "def"
        assert c.post("/v1/sign-scans", json=body, headers=token()).json()["ignored"] == 1
        body["world"] = "abc"
        assert c.post("/v1/sign-scans", json=body, headers=token()).json()["accepted"] == 1


def test_banned_reporter_is_hidden(client: TestClient) -> None:
    client.post("/v1/sign-scans", json=scans(scan()), headers=token())
    r = client.post("/v1/admin/bans", json={"uuid": UUID}, headers={"X-Admin-Token": "admin"})
    assert r.status_code == 200
    assert "signListings" not in listings(client)
