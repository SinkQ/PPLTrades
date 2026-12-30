import base64
import io
import sqlite3
import threading
import time
from collections.abc import Iterator
from contextlib import closing
from dataclasses import replace
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient
from PIL import Image, PngImagePlugin

from app.auth import issue_token
from app.config import Settings
from app.db import Database
from app.main import create_app

SECRET = "test-secret-0123456789"
ADMIN = "admin-token"
UUID = "0123456789abcdef0123456789abcdef"
MOJANG_URL = "https://mojang.test/hasJoined"


def mojang_handler(joined: dict[str, str]):
    """Mock session server: `joined` maps serverId -> username that joined."""

    def handler(request: httpx.Request) -> httpx.Response:
        sid = request.url.params.get("serverId")
        user = request.url.params.get("username")
        if joined.get(sid) == user:
            return httpx.Response(200, json={"id": UUID, "name": user})
        return httpx.Response(204)

    return handler


@pytest.fixture
def settings(tmp_path: Path) -> Settings:
    return Settings(
        secret=SECRET,
        admin_token=ADMIN,
        db_path=str(tmp_path / "test.db"),
        mojang_has_joined_url=MOJANG_URL,
        prices_cache_seconds=0,
        trust_proxy_headers=True,
        trusted_proxy_networks=("192.0.2.10/32",),
    )


@pytest.fixture
def joined() -> dict[str, str]:
    return {}


def make_client(settings: Settings, joined: dict[str, str], *, peer: str = "192.0.2.10") -> TestClient:
    app = create_app(settings, http_transport=httpx.MockTransport(mojang_handler(joined)))
    return TestClient(app, client=(peer, 50000))


@pytest.fixture
def client(settings: Settings, joined: dict[str, str]) -> Iterator[TestClient]:
    with make_client(settings, joined) as c:
        yield c


def token(uuid: str = UUID, name: str = "Steve") -> dict[str, str]:
    return {"Authorization": f"Bearer {issue_token(SECRET, uuid, name, int(time.time()) + 3600)}"}


def report(x: int = 10, sign: list[str] | None = None, item: str = "redstone") -> dict:
    return {
        "dimension": "minecraft:overworld", "x": x, "y": 64, "z": -5,
        "item": item, "count": 1280, "maxStack": 64, "distinctItems": 1,
        "signs": [sign or ["Редстоун", "2 ст - 1 алм", "", "MrGrand434"]],
    }


def report_counts(response: dict) -> dict:
    """The fields every mod version reads; the optional seller state ("shop") is checked separately."""
    response = dict(response)
    shop = response.pop("shop", None)
    assert shop is None or set(shop) == {"tracked", "unread"}
    return response


def body(*reports: dict, server: str = "mc.pepeland.net") -> dict:
    return {"modVersion": "1", "server": server, "reports": list(reports)}


def map_preview(size: tuple[int, int] = (128, 128)) -> str:
    image = Image.new("RGBA", size, (30, 90, 140, 255))
    metadata = PngImagePlugin.PngInfo()
    metadata.add_text("private", "strip this")
    output = io.BytesIO()
    image.save(output, format="PNG", pnginfo=metadata)
    return base64.b64encode(output.getvalue()).decode("ascii")


def test_health(client: TestClient) -> None:
    assert client.get("/v1/health").json() == {"ok": True}


@pytest.mark.parametrize("hidden", [("bundle", "red_bundle"), ("shulker_box", "blue_shulker_box")])
def test_containers_hidden_without_losing_barrel_state(client: TestClient, settings: Settings, hidden) -> None:
    entries = [report(10), report(11)] + [
        report(x, ["Мешок", "1 шт - 2 алм", "", "Seller"], item)
        for x, item in zip((10, 12), hidden)
    ]
    assert client.post("/v1/reports", headers=token(), json=body(*entries)).json()["accepted"] == 4
    # Simulate already-priced historical data, independent of today's sign parser.
    with closing(sqlite3.connect(settings.db_path)) as db, db:
        db.execute("UPDATE reports SET item=?, variant='', price_per_item=2 WHERE x=10 AND id=(SELECT MAX(id) FROM reports WHERE x=10)", (hidden[0],))
        db.execute("UPDATE reports SET item=?, variant='', price_per_item=2 WHERE x=12", (hidden[1],))
    prices = client.get("/v1/prices").json()["items"]
    assert "redstone" in prices
    market = client.get("/v1/stats").json()
    assert market["kpi"]["listings"] == 1
    assert [lot["x"] for lot in client.get("/v1/listings", params={"key": "redstone"}).json()["listings"]] == [11]
    for item in hidden:
        assert item not in prices and item not in market["stock"]
        assert all(item not in point["medians"] for point in market["days"])
        assert client.get("/v1/history", params={"key": item}).json()["points"] == []
        assert client.get("/v1/listings", params={"key": item}).json()["listings"] == []
    with closing(sqlite3.connect(settings.db_path)) as db:
        assert db.execute("SELECT COUNT(*) FROM reports WHERE item IN (?,?) AND price_per_item=2", hidden).fetchone() == (2,)


def test_map_art_bundle_has_its_own_public_price_key(client: TestClient) -> None:
    map_art = {
        **report(x=20, item="bundle", sign=["Мап-Арт «Пейзаж» / 1 мешок - 7 алм", "", "", "Seller"]),
        "count": 3, "maxStack": 1, "variant": "map_art",
        "candidates": [
            {"item": "bundle", "count": 12, "maxStack": 1},
            {"item": "bundle", "variant": "map_art", "count": 3, "maxStack": 1},
        ],
    }
    filled_map = {
        **report(x=21, item="filled_map", sign=["Карта", "1 шт - 9 алм", "", "Seller"]),
        "count": 1, "maxStack": 1,
        "candidates": [{"item": "filled_map", "count": 1, "maxStack": 1}],
    }
    response = client.post("/v1/reports", headers=token(), json=body(map_art, filled_map))
    assert response.status_code == 200 and response.json()["accepted"] == 2

    items = client.get("/v1/prices").json()["items"]
    assert items["bundle@map_art"]["hour"]["median"] == 7
    assert items["filled_map"]["hour"]["median"] == 9
    assert "bundle" not in items

    listing = client.get("/v1/listings", params={"key": "bundle@map_art"}).json()["listings"]
    assert len(listing) == 1
    assert (listing[0]["price"], listing[0]["count"], listing[0]["packSize"],
            listing[0]["packPrice"]) == (7, 3, 1, 7)
    assert client.get("/v1/listings", params={"key": "bundle"}).json()["listings"] == []
    assert len(client.get("/v1/listings", params={"key": "filled_map"}).json()["listings"]) == 1

    stats = client.get("/v1/stats").json()
    assert stats["stock"] == {}
    assert stats["kpi"]["listings"] == 0
    assert all(not point["medians"] for point in stats["days"])
    assert not any(map(any, stats["activity"]))


