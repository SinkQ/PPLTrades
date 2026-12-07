"""Delivery receipts and the shared public ordering boundary."""

from __future__ import annotations

import base64
import hashlib
import hmac
import re
import sqlite3

RETRY_SECONDS = 7 * 86400
MAX_FUTURE_SECONDS = 300  # legacy v2 IDs only
MAX_LEGACY_RECEIPTS = 1_000_000  # frozen compatibility ledger; see docs/observation-delivery.md
ACK_VERSION = 1
_TIMED_ID = re.compile(r"v2-([0-9]{13})-[0-9a-f]{32}")
_WINDOW_ID = re.compile(r"v3-([0-9a-f]{8})([0-9a-f]{32})([A-Za-z0-9_-]{20})")
PLACE = "dimension=? AND world=? AND x=? AND y=? AND z=?"


class LegacyDeliveryError(Exception):
    """The old endpoint cannot express a per-ID failure; roll back the batch."""


def capture_ms(observation_id: str | None) -> int | None:
    match = _TIMED_ID.fullmatch(observation_id) if observation_id else None
    return int(match[1]) if match else None


def window_for(secret: str, uuid: str, issued: int) -> str:
    stamp = f"{issued:08x}"
    mac = hmac.new(secret.encode(), f"observation-window\0{uuid}\0{stamp}".encode(), hashlib.sha256)
    return stamp + base64.urlsafe_b64encode(mac.digest()[:15]).decode()


def visit_nonce(observation_id: str | None) -> str | None:
    if observation_id:
        match = _WINDOW_ID.fullmatch(observation_id)
        if match:
            return match[2]
        draft = re.fullmatch(r"draft-([0-9a-f]{32})-0{24}", observation_id)
        if draft:
            return draft[1]
    return None


