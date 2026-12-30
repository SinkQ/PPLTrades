from collections.abc import Iterator
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from tests.test_api import MOJANG_URL, SECRET, token
from tests.test_shop import BUYER, OTHER, SELLER, barrel, events, send, shop

ALT = "d" * 32


@pytest.fixture
def client(tmp_path: Path) -> Iterator[TestClient]:
    profiles = {"Seller_1": SELLER, "Seller_Alt": ALT, "Alt_Renamed": ALT, "Rival": OTHER}

    def joined(request: httpx.Request) -> httpx.Response:
        name = request.url.params["username"]
        if name == "Alt_Renamed":
            profiles["Seller_Alt"] = OTHER
        return httpx.Response(200, json={"id": profiles[name], "name": name})

    app = create_app(Settings(secret=SECRET, db_path=str(tmp_path / "friends.db"),
                              mojang_has_joined_url=MOJANG_URL, auth_per_minute_per_ip=30),
                     http_transport=httpx.MockTransport(joined))
    with TestClient(app) as c:
        yield c


def verify(client: TestClient, name: str) -> dict[str, str]:
    challenge = client.get("/v1/auth/challenge").json()
    result = client.post("/v1/auth/verify", json={"username": name, "serverId": challenge["serverId"]})
    assert result.status_code == 200, result.text
    return {"Authorization": f"Bearer {result.json()['token']}"}


def friend(client: TestClient, auth: dict[str, str], target: str, action: str = "add") -> dict:
    result = client.post(f"/v1/shop/friends/{action}", headers=auth, json={"name": target})
    assert result.status_code == 200, result.text
    return result.json()


def friends(client: TestClient, auth: dict[str, str]) -> dict:
    result = client.get("/v1/shop/friends", headers=auth)
    assert result.status_code == 200, result.text
    return result.json()


def test_mutual_barrels_and_sales_but_owner_only_mutation_and_events(client: TestClient) -> None:
    own = verify(client, "Seller_1")
    alt = verify(client, "Seller_Alt")
    assert friend(client, own, "Seller_Alt") == {"status": "pending", "friends": [], "pending": ["seller_alt"]}
    assert friends(client, alt) == {"friends": [], "pending": []}

    alt_sign = ["Незерит", "1 шт - 9 алм", "", "Seller_Alt"]
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, ALT, "Seller_Alt", barrel(10, x=20, sign=alt_sign, payment=0))
    send(client, BUYER, "Buyer", barrel(10, x=20, sign=alt_sign, payment=0),
         barrel(7, x=20, sign=alt_sign, payment=27, phase="close"))
    assert [b["x"] for b in shop(client)["barrels"]] == [10]
    assert friend(client, alt, "SELLER_1") == {"status": "linked", "friends": ["seller_1"], "pending": []}
    assert friend(client, own, "seller_alt")["status"] == "linked"
    overview = shop(client)
    assert sorted((b["x"], b.get("owner") or "") for b in overview["barrels"]) == [(10, ""), (20, "Seller_Alt")]
    assert overview["totals"]["day"]["quantity"] == 3
    assert overview["unread"] == 0
    assert events(client) == []
    assert client.post("/v1/shop/events/ack", headers=own, json={"upTo": 2**63 - 1}).json() == {"acked": 0}
    assert client.get("/v1/shop/events", headers=alt).json()["unread"] == 1

    place = {"dimension": "minecraft:overworld", "x": 20, "y": 64, "z": -5}
    assert client.post("/v1/shop/barrels/remove", headers=own, json=place).json() == {"removed": False}
    assert client.post("/v1/shop/barrels/remove", headers=alt, json=place).json() == {"removed": True}
    assert friend(client, own, "seller_alt", "remove")["removed"]
    assert friends(client, alt) == {"friends": [], "pending": ["seller_1"]}
    assert shop(client)["history"] == []


def test_rename_reuse_and_stale_bearer_names_cannot_redirect_a_request(client: TestClient) -> None:
    own = verify(client, "Seller_1")
    # This request exists before the target verifies, so it must remember the first verified UUID.
    assert friend(client, own, "Seller_Alt")["status"] == "pending"
    old_alt = verify(client, "Seller_Alt")
    alt = verify(client, "Alt_Renamed")
    # A still-valid token for the old name may make requests as the same UUID but cannot restore its nickname.
    assert friend(client, old_alt, "Seller_1")["status"] == "linked"
    assert friends(client, own)["friends"] == ["alt_renamed"]
    newcomer = verify(client, "Seller_Alt")
    assert friend(client, newcomer, "Seller_1")["status"] == "pending"
    assert friend(client, alt, "Seller_1")["status"] == "linked"
    assert friends(client, own)["friends"] == ["alt_renamed"]
    assert friends(client, old_alt)["friends"] == ["seller_1"]
    assert friends(client, newcomer)["friends"] == []
    assert friend(client, own, "Alt_Renamed", "remove") == {"removed": True, "friends": [], "pending": []}


