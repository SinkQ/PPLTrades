import pytest

from app.stats import PriceRow, compute_stats, history, history_updates, round_sig

NOW = 1_000_000


def row(ts_ago: int, uuid: str, price: float | None, x: int = 0, item: str = "redstone") -> PriceRow:
    return PriceRow(NOW - ts_ago, uuid, "minecraft:overworld", x, 64, 0, item, price)


def stats(rows, **kw):
    return compute_stats(rows, now=NOW, **kw)


def test_windows_and_omission() -> None:
    rows = [row(10, "a", 1.0, x=1), row(7200, "a", 2.0, x=2), row(200_000, "a", 4.0, x=3),
            row(700_000, "a", 100.0, x=4), row(10, "a", None, x=5, item="dirt")]
    s = stats(rows)
    assert set(s) == {"redstone"}
    assert s["redstone"]["hour"] == {"min": 1.0, "avg": 1.0, "median": 1.0, "n": 1, "sources": 1}
    assert s["redstone"]["day"]["n"] == 2
    assert s["redstone"]["week"]["n"] == 3


def test_latest_price_per_reporter_and_median_per_listing() -> None:
    rows = [
        row(100, "a", 5.0), row(50, "a", 1.0),  # a's latest = 1
        row(60, "b", 3.0),
        row(40, "c", 2.0),
    ]
    s = stats(rows)["redstone"]["hour"]
    assert s["n"] == 1  # one listing
    assert s["median"] == 2.0  # median of 1, 3, 2


def test_min_reporters() -> None:
    rows = [row(10, "a", 1.0, x=1), row(10, "a", 2.0, x=2), row(10, "b", 2.0, x=2)]
    s = stats(rows, min_reporters=2)["redstone"]["hour"]
    assert s["n"] == 1 and s["min"] == 2.0
    assert stats([row(10, "a", 1.0)], min_reporters=2) == {}


def test_solo_cap_keeps_most_recent() -> None:
    rows = [row(100 + i, "a", float(i + 1), x=i) for i in range(10)]
    rows.append(row(5, "b", 50.0, x=100))
    s = stats(rows, max_solo=3, outlier_factor=1000)["redstone"]["hour"]
    assert s["n"] == 4
    assert s["min"] == 1.0
    assert s["avg"] == pytest.approx((1 + 2 + 3 + 50) / 4)


def test_solo_cap_does_not_affect_shared_listings() -> None:
    rows = []
    for i in range(5):
        rows += [row(10, "a", 1.0, x=i), row(10, "b", 1.0, x=i)]
    assert stats(rows, max_solo=1)["redstone"]["hour"]["n"] == 5


def test_outlier_filter() -> None:
    rows = [row(10, "a", 1.0, x=1), row(10, "a", 1.2, x=2), row(10, "a", 0.9, x=3),
            row(10, "a", 100.0, x=4), row(10, "a", 0.001, x=5)]
    s = stats(rows, outlier_factor=8)["redstone"]["hour"]
    assert s["n"] == 3
    assert s["min"] == 0.9


def test_outlier_filter_needs_three_samples() -> None:
    rows = [row(10, "a", 1.0, x=1), row(10, "a", 100.0, x=2)]
    assert stats(rows)["redstone"]["hour"]["n"] == 2


def offer(x, reporter, seller, price):
    return row(10, reporter, price, x=x)._replace(state=f'[["Ресурс","","","{seller}"]]')


def test_duplicate_seller_cannot_move_median_or_make_real_offers_outliers():
    rows = [offer(i, str(i), "Shop" if i % 2 else "SHOP", 1000) for i in range(10)]
    rows += [offer(11, "a", "Alice", 10), offer(12, "b", "Bob", 12)]
    expected = {"min": 10, "median": 11, "avg": 11, "n": 2}
    assert stats(rows)["redstone"]["hour"] == {**expected, "sources": 2}
    for build in (history, history_updates):
        point = build(rows, key="redstone", now=NOW, range_name="day")["points"][-1]
        assert {k: point[k] for k in expected} == expected