@pytest.mark.parametrize("retention_days", [0, 30])
def test_startup_retention(settings: Settings, joined: dict[str, str], monkeypatch: pytest.MonkeyPatch,
                           retention_days: int) -> None:
    with make_client(replace(settings, retention_days=0), joined) as client:
        response = client.post("/v1/reports", headers=token(), json=body(report()))
        assert response.status_code == 200 and response.json()["accepted"] == 1

    with closing(sqlite3.connect(settings.db_path)) as db, db:
        db.execute("UPDATE reports SET ts=?", (int(time.time()) - 400 * 86400,))

    purged = threading.Event()
    original_purge = Database.purge_older_than

    def observe_purge(db: Database, cutoff: int) -> int:
        count = original_purge(db, cutoff)
        purged.set()
        return count

    monkeypatch.setattr(Database, "purge_older_than", observe_purge)
    with make_client(replace(settings, retention_days=retention_days), joined) as client:
        assert client.get("/v1/health").status_code == 200
        if retention_days > 0:
            assert purged.wait(5)
        else:
            assert not purged.is_set()
        with closing(sqlite3.connect(settings.db_path)) as db:
            assert db.execute("SELECT COUNT(*) FROM reports").fetchone() == (int(retention_days == 0),)


def test_negative_retention_is_rejected(settings: Settings) -> None:
    with pytest.raises(ValueError, match="RETENTION_DAYS"):
        replace(settings, retention_days=-1)
    with pytest.raises(ValueError, match="SHOP_EVENT_RETENTION_DAYS"):
        replace(settings, shop_event_retention_days=-1)
    with pytest.raises(ValueError, match="SHOP_MAX_EVENTS_PER_OWNER"):
        replace(settings, shop_max_events_per_owner=-1)


def test_history_is_kept_forever_by_default(monkeypatch: pytest.MonkeyPatch) -> None:
    for name in ("RETENTION_DAYS", "SHOP_EVENT_RETENTION_DAYS", "SHOP_MAX_EVENTS_PER_OWNER"):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("SECRET", "x" * 32)
    s = Settings.from_env()
    assert (s.retention_days, s.shop_event_retention_days, s.shop_max_events_per_owner) == (0, 0, 0)


def test_full_flow(client: TestClient, joined: dict[str, str]) -> None:
    sid = client.get("/v1/auth/challenge").json()["serverId"]
    assert len(sid) == 40 and all(c in "0123456789abcdef" for c in sid)
    joined[sid] = "Steve"

    r = client.post("/v1/auth/verify", json={"username": "Steve", "serverId": sid})
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["uuid"] == UUID and data["name"] == "Steve" and data["expiresAt"] > 0
    headers = {"Authorization": f"Bearer {data['token']}"}

    # challenge is single-use
    r = client.post("/v1/auth/verify", json={"username": "Steve", "serverId": sid})
    assert r.status_code == 401 and "error" in r.json()

    r = client.post("/v1/reports", headers=headers, json=body(
        report(x=1), report(x=2, sign=["Продаю всё", "", "Kiozort", ""]),
        report(x=3, item="minecraft:redstone", sign=["Редстоун", "", "8 бл - 1 алм", "pw"]),
    ))
    assert r.status_code == 200, r.text
    assert report_counts(r.json()) == {"accepted": 3, "duplicates": 0, "unparsed": 1, "ignored": 0}

    prices = client.get("/v1/prices").json()
    assert prices["unit"] == "diamond_per_item"
    red = prices["items"]["redstone"]
    assert set(red) == {"hour", "day", "week"}
    assert red["hour"]["n"] == 2
    assert red["hour"]["min"] == 0.0078125
    assert red["hour"]["avg"] == pytest.approx((1 / 128 + 1 / 8) / 2, rel=1e-5)


def test_verify_not_joined(client: TestClient) -> None:
    sid = client.get("/v1/auth/challenge").json()["serverId"]
    r = client.post("/v1/auth/verify", json={"username": "Steve", "serverId": sid})
    assert r.status_code == 401


def test_verify_unknown_challenge(client: TestClient, joined: dict[str, str]) -> None:
    sid = "a" * 40
    joined[sid] = "Steve"
    r = client.post("/v1/auth/verify", json={"username": "Steve", "serverId": sid})
    assert r.status_code == 401


def test_bad_token(client: TestClient) -> None:
    r = client.post("/v1/reports", headers={"Authorization": "Bearer nope.nope"}, json=body(report()))
    assert r.status_code == 401
    forged = issue_token("another-secret-123456", UUID, "x", 2_000_000_000)
    r = client.post("/v1/reports", headers={"Authorization": f"Bearer {forged}"}, json=body(report()))
    assert r.status_code == 401
    expired = issue_token(SECRET, UUID, "x", 1000)
    r = client.post("/v1/reports", headers={"Authorization": f"Bearer {expired}"}, json=body(report()))
    assert r.status_code == 401
    assert client.post("/v1/reports", json=body(report())).status_code == 401


def test_wrong_server(client: TestClient) -> None:
    r = client.post("/v1/reports", headers=token(), json=body(report(), server="mc.hypixel.net"))
    assert r.status_code == 400


def test_validation(client: TestClient) -> None:
    bad = [
        report(item="Bad Item"),
        report(item="other:thing"),
        {**report(), "x": 40_000_000},
        {**report(), "y": 5000},
        {**report(), "count": 0},
        {**report(), "maxStack": 100},
        {**report(), "signs": []},
        {**report(), "signs": [["a", "b", "c", "d", "e"]]},
        {**report(), "signs": [["x" * 91]]},
        {**report(), "dimension": "overworld"},
    ]
    for rep in bad:
        r = client.post("/v1/reports", headers=token(), json=body(rep))
        assert r.status_code == 400, rep
    assert client.post("/v1/reports", headers=token(), json=body()).status_code == 400
    many = body(*[report(x=i) for i in range(51)])
    assert client.post("/v1/reports", headers=token(), json=many).status_code == 400


def test_short_sign_padded(client: TestClient) -> None:
    r = client.post("/v1/reports", headers=token(), json=body({**report(), "signs": [["1 шт - 2 алм"]]}))
    assert r.json()["accepted"] == 1
    reps = client.get("/v1/admin/reports", headers={"X-Admin-Token": ADMIN}).json()["reports"]
    assert reps[0]["signs"] == [["1 шт - 2 алм", "", "", ""]]
    assert reps[0]["price_per_item"] == 2


def test_body_too_large(client: TestClient) -> None:
    payload = b'{"x": "' + b"a" * 70_000 + b'"}'
    r = client.post("/v1/reports", headers={**token(), "Content-Type": "application/json"},
                    content=payload)
    assert r.status_code == 413


def test_duplicates(client: TestClient) -> None:
    r = client.post("/v1/reports", headers=token(), json=body(report(), report()))
    assert report_counts(r.json()) == {"accepted": 1, "duplicates": 1, "unparsed": 0, "ignored": 0}
    r = client.post("/v1/reports", headers=token(), json=body(report()))
    assert report_counts(r.json()) == {"accepted": 0, "duplicates": 1, "unparsed": 0, "ignored": 0}
    # different sign text is not a duplicate
    r = client.post("/v1/reports", headers=token(), json=body(report(sign=["1 шт - 1 алм"])))
    assert r.json()["accepted"] == 1
    # other account is not a duplicate
    r = client.post("/v1/reports", headers=token(uuid="f" * 32), json=body(report()))
    assert r.json()["accepted"] == 1


def confirm_map(client: TestClient, *reports: dict) -> None:
    response = client.post("/v1/reports", headers=token("a" * 32, "Alex"), json=body(*reports))
    assert response.status_code == 200 and response.json()["accepted"] == len(reports)


