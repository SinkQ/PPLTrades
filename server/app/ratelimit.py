"""Simple in-memory fixed-window rate limiter (single worker)."""

from __future__ import annotations

import threading
import time


class RateLimiter:
    def __init__(self) -> None:
        self._windows: dict[tuple[str, str], tuple[int, int]] = {}
        self._lock = threading.Lock()
        self._last_cleanup = 0.0

    def hit_all(self, checks: list[tuple[str, str, int, int]], cost: int = 1) -> bool:
        """Atomically consume `cost` from every (bucket, key, limit, window) check.

        If any limit would be exceeded, nothing is consumed and False is returned.
        """
        now = time.time()
        with self._lock:
            self._cleanup(now)
            updates = []
            for bucket, key, limit, window in checks:
                start = int(now // window) * window
                win_start, count = self._windows.get((bucket, key), (start, 0))
                if win_start != start:
                    count = 0
                if count + cost > limit:
                    return False
                updates.append(((bucket, key), (start, count + cost)))
            for k, v in updates:
                self._windows[k] = v
            return True

    def hit(self, bucket: str, key: str, limit: int, window: int, cost: int = 1) -> bool:
        return self.hit_all([(bucket, key, limit, window)], cost)

    def _cleanup(self, now: float) -> None:
        if now - self._last_cleanup < 600:
            return
        self._last_cleanup = now
        # Windows are at most an hour long; anything older is stale.
        stale = [k for k, (start, _) in self._windows.items() if now - start > 7200]
        for k in stale:
            del self._windows[k]
