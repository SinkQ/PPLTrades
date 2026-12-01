import base64
import io
import json
from collections.abc import Iterator
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient
from PIL import Image

from app.avatars import _render_head
from app.config import Settings
from app.main import create_app

UUID = "0123456789abcdef0123456789abcdef"
TEXTURE_HASH = "a" * 32
TEXTURE_URL = f"https://textures.minecraft.net/texture/{TEXTURE_HASH}"


@pytest.fixture
def settings(tmp_path: Path) -> Settings:
    return Settings(
        secret="test-secret-0123456789",
        db_path=str(tmp_path / "avatars.db"),
        retention_days=0,
    )


def _profile(uuid: str, skin_url: str | None) -> dict:
    properties = []
    if skin_url is not None:
        value = {"textures": {"SKIN": {"url": skin_url}}}
        encoded = base64.b64encode(json.dumps(value).encode()).decode()
        properties.append({"name": "textures", "value": encoded})
    return {"id": uuid, "name": "TestPlayer", "properties": properties}


def _skin_png(size: tuple[int, int] = (64, 64)) -> bytes:
    skin = Image.new("RGBA", size, (0, 0, 0, 0))
    skin.paste((10, 20, 30, 255), (8, 8, 16, 16))
    if size[0] >= 48 and size[1] >= 16:
        skin.putpixel((40, 8), (110, 120, 130, 128))
    output = io.BytesIO()
    skin.save(output, format="PNG")
    return output.getvalue()


@pytest.fixture
def client(settings: Settings) -> Iterator[TestClient]:
    app = create_app(settings, http_transport=httpx.MockTransport(
        lambda request: httpx.Response(404, request=request),
    ))
    with TestClient(app) as test_client:
        yield test_client


@pytest.mark.parametrize("uuid", [
    " " + UUID,
    UUID.upper(),
    "01234567-89ab-cdef-0123-456789abcde",  # truncated
    "01234567--89ab-cdef-0123-456789abcdef",
    "0123456789abcdef0123456789abcdeg",
])
def test_avatar_rejects_noncanonical_uuids(client: TestClient, uuid: str) -> None:
    assert client.get(f"/v1/comments/avatar/{uuid}").status_code == 400