def test_filled_map_preview_is_sanitized_and_listed(client: TestClient) -> None:
    preview = map_preview()
    response = client.post(
        "/v1/reports", headers=token(),
        json=body({**report(item="filled_map"), "mapPreview": preview}),
    )
    assert response.status_code == 200
    assert response.json()["accepted"] == 1
    confirm_map(client, {**report(item="filled_map"), "mapPreview": preview})

    listings = client.get(
        "/v1/listings", params={"key": "filled_map", "includeMapPreviews": "true"},
    ).json()["listings"]
    assert len(listings) == 1
    normalized = listings[0]["mapPreview"]
    assert normalized != preview
    decoded = base64.b64decode(normalized, validate=True)
    with Image.open(io.BytesIO(decoded)) as image:
        assert image.format == "PNG" and image.size == (128, 128)
        assert image.info == {}

    changed = client.post("/v1/reports", headers=token(), json=body(report(item="redstone")))
    assert changed.status_code == 200 and changed.json()["accepted"] == 1
    assert client.get("/v1/listings", params={"key": "filled_map"}).json()["listings"] == []
    current = client.get("/v1/listings", params={"key": "redstone"}).json()["listings"]
    assert len(current) == 1 and "mapPreview" not in current[0]


def test_preview_only_refresh_does_not_break_duplicate_dedup(client: TestClient) -> None:
    map_report = report(item="filled_map")
    first = client.post("/v1/reports", headers=token(), json=body(map_report))
    assert first.status_code == 200 and first.json()["accepted"] == 1

    refreshed = client.post(
        "/v1/reports", headers=token(),
        json=body({**map_report, "mapPreview": map_preview()}),
    )
    assert refreshed.status_code == 200
    assert report_counts(refreshed.json()) == {"accepted": 0, "duplicates": 1, "unparsed": 0, "ignored": 0}
    confirm_map(client, {**map_report, "mapPreview": map_preview()})
    listings = client.get(
        "/v1/listings", params={"key": "filled_map", "includeMapPreviews": "true"},
    ).json()["listings"]
    assert listings[0]["mapPreview"]


@pytest.mark.parametrize("preview", [
    "not base64",
    "data:image/png;base64,AAAA",
    123,
    pytest.param(map_preview((64, 64)), id="wrong-dimensions"),
    pytest.param(base64.b64encode(b"\x89PNG\r\n\x1a\ninvalid").decode("ascii"), id="invalid-png"),
    pytest.param("A" * 32_769, id="too-long"),
])
def test_invalid_optional_map_preview_does_not_reject_report(
    client: TestClient, preview: object,
) -> None:
    response = client.post(
        "/v1/reports", headers=token(),
        json=body({**report(item="filled_map"), "mapPreview": preview}),
    )
    assert response.status_code == 200 and response.json()["accepted"] == 1
    listings = client.get(
        "/v1/listings", params={"key": "filled_map", "includeMapPreviews": "true"},
    ).json()["listings"]
    assert len(listings) == 1 and "mapPreview" not in listings[0]


def test_preview_is_only_stored_for_resolved_filled_map(client: TestClient) -> None:
    response = client.post(
        "/v1/reports", headers=token(),
        json=body({**report(item="redstone"), "mapPreview": map_preview()}),
    )
    assert response.status_code == 200 and response.json()["accepted"] == 1
    listing = client.get("/v1/listings", params={"key": "redstone"}).json()["listings"][0]
    assert "mapPreview" not in listing


def test_report_rate_limit(settings: Settings, joined: dict[str, str]) -> None:
    with make_client(replace(settings, reports_per_hour_per_account=5), joined) as c:
        r = c.post("/v1/reports", headers=token(), json=body(*[report(x=i) for i in range(4)]))
        assert r.status_code == 200
        r = c.post("/v1/reports", headers=token(), json=body(report(x=10), report(x=11)))
        assert r.status_code == 429
        r = c.post("/v1/reports", headers=token(), json=body(report(x=12)))
        assert r.status_code == 200


def test_ip_rate_limit_uses_forwarded_for(settings: Settings, joined: dict[str, str]) -> None:
    with make_client(replace(settings, reports_per_hour_per_ip=2), joined) as c:
        h = {**token(), "X-Forwarded-For": "198.51.100.4"}
        assert c.post("/v1/reports", headers=h, json=body(report(x=1), report(x=2))).status_code == 200
        assert c.post("/v1/reports", headers=h, json=body(report(x=3))).status_code == 429
        h2 = {**token(), "X-Forwarded-For": "198.51.100.8"}
        assert c.post("/v1/reports", headers=h2, json=body(report(x=3))).status_code == 200


@pytest.mark.parametrize(("peer", "headers"), [
    ("192.0.2.11", ["198.51.100.4", "198.51.100.8"]),
    ("192.0.2.10", ["198.51.100.4, 192.0.2.10", "198.51.100.8, 192.0.2.10"]),
    ("192.0.2.10", ["not-an-ip", "also-not-an-ip"]),
])
def test_ip_rate_limit_falls_back_to_peer(settings, joined, peer, headers):
    with make_client(replace(settings, auth_per_minute_per_ip=1), joined, peer=peer) as c:
        statuses = [c.get("/v1/auth/challenge", headers={"X-Forwarded-For": value}).status_code
                    for value in headers]
        assert statuses == [200, 429]


def test_proxy_trust_is_opt_in(monkeypatch):
    monkeypatch.delenv("TRUST_PROXY_HEADERS", raising=False)
    monkeypatch.delenv("TRUSTED_PROXY_NETWORKS", raising=False)
    monkeypatch.setenv("SECRET", SECRET)
    settings = Settings.from_env()
    assert not settings.trust_proxy_headers
    assert not settings.trusted_proxy_networks


def test_auth_rate_limit(settings: Settings, joined: dict[str, str]) -> None:
    with make_client(replace(settings, auth_per_minute_per_ip=3), joined) as c:
        codes = [c.get("/v1/auth/challenge").status_code for _ in range(4)]
        assert codes == [200, 200, 200, 429]


def test_admin_disabled_without_token(settings: Settings, joined: dict[str, str]) -> None:
    with make_client(replace(settings, admin_token=""), joined) as c:
        assert c.get("/v1/admin/bans", headers={"X-Admin-Token": ""}).status_code == 404


def test_admin_auth(client: TestClient) -> None:
    assert client.get("/v1/admin/bans").status_code == 401
    assert client.get("/v1/admin/bans", headers={"X-Admin-Token": "wrong"}).status_code == 401


@pytest.mark.parametrize("route", ["/v1/admin/bans", "/v1/admin/comment-reports", "/v1/admin/snapshot"])
def test_admin_responses_are_not_cacheable(client: TestClient, route: str) -> None:
    for headers, status in [({}, 401), ({"X-Admin-Token": ADMIN}, 200)]:
        result = client.get(route, headers=headers)
        assert result.status_code == status
        assert result.headers["cache-control"] == "no-store"


