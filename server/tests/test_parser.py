import pytest

from app.parser import RENTAL, normalize, parse_actual_offer, parse_price

CASES = [
    # real signs from the trading zone (second batch)
    (["Черепашье Яйцо", "1.шт - 4.алм", "-=-=-=-=-=-=-=-", "Kr1sTaJl"], 64, 4),
    (["Жаренная", "Свинина", "64.шт -  4.алм", "Kr1sTaJl"], 64, 4 / 64),
    (["Сердце моря", "1.шт - 20.АБ", "-=-=-=-=-=-=-=-", "Kr1sTaJl"], 64, 180),
    (["Печеная", "Картошка", "стак 1 алм", "LIJaKaJl"], 64, 1 / 64),
    (["терракота", "1 алмаз 2 стака", "SFilLoop", ""], 64, 1 / 128),
    (["редстоун", "лазурит", "2 слота 1 алмаз", "polya_sha"], 64, 1 / 128),
    (["булыжник", "1 алмаз 3 слота", "Rediska4488", ""], 64, 1 / 192),
    (["Железо", "1 слот 2 алмаза", "polya_sha", ""], 64, 2 / 64),
    (["Плотная грязь", "1 стак -> 2 алм", "MaFinnIII", ""], 64, 2 / 64),
    (["Мангровое бревн,", "И КОРНИ", "1 слот! - 1 алмаз", "Baz1L"], 64, 1 / 64),
    (["Кварцевый блок", "1 ст, - 3 алм", "Ksandr", ""], 64, 3 / 64),
    (["Починка", "15 алмазов", "0ladushek", ""], 1, 15),
    (["Pigstep", "Пластинка", "10 АБ", "__Ende__"], 1, 90),
    (["platon4ic135", "трезубец", "19 аб", ""], 1, 171),
    (["Глубинносланцев", "угольная руда", "1 шт. - 1 а.б.", "_BuboBubo_"], 64, 9),
    (["Глубинносланцевая", "угольная руда", "1 шт - 2 а. б.", ""], 64, 18),
    (["Алмазные Кирки", "Удч3/шелк, почин", "Эф5, Пр3 - 32 алм", "LIJaKaJl"], 1, 32),
    # real signs from the server that failed before
    (["саженец ели", "1 сажанец= 1 алм", "ilia_pet41", "==============="], 64, 1),
    (["Узор Флага", '"Поток"', "1 шт. - 4 алм", "PWBaad"], 1, 4),
    (["Спороцвет", "---------------", "1шт. - 6 алм.", "Shlyapich"], 64, 6),
    (["Тотем", "1 тотем - 5 алм", "", ""], 1, 5),
    (["Стекло", "2 стака. - 1 алм", "", ""], 64, 1 / 128),
    (["Эндер-Сундук", "1 шт - 10 алм.", "", "Fion_Limon"], 64, 10),
    (["Кирпичи", "64 шт - 2 алм", "", "gogginball"], 64, 2 / 64),
    (["Высохший гаст", "1 слот - 3 алм", "nelisaa", ""], 64, 3 / 64),
    (["Редстоун", "2 ст - 1 алм", "", "MrGrand434"], 64, 1 / 128),
    (["Редстоун", "", "8 бл - 1 алм", "pwgood3"], 64, 1 / 8),
    (["гасты к пиву", "1шт-3алм", "", "Shiorin_rin"], 64, 3),
    (["редстоун пыль", "1слот-3алм", "Leshiy9399", ""], 64, 3 / 64),
    (["Стихи", "1 шт - 10 алм", "", "byNSH"], 64, 10),
    (["камнерезы", "1 шт - 1 а", "", "castorra"], 64, 1),
    (["Эндер-сундук", "1 шт - 15 а", "", "castorra"], 64, 15),
    (["Редстоун", "", "2 стака - 1 алм", "byNSH"], 64, 1 / 128),
    (["Комок", "глины", "1 стак - 1 алм", "kiriehaaa"], 64, 1 / 64),
    (["гаст", "1шт-2алм", "", "Kiozort"], 64, 2),
    (["Редстоун блок", "20 шт - 1 алмаз", "", "trostnic"], 64, 0.05),
    (["Капельник", "1 слот - 1 алм", "", "MrGrand434"], 64, 1 / 64),
    (["Редстоун пыль", "1 ст - 1 алм", "", "RIVIMI"], 64, 1 / 64),
    (["бревно бледного", "дуба", "1стк-2алм", "Perry_Plat_"], 64, 2 / 64),
    (["Туф", "", "1 стк - 1 алм", "ferretona"], 64, 1 / 64),
    (["Камень", "2 cт - 2 алм", "Kavoshn1k", ""], 64, 1 / 64),  # Latin "c" in "ст"
    (["Редстоун блок", "6шт - 1алм", "", "qwee_an"], 64, 1 / 6),
    (["Эндер жемчуг", "16 шт - 1 алм", "", "x"], 16, 1 / 16),
    (["Эндер жемчуг", "1 стак - 2 алм", "", "x"], 16, 2 / 16),
    (["Алмазный блок", "1 аб - 32 шт", "", ""], 64, 9 / 32),
    (["Алмазный блок", "32 шт за 1 алм", "", ""], 64, 1 / 32),
    (["Алмазный блок", "1 алм - 16 шт", "", ""], 64, 1 / 16),
    (["Алмазный блок", "1 шалкер - 5 аб", "", ""], 64, 45 / (27 * 64)),
    (["Вишнёвое бревно", "шалкер", "1шлк - 25 алм", "3ls1"], 64, 25 / (27 * 64)),
    (["1 стак -", "1 алм", "", ""], 64, 1 / 64),
    (["Товар", "1 шт - 2,5 алм", "", ""], 64, 2.5),
    (["Товар", "1шт—3алм", "", ""], 64, 3),
    (["Товар", "1 алмазный блок - 2 стака", "", ""], 64, 9 / 128),
    # extra coverage
    (["стак - 1 алм"], 64, 1 / 64),
    (["64 шт за 2 алм"], 64, 2 / 64),
    (["3 алм - слот"], 64, 3 / 64),
    (["1 аб за 2 стака"], 64, 9 / 128),
    (["1 дк - 10 аб"], 64, 90 / (54 * 64)),
    (["1 шт / 4 алм"], 64, 4),
    (["1 шт = 4 алмаза"], 64, 4),
    (["§a1 шт §7- §b5 алм"], 64, 5),
    (["1 ШТ - 5 АЛМАЗОВ"], 64, 5),
    (["1 шт - 2 алм. блок"], 64, 18),
    (["1 шт - 2 алм.блок"], 64, 18),
    (["1 шт - 2 алмблок"], 64, 18),
    (["1 шт - 1 ал.бл"], 64, 9),
    (["1 шт - 1 алм.бл"], 64, 9),
    (["1 шт - 2 блока алмазов"], 64, 18),
    (["1 блок алмазов - 2 стака"], 64, 9 / 128),
    (["1 шт - 3 ab"], 64, 27),
    (["1 шт - 3 a"], 64, 3),  # latin "a"
    (["1 шт - 2 алмазных блока"], 64, 18),
    (["1 шт - 1 ал"], 64, 1),
    (["2 шулкера - 3 аб"], 64, 27 / (2 * 27 * 64)),
    (["10 штук - 1 алм"], 64, 0.1),
    (["1 ед - 7 алм"], 64, 7),
    (["Nick9", "1 шт - 2 алм"], 64, 2),
]


