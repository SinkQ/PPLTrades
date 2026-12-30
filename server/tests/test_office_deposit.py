import time
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier

import pytest
from fastapi.testclient import TestClient

from app.config import SITE_LOGIN_LOCAL_ORIGIN, Settings
from app.exchange import MAX_DIAMONDS, UNITS, ExchangeConfig
from app.main import create_app

PATH = "/v1/admin/exchange/office-deposit"
ORIGIN = SITE_LOGIN_LOCAL_ORIGIN
HEADERS = {"Origin": ORIGIN, "X-Admin-Token": "admin"}
UUID = "abcdef01" * 4
OTHER = "b" * 32
BODY = {"nickname": "Steve", "uuid": UUID, "diamonds": 7, "reference": "tg-123_456"}
TABLES = (
    "vault_members", "vault_member_assignments", "vault_operations", "vault_operation_lines",
    "vault_operation_events", "vault_ledger", "vault_balances", "vault_exchange_transfers",
    "ex_balances", "ex_journal", "ex_journal_lines", "ex_custody", "ex_office_deposits",
)


@pytest.fixture
def settings(tmp_path, monkeypatch):
    monkeypatch.setenv("PPLTRADES_OFFICE_WALLET", "1")
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE", raising=False)
    return Settings(secret="office-deposit-test-secret-0123456789", admin_token="admin",
                    db_path=str(tmp_path / "office.db"), exchange=ExchangeConfig(enabled=False))


def local_client(app):
    return TestClient(app, base_url=ORIGIN, client=("127.0.0.1", 50000))


@pytest.fixture
def client(settings):
    with local_client(create_app(settings)) as client:
        yield client


def verified(client, uuid=UUID, nickname="Steve"):
    assert client.app.state.site_logins.create_verified_session(uuid, nickname, None, None)


def post(client, **changes):
    return client.post(PATH, headers=HEADERS, json={**BODY, **changes})


def check(response, status):
    assert response.status_code == status, response.text
    assert response.headers["cache-control"] == "no-store"
    return response.json()


def rows(client, sql, args=()):
    return client.app.state.db._tx(lambda conn: [tuple(row) for row in conn.execute(sql, args)])


def counts(client):
    return {table: rows(client, f"SELECT COUNT(*) FROM {table}")[0][0] for table in TABLES}


def test_office_deposit_credits_own_exchange_and_preserves_audit(client):
    assert not client.app.state.exchange.cfg.enabled
    verified(client)
    verified(client)  # Two live sessions for the same UUID are not ambiguous.
    verified(client, OTHER, "Alex")
    assert check(post(client, nickname="sTeVe", uuid=UUID.upper(), reference="tg-123_456"), 200) == {
        "ok": True, "uuid": UUID, "diamonds": 7, "reference": BODY["reference"],
        "duplicate": False, "availableUnits": 7 * UNITS,
    }
    assert rows(client, "SELECT nickname,deposit_box,pickup_box FROM vault_members") == [
        ("Steve", f"office-deposit-{UUID}", f"office-pickup-{UUID}"),
    ]
    assert rows(client, "SELECT available,reserved FROM vault_balances WHERE uuid=?", (UUID,)) == [(0, 0)]
    assert rows(client, """
        SELECT v.uuid,v.kind,v.status,v.reference,l.asset_id,l.quantity,g.available_delta,
               c.account,c.kind,c.asset,c.amount,c.reference,t.uuid,t.diamond_delta
        FROM ex_office_deposits o
        JOIN vault_operations v ON v.id=o.operation_id
        JOIN vault_operation_lines l ON l.operation_id=v.id
        JOIN vault_ledger g ON g.operation_id=v.id
        JOIN ex_custody c ON c.id=o.custody_id
        JOIN vault_exchange_transfers t ON t.custody_id=c.id
    """) == [(UUID, "deposit", "credited", BODY["reference"], "diamond", 7, 7,
              UUID, "deposit", "DIA", 7 * UNITS, BODY["reference"], UUID, -7)]

    before = counts(client)
    assert check(post(client, reference="tg-123_456"), 200)["duplicate"] is True
    check(post(client, diamonds=8), 409)
    check(post(client, uuid=OTHER, nickname="Alex"), 409)
    assert counts(client) == before

    assert check(post(client, reference="manual-Receipt_2", diamonds=3), 200)["reference"] == "manual-receipt_2"
    assert check(post(client), 200)["availableUnits"] == 10 * UNITS
    assert counts(client)["vault_member_assignments"] == 1


def test_auto_boxes_avoid_existing_labels_and_preserve_existing_members(client):
    verified(client)
    verified(client, OTHER, "Alex")
    occupied = f"office-deposit-{UUID}"
    check(client.post("/v1/admin/vault/members", headers=HEADERS, json={
        "nickname": "Alex", "depositBox": "Existing deposit", "pickupBox": occupied.upper(),
    }), 200)
    check(post(client), 200)
    check(post(client, uuid=OTHER, nickname="Alex", reference="manual-alex"), 200)
    assert rows(client, "SELECT uuid,deposit_box,pickup_box FROM vault_members ORDER BY uuid") == [
        (UUID, occupied + "-1", f"office-pickup-{UUID}"),
        (OTHER, "Existing deposit", occupied.upper()),
    ]
    assert counts(client)["vault_member_assignments"] == 2


