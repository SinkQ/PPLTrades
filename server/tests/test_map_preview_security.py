import base64
import io

from fastapi.testclient import TestClient
from PIL import Image

from app.main import KeyedCache
from tests.test_api import body, report, token
from tests.test_api import client, joined, settings  # noqa: F401  (pytest fixtures)

UUID_A = "00000000000000000000000000000a01"
UUID_B = "00000000000000000000000000000b02"
UUID_C = "00000000000000000000000000000c03"


def preview(color: tuple[int, int, int]) -> str:
    output = io.BytesIO()
    Image.new("RGBA", (128, 128), (*color, 255)).save(output, format="PNG")
    return base64.b64encode(output.getvalue()).decode("ascii")


def shown(client: TestClient) -> str:
    listings = client.get("/v1/listings", params={"key": "filled_map", "includeMapPreviews": "true"}).json()["listings"]
    assert len(listings) == 1
    return listings[0]["mapPreview"]


def post(client: TestClient, uuid: str, image: str) -> None:
    r = client.post("/v1/reports", headers=token(uuid, "P" + uuid[-3:]),
                    json=body({**report(x=90, item="filled_map"), "mapPreview": image}))
    assert r.status_code == 200, r.text


def pixel(encoded: str) -> tuple[int, ...]:
    with Image.open(io.BytesIO(base64.b64decode(encoded))) as image:
        return image.convert("RGBA").getpixel((0, 0))


def test_one_account_cannot_replace_someone_elses_map_preview(client: TestClient) -> None:
    post(client, UUID_A, preview((200, 0, 0)))   # the honest first report: red art
    post(client, UUID_B, preview((0, 200, 0)))   # a later "fresh" report of the same barrel state
    assert pixel(shown(client)) == (200, 0, 0, 255)  # a tie keeps the earliest picture

    post(client, UUID_C, preview((0, 200, 0)))   # a second account confirms the green one
    assert pixel(shown(client)) == (0, 200, 0, 255)  # now more accounts agree on it


def test_cache_has_a_byte_budget_and_drops_stale_entries() -> None:
    cache = KeyedCache()
    cache.MAX_BYTES = 10_000
    for i in range(5):
        cache.get_or_compute(("listings", i), 60, lambda: {"i": i, "data": "x" * 2_500})
    assert ("listings", 0) not in cache._values and ("listings", 1) not in cache._values
    assert cache.get_or_compute(("listings", 4), 60, lambda: None)["i"] == 4
    assert cache._bytes <= cache.MAX_BYTES

    cache.get_or_compute(("huge",), 60, lambda: {"x": "x" * cache.MAX_BYTES})
    assert ("huge",) not in cache._values

    assert cache.get_or_compute(("listings", 4), 0, lambda: {"new": 1}) == {"new": 1}
    assert ("listings", 4) not in cache._values
