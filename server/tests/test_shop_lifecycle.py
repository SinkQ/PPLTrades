import threading
from collections.abc import Iterator
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app import config
from app.config import Settings
from app.db import Database
from app.main import create_app
from app.shop import ShopStore
from tests.test_api import MOJANG_URL, SECRET, make_client, mojang_handler, token


@pytest.fixture
def client(tmp_path: Path) -> Iterator[TestClient]:
    settings = Settings(
        secret=SECRET,
        db_path=str(tmp_path / "shop-lifecycle.db"),
        mojang_has_joined_url=MOJANG_URL,
        prices_cache_seconds=0,
    )
    with make_client(settings, {}) as test_client:
        yield test_client


def assert_no_store(response: httpx.Response) -> None:
    assert response.headers["cache-control"] == "no-store"


def test_shop_success_and_auth_failures_are_no_store(client: TestClient) -> None:
    unauthenticated = client.get("/v1/shop")
    assert unauthenticated.status_code == 401
    assert_no_store(unauthenticated)

    authenticated = client.get("/v1/shop", headers=token())
    assert authenticated.status_code == 200
    assert_no_store(authenticated)


def test_shop_validation_and_rate_limit_failures_are_no_store(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    invalid_query = client.get("/v1/shop/events?limit=201", headers=token())
    assert invalid_query.status_code == 400
    assert_no_store(invalid_query)

    invalid_body = client.post("/v1/shop/events/ack", headers=token(), json={"upTo": -1})
    assert invalid_body.status_code == 400
    assert_no_store(invalid_body)

    monkeypatch.setattr(config, "SHOP_PER_MINUTE_PER_ACCOUNT", 0)
    rate_limited = client.get("/v1/shop", headers=token())
    assert rate_limited.status_code == 429
    assert_no_store(rate_limited)


def test_shop_bearer_api_does_not_apply_cookie_csrf_policy(client: TestClient) -> None:
    response = client.post(
        "/v1/shop/events/ack",
        headers={
            **token(),
            "Origin": "https://attacker.example",
            "Sec-Fetch-Site": "cross-site",
        },
        json={"upTo": 0},
    )
    assert response.status_code == 200
    assert_no_store(response)


def test_shop_unhandled_failure_is_no_store(client: TestClient, monkeypatch: pytest.MonkeyPatch) -> None:
    def fail_overview(_: str) -> dict:
        raise RuntimeError("injected shop failure")

    monkeypatch.setattr(client.app.state.shop, "overview", fail_overview)
    response = client.get("/v1/shop", headers=token())
    assert response.status_code == 500
    assert_no_store(response)


def test_shop_body_limit_failure_is_no_store(client: TestClient) -> None:
    response = client.post(
        "/v1/shop/events/ack",
        headers={**token(), "Content-Length": str(config.MAX_BODY_BYTES + 1)},
        content=b"{}",
    )
    assert response.status_code == 413
    assert_no_store(response)


def test_shop_purge_runs_when_report_retention_is_disabled(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    settings = Settings(
        secret=SECRET,
        db_path=str(tmp_path / "shop-purge.db"),
        mojang_has_joined_url=MOJANG_URL,
        retention_days=0,
    )
    shop_purged = threading.Event()
    report_purge_calls: list[int] = []
    original_shop_purge = ShopStore.purge
    original_report_purge = Database.purge_older_than

    def observe_shop_purge(store: ShopStore, now: int | None = None) -> int:
        result = original_shop_purge(store, now)
        shop_purged.set()
        return result

    def observe_report_purge(db: Database, cutoff: int) -> int:
        report_purge_calls.append(cutoff)
        return original_report_purge(db, cutoff)

    monkeypatch.setattr(ShopStore, "purge", observe_shop_purge)
    monkeypatch.setattr(Database, "purge_older_than", observe_report_purge)
    app = create_app(settings, http_transport=httpx.MockTransport(mojang_handler({})))
    with TestClient(app) as client:
        assert client.get("/v1/health").status_code == 200
        assert shop_purged.wait(5)
        assert report_purge_calls == []
