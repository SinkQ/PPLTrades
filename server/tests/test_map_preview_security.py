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
    cache = KeyedCache(stale_after=600)
    cache.MAX_BYTES = 10_000
    for i in range(5):
        cache.set(("listings", i), {"i": i}, size=3_000)
    # only the newest pages fit in the budget, the oldest were evicted first
    assert cache.get(("listings", 0), 60) is None and cache.get(("listings", 1), 60) is None
    assert cache.get(("listings", 4), 60) == {"i": 4}
    assert cache._bytes <= cache.MAX_BYTES

    cache.set(("huge",), {"x": 1}, size=cache.MAX_BYTES + 1)  # bigger than the whole budget: not cached
    assert cache.get(("huge",), 60) is None

    stale = KeyedCache(stale_after=0)
    stale.set(("a",), {"a": 1})
    stale.set(("b",), {"b": 1})  # "a" is already stale and is dropped on the next write
    assert ("a",) not in stale._values and stale._bytes == KeyedCache.DEFAULT_SIZE