def test_existing_bearer_tokens_can_link_without_new_mojang_proofs(client: TestClient) -> None:
    own = token(SELLER, "Seller_1")
    alt = token(ALT, "Seller_Alt")
    assert friend(client, own, "Seller_Alt")["status"] == "pending"
    assert friend(client, alt, "Seller_1")["status"] == "linked"
    assert friends(client, own) == {"friends": ["seller_alt"], "pending": []}
    verify(client, "Alt_Renamed")
    assert friend(client, alt, "Seller_1")["status"] == "linked"
    assert friends(client, own) == {"friends": ["alt_renamed"], "pending": []}


def test_vacant_alias_requires_an_explicit_add_after_reuse(client: TestClient) -> None:
    own = verify(client, "Seller_1")
    former = verify(client, "Seller_Alt")
    verify(client, "Alt_Renamed")
    assert friend(client, former, "Seller_1")["status"] == "pending"
    assert friend(client, own, "Seller_Alt") == {"status": "pending", "friends": [], "pending": ["seller_alt"]}
    newcomer = verify(client, "Seller_Alt")
    assert friend(client, newcomer, "Seller_1")["status"] == "pending"
    # A legacy token for another former holder cannot hijack the current alias, either.
    older = token(BUYER, "Seller_Alt")
    assert friend(client, older, "Seller_1")["status"] == "pending"
    assert friend(client, own, "Seller_Alt") == {"status": "linked", "friends": ["seller_alt"], "pending": []}
    assert friends(client, newcomer)["friends"] == ["seller_1"]
    assert friends(client, former)["friends"] == friends(client, older)["friends"] == []


def test_undercut_is_suppressed_only_for_mutual_friends(client: TestClient) -> None:
    own = verify(client, "Seller_1")
    alt = verify(client, "Seller_Alt")
    send(client, SELLER, "Seller_1", barrel(10))
    friend(client, own, "Seller_Alt")
    send(client, ALT, "Seller_Alt", barrel(10, x=20, sign=["Незерит", "1 шт - 8 алм", "", "Seller_Alt"]))
    assert [e["price"] for e in events(client)] == [8.0]
    friend(client, alt, "Seller_1")

    # A third-party observer still reports the price of an already tracked friend's barrel.
    send(client, BUYER, "Buyer", barrel(10, x=20, sign=["Незерит", "1 шт - 7 алм", "", "Seller_Alt"]))
    assert [e["price"] for e in events(client)] == [8.0]
    assert next(b for b in shop(client)["barrels"] if b["x"] == 10)["competition"]["offers"] == 0
    send(client, OTHER, "Rival", barrel(10, x=30, sign=["Незерит", "1 шт - 6 алм", "", "Rival"]))
    assert [e["price"] for e in events(client)] == [6.0, 8.0]
    friend(client, alt, "Seller_1", "remove")
    send(client, ALT, "Seller_Alt", barrel(10, x=20, sign=["Незерит", "1 шт - 5 алм", "", "Seller_Alt"]))
    assert [e["price"] for e in events(client)] == [5.0, 6.0, 8.0]


def test_request_validation_and_limit(client: TestClient) -> None:
    own = verify(client, "Seller_1")
    assert client.get("/v1/shop/friends").status_code == 401
    assert client.post("/v1/shop/friends/add", json={"name": "Valid"}).status_code == 401
    assert client.post("/v1/shop/friends/add", headers=own, json={"name": "bad name!"}).status_code == 400
    assert client.post("/v1/shop/friends/add", headers=own, json={"name": "Valid", "uuid": ALT}).status_code == 400
    assert friend(client, own, "seller_1")["status"] == "self"
    for i in range(10):
        assert friend(client, own, f"Player{i}")["status"] == "pending"
    assert friend(client, own, "PLAYER0")["status"] == "pending"
    assert friend(client, own, "Player10")["status"] == "limit"
    assert friends(client, own)["pending"] == [f"player{i}" for i in range(10)]
