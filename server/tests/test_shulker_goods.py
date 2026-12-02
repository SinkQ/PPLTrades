"""Goods sold in shulker boxes ("1 шб") and assorted colors of one dyed family."""

import pytest
from fastapi.testclient import TestClient

from app.matching import UNRESOLVED_VARIANT, merge_dyed_families, resolve_offer
from app.parser import parse_price
from test_api import ADMIN, body, client, joined, report, settings, token  # noqa: F401 (fixtures)

REAL_SIGN = [["Керамика", "разная", "1 шб. - 3 аб.", "Ssulfurr"]]


def c(item: str, count: int, max_stack: int = 64, in_shulker: bool = True) -> dict:
    out = {"item": item, "count": count, "maxStack": max_stack}
    if in_shulker:
        out["inShulker"] = True
    return out


def resolve(candidates: list[dict], signs: list[list[str]]) -> tuple:
    top = max(candidates, key=lambda x: x["count"])
    return resolve_offer(candidates, signs, top)


def test_sb_is_a_shulker_unit() -> None:
    price, error = parse_price([["Терракота", "1 шб. - 3 аб.", "", ""]], 64)
    assert error is None and price == pytest.approx(27 / (27 * 64))
    # a shulker box sold as such: one "шб" is one box
    price, _ = parse_price([["Шалкер", "1 шб - 3 аб", "", ""]], 1, shulker=1)
    assert price == 27


def test_real_case_assorted_terracotta_in_shulkers() -> None:
    # 3 shulker boxes of terracotta of different colors
    candidates = [c("red_terracotta", 27 * 64), c("white_terracotta", 27 * 64), c("orange_terracotta", 27 * 64)]
    item, variant, count, max_stack, price, error = resolve(candidates, REAL_SIGN)
    assert (item, variant, count, max_stack, error) == ("terracotta", "", 3 * 27 * 64, 64, None)
    assert price == pytest.approx(0.015625)


@pytest.mark.parametrize("title", [["Терракота", "разноцветная"], ["Керамика", "микс"], ["Любая", "керамика"],
                                   ["Терракота", ""]])
def test_family_titles_merge(title: list[str]) -> None:
    candidates = [c("red_terracotta", 1000), c("blue_terracotta", 728)]
    item, _, count, _, price, error = resolve(candidates, [title + ["1 шб - 3 аб", "Seller"]])
    assert (item, count, error) == ("terracotta", 1728, None)
    assert price == pytest.approx(27 / 1728)


def test_single_color_keeps_exact_item() -> None:
    candidates = [c("white_terracotta", 3 * 27 * 64)]
    sign = [["Белая керамика", "1 шб - 3 аб", "", "Seller"]]
    item, _, count, _, price, error = resolve(candidates, sign)
    assert (item, count, error) == ("white_terracotta", 3 * 27 * 64, None)
    assert price == pytest.approx(27 / 1728)
    # the generic title with only one color in the barrel also keeps it
    item, *_ = resolve(candidates, REAL_SIGN)
    assert item == "white_terracotta"


def test_named_color_is_not_merged() -> None:
    candidates = [c("white_terracotta", 1600), c("red_terracotta", 64)]
    assert merge_dyed_families(candidates, [["Белая керамика", "1 шб - 3 аб", "", ""]]) == candidates


def test_families_without_base_use_most_numerous_color() -> None:
    candidates = [c("blue_wool", 500), c("red_wool", 900, in_shulker=False)]
    item, _, count, _, price, error = resolve(candidates, [["Шерсть", "разная", "1 ст - 1 алм", "Seller"]])
    assert (item, count, error) == ("red_wool", 1400, None)
    assert price == pytest.approx(1 / 64)


def test_glazed_is_its_own_family() -> None:
    merged = merge_dyed_families([c("red_terracotta", 10), c("red_glazed_terracotta", 10)], REAL_SIGN)
    assert {m["item"] for m in merged} == {"red_terracotta", "red_glazed_terracotta"}


def test_unrelated_mixed_barrel_stays_unresolved() -> None:
    candidates = [c("red_terracotta", 100, in_shulker=False), c("stone", 100, in_shulker=False)]
    assert resolve(candidates, [["Блоки", "1 ст - 1 алм", "", ""]])[1] == UNRESOLVED_VARIANT


def test_old_client_shulker_box() -> None:
    # old mods report the box itself (no contents): a box sold as a box keeps its per-box price
    candidates = [c("red_shulker_box", 3, 1, in_shulker=False)]
    item, _, count, max_stack, price, error = resolve(candidates, [["Шалкер", "1 шб. - 3 аб.", "", "Seller"]])
    assert (item, count, max_stack, error) == ("red_shulker_box", 3, 1, None)
    assert price == 27
    # the real terracotta sign no longer publishes 27 diamonds per box: the box isn't the named product
    assert resolve(candidates, REAL_SIGN)[1] == UNRESOLVED_VARIANT


def test_api_accepts_in_shulker_and_reparse_is_stable(client: TestClient) -> None:  # noqa: F811
    rep = {**report(x=5, item="red_terracotta", sign=REAL_SIGN[0]),
           "count": 1728, "distinctItems": 3,
           "candidates": [c("red_terracotta", 1728), c("white_terracotta", 1728), c("orange_terracotta", 1728)]}
    old = {**report(x=6, item="red_shulker_box", sign=["Шалкер", "1 шб. - 3 аб.", "", "Seller"]),
           "count": 3, "maxStack": 1,
           "candidates": [{"item": "red_shulker_box", "count": 3, "maxStack": 1}]}
    assert client.post("/v1/reports", headers=token(), json=body(rep, old)).json()["accepted"] == 2
    admin = {"X-Admin-Token": ADMIN}
    stored = {r["x"]: r for r in client.get("/v1/admin/reports", headers=admin).json()["reports"]}
    assert stored[5]["item"] == "terracotta" and stored[5]["count"] == 3 * 1728
    assert stored[5]["price_per_item"] == pytest.approx(0.015625)
    assert '"inShulker": true' in stored[5]["candidates_json"]
    assert stored[6]["item"] == "red_shulker_box" and stored[6]["price_per_item"] == 27
    assert client.post("/v1/admin/reparse", headers=admin).json()["changed"] == 0
    listing = client.get("/v1/listings", params={"key": "terracotta"}).json()["listings"]
    assert len(listing) == 1 and listing[0]["packSize"] == 1728 and listing[0]["packPrice"] == 27