def test_requires_unambiguous_active_identity_and_rejects_bans(client):
    check(post(client), 404)
    verified(client)
    check(post(client, uuid=OTHER), 409)
    verified(client, OTHER, "steve")
    check(post(client), 409)
    db = client.app.state.db
    db._tx(lambda c: c.execute("UPDATE site_login_sessions SET expires_at=1 WHERE uuid=?", (OTHER,)))
    check(post(client, uuid=OTHER), 409)
    db._tx(lambda c: c.execute("UPDATE site_login_sessions SET revoked_at=1 WHERE uuid=?", (UUID,)))
    check(post(client), 404)
    verified(client)
    db.add_ban(UUID, "test ban", int(time.time()))
    check(post(client), 403)
    assert not any(counts(client).values())


def test_legacy_references_are_not_adopted_and_office_references_are_reserved(client):
    verified(client)
    verified(client, OTHER, "Alex")
    check(client.post("/v1/admin/vault/members", headers=HEADERS, json={
        "nickname": "Steve", "depositBox": "Deposit 1", "pickupBox": "Pickup 1",
    }), 200)
    physical = {"uuid": UUID, "reference": BODY["reference"], "lines": [{"assetId": "diamond", "quantity": 7}]}
    custody = {"account": UUID, "kind": "deposit", "diamonds": 7, "reference": "manual-custody"}
    check(client.post("/v1/admin/vault/deposits", headers=HEADERS, json=physical), 200)
    check(post(client), 409)  # Only the physical leg exists.
    check(client.post("/v1/admin/exchange/custody", headers=HEADERS, json=custody), 200)
    check(post(client, reference=custody["reference"]), 409)  # Only the custody leg exists.
    check(client.post("/v1/admin/vault/deposits", headers=HEADERS,
                      json={**physical, "reference": custody["reference"]}), 200)
    check(post(client, uuid=OTHER, nickname="Alex", reference=custody["reference"]), 409)
    check(post(client, reference=custody["reference"]), 409)  # Both legs still aren't an office receipt.
    reference = "tg-new"
    check(post(client, uuid=OTHER, nickname="Alex", reference=reference), 200)
    before = counts(client)
    check(client.post("/v1/admin/vault/deposits", headers=HEADERS, json={**physical, "reference": reference}), 409)
    check(client.post("/v1/admin/exchange/custody", headers=HEADERS, json={**custody, "reference": reference}), 409)
    assert counts(client) == before


def test_office_deposit_rolls_back_late_failure_and_retries_after_restart(settings):
    with local_client(create_app(settings)) as client:
        verified(client)
        db = client.app.state.db
        before = counts(client)
        # Fail after both ledger legs and the new vault membership were written.
        db._tx(lambda c: c.execute("""
            CREATE TRIGGER injected_office_failure BEFORE INSERT ON ex_office_deposits
            BEGIN SELECT RAISE(ABORT, 'injected failure'); END
        """))
        check(post(client), 409)
        assert counts(client) == before
        db._tx(lambda c: c.execute("DROP TRIGGER injected_office_failure"))
        assert check(post(client), 200)["duplicate"] is False
    with local_client(create_app(settings)) as restarted:
        # Simulates commit succeeding but the caller not receiving its response.
        response = check(post(restarted), 200)
        assert response["duplicate"] and response["availableUnits"] == 7 * UNITS
        assert counts(restarted)["ex_office_deposits"] == counts(restarted)["ex_custody"] == 1


def test_parallel_requests_on_independent_connections_credit_once(client, settings):
    verified(client)
    with local_client(create_app(settings)) as second:
        gate = Barrier(2)

        def credit(peer):
            gate.wait(timeout=5)
            return check(post(peer), 200)

        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(credit, (client, second)))
        assert sorted(result["duplicate"] for result in results) == [False, True]
        assert {result["availableUnits"] for result in results} == {7 * UNITS}
    assert counts(client)["vault_operations"] == counts(client)["ex_office_deposits"] == 1


def test_loopback_token_origin_and_strict_json(client):
    verified(client)
    check(client.post(PATH, headers={"Origin": ORIGIN}, json=BODY), 401)
    check(client.post(PATH, headers=[*HEADERS.items(), ("X-Admin-Token", "admin")], json=BODY), 401)
    check(client.post(PATH, headers={"X-Admin-Token": "admin"}, json=BODY), 403)
    check(client.post(PATH, headers={**HEADERS, "Origin": "https://example.test"}, json=BODY), 403)
    check(client.post(PATH, headers={**HEADERS, "Host": "example.test"}, json=BODY), 404)
    remote = TestClient(client.app, base_url=ORIGIN, client=("192.0.2.1", 50000))
    check(remote.post(PATH, headers={**HEADERS, "X-Forwarded-For": "127.0.0.1"}, json=BODY), 404)
    check(client.post(PATH, headers=HEADERS, data=BODY), 415)
    check(client.post(PATH, headers={**HEADERS, "Content-Type": "application/json"},
                      content='{"diamonds":1,"diamonds":2}'), 400)
    for fields in [
        {"nickname": "bad name"}, {"uuid": "abcdef01-abcd-ef01-abcd-ef01abcdef01"},
        {"diamonds": True}, {"diamonds": "7"}, {"diamonds": 1.0}, {"diamonds": 0},
        {"diamonds": MAX_DIAMONDS + 1}, {"reference": "tg-"}, {"reference": "manual-a/b"},
        {"reference": "tg-" + "a" * 62}, {"reference": "office-123"}, {"extra": "no"},
    ]:
        check(post(client, **fields), 400)
    assert not any(counts(client).values())


def test_office_flag_required(settings, monkeypatch):
    monkeypatch.delenv("PPLTRADES_OFFICE_WALLET")
    with local_client(create_app(settings)) as client:
        verified(client)
        check(post(client), 404)
        assert not any(counts(client).values())
