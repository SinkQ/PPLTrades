from types import SimpleNamespace

from app import ratelimit


def test_capacity_does_not_evict_or_consume_live_counters(monkeypatch):
    clock = SimpleNamespace(now=120)
    monkeypatch.setattr(ratelimit, "time", SimpleNamespace(time=lambda: clock.now))
    limiter = ratelimit.RateLimiter(max_keys=2)
    assert limiter.hit("a", "first", 2, 60)
    assert limiter.hit("a", "second", 1, 60)
    assert not limiter.hit_all([("a", "first", 2, 60), ("a", "third", 2, 60)])
    assert limiter.hit("a", "first", 2, 60)
    assert not limiter.hit("a", "first", 2, 60)
    assert not limiter.hit("a", "second", 1, 60)
    clock.now += 60
    assert limiter.hit("a", "third", 2, 60)