@pytest.mark.parametrize("lines,max_stack,expected", CASES)
def test_parse_cases(lines: list[str], max_stack: int, expected: float) -> None:
    price, error = parse_price([lines], max_stack)
    assert error is None, (lines, error)
    assert price == pytest.approx(expected, rel=1e-9)


def test_bag_offer_unit_is_one_item_not_a_stack_or_slot() -> None:
    sign = [["Мап-Арт «Пейзаж» / 1 мешок - 7 алм", "", "", "Seller"]]
    assert parse_price(sign, 64, slot_size=8) == (7, None)
    terms = parse_actual_offer(sign, 64, slot_size=8, expected_price=7)
    assert terms is not None
    assert (terms.pack_size, terms.pack_price) == (1, 7)


@pytest.mark.parametrize(
    "lines",
    [
        ["Продаю всё", "", "Kiozort", ""],
        ["Бесплатно", "", "", ""],
        ["Leshiy9399", "", "", ""],
        ["", "", "", ""],
        ["Эндер-Сундук", "", "", "Fion_Limon"],
        ["1 шт - 10", "", "", ""],  # no currency
        ["0 шт - 1 алм", "", "", ""],
        ["1 шт - 0 алм", "", "", ""],
        ["1 шт - 200000 алм", "", "", ""],
        ["10 алм", "", "", ""],
        ["за 5 алм", "", "", ""],
    ],
)
def test_unparseable(lines: list[str]) -> None:
    price, error = parse_price([lines], 64)
    assert price is None
    assert error


