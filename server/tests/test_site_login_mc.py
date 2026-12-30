"""Website login with a one-time code from a self-hosted mc-oauth-rs server."""

import time
from http.cookies import SimpleCookie
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app import config
from app.config import Settings
from app.main import create_app

SECRET = "site-login-mc-test-secret-0123456789"
MC_SECRET = "mc-oauth-shared-secret"
MC_URL = "https://ppltrades.chickenkiller.com/mc-oauth"
UUID = "0123456789abcdef0123456789abcdef"
ORIGIN = "https://ppltrades.pages.dev"
PAIR = "__Host-ppltrades_pair"
SESSION = "__Host-ppltrades_site"
ACCOUNT = {"uuid": UUID, "nickname": "Steve"}


class FakeMcOAuth:
    """Single-use, secret-checked codes like mc-oauth-rs."""

    def __init__(self) -> None:
        self.codes: dict[str, dict] = {}
        self.requests: list[httpx.Request] = []
        self.mode = "ok"

    def issue(self, code: str = "123456", nickname: str = "Steve", uuid: str = UUID) -> str:
        self.codes[code] = {"nickname": nickname, "UUID": uuid, "properties": [
            {"name": "textures", "value": "e30=", "signature": "sig"},
        ]}
        return code

    def __call__(self, request: httpx.Request) -> httpx.Response:
        if request.url.host != "ppltrades.chickenkiller.com":
            return httpx.Response(204)  # other outbound calls (mojang, avatars)
        self.requests.append(request)
        if self.mode == "down":
            raise httpx.ConnectError("refused", request=request)
        if self.mode == "error":
            return httpx.Response(502)
        if self.mode == "garbage":
            return httpx.Response(200, json={"nickname": "bad name!", "UUID": "nope"})
        if request.headers.get("x-mc-oauth-secret") != MC_SECRET:
            return httpx.Response(401)
        prefix = "/mc-oauth/code/"
        assert request.url.path.startswith(prefix)
        profile = self.codes.pop(request.url.path[len(prefix):], None)
        if profile is None:
            return httpx.Response(404, json={"error": "not found"})
        return httpx.Response(200, json=profile)


@pytest.fixture
def mc() -> FakeMcOAuth:
    return FakeMcOAuth()


def make_settings(tmp_path: Path, **overrides) -> Settings:
    values = dict(secret=SECRET, admin_token="admin", db_path=str(tmp_path / "mc.db"),
                  mc_oauth_url=MC_URL, mc_oauth_secret=MC_SECRET,
                  mc_oauth_server="ppltrades.chickenkiller.com")
    values.update(overrides)
    return Settings(**values)