def test_admin_ban(client: TestClient, joined: dict[str, str]) -> None:
    admin = {"X-Admin-Token": ADMIN}
    client.post("/v1/reports", headers=token(), json=body(report()))
    assert "redstone" in client.get("/v1/prices").json()["items"]

    dashed = f"{UUID[:8]}-{UUID[8:12]}-{UUID[12:16]}-{UUID[16:20]}-{UUID[20:]}"
    r = client.post("/v1/admin/bans", headers=admin, json={"uuid": dashed, "reason": "spam"})
    assert r.status_code == 200
    assert client.get("/v1/admin/bans", headers=admin).json()["bans"][0]["uuid"] == UUID

    # excluded from stats immediately, new reports and auth rejected
    assert client.get("/v1/prices").json()["items"] == {}
    assert client.post("/v1/reports", headers=token(), json=body(report(x=99))).status_code == 403
    sid = client.get("/v1/auth/challenge").json()["serverId"]
    joined[sid] = "Steve"
    r = client.post("/v1/auth/verify", json={"username": "Steve", "serverId": sid})
    assert r.status_code == 403

    assert client.delete(f"/v1/admin/bans/{UUID}", headers=admin).json()["removed"] is True
    assert "redstone" in client.get("/v1/prices").json()["items"]


def test_admin_reports_delete_reparse_unparsed(client: TestClient) -> None:
    admin = {"X-Admin-Token": ADMIN}
    other = "e" * 32
    client.post("/v1/reports", headers=token(), json=body(
        report(x=1), report(x=2, sign=["Бесплатно"]), report(x=3, sign=["Бесплатно"])))
    client.post("/v1/reports", headers=token(uuid=other), json=body(report(x=1)))

    reps = client.get("/v1/admin/reports", params={"uuid": UUID}, headers=admin).json()["reports"]
    assert len(reps) == 3
    reps = client.get("/v1/admin/reports", params={"limit": 1}, headers=admin).json()["reports"]
    assert len(reps) == 1

    unparsed = client.get("/v1/admin/unparsed", headers=admin).json()["unparsed"]
    assert unparsed[0]["count"] == 2 and unparsed[0]["signs"] == [["Бесплатно", "", "", ""]]

    r = client.post("/v1/admin/reparse", headers=admin).json()
    assert r == {"total": 4, "parsed": 2, "unparsed": 2, "changed": 0}

    assert client.delete("/v1/admin/reports", params={"uuid": UUID}, headers=admin).json() == {"deleted": 3}
    reps = client.get("/v1/admin/reports", headers=admin).json()["reports"]
    assert [r["uuid"] for r in reps] == [other]


def test_settings_require_secret(tmp_path: Path) -> None:
    with pytest.raises(ValueError):
        Settings(secret="short", db_path=str(tmp_path / "x.db"))


def test_admin_snapshot(client: TestClient) -> None:
    import sqlite3

    client.post("/v1/reports", headers=token(), json=body(report()))
    assert client.get("/v1/admin/snapshot").status_code == 401
    r = client.get("/v1/admin/snapshot", headers={"X-Admin-Token": ADMIN})
    assert r.status_code == 200
    assert r.content.startswith(b"SQLite format 3\x00")
    assert "attachment" in r.headers["content-disposition"]
    import os
    import tempfile

    fd, tmp = tempfile.mkstemp(suffix=".db")
    os.write(fd, r.content)
    os.close(fd)
    conn = sqlite3.connect(tmp)
    assert conn.execute("SELECT COUNT(*) FROM reports").fetchone()[0] == 1
    conn.close()
    os.remove(tmp)


def test_variants_are_separate_prices(client: TestClient) -> None:
    def book(x: int, variant: str, price: str) -> dict:
        return {**report(x=x, sign=["Книга", f"1 шт - {price} алм", "", "x"], item="enchanted_book"),
                "maxStack": 1, "variant": variant}

    r = client.post("/v1/reports", headers=token(), json=body(
        book(1, "sharpness=1", "2"), book(2, "mending=1", "15"), book(3, "mending=1", "17")))
    assert r.status_code == 200 and r.json()["accepted"] == 3
    items = client.get("/v1/prices").json()["items"]
    assert items["enchanted_book@sharpness=1"]["hour"]["median"] == 2
    assert items["enchanted_book@mending=1"]["hour"]["median"] == 16
    assert "enchanted_book" not in items

    bad = client.post("/v1/reports", headers=token(), json=body(book(4, "Drop Table", "1")))
    assert bad.status_code == 400


def test_migration_adds_variant_column(tmp_path) -> None:
    import sqlite3

    from app.db import Database

    path = str(tmp_path / "old.db")
    conn = sqlite3.connect(path)
    conn.execute("CREATE TABLE reports (id INTEGER PRIMARY KEY, ts INTEGER, uuid TEXT, name TEXT, ip TEXT, "
                 "server TEXT, dimension TEXT, x INTEGER, y INTEGER, z INTEGER, item TEXT, count INTEGER, "
                 "max_stack INTEGER, distinct_items INTEGER, signs_json TEXT, price_per_item REAL, "
                 "parse_error TEXT, mod_version TEXT)")
    conn.execute("INSERT INTO reports VALUES (1, 100, 'u', 'n', 'ip', 's', 'minecraft:overworld', 0, 0, 0, "
                 "'enchanted_book', 1, 1, 1, '[]', 5.0, NULL, '1')")
    conn.commit()
    conn.close()
    db = Database(path)
    rows = db.price_rows_since(0)
    assert rows[0].item == "enchanted_book" and rows[0].price == 5.0
    db.close()
    conn = sqlite3.connect(path)
    columns = {row[1] for row in conn.execute("PRAGMA table_info(reports)")}
    conn.close()
    assert "ip" not in columns and "variant" in columns and "map_preview" in columns


def test_public_site_endpoints(client: TestClient) -> None:
    client.post("/v1/reports", headers=token(), json=body(
        report(x=1), report(x=2, sign=["Редстоун", "1 ст - 1 алм", "", "Seller"])))
    client.post("/v1/reports", headers=token(uuid="b" * 32, name="Alex"), json=body(report(x=1)))

    ov = client.get("/v1/overview").json()
    assert ov["reports"] == 3 and ov["listings"] == 2 and ov["reporters"] == 2 and ov["items"] == 1
    assert ov["lastReportAt"] is not None

    lst = client.get("/v1/listings", params={"key": "redstone"}).json()["listings"]
    assert len(lst) == 2
    assert lst[0]["price"] == 1 / 128 and lst[0]["reporters"] == 2  # sorted by price, x=1 seen by both
    assert lst[1]["signs"][0][3] == "Seller" and lst[1]["maxStack"] == 64
    assert all("world" not in listing for listing in lst)  # legacy blank world IDs aren't highlightable
    assert "uuid" not in lst[0] and "name" not in lst[0]  # reporters stay private

    for rng in ("day", "week", "month"):
        h = client.get("/v1/history", params={"key": "redstone", "range": rng}).json()
        assert h["points"] and h["points"][-1]["n"] == 2

    assert client.get("/v1/history", params={"key": "nope", "range": "day"}).json()["points"] == []
    assert client.get("/v1/history", params={"key": "redstone", "range": "year"}).status_code == 400
    assert client.get("/v1/listings", params={"key": "Bad Key!"}).status_code == 400


