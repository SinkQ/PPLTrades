import time

import httpx
import pytest
from fastapi.testclient import TestClient

from app import config, main
from app.auth import issue_token
from app.exchange import ExchangeConfig, UNITS
from test_exchange_engine import credit_vault
from test_site_login_mc import FakeMcOAuth, SECRET, SESSION, UUID, cookie, make_settings

ORIGIN = config.SITE_LOGIN_ORIGIN
MIRROR = config.SITE_LOGIN_MIRROR_ORIGIN
ACCOUNT = {"X-Exchange-Account": UUID}
WALLET = "/v1/site-wallet"
MOD_WALLET = "/v1/exchange/wallet"
WITHDRAW = WALLET + "/withdrawals"
BODY = {"requestId": "a" * 32, "diamonds": 3}


def mod_auth(scope="financial"):
    return {**ACCOUNT, "Authorization": "Bearer " + issue_token(
        SECRET, UUID, "Steve", int(time.time()) + 600, scope=scope,
    )}


def site(origin):
    return {"Origin": origin, "Sec-Fetch-Site": "same-origin", **ACCOUNT}


def check(response, status):
    assert response.status_code == status, response.text
    assert response.headers["cache-control"] == "no-store"
    return response.json()


@pytest.fixture
def wallet_app(tmp_path, monkeypatch):
    monkeypatch.setenv("PPLTRADES_OFFICE_WALLET", "1")
    mc = FakeMcOAuth()
    app = main.create_app(make_settings(
        tmp_path, exchange=ExchangeConfig(enabled=True, allowed_uuids=frozenset({"*"})),
    ), http_transport=httpx.MockTransport(mc))
    return app, mc


def login(browser, mc, origin):
    return browser.post("/v1/site-login/mc-code", headers=site(origin), json={"code": mc.issue()})


@pytest.mark.parametrize("origin", [ORIGIN, MIRROR])
def test_website_wallet_reads_and_reserves_real_office_funds(wallet_app, origin):
    app, mc = wallet_app
    with TestClient(app, base_url=origin) as mod:
        browser = TestClient(app, base_url=origin)
        operator = TestClient(app, base_url=config.SITE_LOGIN_LOCAL_ORIGIN, client=("127.0.0.1", 50000))
        credit_vault(app.state.db, UUID, 10, "wallet-fund")
        operator.post("/v1/admin/exchange/custody", headers={
            "X-Admin-Token": "admin", "Origin": config.SITE_LOGIN_LOCAL_ORIGIN,
        }, json={"account": UUID, "kind": "deposit", "diamonds": 10, "reference": "wallet-deposit"}).raise_for_status()

        response = login(browser, mc, origin)
        check(response, 200)
        assert "__Host-ppltrades_withdraw" not in response.cookies
        initial = check(browser.get(WALLET, headers=ACCOUNT), 200)
        assert initial == check(mod.get(MOD_WALLET, headers=mod_auth()), 200)
        assert initial["diamonds"]["available"] == 10 * UNITS

        created = check(browser.post(WITHDRAW, headers=site(origin), json=BODY), 200)
        assert created == {"id": created["id"], "status": "reserved", **BODY}
        assert check(browser.post(WITHDRAW, headers=site(origin), json=BODY), 200) == created
        assert check(mod.post(MOD_WALLET + "/withdrawals", headers=mod_auth(), json=BODY), 200) == created
        updated = check(browser.get(WALLET, headers=ACCOUNT), 200)
        assert updated == check(mod.get(MOD_WALLET, headers=mod_auth()), 200)
        assert updated["withdrawal"] == created
        assert updated["diamonds"]["available"] == 7 * UNITS
        assert updated["history"][0]["delta"] == -3 * UNITS


@pytest.mark.parametrize("origin", [ORIGIN, MIRROR])
def test_site_notice_uses_session_and_shares_mod_limit_without_credit(wallet_app, origin):
    app, mc = wallet_app
    path = WALLET + "/deposit-notices"
    with TestClient(app, base_url=origin) as browser:
        check(browser.post(path, headers=site(origin), json=BODY), 401)
        check(login(browser, mc, origin), 200)
        before = check(browser.get(WALLET, headers=ACCOUNT), 200)
        check(browser.post(path, headers=ACCOUNT, json=BODY), 403)
        check(browser.post(path, headers={**site(origin), "X-Exchange-Account": "f" * 32}, json=BODY), 409)
        check(browser.post(path, headers=site(origin), json={**BODY, "nickname": "Other"}), 400)
        for _ in range(2):
            assert check(browser.post(path, headers=site(origin), json=BODY), 200) == {**BODY, "ok": True}
        mod = TestClient(app, base_url=origin)
        response = mod.post(MOD_WALLET + "/deposit-notices", headers=mod_auth(),
                            json={**BODY, "requestId": "b" * 32})
        assert response.status_code == 429
        assert check(browser.get(WALLET, headers=ACCOUNT), 200) == before
        assert app.state.db._tx(lambda conn: [tuple(r) for r in conn.execute(
            "SELECT uuid,nickname,diamonds FROM ex_office_deposit_notices"
        )]) == [(UUID, "Steve", 3)]


