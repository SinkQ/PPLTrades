import time
from collections.abc import Iterator
from dataclasses import replace
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.auth import issue_token
from app.config import Settings
from app.main import create_app

SECRET = "test-secret-0123456789"
ADMIN = "comments-admin-token"
UUID = "0123456789abcdef0123456789abcdef"
OTHER_UUID = "fedcba9876543210fedcba9876543210"


@pytest.fixture
def settings(tmp_path: Path) -> Settings:
    return Settings(
        secret=SECRET,
        admin_token=ADMIN,
        db_path=str(tmp_path / "comments.db"),
        retention_days=0,
        trust_proxy_headers=True,
        trusted_proxy_networks=("192.0.2.10/32",),
    )


@pytest.fixture
def client(settings: Settings) -> Iterator[TestClient]:
    app = create_app(settings, http_transport=httpx.MockTransport(lambda _: httpx.Response(204)))
    with TestClient(app, client=("192.0.2.10", 50000)) as test_client:
        yield test_client


def auth(uuid: str = UUID, name: str = "Steve") -> dict[str, str]:
    token = issue_token(SECRET, uuid, name, int(time.time()) + 3600)
    return {"Authorization": f"Bearer {token}"}


def admin() -> dict[str, str]:
    return {"X-Admin-Token": ADMIN}


def post(
    client: TestClient,
    text: str,
    key: str = "redstone",
    headers: dict[str, str] | None = None,
):
    return client.post(
        "/v1/comments",
        headers=auth() if headers is None else headers,
        json={"key": key, "text": text},
    )


def test_comments_require_minecraft_identity_and_store_token_identity(client: TestClient) -> None:
    assert post(client, "Hello", headers={}).status_code == 401

    response = post(client, "  Hello world  ")
    assert response.status_code == 201, response.text
    comment = response.json()["comment"]
    assert set(comment) == {"id", "uuid", "nickname", "text", "createdAt"}
    assert comment == {
        "id": comment["id"],
        "uuid": UUID,
        "nickname": "Steve",
        "text": "Hello world",
        "createdAt": comment["createdAt"],
    }
    assert isinstance(comment["createdAt"], int)


@pytest.mark.parametrize("payload", [
    {"key": "redstone", "text": "hello", "uuid": OTHER_UUID},
    {"key": "redstone", "text": "hello", "nickname": "Admin"},
    {"key": "redstone", "text": "hello", "name": "Admin"},
    {"key": "redstone", "text": ""},
    {"key": "redstone", "text": "   "},
    {"key": "redstone", "text": "x" * 281},
    {"key": "redstone", "text": "first\nsecond"},
    {"key": "redstone", "text": "\ntrimmed control"},
    {"key": "Bad Key", "text": "hello"},
])
def test_comments_reject_identity_fields_and_invalid_input(client: TestClient, payload: dict) -> None:
    response = client.post("/v1/comments", headers=auth(), json=payload)
    assert response.status_code == 400, response.text


def test_comment_text_is_unicode_normalized(client: TestClient) -> None:
    response = post(client, "  Cafe\u0301  ")
    assert response.status_code == 201
    assert response.json()["comment"]["text"] == "Café"


@pytest.mark.parametrize("text", [
    "You are a nigger",
    "NIGGER",
    "ＦＡＧＧＯＴ",
    "nig\u200bger",
    "ПИ\u200dДОР",
    "хач",
])
def test_discriminatory_slurs_are_blocked_before_storage(client: TestClient, text: str) -> None:
    response = post(client, text)
    assert response.status_code == 422
    assert response.json() == {"error": "comment_blocked"}
    assert client.get("/v1/comments", params={"key": "redstone"}).json()["comments"] == []


@pytest.mark.parametrize("text", [
    "Nightingale is lovely",
    "I got an assignment today",
    "The Scunthorpe sign is nearby",
    "The car needs a new tranny",
    "Нигер — страна в Африке",
    "Педикюрный салон закрыт",
])
def test_comment_filter_uses_whole_words_and_avoids_ambiguous_terms(
    client: TestClient, text: str,
) -> None:
    response = post(client, text)
    assert response.status_code == 201, response.text