def test_no_signs() -> None:
    assert parse_price([], 64) == (None, "no signs")


def test_first_parsable_sign_wins() -> None:
    signs = [["Продаю", "", "", ""], ["1 шт - 4 алм", "", "", ""], ["1 шт - 9 алм", "", "", ""]]
    assert parse_price(signs, 64) == (4, None)


def test_first_offer_in_sign_used() -> None:
    price, _ = parse_price([["1 шт - 2 алм", "1 стак - 100 алм", "", ""]], 64)
    assert price == 2


def test_normalize() -> None:
    assert normalize("§lЁЖ  1,5 — 2") == "еж 1.5 - 2"


def test_price_only_needs_unstackable_item() -> None:
    # a bare price is a per-item price only for unstackable items (books, tridents, discs)
    assert parse_price([["Высохший", "гаст", "2 алмазов", "AlexanderLer"]], 64) == (None, "no offer found")
    # two prices on one sign: ambiguous
    assert parse_price([["починка  5 алм", "удача 3 5 алм", "_ANCIK_", ""]], 1)[0] is None


def test_slot_means_actual_slot_content() -> None:
    # real case: every barrel slot holds 8 redstone blocks, "2 слота - 1 алм" = 16 blocks for 1 diamond
    sign = [["Редстоун Блоки", "2 слота - 1 алм", "", "MrGrand434"]]
    assert parse_price(sign, 64, slot_size=8)[0] == 1 / 16
    assert parse_price(sign, 64)[0] == 1 / 128  # slot size unknown -> full stack (old behaviour)
    # "стак" stays a full stack whatever the slots hold
    assert parse_price([["1 стак - 2 алм"]], 64, slot_size=8)[0] == 2 / 64
    # nonsense slot sizes are ignored
    assert parse_price(sign, 64, slot_size=100)[0] == 1 / 128
    assert parse_price([["1 слот 2 алмаза"]], 64, slot_size=16)[0] == 2 / 16  # format without a dash


def test_alamaz_typo() -> None:
    assert parse_price([["Аметист", "64шт-1аламаз", "Kalitehnis", ""]], 64)[0] == 1 / 64


def test_actual_offer_reports_whole_pack_terms_and_sign_index() -> None:
    signs = [["Стекло", "1 стак — 1 алм", "", "Seller"]]
    terms = parse_actual_offer(signs, 64, expected_price=1 / 64)
    assert terms is not None
    assert (terms.pack_size, terms.pack_price, terms.sign_index) == (64, 1, 0)


def test_actual_offer_shlk_is_a_full_shulker() -> None:
    sign = [["Вишнёвое бревно", "шалкер", "1шлк - 25 алм", "3ls1"]]
    assert parse_actual_offer(sign, 64, expected_price=25 / 1728) == (1728, 25, 0)