def test_active_pairing_and_existing_sessions_can_withdraw(wallet_app):
    app, mc = wallet_app
    with TestClient(app, base_url=ORIGIN) as browser:
        check(browser.get(WALLET, headers=ACCOUNT), 401)
        check(browser.post(WITHDRAW, headers=site(ORIGIN), json=BODY), 401)
        code = browser.post("/v1/site-login/start", headers=site(ORIGIN), json={"nickname": "Steve"}).json()["code"]
        check(browser.post("/v1/site-login/approve", headers=mod_auth(), json={"code": code}), 200)
        check(browser.post("/v1/site-login/status", headers=site(ORIGIN), json={}), 200)
        check(browser.get(WALLET, headers=ACCOUNT), 200)
        no_funds = {"error": "insufficient available diamonds"}
        assert check(browser.post(WITHDRAW, headers=site(ORIGIN), json=BODY), 409) == no_funds

        old = app.state.site_logins.create_verified_session(UUID, "Steve", None, None)
        old_cookie = {"Cookie": f"{SESSION}={old}"}
        check(browser.get(WALLET, headers={**ACCOUNT, **old_cookie}), 200)
        assert check(browser.post(WITHDRAW, headers={**site(ORIGIN), **old_cookie}, json=BODY), 409) == no_funds
        check(browser.post("/v1/site-login/mc-code", headers={"Origin": ORIGIN}, json={"code": mc.issue()}), 200)
        check(browser.get(WALLET, headers=ACCOUNT), 200)
        assert check(browser.post(WITHDRAW, headers=site(ORIGIN), json=BODY), 409) == no_funds


def test_site_wallet_rejects_cross_origin_mixed_credentials_and_ambiguous_request(wallet_app):
    app, mc = wallet_app
    with TestClient(app, base_url=MIRROR) as browser:
        login(browser, mc, MIRROR).raise_for_status()
        for headers in [
            {"Sec-Fetch-Site": "same-origin", **ACCOUNT},
            {"Origin": MIRROR, **ACCOUNT},
            {**site(MIRROR), "Origin": "null"},
            {**site(MIRROR), "Origin": MIRROR + ".invalid"},
            {**site(MIRROR), "Origin": ORIGIN, "Sec-Fetch-Site": "same-site"},
            {**site(MIRROR), "Sec-Fetch-Site": "cross-site"},
            [*site(MIRROR).items(), ("Origin", MIRROR)],
            [*site(MIRROR).items(), ("Sec-Fetch-Site", "same-origin")],
        ]:
            check(browser.post(WITHDRAW, headers=headers, json=BODY), 403)
        # A direct request to the mirror must not claim the Pages Origin.
        check(browser.post(WITHDRAW, headers=site(ORIGIN), json=BODY), 403)
        check(browser.get(WALLET, headers={**ACCOUNT, "Sec-Fetch-Site": "cross-site"}), 403)
        check(browser.get(WALLET, headers=mod_auth()), 401)
        check(browser.post(WITHDRAW, headers={**site(MIRROR), **mod_auth()}, json=BODY), 401)
        # The mod endpoints continue to reject cookie/Origin callers and standard tokens.
        mod = TestClient(app)
        assert mod.get(MOD_WALLET, headers=mod_auth("standard")).status_code == 401
        assert mod.get(MOD_WALLET, headers={**mod_auth(), "Origin": MIRROR}).status_code == 401
        check(browser.get(WALLET), 409)
        check(browser.get(WALLET, headers={"X-Exchange-Account": "f" * 32}), 409)
        check(browser.post(WITHDRAW, headers=[*site(MIRROR).items(), *ACCOUNT.items()], json=BODY), 409)
        check(browser.post(WITHDRAW, headers=site(MIRROR), data=BODY), 415)
        check(browser.post(WITHDRAW, headers={**site(MIRROR), "Content-Type": "application/json"},
                           content='{"diamonds":2,"diamonds":3}'), 400)
        check(browser.post(WITHDRAW, headers=site(MIRROR), json={**BODY, "uuid": UUID}), 400)
        assert browser.get(WALLET, headers=ACCOUNT).json()["withdrawals"] == []


def test_withdraw_checks_session_lifetime_logout_and_ban(wallet_app, monkeypatch):
    app, mc = wallet_app
    with TestClient(app, base_url=ORIGIN) as browser:
        first = login(browser, mc, ORIGIN)
        first.raise_for_status()
        first_session = cookie(first, SESSION).value
        now = int(time.time())
        with monkeypatch.context() as clock:
            clock.setattr(time, "time", lambda: now + 3600)
            assert check(browser.post(WITHDRAW, headers=site(ORIGIN), json=BODY), 409) == {
                "error": "insufficient available diamonds",
            }
            clock.setattr(time, "time", lambda: now + config.SITE_SESSION_TTL_SECONDS + 1)
            check(browser.post(WITHDRAW, headers={
                **site(ORIGIN), "Cookie": f"{SESSION}={first_session}",
            }, json=BODY), 401)
        second = login(browser, mc, ORIGIN)
        second.raise_for_status()
        second_session = cookie(second, SESSION).value
        assert first_session != second_session
        check(browser.post("/v1/site-login/logout", headers=site(ORIGIN), json={}), 200)
        check(browser.post(WITHDRAW, headers={
            **site(ORIGIN), "Cookie": f"{SESSION}={second_session}",
        }, json=BODY), 401)
        login(browser, mc, ORIGIN).raise_for_status()
        check(browser.post("/v1/admin/bans", headers={"X-Admin-Token": "admin"}, json={"uuid": UUID}), 200)
        check(browser.post(WITHDRAW, headers=site(ORIGIN), json=BODY), 401)


def test_site_wallet_disabled(tmp_path, monkeypatch):
    monkeypatch.delenv("PPLTRADES_OFFICE_WALLET", raising=False)
    with TestClient(main.create_app(make_settings(tmp_path)), base_url=ORIGIN) as browser:
        check(browser.get(WALLET, headers=ACCOUNT), 404)
        check(browser.post(WITHDRAW, headers=site(ORIGIN), json=BODY), 404)
