import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))


@pytest.fixture(scope="session")
def static_site_fixture(tmp_path_factory):
    site = tmp_path_factory.mktemp("ppltrades-static-test")
    (site / "index.html").write_text("<!doctype html><title>PPLTrades</title>", encoding="utf-8")
    return site


@pytest.fixture(autouse=True)
def use_test_site(monkeypatch, static_site_fixture):
    # Real site and deployment configuration are deliberately not in this checkout.
    monkeypatch.setattr("app.main.LOCAL_SITE_DIRECTORY", static_site_fixture)