def test_listings_legacy_shape_and_bounded_stable_keyset_pages(
    client: TestClient, settings: Settings,
) -> None:
    assert client.post(
        "/v1/reports", headers=token(),
        json=body(*[report(x=x) for x in range(10, 15)]),
    ).json()["accepted"] == 5
    with closing(sqlite3.connect(settings.db_path)) as db, db:
        db.execute(
            "UPDATE reports SET price_per_item=CASE WHEN x<13 THEN 1.0 ELSE 2.0 END "
            "WHERE item='redstone'"
        )

    first = client.get("/v1/listings", params={"key": "redstone", "limit": 2}).json()
    assert set(first) == {"key", "listings", "nextCursor"}
    assert first["key"] == "redstone" and first["nextCursor"]
    assert [listing["x"] for listing in first["listings"]] == [10, 11]
    assert "mapPreview" not in first["listings"][0]
    assert {"dimension", "x", "y", "z", "price", "count", "maxStack", "signs",
            "lastSeen", "reporters"} <= first["listings"][0].keys()

    second = client.get(
        "/v1/listings", params={"key": "redstone", "limit": 2, "cursor": first["nextCursor"]},
    ).json()
    assert [listing["x"] for listing in second["listings"]] == [12, 13]
    assert second["nextCursor"]
    third = client.get(
        "/v1/listings", params={"key": "redstone", "limit": 2, "cursor": second["nextCursor"]},
    ).json()
    assert [listing["x"] for listing in third["listings"]] == [14]
    assert third["nextCursor"] is None

    assert client.get(
        "/v1/listings", params={"key": "redstone", "cursor": "not-a-cursor"},
    ).status_code == 400
    assert client.get(
        "/v1/listings", params={"key": "redstone", "limit": 251},
    ).status_code == 400