def observed_at(now: int, age: int, captured: int | None) -> int:
    estimated = now - age
    if captured is not None and abs(estimated - captured // 1000) <= 2:
        return min(now, captured // 1000)
    return estimated


def reserve_order(conn: sqlite3.Connection) -> int:
    return conn.execute("UPDATE observation_meta SET value=value+1 WHERE key='order' RETURNING value").fetchone()[0]


def admit_receipt(conn: sqlite3.Connection, uuid: str, observation_id: str, now: int,
                  *, scan: bool = False, secret: str | None = None) -> tuple[str, str | None]:
    token = "scan:" + observation_id if scan else observation_id
    window = _WINDOW_ID.fullmatch(observation_id)
    captured = capture_ms(observation_id)
    if observation_id.startswith("v3-"):
        if secret is None:
            return "rejected", "protocol_upgrade_required"
        if not window:
            return "rejected", "invalid_delivery_id"
        issued = int(window[1], 16)
        if not hmac.compare_digest(window[1] + window[3], window_for(secret, uuid, issued)):
            # Wrong backend, rotated secret, or wrong account: do not certify permanent loss.
            return "retry", "unrecognized_delivery_window"
        expires_at = issued + RETRY_SECONDS
    elif captured is not None:
        issued = captured // 1000
        expires_at = issued + RETRY_SECONDS
    else:
        issued = 0
        expires_at = None

    if conn.execute("SELECT 1 FROM report_receipts WHERE reporter_uuid=? AND observation_id=?",
                    (uuid, token)).fetchone():
        return "duplicate", None
    if expires_at is not None:
        # Never renew a delivery window or allow a clock rollback to revive a pruned ID.
        pruned = conn.execute("SELECT value FROM observation_meta WHERE key='pruned_at'").fetchone()[0]
        if expires_at <= max(now, pruned):
            return "rejected", "delivery_window_expired"
        if not window and issued > now + MAX_FUTURE_SECONDS:
            return "retry", "legacy_clock_ahead"
    elif conn.execute("UPDATE observation_meta SET value=value+1 WHERE key='legacy_count' AND value<?",
                      (MAX_LEGACY_RECEIPTS,)).rowcount != 1:
        return "rejected", "legacy_receipt_capacity"
    conn.execute("INSERT INTO report_receipts(reporter_uuid, observation_id, expires_at) VALUES (?,?,?)",
                 (uuid, token, expires_at))
    return "processed", None


def record_outcome(outcomes: dict | None, observation_id: str, status: str, reason: str | None) -> None:
    if outcomes is None:
        if status in {"retry", "rejected"}:
            raise LegacyDeliveryError(reason)
        return
    outcomes[observation_id] = {"observationId": observation_id, "outcome": status}
    if reason is not None:
        outcomes[observation_id]["reason"] = reason


def prune_receipts(conn: sqlite3.Connection, now: int) -> None:
    conn.execute("UPDATE observation_meta SET value=MAX(value,?) WHERE key='pruned_at'", (now,))
    conn.execute("DELETE FROM report_receipts WHERE expires_at<=?", (now,))


def place_of(row: dict) -> tuple:
    return row["dimension"], row.get("world", ""), row["x"], row["y"], row["z"]


def offer_terms(row: dict | sqlite3.Row) -> tuple:
    return row["item"], row["variant"] if "variant" in row.keys() else "", row["signs_json"], row["price_per_item"]


def advance_public(conn: sqlite3.Connection, row: dict, *, scan: bool = False) -> int | None:
    """Advance the public head under the ingestion transaction, even without a sample.

    Capture order is comparable only within one reporter/clock domain. Otherwise
    use the estimated server-side time, then the shared transaction order for ties.
    The chosen public timeline never goes backwards, even if an age estimate drifts.
    """
    place = place_of(row)
    head = conn.execute(f"SELECT * FROM public_offers WHERE {PLACE} AND uuid NOT IN (SELECT uuid FROM bans)",
                        place).fetchone()
    if head is None:
        # Lazy bootstrap from retained pre-upgrade public observations (indexed by place).
        columns = "ts, observation_order, uuid, capture_ms, generation, item, variant, signs_json, price_per_item"
        report = conn.execute(f"SELECT {columns} FROM reports WHERE {PLACE} "
                              "AND uuid NOT IN (SELECT uuid FROM bans) "
                              "ORDER BY ts DESC, observation_order DESC, id DESC LIMIT 1", place).fetchone()
        sign = conn.execute(f"SELECT {columns} FROM sign_scans WHERE {PLACE} "
                            "AND uuid NOT IN (SELECT uuid FROM bans)", place).fetchone()
        head = max((x for x in (report, sign) if x is not None),
                   key=lambda r: (r["ts"], r["observation_order"]), default=None)
    order = row["observation_order"]
    ts = row["ts"]
    scope, captured = row.get("capture_scope"), row.get("capture_ms")
    # Remember comparable evidence even if another reporter becomes the public head.
    clock_key = (*place, row["uuid"], scope or "")
    if captured is not None:
        previous = conn.execute(f"SELECT ts,capture_ms FROM public_capture_clocks WHERE {PLACE} AND uuid=? AND scope=?",
                                clock_key).fetchone()
        if previous is not None and (scope is not None or previous["ts"] == ts) and captured < previous["capture_ms"]:
            return None
    terms = offer_terms(row)
    estimate = row.get("estimated_ms", ts * 1000)
    generation = order
    if head is not None:
        modern_head = "capture_scope" in head.keys()
        head_scope = head["capture_scope"] if modern_head else None
        head_estimate = head["estimated_ms"] if modern_head else head["ts"] * 1000
        comparable = (captured is not None and head["capture_ms"] is not None
                      and row["uuid"] == head["uuid"] and scope == head_scope
                      and (scope is not None or ts == head["ts"]))
        earlier = (captured, order) < (head["capture_ms"], head["observation_order"]) if comparable else (
            (estimate, order) < (head_estimate, head["observation_order"]))
        if earlier:
            return None
        row["ts"] = max(ts, head["ts"])
        estimate = max(estimate, head_estimate)
        if offer_terms(head) == terms:
            generation = head["generation"]
        elif scan and head["signs_json"] == row["signs_json"] and (row["price_per_item"] > 0 or row.get("only_known")):
            # A sign guess cannot contradict inventory evidence with the exact same
            # text (slot pricing, unresolved product, sold-out barrel, etc.). It
            # still advances freshness and cannot undo a prior explicit withdrawal.
            generation = head["generation"]
            if head["price_per_item"] != 0:
                terms = offer_terms(head)
            elif row["price_per_item"] > 0:
                generation = order  # restoration after an invalid/withdrawn scan
    conn.execute("INSERT INTO public_offers (dimension,world,x,y,z,ts,observation_order,uuid,capture_ms,capture_scope,"
                 "estimated_ms,generation,item,variant,signs_json,price_per_item) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                 "ON CONFLICT(dimension,world,x,y,z) DO UPDATE SET ts=excluded.ts, observation_order=excluded.observation_order,"
                 "uuid=excluded.uuid,capture_ms=excluded.capture_ms,capture_scope=excluded.capture_scope,"
                 "estimated_ms=excluded.estimated_ms,generation=excluded.generation,item=excluded.item,"
                 "variant=excluded.variant,signs_json=excluded.signs_json,price_per_item=excluded.price_per_item",
                 (*place, row["ts"], order, row["uuid"], captured, scope,
                  estimate, generation, *terms))
    if captured is not None:
        conn.execute("INSERT INTO public_capture_clocks VALUES (?,?,?,?,?,?,?,?,?) "
                     "ON CONFLICT(dimension,world,x,y,z,uuid,scope) DO UPDATE SET ts=excluded.ts,capture_ms=excluded.capture_ms",
                     (*clock_key, row["ts"], captured))
    if scan and generation == order:
        conn.execute("INSERT INTO sign_boundaries VALUES (?,?,?,?,?,?,?,?,?)",
                     (*place, row["ts"], order, row["uuid"], generation))
    return generation