def test_one_reporter_cannot_multiply_votes_by_changing_seller_names():
    rows = [offer(i, "solo", f"Shop{i}", 5) for i in range(10)]
    rows += [offer(20, "a", "Alice", 10), offer(21, "b", "Bob", 12)]
    result = stats(rows)["redstone"]["week"]
    assert result["sources"] == 3
    assert (result["median"], result["n"], result["min"], result["avg"]) == (10, 12, 5, 6)
    # A second observer of the same state confirms a seller independently.
    rows.append(offer(1, "other", "Shop1", 5))
    assert stats(rows)["redstone"]["week"]["median"] == 7.5


def test_two_prices_have_equal_weight_even_with_repeated_barrels():
    rows = [offer(1, "a", "Alice", 1), offer(2, "b", "Bob", 100)]
    rows.append(offer(3, "c", "bob", 100))
    assert stats(rows)["redstone"]["week"]["median"] == 50.5


def test_banned_excluded() -> None:
    rows = [row(10, "a", 1.0, x=1), row(10, "evil", 0.0001, x=2)]
    s = stats(rows, banned={"evil"})["redstone"]["hour"]
    assert s["n"] == 1 and s["min"] == 1.0


def test_round_sig() -> None:
    assert round_sig(1 / 128) == 0.0078125
    assert round_sig(1 / 3) == 0.333333
    assert round_sig(123456789.0) == 123457000.0


def test_previous_periods() -> None:
    rows = [
        row(10, "a", 2.0, x=1),          # current hour
        row(5000, "a", 1.0, x=1),        # previous hour (1h..2h ago)
        row(8000, "b", 9.0, x=2),        # older than 2h: not in hour_prev
        row(100_000, "c", 4.0, x=3),     # previous day
    ]
    s = stats(rows)["redstone"]
    assert s["hour"]["median"] == 2.0
    assert s["hour_prev"] == {"min": 1.0, "avg": 1.0, "median": 1.0, "n": 1, "sources": 1}
    assert s["day"]["n"] == 2  # x=1 (latest 2.0) and x=2
    assert s["day_prev"]["median"] == 4.0
    assert "week_prev" not in s


def test_currency_items_excluded() -> None:
    rows = [row(10, "a", 37.0, item="diamond"), row(10, "a", 9.0, x=1, item="diamond_block"),
            row(10, "a", 1.0, x=2)]
    assert set(stats(rows)) == {"redstone"}


def test_history_rolling_window() -> None:
    from app.stats import history

    rows = [row(100, "a", 1.0, x=1), row(100, "a", 3.0, x=2), row(10 * 3600, "a", 9.0, x=3)]
    h = history(rows, key="redstone", now=NOW, range_name="day")
    assert h["bucketSeconds"] == 3600 and h["lookbackSeconds"] == 6 * 3600
    last = h["points"][-1]
    assert last["t"] == NOW and last["n"] == 2 and last["median"] == 2.0  # the 10h-old one is outside 6h
    assert any(p["median"] == 9.0 for p in h["points"])  # but visible in older points


def test_history_updates_events_same_second_replacement_and_expiration() -> None:
    start = NOW - 86400
    first = start + 100
    rows = [
        PriceRow(first, "a", "minecraft:overworld", 1, 64, 0, "redstone", 1.0, "a"),
        PriceRow(first, "b", "minecraft:overworld", 2, 64, 0, "redstone", 3.0, "b"),
        PriceRow(first, "a", "minecraft:overworld", 1, 64, 0, "redstone", 2.0, "a"),
        # At one timestamp, the final state of this barrel is non-target, but both accepted
        # observations still count as relevant updates.
        PriceRow(first, "c", "minecraft:overworld", 3, 64, 0, "redstone", 5.0, "c"),
        PriceRow(first, "c", "minecraft:overworld", 3, 64, 0, "cobblestone", 8.0, "d"),
        PriceRow(first + 10, "a", "minecraft:overworld", 1, 64, 0, "redstone", 4.0, "e"),
        PriceRow(first + 20, "a", "minecraft:overworld", 1, 64, 0, "cobblestone", 8.0, "f"),
    ]

    result = history_updates(rows, key="redstone", now=NOW, range_name="day")
    points = result["points"]
    assert result["generatedAt"] == NOW and result["lookbackSeconds"] == 6 * 3600
    assert [point["t"] for point in points] == [
        start, first, first + 10, first + 20, first + 6 * 3600, NOW,
    ]
    assert points[0] == {"t": start, "min": None, "avg": None, "median": None, "n": 0, "updates": 0}
    assert points[1] == {
        "t": first, "min": 2.0, "avg": 2.5, "median": 2.5, "n": 2, "updates": 5,
    }
    assert points[2]["updates"] == 1 and points[2]["n"] == 2
    assert points[3]["updates"] == 1 and points[3]["n"] == 1
    # The last still-priced listing expires exactly six hours after its observation.
    assert points[4] == {
        "t": first + 6 * 3600, "min": None, "avg": None, "median": None, "n": 0, "updates": 0,
    }
    assert points[-1] == {"t": NOW, "min": None, "avg": None, "median": None, "n": 0, "updates": 0}


