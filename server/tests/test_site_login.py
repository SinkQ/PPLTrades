import re
import sqlite3
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from http.cookies import SimpleCookie
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest
from fastapi.testclient import TestClient

from app import config, ratelimit
from app.auth import FINANCIAL_SCOPE, STANDARD_SCOPE, Identity, issue_token
from app.config import Settings
from app.db import Database
from app.main import create_app
from app.site_login import PairingNotFound, PairingUnavailable, SiteLoginStore

SECRET = "site-login-test-secret-0123456789"
UUID = "0123456789abcdef0123456789abcdef"
OTHER_UUID = "fedcba9876543210fedcba9876543210"
ORIGIN = "https://ppltrades.pages.dev"
PAIR = "__Host-ppltrades_pair"
SESSION = "__Host-ppltrades_site"
ACCOUNT = {"uuid": UUID, "nickname": "Steve"}
IDENTITY = Identity(UUID, "Steve", 2**31)


@pytest.fixture
def settings(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Settings:
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE", raising=False)
    return Settings(secret=SECRET, admin_token="site-login-admin",
                    db_path=str(tmp_path / "site-login.db"), retention_days=0)


def app_for(settings: Settings):
    return create_app(settings, http_transport=httpx.MockTransport(lambda _: httpx.Response(204)))


@pytest.fixture
def client(settings: Settings):
    with TestClient(app_for(settings), base_url=ORIGIN) as client:
        yield client


def browser(client: TestClient, action: str, body: dict | None = None, **kwargs):
    return client.post(f"/v1/site-login/{action}", json={} if body is None else body,
                       headers={"Origin": ORIGIN, **kwargs.pop("headers", {})}, **kwargs)


def auth(name: str = "Steve", uuid: str = UUID, *, action: str = "inspect") -> dict[str, str]:
    scope = FINANCIAL_SCOPE if action == "approve" else STANDARD_SCOPE
    return {"Authorization": "Bearer " + issue_token(SECRET, uuid, name, int(time.time()) + 600, scope=scope)}


def native(client: TestClient, action: str, code: str, **kwargs):
    return client.post(f"/v1/site-login/{action}", json={"code": code},
                       headers=kwargs.pop("headers", auth(action=action)), **kwargs)


def start(client: TestClient, nickname: str = "Steve") -> dict:
    response = browser(client, "start", {"nickname": nickname})
    assert response.status_code == 200, response.text
    return response.json()


def login(client: TestClient) -> str:
    code = start(client)["code"]
    assert native(client, "approve", code).json() == {"ok": True}
    assert browser(client, "status").json() == {"status": "authenticated", "account": ACCOUNT}
    return client.cookies[SESSION]


def post_comment(client, text="Hello from the website", **headers):
    return client.post("/v1/comments", json={"key": "redstone", "text": text},
                       headers={"Origin": ORIGIN, **headers})


def cookie(response: httpx.Response, name: str):
    jar = SimpleCookie()
    for header in response.headers.get_list("set-cookie"):
        jar.load(header)
    return jar[name]


def test_complete_login_uses_signed_identity_and_one_time_approval(client: TestClient):
    attempt = start(client, "sTeVe")
    assert set(attempt) == {"code", "expiresAt"}
    assert re.fullmatch(r"[A-HJ-NP-Z2-9]{12}", attempt["code"])
    assert 295 <= attempt["expiresAt"] - int(time.time()) <= 300
    assert browser(client, "status").json() == {"status": "pending"}
    assert client.get("/v1/site-login/session").json() == {"account": None}
    assert native(client, "inspect", attempt["code"].lower()).json() == {
        "nickname": "sTeVe", "origin": ORIGIN, "expiresAt": attempt["expiresAt"],
    }
    assert native(client, "approve", attempt["code"].lower()).json() == {"ok": True}
    assert native(client, "approve", attempt["code"]).status_code == 404
    assert native(client, "inspect", attempt["code"]).status_code == 404
    pairing = client.cookies[PAIR]
    response = browser(client, "status")
    assert response.json() == {"status": "authenticated", "account": ACCOUNT}
    assert PAIR not in client.cookies
    assert client.get("/v1/site-login/session").json() == {"account": ACCOUNT}
    # A captured old cookie never mints a second session or returns the account.
    assert browser(client, "status", headers={"Cookie": f"{PAIR}={pairing}"}).json() == {
        "status": "expired",
    }
    assert client.get("/v1/site-login/session").json() == {"account": ACCOUNT}


def test_production_cookie_security_and_no_secret_response_body(client: TestClient):
    response = browser(client, "start", {"nickname": "Steve"})
    pair_cookie = cookie(response, PAIR)
    assert pair_cookie["secure"] and pair_cookie["httponly"]
    assert pair_cookie["samesite"] == "strict" and pair_cookie["path"] == "/"
    assert not pair_cookie["domain"] and int(pair_cookie["max-age"]) == 300
    assert re.fullmatch(r"[A-Za-z0-9_-]{43}", pair_cookie.value)
    assert pair_cookie.value not in response.text
    code = response.json()["code"]
    assert code != pair_cookie.value
    native(client, "approve", code)
    response = browser(client, "status")
    session_cookie = cookie(response, SESSION)
    assert session_cookie["secure"] and session_cookie["httponly"]
    assert session_cookie["samesite"] == "strict" and session_cookie["path"] == "/"
    assert not session_cookie["domain"]
    assert int(session_cookie["max-age"]) == config.SITE_SESSION_TTL_SECONDS
    assert re.fullmatch(r"[A-Za-z0-9_-]{43}", session_cookie.value)
    assert session_cookie.value != pair_cookie.value and session_cookie.value not in response.text
    cleared = cookie(response, PAIR)
    assert cleared["max-age"] == "0" and cleared["secure"] and cleared["httponly"]
    assert cleared["samesite"] == "strict"


def test_local_cookies_require_explicit_flag_and_exact_loopback_host(settings, monkeypatch):
    monkeypatch.setenv("PPLTRADES_LOCAL_SITE", "1")
    with TestClient(app_for(settings), base_url=config.SITE_LOGIN_LOCAL_ORIGIN) as local:
        response = local.post("/v1/site-login/start", json={"nickname": "Steve"},
                              headers={"Origin": config.SITE_LOGIN_LOCAL_ORIGIN})
        assert response.status_code == 200
        local_pair = cookie(response, "ppltrades_pair")
        assert not local_pair["secure"] and local_pair["httponly"]
        assert local_pair["samesite"] == "strict"
        code = response.json()["code"]
        assert native(local, "inspect", code).json()["origin"] == config.SITE_LOGIN_LOCAL_ORIGIN
        native(local, "approve", code)
        response = local.post("/v1/site-login/status", json={},
                              headers={"Origin": config.SITE_LOGIN_LOCAL_ORIGIN})
        assert response.json()["status"] == "authenticated"
        assert not cookie(response, "ppltrades_site")["secure"]
        assert local.get("/v1/site-login/session").json()["account"] == ACCOUNT
        assert post_comment(local, Origin=config.SITE_LOGIN_LOCAL_ORIGIN).status_code == 201
    # Even a local-preview process keeps Secure __Host- cookies on production.
    with TestClient(app_for(settings), base_url=ORIGIN) as production:
        response = browser(production, "start", {"nickname": "Alex"})
        assert cookie(response, PAIR)["secure"]
        assert all(not value.startswith("ppltrades_pair=")
                   for value in response.headers.get_list("set-cookie"))


@pytest.mark.parametrize("origin", [
    None, "null", "http://ppltrades.pages.dev", "https://evil.test",
    "https://ppltrades.pages.dev.evil.test", "https://ppltrades.pages.dev/",
    "https://ppltrades.pages.dev:443", "http://127.0.0.1:8788",
])
@pytest.mark.parametrize("action,body", [
    ("start", {"nickname": "Steve"}), ("status", {}), ("cancel", {}), ("logout", {}),
])
def test_browser_writes_require_exact_allowed_origin(client, origin, action, body):
    headers = {} if origin is None else {"Origin": origin}
    response = client.post(f"/v1/site-login/{action}", json=body, headers=headers)
    assert response.status_code == 403
    assert response.headers["cache-control"] == "no-store"
    assert "access-control-allow-origin" not in response.headers


@pytest.mark.parametrize("action,body", [
    ("start", {"nickname": "Steve"}), ("status", {}), ("cancel", {}), ("logout", {}),
    ("inspect", {"code": "A" * 12}), ("approve", {"code": "A" * 12}),
])
def test_login_requires_json_and_rejects_cross_site_fetch_metadata(client, action, body):
    headers = auth(action=action) if action in {"inspect", "approve"} else {"Origin": ORIGIN}
    response = client.post(f"/v1/site-login/{action}", content="{}", headers=headers)
    assert response.status_code == 415
    for fetch_site in ("cross-site", "same-site", "none"):
        response = client.post(f"/v1/site-login/{action}", json=body,
                               headers={**headers, "Sec-Fetch-Site": fetch_site})
        assert response.status_code == 403
    assert client.options(f"/v1/site-login/{action}", headers={
        "Origin": "https://evil.test", "Access-Control-Request-Method": "POST",
    }).status_code == 403


def test_session_read_rejects_cross_origin_but_allows_normal_originless_get(client):
    login(client)
    assert client.get("/v1/site-login/session").json() == {"account": ACCOUNT}
    for headers in ({"Origin": "https://evil.test"}, {"Sec-Fetch-Site": "cross-site"},
                    {"Origin": "null"}, {"Sec-Fetch-Site": "same-site"}):
        assert client.get("/v1/site-login/session", headers=headers).status_code == 403
    assert client.get("/v1/site-login/session", headers={
        "Sec-Fetch-Site": "same-origin",
    }).json() == {"account": ACCOUNT}


def test_duplicate_origins_cannot_bypass_exact_origin_policy(client):
    response = client.post("/v1/site-login/start", json={"nickname": "Steve"}, headers=[
        ("Origin", "https://evil.test"), ("Origin", ORIGIN),
    ])
    assert response.status_code == 403


@pytest.mark.parametrize("action", ["inspect", "approve"])
def test_mod_endpoints_need_bearer_and_refuse_other_player(client, action):
    code = start(client)["code"]
    assert native(client, action, code, headers={}).status_code == 401
    assert native(client, action, code, headers={"Authorization": "Bearer fake"}).status_code == 401
    assert native(client, action, code, headers=auth("Alex", OTHER_UUID, action=action)).status_code == 404
    assert native(client, action, code, headers={**auth(action=action), "Origin": ORIGIN}).status_code == 403
    assert native(client, action, code, headers={
        **auth("Alex", OTHER_UUID, action=action), "X-Nickname": "Steve", "X-UUID": UUID,
    }).status_code == 404
    response = client.post(f"/v1/site-login/{action}",
                           json={"code": code, "nickname": "Steve", "uuid": UUID},
                           headers=auth("Alex", OTHER_UUID, action=action))
    assert response.status_code == 400
    assert browser(client, "status").json() == {"status": "pending"}


def test_regular_token_may_inspect_but_cannot_mint_a_website_session(client):
    code = start(client)["code"]
    assert native(client, "inspect", code, headers=auth()).status_code == 200
    denied = native(client, "approve", code, headers=auth())
    assert denied.status_code == 401
    assert denied.headers["cache-control"] == "no-store"
    assert browser(client, "status").json() == {"status": "pending"}
    assert client.get("/v1/exchange/account").status_code == 401
    assert native(client, "approve", code).status_code == 200
    assert browser(client, "status").json() == {"status": "authenticated", "account": ACCOUNT}
    assert client.get("/v1/exchange/account").json()["uuid"] == UUID
    # Sending a regular bearer cannot fall back to the valid browser cookie.
    assert client.get("/v1/exchange/account", headers=auth()).status_code == 401


@pytest.mark.parametrize("nickname", ["", "a" * 17, "Steve\n", "Steve ", " Степан", 123, None])
def test_start_validates_nickname(client, nickname):
    assert browser(client, "start", {"nickname": nickname}).status_code == 400


def test_browser_cannot_supply_identity_at_any_stage(client):
    assert browser(client, "start", {"nickname": "Steve", "uuid": UUID}).status_code == 400
    start(client)
    for action in ("status", "cancel", "logout"):
        assert browser(client, action, {"uuid": UUID, "nickname": "Steve"}).status_code == 400


@pytest.mark.parametrize("code", ["A" * 12, "", "a" * 11, "I" * 12, "O" * 12, "0" * 12, "2" * 13])
def test_unknown_and_malformed_codes_are_not_found(client, code):
    for action in ("inspect", "approve"):
        response = native(client, action, code)
        assert response.status_code == 404
        assert response.json() == {"error": "pairing not found"}


def test_code_cannot_authenticate_or_poll_from_different_browser(client):
    code = start(client)["code"]
    pairing = client.cookies[PAIR]
    native(client, "approve", code)
    assert browser(client, "status", headers={"Cookie": ""}).json() == {"status": "expired"}
    for value in (code, code.lower(), "x" * 43):
        assert browser(client, "status", headers={"Cookie": f"{PAIR}={value}"}).json() == {
            "status": "expired",
        }
        assert client.get("/v1/site-login/session", headers={
            "Cookie": f"{SESSION}={value}",
        }).json() == {"account": None}
    # Invalid probes consumed none of the original browser's approval.
    assert browser(client, "status", headers={"Cookie": f"{PAIR}={pairing}"}).json() == {
        "status": "authenticated", "account": ACCOUNT,
    }


def test_site_and_mod_credentials_are_not_interchangeable(client):
    session = login(client)
    assert client.post("/v1/site-login/inspect", json={"code": "A" * 12},
                       headers={"Authorization": f"Bearer {session}"}).status_code == 401
    assert client.post("/v1/comments", json={"key": "redstone", "text": "hello"}).status_code == 403
    token = auth()["Authorization"].removeprefix("Bearer ")
    assert client.get("/v1/site-login/session", headers={
        "Cookie": f"{SESSION}={token}",
    }).json() == {"account": None}
    assert post_comment(client, Cookie=f"{SESSION}={token}").status_code == 401
    for authorization in ("", "Basic fallback", f"Bearer {session}"):
        assert post_comment(client, Authorization=authorization).status_code == 401
    response = post_comment(client, **auth("Alex", OTHER_UUID))
    assert response.status_code == 201
    assert response.json()["comment"]["uuid"] == OTHER_UUID
    assert response.json()["comment"]["nickname"] == "Alex"


def test_browser_comments_use_verified_identity_and_share_the_public_feed(client):
    assert post_comment(client).status_code == 401
    start(client)
    assert post_comment(client).status_code == 401
    login(client)
    response = post_comment(client, "  Cafe\u0301  ", **{"Sec-Fetch-Site": "same-origin"})
    assert response.status_code == 201, response.text
    assert response.headers["cache-control"] == "no-store"
    comment = response.json()["comment"]
    assert comment == {"id": comment["id"], **ACCOUNT, "text": "Café", "createdAt": comment["createdAt"]}
    assert client.get("/v1/comments", params={"key": "redstone"}).json()["comments"] == [comment]
    assert client.post("/v1/comments", headers={"Origin": ORIGIN}, json={
        "key": "redstone", "text": "hello", "nickname": "Alex", "uuid": OTHER_UUID,
    }).status_code == 400
    assert post_comment(client, "x" * 281).status_code == 400
    assert post_comment(client, "two\nlines").status_code == 400


def test_browser_report_uses_site_session_nickname(client):
    login(client)
    comment = post_comment(client).json()["comment"]
    path = f"/v1/comments/{comment['id']}/reports"
    assert client.post(path, headers={"Origin": ORIGIN}, json={"reason": "other"}).json() == {"reported": True}
    report = client.app.state.db.list_comment_reports(1)[0]
    assert report["reporterNickname"] == ACCOUNT["nickname"]


def test_browser_comments_accept_cyrillic(client):
    login(client)
    response = post_comment(client, "Незерит проклят", **{"Sec-Fetch-Site": "same-origin"})
    assert response.status_code == 201, response.text
    assert response.json()["comment"]["text"] == "Незерит проклят"


def test_browser_comments_require_same_origin_json(client):
    login(client)
    payload = {"key": "redstone", "text": "hello"}
    for headers in (
        [], [("Origin", "null")], [("Origin", "https://evil.test")],
        [("Origin", ORIGIN), ("Sec-Fetch-Site", "same-site")],
        [("Origin", ORIGIN), ("Origin", ORIGIN)],
    ):
        response = client.post("/v1/comments", json=payload, headers=headers)
        assert response.status_code == 403
        assert response.headers["cache-control"] == "no-store"
    response = client.post("/v1/comments", data=payload, headers={"Origin": ORIGIN})
    assert response.status_code == 415
    assert client.get("/v1/comments", params={"key": "redstone"}).json()["comments"] == []


def test_browser_and_mod_share_comment_moderation_and_quotas(settings):
    settings = replace(settings, comment_extra_blocked_words=("customword",),
                       comments_per_minute_per_account=1, comments_per_minute_per_ip=2)
    app = app_for(settings)
    with TestClient(app, base_url=ORIGIN) as client:
        login(client)
        blocked = post_comment(client, "CUSTOMWORD")
        assert blocked.status_code == 422
        assert blocked.json() == {"error": "comment_blocked"}
        assert post_comment(client).status_code == 201
        client.cookies.clear()
        login(client)
        assert post_comment(client).status_code == 429
        assert post_comment(client, **auth()).status_code == 429
        assert post_comment(client, **auth("Alex", OTHER_UUID)).status_code == 201
        assert post_comment(client, **auth("Other", "a" * 32)).status_code == 429


@pytest.mark.parametrize("approved", [False, True])
def test_expired_challenge_is_private_and_cannot_be_approved(client, monkeypatch, approved):
    attempt = start(client)
    if approved:
        assert native(client, "approve", attempt["code"]).status_code == 200
    monkeypatch.setattr("app.site_login.time.time", lambda: attempt["expiresAt"])
    assert native(client, "inspect", attempt["code"]).status_code == 404
    assert native(client, "approve", attempt["code"]).status_code == 404
    assert browser(client, "status").json() == {"status": "expired"}
    assert client.get("/v1/site-login/session").json() == {"account": None}


def test_session_expiry_and_unknown_cookie_are_inactive(client, monkeypatch):
    session = login(client)
    now = int(time.time()) + config.SITE_SESSION_TTL_SECONDS
    monkeypatch.setattr("app.site_login.time.time", lambda: now)
    response = client.get("/v1/site-login/session", headers={"Cookie": f"{SESSION}={session}"})
    assert response.json() == {"account": None}
    assert cookie(response, SESSION)["max-age"] == "0"
    assert post_comment(client, Cookie=f"{SESSION}={session}").status_code == 401
    assert browser(client, "logout").json() == {"ok": True}


def test_cancel_invalidates_challenge_and_replacement_invalidates_old_attempt(client):
    first = start(client)["code"]
    assert browser(client, "cancel").json() == {"ok": True}
    assert native(client, "approve", first).status_code == 404
    assert browser(client, "status").json() == {"status": "expired"}
    second = start(client)["code"]
    third = start(client)["code"]
    assert second != third
    assert native(client, "approve", second).status_code == 404
    assert native(client, "approve", third).status_code == 200


def test_logout_revokes_session_and_pending_login_and_handles_stale_cookies(client):
    secret = login(client)
    response = browser(client, "logout")
    assert response.json() == {"ok": True}
    assert cookie(response, SESSION)["max-age"] == "0"
    assert cookie(response, SESSION)["secure"] and cookie(response, SESSION)["httponly"]
    assert client.get("/v1/site-login/session", headers={
        "Cookie": f"{SESSION}={secret}",
    }).json() == {"account": None}
    assert post_comment(client, Cookie=f"{SESSION}={secret}").status_code == 401
    code = start(client)["code"]
    assert browser(client, "logout").json() == {"ok": True}
    assert native(client, "approve", code).status_code == 404
    assert browser(client, "logout", headers={
        "Cookie": f"{PAIR}=malformed; {SESSION}=malformed",
    }).json() == {"ok": True}


def test_ban_revokes_sessions_permanently_and_blocks_approved_pairing(client):
    secret = login(client)
    # Another browser approves, but has not consumed, a login for the same UUID.
    attempt = browser(client, "start", {"nickname": "Steve"}, headers={"Cookie": ""}).json()
    assert native(client, "approve", attempt["code"]).status_code == 200
    assert client.post("/v1/admin/bans", json={"uuid": UUID},
                       headers={"X-Admin-Token": "site-login-admin"}).status_code == 200
    assert client.get("/v1/site-login/session", headers={
        "Cookie": f"{SESSION}={secret}",
    }).json() == {"account": None}
    assert browser(client, "status").json() == {"status": "expired"}
    assert native(client, "approve", attempt["code"]).status_code == 403
    assert post_comment(client, Cookie=f"{SESSION}={secret}").status_code == 401
    assert client.delete(f"/v1/admin/bans/{UUID}", headers={
        "X-Admin-Token": "site-login-admin",
    }).status_code == 200
    assert client.get("/v1/site-login/session", headers={
        "Cookie": f"{SESSION}={secret}",
    }).json() == {"account": None}
    assert native(client, "approve", attempt["code"]).status_code == 404
    assert post_comment(client, Cookie=f"{SESSION}={secret}").status_code == 401


def test_session_defensively_checks_bans_even_if_inserted_outside_admin(client):
    session = login(client)
    client.app.state.db._tx(lambda c: c.execute(
        "INSERT INTO bans VALUES (?,?,?)", (UUID, "", int(time.time())),
    ))
    assert client.get("/v1/site-login/session").json() == {"account": None}
    client.app.state.db.remove_ban(UUID)
    assert client.get("/v1/site-login/session", headers={
        "Cookie": f"{SESSION}={session}",
    }).json() == {"account": None}


def test_codes_browser_bindings_sessions_and_revocations_survive_restart(settings):
    with TestClient(app_for(settings), base_url=ORIGIN) as first:
        attempt = start(first)
        pairing = first.cookies[PAIR]
    with TestClient(app_for(settings), base_url=ORIGIN) as second:
        assert native(second, "inspect", attempt["code"]).status_code == 200
        native(second, "approve", attempt["code"])
    with TestClient(app_for(settings), base_url=ORIGIN) as third:
        response = browser(third, "status", headers={"Cookie": f"{PAIR}={pairing}"})
        assert response.json() == {"status": "authenticated", "account": ACCOUNT}
        session = third.cookies[SESSION]
    with TestClient(app_for(settings), base_url=ORIGIN) as fourth:
        assert fourth.get("/v1/site-login/session", headers={
            "Cookie": f"{SESSION}={session}",
        }).json() == {"account": ACCOUNT}
        assert native(fourth, "approve", attempt["code"]).status_code == 404
        assert browser(fourth, "logout", headers={
            "Cookie": f"{SESSION}={session}",
        }).json() == {"ok": True}
    with TestClient(app_for(settings), base_url=ORIGIN) as fifth:
        assert fifth.get("/v1/site-login/session", headers={
            "Cookie": f"{SESSION}={session}",
        }).json() == {"account": None}


def test_database_contains_only_scoped_hmac_credentials(client, settings):
    attempt = start(client)
    pairing = client.cookies[PAIR]
    native(client, "approve", attempt["code"])
    browser(client, "status")
    session = client.cookies[SESSION]
    with sqlite3.connect(settings.db_path) as conn:
        pair_row = conn.execute("SELECT secret_hash,code_hash FROM site_login_pairings").fetchone()
        session_row = conn.execute("SELECT secret_hash FROM site_login_sessions").fetchone()
    for digest in (*pair_row, *session_row):
        assert re.fullmatch("[0-9a-f]{64}", digest)
        assert digest not in {attempt["code"], pairing, session}
    assert len(set((*pair_row, *session_row))) == 3


def test_rate_limits_start_polling_and_native_account(client, monkeypatch):
    # All requests below exercise the same fixed window, even across a real minute boundary.
    now = time.time()
    monkeypatch.setattr(ratelimit, "time", SimpleNamespace(time=lambda: now))
    for i in range(10):
        assert browser(client, "start", {"nickname": f"Steve{i}"}).status_code == 200
    assert browser(client, "start", {"nickname": "Steve11"}).status_code == 429
    for _ in range(90):
        assert browser(client, "status").status_code == 200
    assert browser(client, "status").status_code == 429
    for _ in range(60):
        assert native(client, "inspect", "A" * 12).status_code == 404
    assert native(client, "approve", "A" * 12).status_code == 429


def test_untrusted_native_requests_are_ip_limited(client):
    for _ in range(120):
        assert native(client, "inspect", "A" * 12, headers={}).status_code == 401
    assert native(client, "approve", "A" * 12, headers={}).status_code == 429


def test_login_surface_is_no_store_on_success_and_errors(client):
    for response in (
        client.get("/v1/site-login/session"),
        browser(client, "start", {"nickname": "Steve"}),
        browser(client, "status"),
        native(client, "inspect", "A" * 12),
        browser(client, "start", {"nickname": ""}),
        client.get("/v1/site-login/start"),
        client.post("/v1/site-login/status", content="x" * (config.MAX_BODY_BYTES + 1),
                    headers={"Origin": ORIGIN, "Content-Type": "application/json"}),
    ):
        assert response.headers["cache-control"] == "no-store"
        assert "access-control-allow-origin" not in response.headers


@pytest.fixture
def stores(settings):
    db1, db2 = Database(settings.db_path), Database(settings.db_path)
    try:
        yield SiteLoginStore(db1, SECRET), SiteLoginStore(db2, SECRET)
    finally:
        db1.close()
        db2.close()


def race(a, b):
    barrier = threading.Barrier(2)

    def run(fn):
        barrier.wait(timeout=10)
        return fn()

    with ThreadPoolExecutor(max_workers=2) as pool:
        one, two = pool.submit(run, a), pool.submit(run, b)
        return one.result(timeout=15), two.result(timeout=15)


def test_comment_authorization_and_write_exclude_concurrent_revocation(stores, settings):
    one, two = stores
    code, pairing, _ = one.start("Steve", ORIGIN, None, None)
    one.approve(code, IDENTITY)
    _, _, session = one.status(pairing, None)
    assert session is not None

    def check(uuid):
        assert uuid == UUID
        # A second connection (such as another worker handling logout or ban)
        # cannot start a write after this authorization but before the insert.
        conn = sqlite3.connect(settings.db_path, timeout=0)
        try:
            with pytest.raises(sqlite3.OperationalError, match="locked"):
                conn.execute("BEGIN IMMEDIATE")
        finally:
            conn.close()

    comment = one.create_comment(session, "redstone", "Before logout", check)
    assert comment is not None
    two.logout(None, session)
    assert one.create_comment(session, "redstone", "After logout", check) is None
    assert two.db.list_comments("redstone", None, 30) == [comment]


def test_approve_and_consume_are_single_use_across_connections(stores):
    one, two = stores
    code, pairing, _ = one.start("Steve", ORIGIN, None, None)

    def approve(store):
        try:
            store.approve(code, IDENTITY)
            return "ok"
        except PairingNotFound:
            return "not found"

    assert sorted(race(lambda: approve(one), lambda: approve(two))) == ["not found", "ok"]
    results = race(lambda: one.status(pairing, None), lambda: two.status(pairing, None))
    assert sorted(result[0] for result in results) == ["authenticated", "expired"]
    minted = next(result[2] for result in results if result[2] is not None)
    assert one.session(minted) == ACCOUNT
    assert one.db._tx(lambda c: c.execute("SELECT COUNT(*) FROM site_login_sessions").fetchone()[0]) == 1


@pytest.mark.parametrize("action", ["logout", "cancel"])
def test_logout_or_cancel_racing_consumption_cannot_resurrect_session(stores, action):
    one, two = stores
    for _ in range(8):
        code, pairing, _ = one.start("Steve", ORIGIN, None, None)
        one.approve(code, IDENTITY)
        stop = (lambda: two.logout(pairing, None)) if action == "logout" else (lambda: two.cancel(pairing))
        consumed, _ = race(lambda: one.status(pairing, None), stop)
        if consumed[2] is not None:
            assert one.session(consumed[2]) is None
        assert one.status(pairing, None)[0] == "expired"


def test_new_start_racing_old_consume_never_leaves_old_session_live(stores):
    one, two = stores
    code, pairing, _ = one.start("Steve", ORIGIN, None, None)
    one.approve(code, IDENTITY)
    consumed, replacement = race(
        lambda: one.status(pairing, None),
        lambda: two.start("Alex", ORIGIN, pairing, None),
    )
    if consumed[2] is not None:
        assert one.session(consumed[2]) is None
    assert one.status(pairing, None)[0] == "expired"
    assert one.status(replacement[1], None)[0] == "pending"
    # A logout with pre-replacement cookies also cancels the new attempt.
    one.logout(pairing, None)
    assert one.status(replacement[1], None)[0] == "expired"


def test_stale_session_logout_cancels_new_login_lineage(stores):
    one, _ = stores
    code, pairing, _ = one.start("Steve", ORIGIN, None, None)
    one.approve(code, IDENTITY)
    _, _, session = one.status(pairing, None)
    code2, pairing2, _ = one.start("Steve", ORIGIN, None, session)
    assert one.session(session) is None
    one.approve(code2, IDENTITY)
    _, _, session2 = one.status(pairing2, None)
    assert one.session(session2) == ACCOUNT
    one.logout(None, session)
    assert one.session(session2) is None


def test_expiry_cleanup_does_not_break_logout_with_in_flight_pairing_cookie(stores, monkeypatch):
    one, _ = stores
    code, pairing, expiry = one.start("Steve", ORIGIN, None, None)
    one.approve(code, IDENTITY)
    _, _, session = one.status(pairing, None)
    monkeypatch.setattr("app.site_login.time.time", lambda: expiry)
    # Another browser triggers cleanup after this cookie expires, while the
    # response setting the first browser's session could still be in flight.
    one.start("Alex", ORIGIN, None, None)
    assert one.session(session) == ACCOUNT
    one.logout(pairing, None)
    assert one.session(session) is None


def test_ban_racing_consume_never_leaves_account_authenticated(stores):
    one, two = stores
    code, pairing, _ = one.start("Steve", ORIGIN, None, None)
    one.approve(code, IDENTITY)
    consumed, _ = race(
        lambda: one.status(pairing, None),
        lambda: two.db.add_ban(UUID, "", int(time.time())),
    )
    if consumed[2] is not None:
        assert one.session(consumed[2]) is None
    assert one.status(pairing, None)[0] == "expired"
    two.db.remove_ban(UUID)
    if consumed[2] is not None:
        assert one.session(consumed[2]) is None


def test_pairing_capacity_preserves_live_challenges_and_cleans_expiry(stores, monkeypatch):
    store, _ = stores
    monkeypatch.setattr(config, "SITE_LOGIN_MAX_PAIRINGS", 2)
    code, pairing, expiry = store.start("Steve", ORIGIN, None, None)
    store.start("Alex", ORIGIN, None, None)
    with pytest.raises(PairingUnavailable):
        store.start("Third", ORIGIN, None, None)
    assert store.status(pairing, None)[0] == "pending"
    assert store.inspect(code, IDENTITY)["nickname"] == "Steve"
    monkeypatch.setattr("app.site_login.time.time", lambda: expiry)
    _, replacement, _ = store.start("Steve", ORIGIN, None, None)
    assert store.status(replacement, None)[0] == "pending"
    assert store.db._tx(lambda c: c.execute("SELECT COUNT(*) FROM site_login_pairings").fetchone()[0]) == 1


def test_session_capacity_never_evicts_live_session_or_consumes_approval(stores, monkeypatch):
    store, _ = stores
    monkeypatch.setattr(config, "SITE_LOGIN_MAX_SESSIONS", 1)
    code, pairing, _ = store.start("Steve", ORIGIN, None, None)
    store.approve(code, IDENTITY)
    _, _, session = store.status(pairing, None)
    code2, pairing2, _ = store.start("Steve", ORIGIN, None, None)
    store.approve(code2, IDENTITY)
    with pytest.raises(PairingUnavailable):
        store.status(pairing2, None)
    assert store.session(session) == ACCOUNT
    monkeypatch.setattr(config, "SITE_LOGIN_MAX_SESSIONS", 2)
    assert store.status(pairing2, None)[0] == "authenticated"
