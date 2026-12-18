import base64
import io
import sqlite3
from contextlib import closing
from dataclasses import replace

from PIL import Image

from app.db import MAP_REVIEWER_UUID
from tests.test_api import ADMIN, body, client, joined, make_client, map_preview, report, settings, token  # noqa: F401
from tests.test_sign_scans import scan, scans

SECOND = "2" * 32
THIRD = "3" * 32
SETS = {"key": "filled_map", "includeMapPreviews": "true", "includeMapSets": "true"}


def map_set(kind, x, maps=4, stock=2, price=7, preview=None):
    shulker = kind == "shulker"
    slot_item = "blue_shulker_box" if shulker else "green_bundle"
    item, variant = ("filled_map", "") if shulker else ("bundle", "map_art")
    candidate = {"item": item, "variant": variant, "count": maps * stock if shulker else stock,
                 "maxStack": 64 if shulker else 1}
    unit = "шб" if shulker else "мешок"
    return {
        **report(x, ["Мап-Арт «Пейзаж»", f"1 {unit} - {price} алм", "", "Seller"], item),
        **candidate,
        "candidates": [{**candidate, **({"inShulker": True} if shulker else {})}],
        "slots": [
            {"slot": i, "item": slot_item, "count": 1,
             **({"contents": [{"item": "filled_map", "count": maps}]} if shulker else {})}
            for i in range(stock)
        ] + [{"slot": 26, "item": "diamond", "count": 2}],
        "mapSet": {"kind": kind, "count": maps},
        **({"mapPreview": preview} if preview is not None else {}),
    }


def post(c, *reports, uuid=None):
    response = c.post("/v1/reports", headers=token(uuid) if uuid else token(),
                      json={**body(*reports), "modVersion": "1.1.1"})
    assert response.status_code == 200, response.text
    return response.json()


def listings(c, **params):
    response = c.get("/v1/listings", params={**SETS, **params})
    assert response.status_code == 200, response.text
    return response.json()["listings"]


def test_union_price_cursor_compatibility_and_cache(settings, joined):
    with make_client(replace(settings, prices_cache_seconds=60), joined) as c:
        image = map_preview()
        regular = {
            **report(20, ["Карта", "1 шт - 7 алм", "", "Seller"], "filled_map"),
            "count": 4,
        }
        bundle = map_set("bundle", 21, preview=image)
        shulker = map_set("shulker", 22, price=11, preview=image)
        shulker["slots"][0]["contents"].append({"item": "diamond", "count": 1})
        assert post(c, regular, bundle, shulker)["accepted"] == 3
        assert [row["x"] for row in listings(c)] == [20]
        assert post(c, bundle, shulker)["duplicates"] == 2
        assert post(c, bundle, shulker, uuid=SECOND)["accepted"] == 2
        by_x = {row["x"]: row for row in listings(c)}
        assert set(by_x) == {20, 21, 22}
        assert "mapSet" not in by_x[20]
        for x, kind, expected_price in ((21, "bundle", 7), (22, "shulker", 11)):
            row = by_x[x]
            assert row["mapSet"] == {"kind": kind, "count": 4}
            assert (row["price"], row["count"], row["maxStack"], row["packSize"],
                    row["packPrice"], row["reporters"]) == (expected_price, 2, 1, 1, expected_price, 2)
            with Image.open(io.BytesIO(base64.b64decode(row["mapPreview"]))) as decoded:
                assert decoded.size == (128, 128)
                assert "private" not in decoded.info
        assert all("mapPreview" not in row for row in listings(c, includeMapPreviews="false"))
        legacy = listings(c, includeMapSets="false")
        assert [row["x"] for row in legacy] == [20]
        legacy_bundles = c.get("/v1/listings", params={"key": "bundle@map_art"}).json()["listings"]
        assert len(legacy_bundles) == 1 and "mapSet" not in legacy_bundles[0]
        prices = c.get("/v1/prices").json()["items"]
        assert prices["filled_map"]["hour"]["median"] == 7
        assert prices["bundle@map_art"]["hour"]["median"] == 7
        assert "shulker_box" not in prices
        assert c.post("/v1/admin/reparse", headers={"X-Admin-Token": ADMIN}).json()["changed"] == 0

        cursor = None
        for x in (20, 21, 22):
            page = c.get("/v1/listings", params={**SETS, "limit": 1, **({"cursor": cursor} if cursor else {})}).json()
            assert [row["x"] for row in page["listings"]] == [x]
            cursor = page["nextCursor"]
            if cursor:
                assert c.get("/v1/listings", params={**SETS, "limit": 1, "cursor": cursor,
                             "includeMapSets": "false"}).status_code == 400
        assert cursor is None


def test_reviewer_publishes_both_set_types_without_inflating_reporter_count(settings, joined):
    with make_client(replace(settings, prices_cache_seconds=60), joined) as c:
        image = map_preview()
        sets = [map_set("bundle", 25, preview=image), map_set("shulker", 26, preview=image)]
        assert listings(c) == []
        post(c, *sets, uuid=MAP_REVIEWER_UUID)
        rows = listings(c)
        assert {r["mapSet"]["kind"] for r in rows} == {"bundle", "shulker"}
        assert all(r["reporters"] == 1 and r["mapPreview"] for r in rows)
        assert c.post("/v1/admin/bans", headers={"X-Admin-Token": ADMIN},
                      json={"uuid": MAP_REVIEWER_UUID, "reason": "test"}).status_code == 200
        post(c, *sets, uuid=SECOND)
        assert listings(c) == []