def test_history_updates_seeds_active_pre_start_listing() -> None:
    start = NOW - 86400
    rows = [PriceRow(start - 10, "a", "minecraft:overworld", 1, 64, 0, "redstone", 2.0, "a")]

    result = history_updates(rows, key="redstone", now=NOW, range_name="day")

    assert result["points"][0] == {
        "t": start, "min": 2.0, "avg": 2.0, "median": 2.0, "n": 1, "updates": 0,
    }


def test_history_updates_keeps_solo_cap_order_stable_after_reinsertion() -> None:
    start = NOW - 86400
    first, replaced, restored = start + 100, start + 200, start + 300
    rows = [
        PriceRow(first, "a", "minecraft:overworld", 1, 64, 0, "redstone", 1.0, "a-old"),
        PriceRow(first + 10, "a", "minecraft:overworld", 2, 64, 0, "redstone", 3.0, "b-old"),
        PriceRow(replaced, "a", "minecraft:overworld", 1, 64, 0, "cobblestone", 8.0, "a-other"),
        PriceRow(replaced, "a", "minecraft:overworld", 2, 64, 0, "cobblestone", 8.0, "b-other"),
        # Both listings return at the same timestamp, with B's original row order first.
        PriceRow(restored, "a", "minecraft:overworld", 2, 64, 0, "redstone", 2.0, "b-new"),
        PriceRow(restored, "a", "minecraft:overworld", 1, 64, 0, "redstone", 1.0, "a-new"),
    ]

    result = history_updates(rows, key="redstone", now=NOW, range_name="day", max_solo=1)
    restored_point = next(point for point in result["points"] if point["t"] == restored)

    assert restored_point["updates"] == 2
    assert restored_point["n"] == 1 and restored_point["median"] == 2.0


def test_current_state_new_owner_and_price_change() -> None:
    from app.stats import current_state

    old_owner = PriceRow(NOW - 5000, "a", "minecraft:overworld", 0, 64, 0, "redstone", 1.0, "sign-A")
    confirm = PriceRow(NOW - 4000, "b", "minecraft:overworld", 0, 64, 0, "redstone", 1.0, "sign-A")
    new_owner = PriceRow(NOW - 100, "c", "minecraft:overworld", 0, 64, 0, "cobblestone", 0.01, "sign-B")
    other = PriceRow(NOW - 100, "a", "minecraft:overworld", 5, 64, 0, "redstone", 2.0, "sign-C")
    assert current_state([old_owner, confirm, new_owner, other]) == [new_owner, other]

    # the same owner changed the price: only the new sign counts
    repriced = PriceRow(NOW - 50, "a", "minecraft:overworld", 5, 64, 0, "redstone", 3.0, "sign-D")
    s = stats([old_owner, confirm, new_owner, other, repriced])
    assert s["redstone"]["hour"] == {"min": 3.0, "avg": 3.0, "median": 3.0, "n": 1, "sources": 1}
    assert s["cobblestone"]["hour"]["median"] == 0.01

    # an unreadable new sign also hides the old listing
    unparsed = PriceRow(NOW - 10, "a", "minecraft:overworld", 5, 64, 0, "redstone", None, "sign-E")
    assert "hour" not in stats([other, repriced, unparsed]).get("redstone", {})
