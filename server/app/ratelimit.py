"""Simple in-memory fixed-window rate limiter (single worker)."""

from __future__ import annotations

import threading
import time


class RateLimiter:
    def __init__(self, *, max_keys: int = 50_000) -> None:
        self._windows: dict[tuple[str, str], tuple[int, int, int]] = {}
        self._max_keys = max_keys
        self._lock = threading.Lock()
        self._last_cleanup = 0.0

    def hit_all(self, checks: list[tuple[str, str, int, int]], cost: int = 1) -> bool:
        """Atomically consume `cost` from every (bucket, key, limit, window) check.

        If any limit would be exceeded, nothing is consumed and False is returned.
        """
        now = time.time()
        with self._lock:
            self._cleanup(now)
            updates = {}
            for bucket, key, limit, window in checks:
                start = int(now // window) * window
                ident = bucket, key
                win_start, expires, count = updates.get(ident, self._windows.get(ident, (start, start + window, 0)))
                if win_start != start or expires != start + window:
                    count = 0
                if count + cost > limit:
                    return False
                updates[ident] = (start, start + window, count + cost)
            if len(self._windows) + sum(key not in self._windows for key in updates) > self._max_keys:
                # Do not evict live counters: that would silently reset their quotas.
                return False
            self._windows.update(updates)
            return True

    def hit(self, bucket: str, key: str, limit: int, window: int, cost: int = 1) -> bool:
        return self.hit_all([(bucket, key, limit, window)], cost)

    def _cleanup(self, now: float) -> None:
        if now - self._last_cleanup < 60:
            return
        self._last_cleanup = now
        stale = [k for k, (_, expires, _) in self._windows.items() if now >= expires]
        for k in stale:
            del self._windows[k]
