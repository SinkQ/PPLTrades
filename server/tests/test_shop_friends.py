"""Linked accounts: "/ppltrades friend add <nick>" from both sides shares "My barrels"."""

from fastapi.testclient import TestClient

from tests.test_api import token
from tests.test_shop import BUYER, OTHER, SELLER, barrel, client, send, shop  # noqa: F401

ALT = "dddddddddddddddddddddddddddddddd"


def friend(client: TestClient, uuid: str, name: str, target: str, action: str = "add") -> dict:
    resp = client.post(f"/v1/shop/friends/{action}", headers=token(uuid, name), json={"name": target})
    assert resp.status_code == 200, resp.text
    return resp.json()


def test_mutual_link_shows_each_others_barrels(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    send(client, ALT, "Seller_Alt", barrel(5, x=20, sign=["Незерит", "1 шт - 9 алм", "", "Seller_Alt"]))

    first = friend(client, SELLER, "Seller_1", "Seller_Alt")
    assert first["status"] == "pending" and first["pending"] == ["seller_alt"]
    # a one-sided request shares nothing and is invisible to the other account
    assert [b["x"] for b in shop(client)["barrels"]] == [10]
    assert client.get("/v1/shop/friends", headers=token(ALT, "Seller_Alt")).json() == {"friends": [], "pending": []}

    assert friend(client, ALT, "Seller_Alt", "SELLER_1")["status"] == "linked"
    mine = shop(client)["barrels"]
    assert sorted(b["x"] for b in mine) == [10, 20]
    assert [b.get("owner") for b in sorted(mine, key=lambda b: b["x"])] == [None, "Seller_Alt"]
    # the alt's barrel is not a competitor of the main account's barrel
    own = next(b for b in mine if b["x"] == 10)
    assert own["competition"]["offers"] == 0
    theirs = shop(client, ALT, "Seller_Alt")["barrels"]
    assert next(b for b in theirs if b["x"] == 10)["owner"] == "Seller_1"
    # only the real owner removes a barrel
    place = {"dimension": "minecraft:overworld", "x": 20, "y": 64, "z": -5}
    resp = client.post("/v1/shop/barrels/remove", headers=token(SELLER, "Seller_1"), json=place)
    assert resp.json() == {"removed": False}

    assert friend(client, SELLER, "Seller_1", "Seller_Alt", "remove")["removed"] is True
    assert [b["x"] for b in shop(client)["barrels"]] == [10]
    assert [b["x"] for b in shop(client, ALT, "Seller_Alt")["barrels"]] == [20]


def test_friend_requests_reject_self_and_bad_names(client: TestClient) -> None:
    assert friend(client, SELLER, "Seller_1", "seller_1")["status"] == "self"
    resp = client.post("/v1/shop/friends/add", headers=token(SELLER, "Seller_1"), json={"name": "bad name!"})
    assert resp.status_code in (400, 422)


def test_link_survives_rename_and_is_not_inherited_with_a_name(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", barrel(10))
    friend(client, SELLER, "Seller_1", "Seller_Alt")
    friend(client, ALT, "Seller_Alt", "Seller_1")
    # the alt renames: still linked, listed under the new name
    lists = client.get("/v1/shop/friends", headers=token(ALT, "Alt_Renamed")).json()
    assert lists == {"friends": ["seller_1"], "pending": []}
    assert client.get("/v1/shop/friends", headers=token(SELLER, "Seller_1")).json()["friends"] == ["alt_renamed"]
    # another account takes the released name and asks Seller_1: nothing is shared
    assert friend(client, OTHER, "Seller_Alt", "Seller_1")["status"] == "pending"
    assert all(b.get("owner") is None for b in shop(client, OTHER, "Seller_Alt")["barrels"])
    assert [b["x"] for b in shop(client, OTHER, "Seller_Alt")["barrels"]] == []
    # removing by the friend's current name works
    assert friend(client, SELLER, "Seller_1", "Alt_Renamed", "remove")["removed"] is True
    assert client.get("/v1/shop/friends", headers=token(SELLER, "Seller_1")).json() == {"friends": [], "pending": []}