def test_avatar_renders_official_skin_and_caches_success(settings: Settings) -> None:
    requests: list[httpx.Request] = []

    def upstream(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        if request.url.host == "sessionserver.mojang.com":
            return httpx.Response(200, json=_profile(UUID, f"http://textures.minecraft.net/texture/{TEXTURE_HASH}"))
        if request.url.host == "textures.minecraft.net":
            return httpx.Response(200, content=_skin_png())
        return httpx.Response(200, content=b"unexpected")

    app = create_app(settings, http_transport=httpx.MockTransport(upstream))
    with TestClient(app) as client:
        compact = client.get(f"/v1/comments/avatar/{UUID}")
        hyphenated = client.get("/v1/comments/avatar/01234567-89ab-cdef-0123-456789abcdef")

    assert compact.status_code == 200
    assert compact.headers["content-type"] == "image/png"
    assert compact.headers["cache-control"] == "public, max-age=3600"
    assert hyphenated.content == compact.content
    assert len(requests) == 2  # one profile and one texture fetch, not one per page view
    assert requests[0].url == f"https://sessionserver.mojang.com/session/minecraft/profile/{UUID}"
    assert requests[1].url == TEXTURE_URL  # profile http:// URLs are upgraded to HTTPS

    with Image.open(io.BytesIO(compact.content)) as head:
        assert head.size == (8, 8)
        assert head.getpixel((0, 0)) == (60, 70, 80, 255)
        assert head.getpixel((1, 0)) == (10, 20, 30, 255)


def test_avatar_negative_cache_and_cache_header(settings: Settings) -> None:
    requests: list[httpx.Request] = []

    def upstream(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(200, json=_profile(UUID, None))

    app = create_app(settings, http_transport=httpx.MockTransport(upstream))
    with TestClient(app) as client:
        first = client.get(f"/v1/comments/avatar/{UUID}")
        second = client.get(f"/v1/comments/avatar/{UUID}")

    assert first.status_code == second.status_code == 404
    assert first.headers["cache-control"] == "public, max-age=300"
    assert second.headers["cache-control"] == "public, max-age=300"
    assert len(requests) == 1


@pytest.mark.parametrize("url", [
    f"https://example.com/texture/{TEXTURE_HASH}",
    f"https://textures.minecraft.net.evil.example/texture/{TEXTURE_HASH}",
    f"https://textures.minecraft.net/texture/{TEXTURE_HASH.upper()}",
    f"https://textures.minecraft.net/texture/{TEXTURE_HASH}?redirect=https://evil.example",
])
def test_avatar_only_accepts_exact_official_texture_urls(
    settings: Settings,
    url: str,
) -> None:
    requests: list[httpx.Request] = []

    def upstream(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(200, json=_profile(UUID, url))

    app = create_app(settings, http_transport=httpx.MockTransport(upstream))
    with TestClient(app) as client:
        response = client.get(f"/v1/comments/avatar/{UUID}")

    assert response.status_code == 404
    assert len(requests) == 1
    assert requests[0].url.host == "sessionserver.mojang.com"


def test_avatar_does_not_follow_texture_redirects(settings: Settings) -> None:
    requests: list[httpx.Request] = []

    def upstream(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        if request.url.host == "sessionserver.mojang.com":
            return httpx.Response(200, json=_profile(UUID, TEXTURE_URL))
        return httpx.Response(
            302,
            headers={"Location": "https://evil.example/skin.png"},
        )

    app = create_app(settings, http_transport=httpx.MockTransport(upstream))
    with TestClient(app) as client:
        response = client.get(f"/v1/comments/avatar/{UUID}")

    assert response.status_code == 404
    assert [request.url.host for request in requests] == [
        "sessionserver.mojang.com", "textures.minecraft.net",
    ]


def test_avatar_does_not_follow_profile_redirects(settings: Settings) -> None:
    requests: list[httpx.Request] = []

    def upstream(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(
            302,
            headers={"Location": "https://evil.example/profile"},
        )

    app = create_app(settings, http_transport=httpx.MockTransport(upstream))
    with TestClient(app) as client:
        response = client.get(f"/v1/comments/avatar/{UUID}")

    assert response.status_code == 404
    assert [request.url.host for request in requests] == ["sessionserver.mojang.com"]


def test_avatar_requires_matching_profile_id(settings: Settings) -> None:
    requests: list[httpx.Request] = []

    def upstream(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(200, json=_profile("f" * 32, TEXTURE_URL))

    app = create_app(settings, http_transport=httpx.MockTransport(upstream))
    with TestClient(app) as client:
        response = client.get(f"/v1/comments/avatar/{UUID}")

    assert response.status_code == 404
    assert len(requests) == 1


def test_avatar_rejects_non_vanilla_skin_dimensions() -> None:
    assert _render_head(_skin_png((128, 64))) is None


def test_legacy_avatar_face_is_opaque_and_respects_overlay_detection() -> None:
    legacy = Image.new("RGBA", (64, 32), (0, 0, 0, 0))
    legacy.paste((5, 15, 25, 0), (8, 8, 16, 16))
    legacy.putpixel((40, 8), (100, 110, 120, 255))
    stream = io.BytesIO()
    legacy.save(stream, format="PNG")

    rendered = _render_head(stream.getvalue())
    assert rendered is not None
    with Image.open(io.BytesIO(rendered)) as head:
        assert head.getpixel((0, 0)) == (100, 110, 120, 255)
        assert head.getpixel((1, 0)) == (5, 15, 25, 255)

    # Legacy skins with >=128 alpha throughout the overlay-detection area have
    # no hat layer according to SkinTextureDownloader.
    opaque_detection = Image.new("RGBA", (64, 32), (0, 0, 0, 0))
    opaque_detection.paste((5, 15, 25, 0), (8, 8, 16, 16))
    opaque_detection.paste((1, 2, 3, 128), (32, 0, 64, 32))
    opaque_detection.putpixel((40, 8), (100, 110, 120, 255))
    stream = io.BytesIO()
    opaque_detection.save(stream, format="PNG")

    rendered = _render_head(stream.getvalue())
    assert rendered is not None
    with Image.open(io.BytesIO(rendered)) as head:
        assert head.getpixel((0, 0)) == (5, 15, 25, 255)
