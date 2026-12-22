"""My barrels: a barrel selling "Удача/Шёлк" shows both books and counts sales of each."""

from fastapi.testclient import TestClient

from tests.test_shop import BUYER, SELLER, client, send, shop  # noqa: F401

SIGN = ["Удача/Шёлк", "1 шт - 3 алм", "", "Seller_1"]


def books(fortune: int, silk: int) -> dict:
    candidates = [{"item": "enchanted_book", "variant": "minecraft:fortune=3", "count": fortune, "maxStack": 1},
                  {"item": "enchanted_book", "variant": "minecraft:silk_touch=1", "count": silk, "maxStack": 1}]
    candidates = [c for c in candidates if c["count"] > 0]
    return {"dimension": "minecraft:overworld", "x": 10, "y": 64, "z": -5, "signs": [SIGN], "phase": "open",
            "age": 0, "item": "enchanted_book", "variant": candidates[0]["variant"],
            "count": candidates[0]["count"], "maxStack": 1, "distinctItems": len(candidates),
            "candidates": candidates}


def test_co_product_listed_and_its_sales_counted(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", books(2, 3))
    entry = shop(client)["barrels"][0]
    assert entry["item"] == "enchanted_book" and entry["variant"] == "minecraft:fortune=3"
    assert [(c["variant"], c["count"], c["price"]) for c in entry["coItems"]] == [("minecraft:silk_touch=1", 3, 3.0)]

    send(client, BUYER, "Buyer_1", books(2, 1))
    data = shop(client)
    entry = data["barrels"][0]
    assert entry["coItems"][0]["count"] == 1
    assert entry["sales"]["week"]["quantity"] == 2 and entry["sales"]["week"]["revenue"] == 6.0
    assert data["totals"]["week"]["quantity"] == 2


def test_co_product_sales_count_when_it_becomes_main_item(client: TestClient) -> None:
    send(client, SELLER, "Seller_1", books(2, 3))

    # Fortune is gone; Silk Touch is now the primary resolved item, with two sold since the prior view.
    send(client, BUYER, "Buyer_1", books(0, 1))

    data = shop(client)
    entry = data["barrels"][0]
    assert entry["variant"] == "minecraft:silk_touch=1" and entry["count"] == 1
    assert entry["sales"]["week"]["quantity"] == 2
    assert entry["sales"]["week"]["revenue"] == 6.0
    assert data["totals"]["week"]["quantity"] == 2
