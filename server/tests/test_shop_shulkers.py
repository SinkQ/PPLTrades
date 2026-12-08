"""My Barrels with goods kept inside shulker boxes: stock, sold-out alerts and the slot preview."""

from fastapi.testclient import TestClient

from app.shop import shulker_blind
from tests.test_api import token
from tests.test_shop import BUYER, OTHER, SELLER, client, events, shop  # noqa: F401

SIGN = ["Золотая морковь", "1 шб - 50 алм", "", "Seller_1"]
SHULKER = {"slot": 4, "item": "yellow_shulker_box", "count": 1,
           "contents": [{"item": "golden_carrot", "count": 960}]}


def report(loose: int, *, shulker: dict | None = SHULKER, in_box: int = 960, phase: str = "open",
           payment: int | None = None) -> dict:
    """What a 1.0.6.2+ mod sends: shulker contents are counted as goods (inShulker)."""
    slots = [{"slot": 0, "item": "golden_carrot", "count": loose}] if loose else []
    if shulker is not None:
        slots.append(shulker)
    count = loose + in_box
    r: dict = {"dimension": "minecraft:overworld", "x": 24, "y": 0, "z": 41, "signs": [SIGN], "phase": phase,
               "item": "golden_carrot", "count": count, "maxStack": 64, "distinctItems": 1,
               "candidates": [{"item": "golden_carrot", "count": count, "maxStack": 64,
                               **({"inShulker": True} if in_box else {})}],
               "slots": slots}
    if payment is not None:
        r["payment"] = payment
    return r


def old_report(loose: int) -> dict:
    """What a mod before 1.0.6.2 sends for the same barrel: the renamed box is an item of its own."""
    candidates = [{"item": "yellow_shulker_box", "variant": "named", "count": 1, "maxStack": 1}]
    slots = [{"slot": 4, "item": "yellow_shulker_box", "count": 1}]
    if loose:
        candidates.insert(0, {"item": "golden_carrot", "count": loose, "maxStack": 64})
        slots.insert(0, {"slot": 0, "item": "golden_carrot", "count": loose})
    top = candidates[0]
    return {"dimension": "minecraft:overworld", "x": 24, "y": 0, "z": 41, "signs": [SIGN],
            "item": top["item"], "variant": top.get("variant", ""), "count": top["count"],
            "maxStack": top["maxStack"], "distinctItems": len(candidates), "candidates": candidates,
            "slots": slots}


def send(client: TestClient, uuid: str, name: str, *reports: dict, version: str = "1.0.7") -> dict:
    resp = client.post("/v1/reports", headers=token(uuid, name),
                       json={"modVersion": version, "server": "mc.pepeland.net", "reports": list(reports)})
    assert resp.status_code == 200, resp.text
    return resp.json()


def test_loose_goods_bought_out_but_shulker_full_is_a_sale_not_sold_out(client: TestClient) -> None:  # noqa: F811
    send(client, SELLER, "Seller_1", report(64))
    send(client, BUYER, "Buyer", report(64), report(0, phase="close"))
    assert [(e["kind"], e["quantity"]) for e in events(client)] == [("sale", 64)]
    b = shop(client)["barrels"][0]
    assert (b["item"], b["count"], b["soldOut"]) == ("golden_carrot", 960, False)


def test_old_mod_reading_does_not_report_sold_out_for_goods_in_shulkers(client: TestClient) -> None:  # noqa: F811
    send(client, SELLER, "Seller_1", report(64))
    # The buyer runs a mod that sees only the box: the sign's product looks missing.
    send(client, BUYER, "Buyer", old_report(64), old_report(0), version="1.0.6.1+26.3")
    send(client, OTHER, "Other", old_report(0), version="1.0.5")
    assert events(client) == []
    b = shop(client)["barrels"][0]
    assert (b["count"], b["soldOut"]) == (1024, False)
    # A modern reading afterwards compares with the last trusted baseline.
    send(client, BUYER, "Buyer", report(0))
    assert [(e["kind"], e["quantity"]) for e in events(client)] == [("sale", 64)]


def test_really_empty_barrel_is_still_sold_out(client: TestClient) -> None:  # noqa: F811
    send(client, SELLER, "Seller_1", report(64))
    empty = {"dimension": "minecraft:overworld", "x": 24, "y": 0, "z": 41, "signs": [SIGN], "empty": True,
             "phase": "close"}
    send(client, BUYER, "Buyer", report(64), empty)
    assert [e["kind"] for e in events(client, unread=True)] == ["sale", "sold_out"]


def test_shulker_contents_are_stored_and_returned(client: TestClient) -> None:  # noqa: F811
    empty_box = {"slot": 5, "item": "shulker_box", "count": 1, "contents": []}
    unknown_box = {"slot": 6, "item": "black_shulker_box", "count": 1}
    mixed = {"slot": 7, "item": "red_shulker_box", "count": 1, "contentsMore": 12,
             "contents": [{"item": "minecraft:enchanted_book", "variant": "mending=1", "count": 3},
                          {"item": "BAD ITEM", "count": 1}, {"item": "stone", "count": 0},
                          {"item": "stone", "count": True}, "junk", {"item": "dirt", "count": 5, "extra": 1}]}
    r = report(64)
    r["slots"] += [empty_box, unknown_box, mixed]
    send(client, SELLER, "Seller_1", r)
    slots = {s["slot"]: s for s in shop(client)["barrels"][0]["slots"]}
    assert slots[4] == SHULKER
    assert slots[5] == empty_box  # known empty
    assert slots[6] == unknown_box and "contents" not in slots[6]  # unknown stays unknown
    assert slots[7] == {"slot": 7, "item": "red_shulker_box", "count": 1, "contentsMore": 12,
                        "contents": [{"item": "enchanted_book", "variant": "mending=1", "count": 3},
                                     {"item": "dirt", "count": 5}]}
    assert slots[0] == {"slot": 0, "item": "golden_carrot", "count": 64}  # no null fields added


def test_malformed_contents_never_reject_the_report(client: TestClient) -> None:  # noqa: F811
    r = report(64)
    r["slots"][1] = {**SHULKER, "contents": "nope", "contentsMore": -3}
    send(client, SELLER, "Seller_1", r)
    slot = shop(client)["barrels"][0]["slots"][1]
    assert slot == {"slot": 4, "item": "yellow_shulker_box", "count": 1}


def test_shulker_blind_versions() -> None:
    items = ["golden_carrot", "yellow_shulker_box"]
    assert shulker_blind("1.0.6.1+26.3", items, "golden_carrot")
    assert shulker_blind("1.0.6", items, "air")
    assert not shulker_blind("1.0.6.2+26.3", items, "golden_carrot")
    assert not shulker_blind("1.0.7", items, "golden_carrot")
    assert not shulker_blind("dev", items, "golden_carrot")  # unknown: trusted
    assert not shulker_blind("1.0.5", ["golden_carrot"], "golden_carrot")
    # A shop that sells shulker boxes themselves is counted correctly by every version.
    assert not shulker_blind("1.0.5", ["red_shulker_box"], "red_shulker_box")