def test_comment_extra_block_list_is_read_from_environment(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("SECRET", SECRET)
    monkeypatch.setenv("DB_PATH", str(tmp_path / "env-comments.db"))
    monkeypatch.setenv("COMMENT_EXTRA_BLOCKED_WORDS", "customword, anotherword ")
    env_settings = Settings.from_env()
    assert env_settings.comment_extra_blocked_words == ("customword", "anotherword")
    app = create_app(env_settings, http_transport=httpx.MockTransport(lambda _: httpx.Response(204)))
    with TestClient(app) as client:
        response = post(client, "CUSTOMWORD", headers=auth())
        assert response.status_code == 422
        assert response.json() == {"error": "comment_blocked"}


def test_banned_accounts_cannot_comment(client: TestClient) -> None:
    assert client.post(
        "/v1/admin/bans", headers=admin(), json={"uuid": UUID, "reason": "abuse"},
    ).status_code == 200
    assert post(client, "Hello").status_code == 403
    assert client.get("/v1/comments", params={"key": "redstone"}).json()["comments"] == []


def test_ban_after_bearer_check_is_rechecked_before_comment_insert(
    client: TestClient, monkeypatch: pytest.MonkeyPatch,
) -> None:
    db = client.app.state.db
    create_comment = db.create_comment

    def ban_before_create(key: str, uuid: str, nickname: str, text: str, created_at: int):
        # Deterministically sequence a ban after request authentication but before
        # the comment transaction, without relying on thread scheduling.
        db.add_ban(uuid, "test ban", created_at)
        return create_comment(key, uuid, nickname, text, created_at)

    monkeypatch.setattr(db, "create_comment", ban_before_create)

    response = post(client, "Hello")
    assert response.status_code == 403
    assert client.get("/v1/comments", params={"key": "redstone"}).json()["comments"] == []


def test_comments_pagination_is_newest_first_and_key_isolated(client: TestClient) -> None:
    posted = []
    for number in range(32):
        response = post(client, f"comment {number}", headers={
            **auth(f"{number + 1:032x}"), "X-Forwarded-For": f"192.0.2.{number + 1}",
        })
        assert response.status_code == 201
        posted.append(response.json()["comment"])
    post(client, "variant comment", key="enchanted_book@sharpness=1")
    post(client, "other variant", key="enchanted_book@mending=1")

    first = client.get("/v1/comments", params={"key": "redstone"})
    assert first.status_code == 200
    data = first.json()
    assert data["key"] == "redstone"
    assert len(data["comments"]) == 30
    assert [comment["id"] for comment in data["comments"]] == [
        comment["id"] for comment in reversed(posted[-30:])
    ]
    assert data["nextBefore"] == data["comments"][-1]["id"]

    second = client.get(
        "/v1/comments", params={"key": "redstone", "before": data["nextBefore"]},
    ).json()
    assert [comment["id"] for comment in second["comments"]] == [
        comment["id"] for comment in reversed(posted[:2])
    ]
    assert second["nextBefore"] is None

    sharpness = client.get(
        "/v1/comments", params={"key": "enchanted_book@sharpness=1"},
    ).json()
    mending = client.get(
        "/v1/comments", params={"key": "enchanted_book@mending=1"},
    ).json()
    assert [comment["text"] for comment in sharpness["comments"]] == ["variant comment"]
    assert [comment["text"] for comment in mending["comments"]] == ["other variant"]
    assert client.get("/v1/comments", params={"key": "redstone", "before": 0}).status_code == 400
    assert client.get("/v1/comments", params={"key": "redstone", "before": 2**63}).status_code == 400


def test_admin_comment_delete_requires_admin_token(client: TestClient) -> None:
    comment = post(client, "abuse").json()["comment"]
    path = f"/v1/admin/comments/{comment['id']}"
    assert client.delete(path).status_code == 401
    assert client.delete(path, headers=admin()).json() == {"ok": True, "removed": True}
    assert client.delete(path, headers=admin()).json() == {"ok": True, "removed": False}
    assert client.get("/v1/comments", params={"key": "redstone"}).json()["comments"] == []


def test_authenticated_report_shows_verified_nick_only_to_moderators(client):
    comment = post(client, "Please review").json()["comment"]
    path = f"/v1/comments/{comment['id']}/reports"
    reporter = auth("fedcba9876543210fedcba9876543210", "Reporter")
    assert client.post(path, headers=reporter, json={"reason": "spam"}).json() == {"reported": True}
    assert client.post(path, headers=reporter, json={"reason": "other"}).json() == {"reported": True}
    rows = client.get("/v1/admin/comment-reports", headers=admin()).json()["reports"]
    assert [(row["reporterNickname"], row["comment"]["nickname"], row["reason"]) for row in rows] == [
        ("Reporter", "Steve", "spam"),
    ]


def test_comment_reports_are_public_idempotent_private_and_admin_dismissible(
    client: TestClient,
) -> None:
    comment = post(client, "Please review", key="diamond_block").json()["comment"]
    path = f"/v1/comments/{comment['id']}/reports"
    reporter = {"X-Forwarded-For": "198.51.100.14"}

    assert client.post(path, headers=reporter, json={"reason": "other"}).json() == {
        "reported": True,
    }
    # Repeating the same comment/IP is idempotent and does not replace the first reason.
    assert client.post(path, headers=reporter, json={"reason": "spam"}).json() == {
        "reported": True,
    }
    assert client.post(
        path, headers={"X-Forwarded-For": "198.51.100.15"}, json={"reason": "spam"},
    ).json() == {"reported": True}
    assert client.post(
        "/v1/comments/999999/reports", json={"reason": "other"},
    ).status_code == 404
    assert client.post(path, json={"reason": "invalid"}).status_code == 400
    assert client.post(
        path, json={"reason": "other", "uuid": UUID},
    ).status_code == 400

    admin_path = "/v1/admin/comment-reports"
    assert client.get(admin_path).status_code == 401
    response = client.get(admin_path, headers=admin())
    assert response.status_code == 200
    rows = response.json()["reports"]
    assert len(rows) == 2
    assert rows[0]["reason"] == "spam"
    assert rows[1]["reason"] == "other"
    assert rows[0]["comment"] == {
        "id": comment["id"],
        "key": "diamond_block",
        "uuid": UUID,
        "nickname": "Steve",
        "text": "Please review",
        "createdAt": comment["createdAt"],
    }
    assert all(set(row) == {"id", "commentId", "reportedAt", "reason", "comment", "reporterNickname"} for row in rows)
    assert all(row["reporterNickname"] is None for row in rows)
    assert "reporter_fingerprint" not in response.text
    assert "198.51.100." not in response.text
    fingerprints = [
        row["reporter_fingerprint"]
        for row in client.app.state.db._conn.execute(
            "SELECT reporter_fingerprint FROM comment_reports"
        ).fetchall()
    ]
    assert len(fingerprints) == 2
    assert len(set(fingerprints)) == 2
    assert all("198.51.100." not in value for value in fingerprints)

    dismiss = f"{admin_path}/{rows[0]['id']}"
    assert client.delete(dismiss).status_code == 401
    assert client.delete(dismiss, headers=admin()).json() == {"ok": True, "removed": True}
    assert client.delete(dismiss, headers=admin()).json() == {"ok": True, "removed": False}

    # Admin comment deletion cascades to reports.
    assert client.delete(
        f"/v1/admin/comments/{comment['id']}", headers=admin(),
    ).json() == {"ok": True, "removed": True}
    assert client.get(admin_path, headers=admin()).json()["reports"] == []


def test_comment_report_blocks_cross_origin_browser_submissions(client: TestClient) -> None:
    comment = post(client, "Please review").json()["comment"]
    path = f"/v1/comments/{comment['id']}/reports"
    # FastAPI versions with strict content-type parsing can reject this before our handler.
    assert client.post(path, content='{"reason":"spam"}').status_code in {400, 415}
    for site in ("cross-site", "same-site"):
        response = client.post(path, headers={"Sec-Fetch-Site": site}, json={"reason": "spam"})
        assert response.status_code == 403
    assert client.get("/v1/admin/comment-reports", headers=admin()).json()["reports"] == []
    response = client.post(path, headers={"Sec-Fetch-Site": "same-origin"}, json={"reason": "spam"})
    assert response.json() == {"reported": True}


def test_comment_report_rate_limit_is_five_per_ip(client: TestClient) -> None:
    comments = []
    for number in range(6):
        response = post(
            client,
            f"comment {number}",
            headers={
                **auth(f"{number + 1:032x}"),
                "X-Forwarded-For": f"192.0.2.{number + 1}",
            },
        )
        assert response.status_code == 201
        comments.append(response.json()["comment"])

    reporter = {"X-Forwarded-For": "203.0.113.12"}
    statuses = [
        client.post(
            f"/v1/comments/{comment['id']}/reports",
            headers=reporter,
            json={"reason": "spam"},
        ).status_code
        for comment in comments
    ]
    assert statuses == [200, 200, 200, 200, 200, 429]


def test_comment_account_and_ip_rate_limits_are_atomic(settings: Settings) -> None:
    restricted = replace(
        settings, comments_per_minute_per_account=1, comments_per_minute_per_ip=2,
    )
    app = create_app(restricted, http_transport=httpx.MockTransport(lambda _: httpx.Response(204)))
    with TestClient(app, client=("192.0.2.10", 50000)) as client:
        assert post(client, "one", headers={**auth(), "X-Forwarded-For": "1.2.3.4"}).status_code == 201
        # The account limit rejects without consuming the fresh IP bucket.
        assert post(client, "two", headers={**auth(), "X-Forwarded-For": "5.6.7.8"}).status_code == 429
        assert post(
            client, "three",
            headers={**auth(OTHER_UUID), "X-Forwarded-For": "5.6.7.8"},
        ).status_code == 201
        assert post(
            client, "four",
            headers={**auth("a" * 32), "X-Forwarded-For": "1.2.3.4"},
        ).status_code == 201
        assert post(
            client, "five",
            headers={**auth("b" * 32), "X-Forwarded-For": "1.2.3.4"},
        ).status_code == 429


def test_local_site_mount_is_opt_in(settings: Settings, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("PPLTRADES_LOCAL_SITE", raising=False)
    app = create_app(settings, http_transport=httpx.MockTransport(lambda _: httpx.Response(204)))
    with TestClient(app) as client:
        assert client.get("/").status_code == 404

    monkeypatch.setenv("PPLTRADES_LOCAL_SITE", "1")
    app = create_app(settings, http_transport=httpx.MockTransport(lambda _: httpx.Response(204)))
    with TestClient(app) as client:
        response = client.get("/")
        assert response.status_code == 200
        assert "PPLTrades" in response.text
        assert client.get("/v1/health").json() == {"ok": True}