def test_set_metadata_and_cover_have_independent_quorums(client):
    first = map_set("shulker", 30)
    with_image = {**first, "mapPreview": map_preview()}
    post(client, with_image)
    assert listings(client) == []
    post(client, first, uuid=SECOND)
    row, = listings(client)
    assert row["mapSet"] == {"kind": "shulker", "count": 4}
    assert "mapPreview" not in row
    post(client, with_image, uuid=SECOND)
    row, = listings(client)
    assert "mapPreview" in row
    post(client, first, uuid=THIRD)
    assert listings(client)[0]["mapPreview"] == row["mapPreview"]
    assert client.post("/v1/admin/bans", headers={"X-Admin-Token": ADMIN},
                       json={"uuid": SECOND, "reason": "test ban"}).status_code == 200
    row, = listings(client)
    assert "mapSet" in row and "mapPreview" not in row


def test_set_votes_do_not_survive_stock_change_restore_or_delayed_upload(client):
    image = map_preview()
    initial = map_set("bundle", 40, preview=image)
    changed = map_set("bundle", 40, maps=8, stock=1, preview=image)
    post(client, initial)
    post(client, initial, uuid=SECOND)
    assert listings(client)[0]["mapSet"]["count"] == 4
    post(client, changed)
    assert listings(client) == []
    post(client, {**initial, "age": 20}, uuid=THIRD)
    assert listings(client) == []
    post(client, changed, uuid=SECOND)
    assert listings(client)[0]["mapSet"]["count"] == 8
    post(client, initial)
    assert listings(client) == []
    post(client, initial, uuid=SECOND)
    assert listings(client)[0]["mapSet"]["count"] == 4
    sold = {k: initial[k] for k in ("dimension", "x", "y", "z", "signs")}
    post(client, {**sold, "empty": True})
    assert listings(client) == []


def test_changed_cover_requires_fresh_votes_even_when_restored(client):
    a = map_preview()
    output = io.BytesIO()
    Image.new("RGB", (128, 128), (250, 20, 30)).save(output, "PNG")
    b = base64.b64encode(output.getvalue()).decode()
    initial = map_set("bundle", 50, preview=a)
    changed = {**initial, "mapPreview": b}
    post(client, initial)
    post(client, initial, uuid=SECOND)
    old_cover = listings(client)[0]["mapPreview"]
    post(client, changed, uuid=SECOND)
    assert "mapPreview" not in listings(client)[0]
    post(client, changed)
    assert listings(client)[0]["mapPreview"] != old_cover
    post(client, initial)
    assert "mapPreview" not in listings(client)[0]
    post(client, initial, uuid=SECOND)
    assert listings(client)[0]["mapPreview"] == old_cover


def test_new_sign_hides_set_and_invalidates_cached_gallery(settings, joined):
    with make_client(replace(settings, prices_cache_seconds=60), joined) as c:
        lot = map_set("bundle", 60, preview=map_preview())
        post(c, lot)
        post(c, lot, uuid=SECOND)
        assert listings(c)
        response = c.post("/v1/sign-scans", headers=token(THIRD), json=scans(scan(x=60)))
        assert response.status_code == 200 and response.json()["changed"] == 1
        assert listings(c) == []
        post(c, lot)
        assert listings(c) == []
        post(c, lot, uuid=SECOND)
        assert listings(c)[0]["mapPreview"]


def test_optional_metadata_does_not_override_layout_or_break_old_client(client):
    image = map_preview()
    loose_map = {
        **report(70, ["Карта", "1 шт - 7 алм", "", "Seller"], "filled_map"), "count": 1,
        "slots": [{"slot": 0, "item": "filled_map", "count": 1}],
        "mapSet": {"kind": "shulker", "count": 1}, "mapPreview": image,
    }
    bad_shulker = map_set("shulker", 71, preview=image)
    bad_shulker["slots"][0]["contentsMore"] = 1
    old_bundle = map_set("bundle", 72, preview=image)
    del old_bundle["mapSet"]
    for who in (token(), token(SECOND)):
        response = client.post("/v1/reports", headers=who,
                               json={**body(loose_map, bad_shulker, old_bundle), "modVersion": "1.1.0"})
        assert response.status_code == 200
    rows = listings(client)
    assert 70 in [row["x"] for row in rows] and 72 not in [row["x"] for row in rows]
    assert all("mapSet" not in row and "mapPreview" not in row for row in rows)


def test_migrate_database_without_map_set_columns(settings, joined):
    with make_client(settings, joined) as c:
        post(c, {**report(80, item="filled_map"), "count": 1})
    with closing(sqlite3.connect(settings.db_path)) as db, db:
        db.execute("DROP INDEX idx_reports_map_set_epoch")
        for column in ("map_set_kind", "map_set_count", "map_set_epoch"):
            db.execute(f"ALTER TABLE reports DROP COLUMN {column}")
    with make_client(settings, joined) as c:
        assert [row["x"] for row in listings(c)] == [80]
        shulker = map_set("shulker", 81, price=7, preview=map_preview())
        post(c, shulker)
        post(c, shulker, uuid=SECOND)
        assert [row["x"] for row in listings(c)] == [80, 81]
    with make_client(settings, joined) as c:
        assert len(listings(c)) == 2