@pytest.fixture
def client(tmp_path: Path, mc: FakeMcOAuth, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE", raising=False)
    # X-Forwarded-For is honoured only from a configured reverse proxy (here: the test peer).
    settings = make_settings(tmp_path, trust_proxy_headers=True, trusted_proxy_networks=("192.0.2.10/32",))
    app = create_app(settings, http_transport=httpx.MockTransport(mc))
    with TestClient(app, base_url=ORIGIN, client=("192.0.2.10", 50000)) as c:
        yield c


def submit(client: TestClient, code, **kwargs):
    headers = {"Origin": ORIGIN, **kwargs.pop("headers", {})}
    return client.post("/v1/site-login/mc-code", json={"code": code}, headers=headers, **kwargs)


def cookie(response: httpx.Response, name: str):
    jar = SimpleCookie()
    for header in response.headers.get_list("set-cookie"):
        jar.load(header)
    return jar[name]


def test_valid_code_creates_the_same_site_session(client, mc):
    code = mc.issue()
    response = submit(client, code)
    assert response.status_code == 200, response.text
    assert response.json() == {"status": "authenticated", "account": ACCOUNT}
    assert response.headers["cache-control"] == "no-store"
    session = cookie(response, SESSION)
    assert session["secure"] and session["httponly"] and session["samesite"] == "strict"
    assert session["path"] == "/" and not session["domain"]
    assert int(session["max-age"]) == config.SITE_SESSION_TTL_SECONDS
    assert session.value not in response.text
    assert mc.requests[0].headers["x-mc-oauth-secret"] == MC_SECRET
    assert str(mc.requests[0].url) == f"{MC_URL}/code/{code}"
    assert client.get("/v1/site-login/session").json() == {"account": ACCOUNT}
    exchange = client.get("/v1/exchange/account")
    assert exchange.status_code == 200 and exchange.json()["uuid"] == ACCOUNT["uuid"]
    assert exchange.headers["cache-control"] == "no-store"
    # Single use upstream: replay fails and does not disturb the session.
    assert submit(client, code).status_code == 400
    assert client.get("/v1/site-login/session").json() == {"account": ACCOUNT}
    # Logout works exactly as for mod-approved sessions.
    assert client.post("/v1/site-login/logout", json={}, headers={"Origin": ORIGIN}).json() == {"ok": True}
    assert client.get("/v1/exchange/account").status_code == 401
    assert client.get("/v1/site-login/session", headers={"Cookie": f"{SESSION}={session.value}"}).json() == {
        "account": None,
    }


def test_official_mirror_has_its_own_login_session(client, mc):
    mirror = config.SITE_LOGIN_MIRROR_ORIGIN
    with TestClient(client.app, base_url=mirror) as browser:
        headers = {"Origin": mirror, "Sec-Fetch-Site": "same-origin"}
        pairing = browser.post("/v1/site-login/start", headers=headers, json={"nickname": "Steve"})
        assert pairing.status_code == 200 and pairing.json()["code"]
        response = browser.post("/v1/site-login/mc-code", headers=headers, json={"code": mc.issue()})
        assert response.status_code == 200 and response.json()["account"] == ACCOUNT
        assert cookie(response, SESSION)["secure"] and not cookie(response, SESSION)["domain"]
        assert browser.get("/v1/site-login/session").json()["account"] == ACCOUNT
        assert client.get("/v1/site-login/session").json()["account"] is None
        assert browser.post("/v1/site-login/logout", headers={**headers, "Sec-Fetch-Site": "cross-site"},
                            json={}).status_code == 403
        assert browser.post("/v1/site-login/logout", headers={**headers, "Origin": mirror + ".example"},
                            json={}).status_code == 403


def test_new_login_supersedes_previous_session_and_pending_pairing(client, mc):
    assert submit(client, mc.issue("111111")).status_code == 200
    old = client.cookies[SESSION]
    start = client.post("/v1/site-login/start", json={"nickname": "Steve"}, headers={"Origin": ORIGIN})
    assert start.status_code == 200
    response = submit(client, mc.issue("222222", nickname="Alex", uuid="f" * 32))
    assert response.json()["account"] == {"uuid": "f" * 32, "nickname": "Alex"}
    assert cookie(response, PAIR)["max-age"] == "0"
    assert client.post("/v1/site-login/status", json={}, headers={"Origin": ORIGIN}).json() == {
        "status": "expired",
    }
    assert client.get("/v1/site-login/session").json()["account"]["nickname"] == "Alex"
    stale = client.get("/v1/site-login/session", headers={"Cookie": f"{SESSION}={old}"})
    assert stale.json() == {"account": None}


@pytest.mark.parametrize("code", ["12345", "1234567", "abcdef", "12 456", "１２３４５６", ""])
def test_malformed_code_is_rejected_without_upstream_call(client, mc, code):
    response = submit(client, code)
    assert response.status_code == 400
    assert response.json() == {"error": "invalid or expired code"}
    assert mc.requests == []


def test_unknown_or_expired_code_is_400(client, mc):
    response = submit(client, "654321")
    assert response.status_code == 400
    assert response.json() == {"error": "invalid or expired code"}
    assert SESSION not in client.cookies
    assert client.get("/v1/site-login/session").json() == {"account": None}


def test_banned_player_gets_no_session(client, mc):
    client.app.state.db.add_ban(UUID, "", int(time.time()))
    response = submit(client, mc.issue())
    assert response.status_code == 403
    assert response.json() == {"error": "banned"}
    assert SESSION not in client.cookies


@pytest.mark.parametrize("mode", ["down", "error", "garbage"])
def test_upstream_failure_is_503(client, mc, mode):
    mc.mode = mode
    response = submit(client, mc.issue())
    assert response.status_code == 503
    assert response.json() == {"error": "Minecraft login server unavailable"}
    assert SESSION not in client.cookies


def test_wrong_shared_secret_is_reported_as_unavailable(tmp_path, mc, monkeypatch):
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE", raising=False)
    app = create_app(make_settings(tmp_path, mc_oauth_secret="wrong"),
                     http_transport=httpx.MockTransport(mc))
    with TestClient(app, base_url=ORIGIN) as c:
        assert submit(c, mc.issue()).status_code == 503


def test_rate_limit_per_ip(client, mc):
    for i in range(10):
        assert submit(client, f"{i:06d}").status_code == 400
    assert submit(client, mc.issue()).status_code == 429
    # Another client IP is not affected.
    assert submit(client, mc.issue("999999"),
                  headers={"X-Forwarded-For": "203.0.113.9"}).status_code == 200


def test_rate_limit_per_code(client, mc):
    for i in range(5):
        response = submit(client, "777777", headers={"X-Forwarded-For": f"203.0.113.{i}"})
        assert response.status_code == 400
    mc.issue("777777")
    assert submit(client, "777777", headers={"X-Forwarded-For": "203.0.113.200"}).status_code == 429


def test_csrf_and_content_type_checks_apply(client, mc):
    code = mc.issue()
    assert submit(client, code, headers={"Origin": "https://evil.example"}).status_code == 403
    assert client.post("/v1/site-login/mc-code", json={"code": code}).status_code == 403
    assert submit(client, code, headers={"Sec-Fetch-Site": "cross-site"}).status_code == 403
    assert client.post("/v1/site-login/mc-code", content=f'{{"code":"{code}"}}',
                       headers={"Origin": ORIGIN, "Content-Type": "text/plain"}).status_code == 415
    assert mc.requests == []
    assert client.post("/v1/site-login/mc-code", json={"code": code, "x": 1},
                       headers={"Origin": ORIGIN}).status_code == 400


def test_config_advertises_server_only_when_enabled(client, tmp_path, monkeypatch):
    assert client.get("/v1/config").json()["mcAuthServer"] == "ppltrades.chickenkiller.com"
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE", raising=False)
    app = create_app(Settings(secret=SECRET, db_path=str(tmp_path / "off.db")),
                     http_transport=httpx.MockTransport(lambda _: httpx.Response(204)))
    with TestClient(app, base_url=ORIGIN) as off:
        assert "mcAuthServer" not in off.get("/v1/config").json()
        response = submit(off, "123456")
        assert response.status_code == 404


def test_server_address_defaults_to_mc_oauth_host(tmp_path):
    assert make_settings(tmp_path, mc_oauth_server="").mc_oauth_display_server == \
        "ppltrades.chickenkiller.com"


def test_settings_validation(tmp_path, monkeypatch):
    with pytest.raises(ValueError):
        make_settings(tmp_path, mc_oauth_secret="")
    with pytest.raises(ValueError):
        make_settings(tmp_path, mc_oauth_url="http://example.com/mc-oauth")
    monkeypatch.setenv("SECRET", SECRET)
    monkeypatch.setenv("MC_OAUTH_URL", MC_URL + "/")
    monkeypatch.setenv("MC_OAUTH_SECRET", MC_SECRET)
    monkeypatch.delenv("MC_OAUTH_SERVER", raising=False)
    settings = Settings.from_env()
    assert settings.mc_oauth_url == MC_URL and settings.mc_oauth_enabled