def test_actual_offer_requires_stored_slot_size() -> None:
    sign = [["Редстоун блоки", "2 слота - 1 алм", "", "Seller"]]
    assert parse_actual_offer(sign, 64, expected_price=1 / 128) is None
    terms = parse_actual_offer(sign, 64, slot_size=8, expected_price=1 / 16)
    assert terms is not None
    assert (terms.pack_size, terms.pack_price) == (16, 1)


def test_actual_offer_rejects_ambiguous_or_fractional_terms() -> None:
    # Same normalized per-item ratio, but different pack purchases.
    assert parse_actual_offer([["1 стак - 1 алм", "2 стака - 2 алм"]], 64) is None
    assert parse_actual_offer([["1.5 шт - 1 алм"]], 64) is None
    assert parse_actual_offer([["1 шт - 0.5 алм"]], 64) is None
    assert parse_actual_offer([["1 шт - 2 алм", "1 стак - 100 алм"]], 64) is None


def test_actual_offer_rejects_compound_currency_and_secondary_no_separator_offer() -> None:
    compound = [["стак — 1 АБ + 2 алм"]]
    # Keep the historical normalized parser contract; the additive actual-price parser is stricter.
    assert parse_price(compound, 64)[0] == 9 / 64
    assert parse_actual_offer(compound, 64) is None

    secondary = [["стак - 1 алм, 16 шт 1 алм"]]
    assert parse_price(secondary, 64)[0] == 1 / 64
    assert parse_actual_offer(secondary, 64) is None
    assert parse_actual_offer([["1 стак - 1 алм"], ["2 алм"]], 64) is None


def test_actual_offer_uses_exact_decimal_amounts() -> None:
    near_integer_price = [["1 шт - 1.0000000000000001 алм"]]
    assert parse_price(near_integer_price, 64)[0] == 1  # float-based legacy behavior is unchanged
    assert parse_actual_offer(near_integer_price, 64) is None
    near_integer_quantity = [["1.0000000000000001 шт - 1 алм"]]
    assert parse_actual_offer(near_integer_quantity, 64) is None


def test_actual_offer_allows_repeated_matching_sign_terms_and_price_only_nonstack_item() -> None:
    terms = parse_actual_offer(
        [["unparsed"], ["1 стак - 1 алм"], ["64 шт - 1 алм"]],
        64,
        expected_price=1 / 64,
    )
    assert terms is not None
    assert (terms.pack_size, terms.pack_price, terms.sign_index) == (64, 1, 1)
    assert parse_actual_offer([["15 алмазов"]], 1, expected_price=15) == (1, 15, 0)
    assert parse_actual_offer([["15 алмазов"]], 64) is None


@pytest.mark.parametrize("sign, max_stack", [
    (["губки аренда", "1 губка", "1 час = 1 алм", "CyHDooochok"], 64),
    (["Элитры", "аренда 1 алм 1 час", "", ""], 1),
    (["Элитры", "1 час 1 алм", "", ""], 1),
    (["Трезубец", "1 алм / час", "", ""], 1),
    (["Прокат элитр", "5 алм", "", ""], 1),
    (["Маяк", "3 аб в сутки", "", ""], 64),
])
def test_rental_signs_are_not_sale_prices(sign: list[str], max_stack: int) -> None:
    assert parse_price([sign], max_stack) == (None, RENTAL)
    assert parse_actual_offer([sign], max_stack) is None


@pytest.mark.parametrize("sign, max_stack, expected", [
    (["Часы", "1 шт - 2 алм", "", ""], 64, 2),
    (["Сундук", "1 дк - 5 аб", "", ""], 64, 45 / (54 * 64)),
    (["Удача/Шёлк", "1 шт - 3 алм", "", "VidLex"], 1, 3),
    (["Ночное зрение", "8 мин", "2 алм", ""], 1, 2),
])
def test_rental_detection_keeps_sale_signs(sign: list[str], max_stack: int, expected: float) -> None:
    price, error = parse_price([sign], max_stack)
    assert error is None and price == pytest.approx(expected)
