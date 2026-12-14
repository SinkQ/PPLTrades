"""One barrel, several products at one price: "Удача/Шёлк / 1 шт - 3 алм" sells both books."""

from fastapi.testclient import TestClient

from app.matching import co_products, resolve_offer
from tests.test_api import body, client, joined, settings, token  # noqa: F401

FORTUNE = "enchanted_book@minecraft:fortune=3"
SILK = "enchanted_book@minecraft:silk_touch=1"


def book(variant: str, count: int = 1) -> dict:
    return {"item": "enchanted_book", "variant": variant, "count": count, "maxStack": 1}


def books_report(sign: list[str], *variants: str, x: int = 10) -> dict:
    candidates = [book(v) for v in variants]
    return {"dimension": "minecraft:overworld", "x": x, "y": 64, "z": -5, "item": "enchanted_book",
            "variant": variants[0], "count": len(variants), "maxStack": 1, "distinctItems": len(variants),
            "candidates": candidates, "signs": [sign]}


def item(name: str, count: int = 5) -> dict:
    return {"item": name, "variant": "", "count": count, "maxStack": 64}


def test_title_parts_name_each_product() -> None:
    fortune, silk = book("minecraft:fortune=3"), book("minecraft:silk_touch=1")
    looting, falling = book("minecraft:looting=3"), book("minecraft:feather_falling=4")
    assert co_products([fortune, silk], [["Удача/Шёлк", "1 шт - 3 алм", "", "VidLex"]],
                       "enchanted_book", "minecraft:fortune=3") == [silk]
    assert co_products([looting, falling], [["Добыча 3", "Невесомость 4", "1 шт - 3 алм", "0x02"]],
                       "enchanted_book", "minecraft:looting=3") == [falling]
    # one name on two lines, a full name with filler, a product absent from the barrel: one product
    for candidates, sign in (
        ([item("golden_carrot"), item("carrot")], ["Золотая", "морковь", "1 ст - 3 алм", ""]),
        ([item("netherite_ingot"), item("netherite_scrap")], ["Незеритовый", "слиток", "1 шт - 30 алм", ""]),
        ([fortune, book("minecraft:mending=1")], ["Удача/Шёлк", "1 шт - 3 алм", "", ""]),
    ):
        product, variant = resolve_offer(candidates, [sign], candidates[0])[:2]
        assert co_products(candidates, [sign], product, variant) == [], sign


def test_separately_priced_products_are_not_fanned_out() -> None:
    from app.matching import co_offers

    fortune, silk = book("minecraft:fortune=3"), book("minecraft:silk_touch=1")
    for sign in (["Удача - 5 алм", "Шёлк - 3 алм", "", ""], ["Удача/Шёлк", "1 шт - 3 алм, 2 шт - 5 алм", "", ""]):
        product, variant, _, _, price, _ = resolve_offer([fortune, silk], [sign], fortune)
        assert co_offers([fortune, silk], [sign], product, variant, price) == [], sign
    redstone, lapis = item("redstone"), item("lapis_lazuli")
    sign = ["Редстоун/Лазурит", "1 ст - 1 алм", "", ""]
    product, variant, _, _, price, _ = resolve_offer([redstone, lapis], [sign], redstone)
    assert [o["item"] for o in co_offers([redstone, lapis], [sign], product, variant, price)] in (
        ["redstone"], ["lapis_lazuli"])


def test_co_product_gets_price_and_listing_until_it_leaves(client: TestClient) -> None:
    sign = ["Удача/Шёлк", "1 шт - 3 алм", "", "VidLex"]
    resp = client.post("/v1/reports", headers=token(),
                       json=body(books_report(sign, "minecraft:fortune=3", "minecraft:silk_touch=1")))
    assert resp.status_code == 200, resp.text
    prices = client.get("/v1/prices").json()["items"]
    assert FORTUNE in prices and SILK in prices
    for key in (FORTUNE, SILK):
        lots = client.get("/v1/listings", params={"key": key}).json()["listings"]
        assert [(lot["x"], lot["price"]) for lot in lots] == [(10, 3.0)], key

    # The seller replaces the sign with one product: the silk touch offer ends at this barrel.
    client.post("/v1/reports", headers=token(),
                json=body(books_report(["Удача 3", "1 шт - 3 алм", "", "VidLex"], "minecraft:fortune=3")))
    assert client.get("/v1/listings", params={"key": SILK}).json()["listings"] == []
    assert [lot["x"] for lot in client.get("/v1/listings", params={"key": FORTUNE}).json()["listings"]] == [10]
    assert SILK not in client.get("/v1/prices").json()["items"]


def test_co_product_sales_count_in_market_stats(client: TestClient) -> None:
    from app.market import estimate_sales

    sign = ["Удача/Шёлк", "1 шт - 3 алм", "", "VidLex"]

    def seen(fortune: int, silk: int) -> dict:
        r = books_report(sign, "minecraft:fortune=3", "minecraft:silk_touch=1")
        r["candidates"] = [book("minecraft:fortune=3", fortune), book("minecraft:silk_touch=1", silk)]
        return r

    for fortune, silk, who in ((2, 3, "1" * 32), (2, 1, "2" * 32)):
        resp = client.post("/v1/reports", headers=token(who, f"P{who[:4]}"), json=body(seen(fortune, silk)))
        assert resp.status_code == 200, resp.text
    rows = client.app.state.db.market_rows_since(0)
    sales = estimate_sales(rows)
    assert [(s.key, s.items, s.revenue) for s in sales] == [(SILK, 2, 6.0)]
    # the item card of the co-product sees its barrel too
    assert any(r.key == SILK for r in client.app.state.db.market_rows_since(0, "enchanted_book", "minecraft:silk_touch=1"))
