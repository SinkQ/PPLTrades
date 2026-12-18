"""Rental offers are exposed separately from current sale-price listings."""

import time
from collections.abc import Iterator
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.auth import issue_token
from app.config import Settings
from app.main import create_app

SECRET = "test-secret-0123456789"
UUID = "0123456789abcdef0123456789abcdef"
RENTAL_SIGN = ["Редстоун", "Аренда", "1 час = 1 алм", "RentalShop"]
SALE_SIGN = ["Редстоун", "2 ст - 1 алм", "", "Seller"]


@pytest.fixture
def client(tmp_path: Path) -> Iterator[TestClient]:
    settings = Settings(secret=SECRET, db_path=str(tmp_path / "rentals.db"),
                        mojang_has_joined_url="https://mojang.test", prices_cache_seconds=0)
    app = create_app(settings, http_transport=httpx.MockTransport(lambda _: httpx.Response(204)))
    with TestClient(app) as test_client:
        yield test_client


def headers() -> dict[str, str]:
    token = issue_token(SECRET, UUID, "Steve", int(time.time()) + 3600)
    return {"Authorization": f"Bearer {token}"}


def report(x: int, sign: list[str], item: str = "redstone", *, max_stack: int = 64) -> dict:
    return {
        "dimension": "minecraft:overworld",
        "x": x,
        "y": 64,
        "z": -5,
        "item": item,
        "count": 1280,
        "maxStack": max_stack,
        "distinctItems": 1,
        "signs": [sign],
    }


def send_reports(client: TestClient, *reports: dict) -> None:
    response = client.post("/v1/reports", headers=headers(), json={
        "modVersion": "1",
        "server": "mc.pepeland.net",
        "reports": list(reports),
    })
    assert response.status_code == 200


def test_rentals_are_separate_from_sale_listings_and_prices(client: TestClient) -> None:
    send_reports(client, report(10, RENTAL_SIGN), report(11, SALE_SIGN))

    rental_response = client.get("/v1/rentals")
    assert rental_response.status_code == 200
    data = rental_response.json()
    assert set(data) == {"listings"}
    [rental] = data["listings"]
    assert rental["item"] == "redstone"
    assert rental["conditions"] == ["\n".join(RENTAL_SIGN)]
    assert (rental["x"], rental["y"], rental["z"]) == (10, 64, -5)
    assert rental["lastSeen"] > 0
    assert "price" not in rental
    assert "price" not in rental_response.text

    sales = client.get("/v1/listings", params={"key": "redstone"}).json()["listings"]
    assert [sale["x"] for sale in sales] == [11]
    prices = client.get("/v1/prices").json()["items"]
    assert prices["redstone"]["week"]["n"] == 1


def test_sponge_rentals_are_hidden_even_before_reparse(client: TestClient) -> None:
    signs = [["Губки Аренда", "64.шт - 1.АБ/ч", "-=-=-=-=-=-=-=-", "Trader1"],
             ["губки аренда", "1 губка", "1 час = 1 алм", "Trader2"],
             ["Губки", "1 шт - 5 АБ", "", "Trader3"]]
    split = report(13, signs[2], "sponge")
    split["signs"].append(["Аренда", "", "", ""])
    send_reports(client, *(report(10 + i, sign, "sponge") for i, sign in enumerate(signs)), split)
    assert client.get("/v1/prices").json()["items"]["sponge"]["week"]["n"] == 1
    db = client.app.state.db
    db._tx(lambda c: c.execute("UPDATE reports SET price_per_item=1 WHERE x IN (10,11,13)"))
    assert [r["x"] for r in client.get("/v1/listings?key=sponge").json()["listings"]] == [12]
    db.reparse_all()
    assert client.get("/v1/prices").json()["items"]["sponge"]["week"]["n"] == 1


def test_only_latest_current_rental_state_is_returned(client: TestClient) -> None:
    send_reports(client, report(10, RENTAL_SIGN))
    assert len(client.get("/v1/rentals").json()["listings"]) == 1

    send_reports(client, report(10, SALE_SIGN))
    assert client.get("/v1/rentals").json()["listings"] == []


def test_newer_sign_scan_in_another_generation_hides_old_rental(client: TestClient) -> None:
    send_reports(client, report(10, RENTAL_SIGN))
    scan_response = client.post("/v1/sign-scans", headers=headers(), json={
        "modVersion": "1",
        "server": "mc.pepeland.net",
        "dimension": "minecraft:overworld",
        "scans": [{
            "x": 10, "y": 64, "z": -5, "item": "redstone", "maxStack": 64,
            "signs": [SALE_SIGN],
        }],
    })
    assert scan_response.status_code == 200
    with client.app.state.db._lock:
        report_generation = client.app.state.db._conn.execute(
            "SELECT generation FROM reports WHERE x=10 ORDER BY id DESC LIMIT 1"
        ).fetchone()[0]
        scan_generation = client.app.state.db._conn.execute(
            "SELECT generation FROM sign_scans WHERE x=10"
        ).fetchone()[0]
    assert scan_generation != report_generation
    assert client.get("/v1/rentals").json()["listings"] == []


def test_sold_out_variant_is_not_a_rental_offer(client: TestClient) -> None:
    send_reports(client, report(10, RENTAL_SIGN))
    client.app.state.db._tx(lambda conn: conn.execute(
        "UPDATE reports SET variant='sold_out' WHERE x=10"
    ))
    assert client.get("/v1/rentals").json()["listings"] == []


def test_sale_sign_with_duration_is_not_misclassified_as_rental(client: TestClient) -> None:
    timed_potion_sign = ["Ночное зрение", "8 мин", "2 алм", "Seller"]
    send_reports(client, report(12, timed_potion_sign, item="potion", max_stack=1))
    assert client.get("/v1/rentals").json()["listings"] == []