def test_listing_history_is_scoped_public_and_excludes_bans_and_rentals(
    client: TestClient, settings: Settings, monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = int(time.time())
    monkeypatch.setattr("app.main.time.time", lambda: now)
    prices = {
        1: 1.0, 2: 2.0, 3: 75.0, 4: 99.0, 5: 3.0, 6: 777.0, 7: 4.0,
        8: 88.0, 9: 66.0,
    }

    def observe(
        number: int, age: int, owner: str, *, item: str = "redstone", x: int = 100,
        world: str = "abcdef12", sign_price: str = "1 шт - 1 алм",
    ) -> str:
        uuid = f"{number:032x}"
        entry = {
            **report(x=x, item=item, sign=["Редстоун", sign_price, "", owner]),
            "world": world, "age": age,
        }
        response = client.post("/v1/reports", headers=token(uuid, f"Reporter{number}"), json=body(entry))
        assert response.status_code == 200 and response.json()["accepted"] == 1
        return uuid

    uuid_by_number = {
        1: observe(1, 600, "SellerA"),
        2: observe(2, 500, "SellerA", sign_price="2 шт - 1 алм"),
        # A different product and another sign seller at the same place stay out of scope.
        3: observe(3, 480, "SellerA", item="cobblestone"),
        4: observe(4, 450, "SellerB"),
        5: observe(5, 400, "SellerA", sign_price="3 шт - 1 алм"),
        6: observe(6, 300, "SellerA", sign_price="Аренда 1 минута - 5 алм"),
        7: observe(7, 200, "SellerA", sign_price="4 шт - 1 алм"),
        # Same coordinates elsewhere and a different barrel are both out of scope.
        8: observe(8, 100, "SellerA", world="abcdef13"),
        9: observe(9, 90, "SellerA", x=101),
    }
    with closing(sqlite3.connect(settings.db_path)) as db, db:
        for number, price in prices.items():
            db.execute("UPDATE reports SET price_per_item=? WHERE uuid=?", (price, uuid_by_number[number]))
    banned_uuid = uuid_by_number[5]
    banned = client.post(
        "/v1/admin/bans", headers={"X-Admin-Token": ADMIN},
        json={"uuid": banned_uuid, "reason": "history test"},
    )
    assert banned.status_code == 200

    response = client.get("/v1/listing-history", params={
        "key": "redstone", "range": "month", "dimension": "minecraft:overworld",
        "world": "abcdef12", "x": 100, "y": 64, "z": -5, "seller": "SellerA",
    })
    assert response.status_code == 200
    data = response.json()
    assert set(data) == {"key", "range", "generatedAt", "points"}
    assert data["key"] == "redstone" and data["range"] == "month"
    assert all(set(point) == {"t", "price"} for point in data["points"])
    assert data["points"] == [
        {"t": now - 600, "price": 1.0},
        {"t": now - 500, "price": 2.0},
        {"t": now - 200, "price": 4.0},
    ]


def test_listing_history_validates_range_seller_and_location(client: TestClient) -> None:
    params = {
        "key": "redstone", "dimension": "minecraft:overworld",
        "x": 100, "y": 64, "z": -5, "seller": "SellerA",
    }
    assert client.get("/v1/listing-history", params={**params, "range": "year"}).status_code == 400
    assert client.get("/v1/listing-history", params={**params, "seller": "not a nick"}).status_code == 400
    assert client.get("/v1/listing-history", params={**params, "x": 40_000_000}).status_code == 400


def test_map_previews_are_opt_in_and_limited_to_filled_maps(client: TestClient) -> None:
    assert client.post(
        "/v1/reports", headers=token(),
        json=body({**report(item="filled_map"), "mapPreview": map_preview()}),
    ).json()["accepted"] == 1
    default_listing = client.get("/v1/listings", params={"key": "filled_map"}).json()["listings"][0]
    assert "mapPreview" not in default_listing
    confirm_map(client, {**report(item="filled_map"), "mapPreview": map_preview()})

    opt_in = client.get(
        "/v1/listings", params={"key": "filled_map", "includeMapPreviews": "true"},
    )
    assert opt_in.status_code == 200 and opt_in.json()["listings"][0]["mapPreview"]
    assert client.get(
        "/v1/listings", params={"key": "redstone", "includeMapPreviews": "true"},
    ).status_code == 400
    assert client.get(
        "/v1/listings",
        params={"key": "filled_map", "includeMapPreviews": "true", "limit": 31},
    ).status_code == 400


def test_listing_cache_varies_by_page_and_preview_options(
    settings: Settings, joined: dict[str, str],
) -> None:
    with make_client(replace(settings, prices_cache_seconds=60), joined) as client:
        preview = map_preview()
        response = client.post(
            "/v1/reports", headers=token(),
            json=body(
                {**report(x=70, item="filled_map"), "mapPreview": preview},
                {**report(x=71, item="filled_map"), "mapPreview": preview},
            ),
        )
        assert response.status_code == 200 and response.json()["accepted"] == 2

        confirm_map(client, *[
            {**report(x=x, item="filled_map"), "mapPreview": preview} for x in (70, 71)
        ])
        one = client.get("/v1/listings", params={"key": "filled_map", "limit": 1}).json()
        two = client.get("/v1/listings", params={"key": "filled_map", "limit": 2}).json()
        assert len(one["listings"]) == 1 and len(two["listings"]) == 2
        next_page = client.get(
            "/v1/listings",
            params={"key": "filled_map", "limit": 1, "cursor": one["nextCursor"]},
        ).json()
        assert next_page["listings"][0]["x"] != one["listings"][0]["x"]
        previewed = client.get(
            "/v1/listings",
            params={"key": "filled_map", "limit": 1, "includeMapPreviews": "true"},
        ).json()
        assert previewed["listings"][0]["mapPreview"]


def test_history_updates_resolution_preserves_default_schema(client: TestClient,
                                                             monkeypatch: pytest.MonkeyPatch) -> None:
    now = int(time.time())
    headers = token()
    monkeypatch.setattr("app.main.time.time", lambda: now)

    assert client.post("/v1/reports", headers=headers, json=body(report(x=80))).json()["accepted"] == 1
    assert client.post("/v1/reports", headers=headers, json=body(empty_report(x=80))).json()["accepted"] == 1

    sampled = client.get("/v1/history", params={"key": "redstone", "range": "day"}).json()
    assert sampled == {
        "key": "redstone", "range": "day", "bucketSeconds": 3600,
        "lookbackSeconds": 6 * 3600, "points": [],
    }

    updates = client.get(
        "/v1/history", params={"key": "redstone", "range": "day", "resolution": "updates"},
    ).json()
    start = now - 86400
    assert set(updates) == {"key", "range", "resolution", "generatedAt", "lookbackSeconds", "points"}
    assert updates["key"] == "redstone" and updates["range"] == "day"
    assert updates["resolution"] == "updates" and updates["generatedAt"] == now
    assert updates["lookbackSeconds"] == 6 * 3600
    assert updates["points"] == [
        {"t": start, "min": None, "avg": None, "median": None, "n": 0, "updates": 0},
        {"t": now, "min": None, "avg": None, "median": None, "n": 0, "updates": 2},
    ]


def test_listing_includes_verified_actual_pack_fields_and_world(client: TestClient) -> None:
    response = client.post(
        "/v1/reports", headers=token(),
        json=body({**report(x=30, item="glass", sign=["Стекло", "1 стак — 1 алм", "", "Seller"]),
                   "world": "abcdef12"}),
    )
    assert response.status_code == 200
    listing = client.get("/v1/listings", params={"key": "glass"}).json()["listings"][0]
    assert (listing["packSize"], listing["packPrice"], listing["signIndex"]) == (64, 1, 0)
    assert listing["world"] == "abcdef12"
    assert listing["price"] == 1 / 64


def test_listing_pack_terms_use_exact_candidate_slot_size(client: TestClient) -> None:
    rep = {**report(x=31, item="redstone_block", sign=["Редстоун блоки", "2 слота - 1 алм", "", "Seller"]),
           "candidates": [{"item": "redstone_block", "count": 192, "maxStack": 64, "slotSize": 8}]}
    assert client.post("/v1/reports", headers=token(), json=body(rep)).json()["accepted"] == 1
    listing = client.get("/v1/listings", params={"key": "redstone_block"}).json()["listings"][0]
    assert (listing["packSize"], listing["packPrice"]) == (16, 1)
    assert listing["price"] == 1 / 16

    wrong_slot = {**report(x=32, item="redstone_block",
                           sign=["Редстоун блоки", "2 слота - 1 алм", "", "Seller"]),
                  "candidates": [{"item": "other_item", "count": 1, "maxStack": 64, "slotSize": 8},
                                 {"item": "redstone_block", "count": 192, "maxStack": 64}]}
    assert client.post("/v1/reports", headers=token(uuid="b" * 32), json=body(wrong_slot)).json()["accepted"] == 1
    listing = next(x for x in client.get("/v1/listings", params={"key": "redstone_block"}).json()["listings"]
                   if x["x"] == 32)
    assert listing["price"] == 1 / 128
    assert not {"packSize", "packPrice", "signIndex"} & listing.keys()


def test_listing_omits_actual_terms_when_slot_or_price_is_untrusted(client: TestClient) -> None:
    rep = report(x=33, item="redstone_block", sign=["Редстоун блоки", "2 слота - 1 алм", "", "Seller"])
    assert client.post("/v1/reports", headers=token(), json=body(rep)).json()["accepted"] == 1
    listing = client.get("/v1/listings", params={"key": "redstone_block"}).json()["listings"][0]
    assert listing["price"] == 1 / 128
    assert not {"packSize", "packPrice", "signIndex"} & listing.keys()

    db = client.app.state.db
    with db._lock:
        db._conn.execute("UPDATE reports SET price_per_item=? WHERE x=?", (0.02, 33))
    listing = client.get("/v1/listings", params={"key": "redstone_block"}).json()["listings"][0]
    assert listing["price"] == 0.02
    assert not {"packSize", "packPrice", "signIndex"} & listing.keys()


def test_listings_follow_barrel_owner_change(client: TestClient) -> None:
    client.post("/v1/reports", headers=token(), json=body(report(x=7)))  # redstone
    client.post("/v1/reports", headers=token(uuid="c" * 32, name="New"), json=body(
        report(x=7, item="cobblestone", sign=["Булыжник", "1 ст - 1 алм", "", "NewOwner"])))
    assert client.get("/v1/listings", params={"key": "redstone"}).json()["listings"] == []
    cob = client.get("/v1/listings", params={"key": "cobblestone"}).json()["listings"]
    assert len(cob) == 1 and cob[0]["signs"][0][3] == "NewOwner"
    items = client.get("/v1/prices").json()["items"]
    assert "redstone" not in items and "cobblestone" in items


def test_product_chosen_by_sign(client: TestClient) -> None:
    rep = {**report(x=9, item="wind_charge", sign=["порыв ветра 1", "1шт-45аб", "Dyoma_5o", ""]),
           "candidates": [
               {"item": "wind_charge", "count": 6, "maxStack": 64},
               {"item": "breeze_rod", "count": 3, "maxStack": 64},
               {"item": "enchanted_book", "variant": "wind_burst=1", "count": 1, "maxStack": 1}]}
    assert client.post("/v1/reports", headers=token(), json=body(rep)).json()["accepted"] == 1
    items = client.get("/v1/prices").json()["items"]
    assert "wind_charge" not in items
    assert items["enchanted_book@wind_burst=1"]["hour"]["median"] == 405
    stored = client.get("/v1/admin/reports", headers={"X-Admin-Token": ADMIN}).json()["reports"][0]
    assert stored["item"] == "enchanted_book" and stored["candidates_json"]
    r = client.post("/v1/admin/reparse", headers={"X-Admin-Token": ADMIN}).json()
    assert r["changed"] == 0  # the choice is stable on reparse


def test_reparse_moves_legacy_netherite_block_to_correct_listing(client: TestClient) -> None:
    rep = report(x=90, item="netherite_ingot", sign=["Незеритовый бл", "Незерит", "1шт - 45аб", "Zadenda1"])
    rep["candidates"] = [
        {"item": "netherite_ingot", "count": 5, "maxStack": 64},
        {"item": "netherite_block", "count": 1, "maxStack": 64},
    ]
    assert client.post("/v1/reports", headers=token(), json=body(rep)).json()["accepted"] == 1
    # Simulate the old persisted classification without altering the observed sign/candidates.
    client.app.state.db._tx(lambda conn: conn.execute(
        "UPDATE reports SET item='netherite_ingot', count=5 WHERE item='netherite_block'",
    ))
    result = client.post("/v1/admin/reparse", headers={"X-Admin-Token": ADMIN})
    assert result.status_code == 200 and result.json()["changed"] == 1
    assert client.get("/v1/listings", params={"key": "netherite_ingot"}).json()["listings"] == []
    listings = client.get("/v1/listings", params={"key": "netherite_block"}).json()["listings"]
    assert len(listings) == 1
    assert client.get("/v1/prices").json()["items"]["netherite_block"]["hour"]["median"] == 405


@pytest.mark.parametrize(("item", "count", "price", "sign"), [
    ("wind_charge", 11, 261, ["порыв ветра 1", "1 шт - 29 аб", "", "Seller"]),
    ("light_blue_stained_glass_pane", 9, 72, ["Губки", "", "1 шт 8 АБ!!!", "Seller"]),
])
def test_reparse_removes_display_stock_from_prices(client, item, count, price, sign):
    rep = {**report(item=item, sign=sign), "count": count,
           "candidates": [{"item": item, "count": count, "maxStack": 64}]}
    result = client.post("/v1/reports", headers=token(), json=body(rep)).json()
    assert result["accepted"] == result["unparsed"] == 1
    client.app.state.db._tx(lambda conn: conn.execute(
        "UPDATE reports SET item=?, variant='', count=?, price_per_item=?, parse_error=NULL", (item, count, price)))
    assert client.get("/v1/prices").json()["items"][item]["week"]["median"] == price
    assert client.post("/v1/admin/reparse", headers={"X-Admin-Token": ADMIN}).json()["changed"] == 1
    assert item not in client.get("/v1/prices").json()["items"]
    assert not client.get("/v1/listings", params={"key": item}).json()["listings"]


def test_mismatched_shop_signs_do_not_price_filler(client: TestClient) -> None:
    reports = []
    cases = (
        ("nautilus_shell", ["Трезубец", "Фул чар", "1шт - 18аб", "Seller"]),
        ("spruce_sapling", ["Незеритовые", "мечи", "1 шт - 20 аб", "Seller"]),
        ("wind_charge", ["Булава-1 шт.", "8 АБ", "", "Seller"]),
        ("magenta_stained_glass_pane", ["Фулл меч", "45 алм- 1 шт", "", "Seller"]),
    )
    for x, (item, sign) in enumerate(cases):
        rep = report(x=x, item=item, sign=sign)
        rep["candidates"] = [{"item": item, "count": 1, "maxStack": 64}]
        reports.append(rep)
    response = client.post("/v1/reports", headers=token(), json=body(*reports))
    assert report_counts(response.json()) == {"accepted": 4, "duplicates": 0, "unparsed": 4, "ignored": 0}
    assert not client.get("/v1/prices").json()["items"]
    for item, _ in cases:
        assert client.get("/v1/listings", params={"key": item}).json()["listings"] == []
    assert client.post("/v1/admin/reparse", headers={"X-Admin-Token": ADMIN}).json()["changed"] == 0


def test_ambiguous_barrel_invalidates_old_listing_and_can_restock(client: TestClient) -> None:
    sign = ["1 шт - 1 алм", "", "", "Seller"]
    stock = {**report(x=9, sign=sign), "candidates": [{"item": "redstone", "count": 10, "maxStack": 64}]}
    mixed = {**stock, "candidates": [
        {"item": "redstone", "count": 10, "maxStack": 64},
        {"item": "paper", "count": 64, "maxStack": 64},
    ]}
    listings = lambda: client.get("/v1/listings", params={"key": "redstone"}).json()["listings"]
    admin = {"X-Admin-Token": ADMIN}
    assert client.post("/v1/reports", headers=token(), json=body(stock)).json()["accepted"] == 1
    assert len(listings()) == 1
    assert client.post("/v1/reports", headers=token(), json=body(mixed)).json()["unparsed"] == 1
    assert client.post("/v1/admin/reparse", headers=admin).json()["changed"] == 0
    stored = client.get("/v1/admin/reports", headers=admin).json()["reports"][0]
    assert stored["variant"] == "unresolved" and stored["price_per_item"] is None
    assert listings() == []
    assert client.post("/v1/reports", headers=token(), json=body(stock)).json()["accepted"] == 1
    assert client.post("/v1/admin/reparse", headers=admin).json()["changed"] == 0
    assert len(listings()) == 1


def test_trading_world_filter(settings: Settings, joined: dict[str, str]) -> None:
    trade, other = "a1b2c3d4e5f60718", "ffff000011112222"
    with make_client(replace(settings, trading_worlds=(trade,)), joined) as c:
        assert c.get("/v1/config").json() == {"tradingWorlds": [trade], "observationProtocol": 2}
        r = c.post("/v1/reports", headers=token(), json=body(
            {**report(x=1), "world": trade},
            {**report(x=1, sign=["Редстоун", "1 ст - 1 алм", "", "x"]), "world": other},  # same coords, other world
            report(x=2)))  # old mod without world id: kept as legacy
        assert report_counts(r.json()) == {"accepted": 2, "duplicates": 0, "unparsed": 0, "ignored": 1}
        assert c.get("/v1/prices").json()["items"]["redstone"]["hour"]["n"] == 2
        assert len(c.get("/v1/listings", params={"key": "redstone"}).json()["listings"]) == 2
        worlds = c.get("/v1/admin/worlds", headers={"X-Admin-Token": ADMIN}).json()["worlds"]
        assert {w["world"] for w in worlds} == {trade, ""}
        assert c.post("/v1/reports", headers=token(), json=body({**report(), "world": "NOT-HEX"})).status_code == 400


def test_same_coords_in_two_worlds_are_two_barrels(client: TestClient) -> None:
    # discovery mode (no TRADING_WORLDS): everything is stored, worlds don't override each other
    client.post("/v1/reports", headers=token(), json=body({**report(x=3), "world": "aaaa"}))
    client.post("/v1/reports", headers=token(), json=body(
        {**report(x=3, item="cobblestone", sign=["Булыжник", "1 ст - 1 алм", "", "y"]), "world": "bbbb"}))
    items = client.get("/v1/prices").json()["items"]
    assert "redstone" in items and "cobblestone" in items


def test_sold_out_barrel_hides_old_listing(client: TestClient) -> None:
    sign = ["Гладкий базальт", "1 ст - 2 алм", "", "Shlyapich"]
    full = {**report(x=11, item="smooth_basalt", sign=sign),
            "candidates": [{"item": "smooth_basalt", "count": 640, "maxStack": 64}]}
    assert client.post("/v1/reports", headers=token(), json=body(full)).json()["accepted"] == 1
    # (no /v1/prices call here: responses are cached for PRICES_CACHE_SECONDS)

    deco = {**report(x=11, item="calcite", sign=sign), "candidates": [
        {"item": "calcite", "count": 6, "maxStack": 64}, {"item": "amethyst_shard", "count": 6, "maxStack": 64}]}
    r = client.post("/v1/reports", headers=token(uuid="d" * 32, name="Other"), json=body(deco)).json()
    assert r["unparsed"] == 1
    items = client.get("/v1/prices").json()["items"]
    assert "smooth_basalt" not in items and "calcite" not in items  # sold out, decoration not counted
    assert client.get("/v1/listings", params={"key": "smooth_basalt"}).json()["listings"] == []


def test_slot_size_from_barrel(client: TestClient) -> None:
    rep = {**report(x=12, item="redstone_block", sign=["Редстоун Блоки", "2 слота - 1 алм", "", "MrGrand434"]),
           "candidates": [{"item": "redstone_block", "count": 192, "maxStack": 64, "slotSize": 8}]}
    assert client.post("/v1/reports", headers=token(), json=body(rep)).json()["accepted"] == 1
    assert client.get("/v1/prices").json()["items"]["redstone_block"]["hour"]["median"] == 1 / 16
    listing = client.get("/v1/listings", params={"key": "redstone_block"}).json()["listings"][0]
    assert (listing["packSize"], listing["packPrice"], listing["signIndex"]) == (16, 1, 0)


def test_config_update_notice(settings: Settings, joined: dict[str, str]) -> None:
    url = "https://github.com/SinkQ/PPLTrades/releases/download/v1.0.1%2B26.3/ppltrades-1.0.1+26.3.jar"
    with make_client(replace(settings, latest_mod_version="1.0.1+26.3", mod_download_url=url), joined) as c:
        assert c.get("/v1/config").json() == {
            "tradingWorlds": [], "observationProtocol": 2, "latestVersion": "1.0.1+26.3", "downloadUrl": url,
        }
    # not configured, or not https -> no notice
    with make_client(replace(settings, latest_mod_version="1.0.1+26.3", mod_download_url="http://x"), joined) as c:
        assert "latestVersion" not in c.get("/v1/config").json()


def empty_report(x: int, sign: list[str] | None = None) -> dict:
    return {"dimension": "minecraft:overworld", "x": x, "y": 64, "z": -5, "empty": True,
            "signs": [sign or ["Редстоун", "2 ст - 1 алм", "", "MrGrand434"]]}


def test_market_feed_sync(client: TestClient) -> None:
    path = "/v1/market/changes"
    assert client.get(path).json() == {"changes": [], "nextCursor": 0, "hasMore": False}
    assert client.get(path + "?after=-1").status_code == 400
    assert client.get(path + "?limit=251").status_code == 400
    client.post("/v1/reports", headers=token(), json=body(report(10), report(11), empty_report(12))).raise_for_status()
    first = client.get(path + "?limit=1")
    assert first.headers["cache-control"] == "no-store"
    page = first.json()
    assert page["hasMore"]
    row, = page["changes"]
    assert row == {"op": "upsert", "dimension": "minecraft:overworld", "world": "", "x": 10,
                   "y": 64, "z": -5, "item": "redstone", "variant": "", "price": 1 / 128,
                   "seller": "MrGrand434", "count": 1280, "lastSeen": row["lastSeen"]}
    page = client.get(path, params={"after": page["nextCursor"]}).json()
    assert [r["x"] for r in page["changes"]] == [11] and not page["hasMore"]
    cursor = page["nextCursor"]
    assert client.get(path, params={"after": cursor}).json()["changes"] == []
    client.post("/v1/reports", headers=token(), json=body(empty_report(10), dict(report(11), count=64))).raise_for_status()
    delta = client.get(path, params={"after": cursor}).json()
    assert [(r["x"], r["op"], r.get("count")) for r in delta["changes"]] == [
        (10, "remove", None), (11, "upsert", 64)]
    db = client.app.state.db
    db.add_ban(UUID, "test", int(time.time()))
    removed = client.get(path, params={"after": delta["nextCursor"]}).json()
    assert [(r["x"], r["op"]) for r in removed["changes"]] == [(11, "remove")]
    db.remove_ban(UUID)
    restored = client.get(path, params={"after": removed["nextCursor"]}).json()
    assert restored["changes"][0]["op"] == "upsert"
    expired = db.market_changes(int(time.time()) + 60, restored["nextCursor"], 100)
    assert expired["changes"][0]["op"] == "remove"


def test_empty_barrel_hides_listing_and_restock_returns_it(client: TestClient) -> None:
    sign = ["Редстоун", "2 ст - 1 алм", "", "MrGrand434"]

    def listings() -> list:
        return client.get("/v1/admin/reports", headers={"X-Admin-Token": ADMIN}).json()["reports"]

    stocked = report(x=20, sign=sign)
    assert client.post("/v1/reports", headers=token(), json=body(stocked)).json()["accepted"] == 1
    r = client.post("/v1/reports", headers=token(), json=body(empty_report(20, sign))).json()
    assert r["accepted"] == 1
    last = listings()[0]
    assert (last["item"], last["variant"], last["price_per_item"]) == ("air", "sold_out", None)
    assert client.get("/v1/listings", params={"key": "redstone"}).json()["listings"] == []
    items = client.get("/v1/prices").json()["items"]
    assert "redstone" not in items and not any(k.startswith("air") for k in items)

    # reparse must not give the empty barrel the price from its sign
    client.post("/v1/admin/reparse", headers={"X-Admin-Token": ADMIN})
    assert listings()[0]["price_per_item"] is None
    # an empty barrel isn't a parser problem
    assert client.get("/v1/admin/unparsed", headers={"X-Admin-Token": ADMIN}).json()["unparsed"] == []

    # repeated empty observation is a duplicate; restocking within the duplicate window is not
    again = client.post("/v1/reports", headers=token(), json=body(empty_report(20, sign))).json()
    assert again["duplicates"] == 1
    back = client.post("/v1/reports", headers=token(), json=body(stocked)).json()
    assert back["accepted"] == 1
    client.post("/v1/admin/reparse", headers={"X-Admin-Token": ADMIN})  # drops the caches
    assert len(client.get("/v1/listings", params={"key": "redstone"}).json()["listings"]) == 1


def test_same_batch_open_and_close_reports_keep_order(client: TestClient) -> None:
    # the mod reports a barrel on open and, if it was bought out, again on close: both can land in
    # one batch with the same ts, and the later (empty) report must define the barrel's state
    sign = ["Редстоун", "2 ст - 1 алм", "", "MrGrand434"]
    r = client.post("/v1/reports", headers=token(),
                    json=body(report(x=40, sign=sign), empty_report(40, sign))).json()
    assert r["accepted"] == 2
    assert client.get("/v1/listings", params={"key": "redstone"}).json()["listings"] == []
    assert "redstone" not in client.get("/v1/prices").json()["items"]

    # restocked in the same batch: the stocked report is the latest one
    r = client.post("/v1/reports", headers=token(),
                    json=body(empty_report(41, sign), report(x=41, sign=sign))).json()
    assert r["accepted"] == 2
    client.post("/v1/admin/reparse", headers={"X-Admin-Token": ADMIN})  # drops the caches
    assert [x["x"] for x in client.get("/v1/listings", params={"key": "redstone"}).json()["listings"]] == [41]


def test_empty_report_validation(client: TestClient) -> None:
    def status(rep: dict) -> int:
        return client.post("/v1/reports", headers=token(), json=body(rep)).status_code

    assert status(empty_report(30)) == 200
    assert status({**empty_report(31), "count": 5}) == 400
    assert status({**empty_report(32), "candidates": [{"item": "dirt", "count": 1, "maxStack": 64}]}) == 400
    no_item = report(x=33)
    del no_item["item"]
    assert status(no_item) == 400  # still required for a stocked barrel
    assert status({**report(x=34), "count": 0}) == 400
