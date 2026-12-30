import pytest

from app.matching import candidate_names, choose, detect_sold_out, resolve_offer


def c(item: str, count: int, variant: str = "", max_stack: int = 64) -> dict:
    return {"item": item, "variant": variant, "count": count, "maxStack": max_stack}


@pytest.mark.parametrize("lines", [
    ["колотый сланец", "5 стаков - 1 алм", "туф 2стака 1 алм", "fitan100"],
    ["Записка с пре-", "дупреждением", "1 записка - 3 АБ", "Gribo_ed"],
    ["Кости", "1 ст - 1 алм", "", "Signs"],
])
def test_spare_sign_is_not_the_product(lines) -> None:
    for variant in ("", "named"):
        spare = c("cherry_sign", 1, variant, 16)
        assert resolve_offer([spare], [lines], spare)[1:5] == ("unresolved", 0, 16, None)


@pytest.mark.parametrize("title", ["Дубовые таблички", "Oak signs", "16 табличек"])
def test_explicit_sign_sale(title) -> None:
    signs = c("oak_sign", 48, max_stack=16)
    result = resolve_offer([signs], [[title, "", "3 стака - 1 алм", "Seller"]], signs)
    assert result[:5] == ("oak_sign", "", 48, 16, 1 / 48)


def test_set_price_is_not_a_component_price() -> None:
    heads = c("player_head", 40, "named")
    parts = [dict(p, inShulker=True) for p in (c("red_wool", 44), heads, c("coal_block", 37))]
    for sign in [["Набор шахмат", "из голов", "1 набор - 48 АБ", "Seller"],
                 ["Головы", "", "1 комплект - 48 АБ", "Seller"]]:
        result = resolve_offer(parts, [sign], heads)
        assert result[1:5] == ("unresolved", 0, 64, None)
    assert resolve_offer([heads], [["Голова игрока", "", "1 шт - 48 АБ", "Seller"]], heads)[4] == 432


def test_real_products_win_over_wind_charges_and_display_panes() -> None:
    charges = c("wind_charge", 11)
    book = c("enchanted_book", 1, "wind_burst=1", 1)
    pane = c("light_blue_stained_glass_pane", 9)
    sponge = c("sponge", 3)
    for title, product, filler in [("Губки", sponge, pane), ("Порыв ветра I", book, charges),
                                   ("Заряды ветра", charges, None), ("Голубая стеклянная панель", pane, None)]:
        signs = [[title, "1 шт - 8 АБ", "", "Seller"]]
        result = resolve_offer([filler, product] if filler else [product], signs, filler or product)
        assert (result[0], result[2], result[4]) == (product["item"], product["count"], 72)


def test_book_named_on_sign_beats_numerous_filler() -> None:
    # real case: wind charges and breeze rods as filler, one "Wind Burst I" book is the product
    candidates = [c("wind_charge", 6), c("breeze_rod", 3), c("enchanted_book", 1, "wind_burst=1", 1)]
    chosen = choose(candidates, [["порыв ветра 1", "1шт-45аб", "Dyoma_5o", ""]])
    assert chosen["item"] == "enchanted_book" and chosen["variant"] == "wind_burst=1"


def test_item_named_on_sign() -> None:
    candidates = [c("wind_charge", 192), c("breeze_rod", 2)]
    assert choose(candidates, [["Заряд ветра", "заряды ветра", "1 стак - 1 АБ", "Freezzer_"]])["item"] \
        == "wind_charge"
    # "редстоун" matches "Редстоуновая пыль" by stem even with more redstone blocks in the barrel
    assert choose([c("redstone_block", 30), c("redstone", 10)], [["Редстоун", "2 ст - 1 алм", "", "x"]]) \
        ["item"] in ("redstone", "redstone_block")


def test_no_match_falls_back_to_most_numerous() -> None:
    candidates = [c("stone", 5), c("dirt", 50)]
    assert choose(candidates, [["Продаю", "1 стак - 1 алм", "", "nick"]])["item"] == "dirt"
    assert choose([], [["x"]]) is None


def test_ambiguous_tie_falls_back() -> None:
    # both books are "Чародейская книга" and the sign names neither enchantment
    candidates = [c("enchanted_book", 2, "mending=1", 1), c("enchanted_book", 5, "sharpness=1", 1)]
    assert choose(candidates, [["Книги", "1 шт - 10 алм", "", ""]])["variant"] == "sharpness=1"


def test_candidate_names() -> None:
    assert candidate_names("enchanted_book", "mending=1,unbreaking=3")[:2] == ["Починка", "Прочность"]
    assert "Порыв ветра" in candidate_names("enchanted_book", "wind_burst=1")
    assert candidate_names("wind_charge", "") == ["Заряд ветра"]


def test_sold_out_barrel_with_decoration() -> None:
    from app.matching import missing_product

    # real case: "Гладкий базальт" sign, the barrel only holds a calcite + amethyst shard frame
    deco = [c("calcite", 6), c("amethyst_shard", 6)]
    sign = [["Гладкий базальт", "===============", "1 ст - 2 алм", "Shlyapich"]]
    assert missing_product(deco, sign) == "smooth_basalt"
    # the product is there -> not sold out
    assert missing_product(deco + [c("smooth_basalt", 64)], sign) is None
    # a one-word name never triggers ("Сера"), nor a sign that names a candidate
    assert missing_product([c("stone", 3)], [["Сера", "1 стак - 1 алм", "", ""]]) is None
    assert missing_product([c("calcite", 64)], [["Кальцит", "1 стак - 1алм", "", ""]]) is None
    # books are matched by enchantment name, so the wind burst case is not "sold out"
    books = [c("wind_charge", 6), c("enchanted_book", 1, "wind_burst=1", 1)]
    assert missing_product(books, [["порыв ветра 1", "1шт-45аб", "", ""]]) is None


def test_netherite_signs_with_netherrack_filler_are_sold_out() -> None:
    from app.matching import missing_product

    # real cases: the barrels hold only netherrack (+ some filler), the netherite is sold out
    cases = [
        ([c("netherrack", 16)], ["незерит. лом", "1шт - 8 алм", "SirAlpha_", ""], "netherite_scrap"),
        ([c("netherrack", 24)], ["Незеритовый", "слиток", "23 алм - 1шт", "_harek_"], "netherite_ingot"),
        ([c("netherrack", 13)], ["Незеритовые", "слитки", "1шт.-30 алмазов", "VE3HNA"], "netherite_ingot"),
        ([c("netherrack", 6), c("gold_ingot", 4)], ["Незеритовый", "Слиток", "40 алм - 1 шт", ""], "netherite_ingot"),
        ([c("netherrack", 145)], ["Слиток Незерита", "1 шт - 40 алм", "_Goldberg_", ""], "netherite_ingot"),
    ]
    for candidates, sign, expected in cases:
        assert missing_product(candidates, [sign]) == expected, sign
    # netherrack sold as netherrack is fine
    assert missing_product([c("netherrack", 640)], [["Незерак", "4ст - 1алм", "E0JIK", ""]]) is None
    # the ingot really is in the barrel -> chosen, not sold out
    stocked = [c("netherrack", 20), c("netherite_ingot", 3)]
    sign = [["Незеритовый", "слиток", "1шт - 35 алм", ""]]
    assert missing_product(stocked, sign) is None
    assert choose(stocked, sign)["item"] == "netherite_ingot"


def test_no_false_sold_out() -> None:
    from app.matching import missing_product

    # real signs from the reparse diff that must NOT be "sold out"
    assert missing_product([c("redstone_block", 200)], [["Блоки редстоуна", "20 шт - 1 алмаз", "SiYoUDi", ""]]) is None
    assert missing_product([c("waxed_oxidized_copper_chest", 4)], [["медные сундуки", "4-2алмаза", "", ""]]) is None
    assert missing_product([c("cobbled_deepslate", 640)], [["Кол. глуб. сланец", "Слот - 1 алм", "", ""]]) is None
    assert missing_product([c("deepslate_coal_ore", 64)], [["Сланцевая", "угольная руда", "1 штука - 3 алм", ""]]) is None
    assert missing_product([c("guster_pottery_sherd", 3)], [["глиняные", "черепки", "1шт - 1алм", ""]]) is None
    # filler only + a price in diamonds: the price word never makes a "diamond block" product,
    # the named product ("Редстоуновый блок" in game) is reported as sold out
    assert missing_product([c("dirt", 5)], [["Редстоуновый блок", "20 шт - 1 алмаз", "", ""]]) == "redstone_block"
    assert missing_product([c("dirt", 5)], [["Блоки", "20 шт - 1 алмазный блок", "", ""]]) is None


def test_word_endings() -> None:
    from app.matching import INFLECTION, word_score

    assert word_score("слиток", "слитки") == INFLECTION
    assert word_score("незеритовый", "незеритовые") == INFLECTION
    assert word_score("алмазная", "алмазный") == INFLECTION
    assert word_score("незерак", "незерит") == 0
    assert word_score("незеритовый", "незерит") == 1.0  # truncated word on a sign


def test_choose_by_inflected_word() -> None:
    picks = [c("glow_lichen", 40), c("diamond_pickaxe", 1, max_stack=1)]
    assert choose(picks, [["ТОП КИРКИ", "1шт - 22 алм", "", "Arrla"]])["item"] == "diamond_pickaxe"


def test_netherite_slang() -> None:
    from app.matching import missing_product

    # real case: "Незерит / 1шт.-40алм / Kiozort", the barrel holds netherrack, quartz and a gold nugget
    filler = [c("netherrack", 6), c("quartz", 2), c("gold_nugget", 1)]
    sign = [["Незерит", "1шт.-40алм", "Kiozort", ""]]
    assert missing_product(filler, sign) == "netherite_ingot"
    # the ingot is in the barrel -> chosen by the slang word
    stocked = filler + [c("netherite_ingot", 2)]
    assert missing_product(stocked, sign) is None
    assert choose(stocked, sign)["item"] == "netherite_ingot"
    # a full name still wins over the slang
    assert missing_product([c("netherrack", 16)], [["незерит. лом", "1шт - 8 алм", "", ""]]) == "netherite_scrap"


def test_netherite_block_abbreviation_beats_ingot_slang_on_reparse() -> None:
    sign = [["Незеритовый бл", "Незерит", "1шт - 45аб", "Zadenda1"]]
    candidates = [c("netherite_ingot", 5), c("netherite_block", 1)]
    resolved = resolve_offer(candidates, sign, c("netherite_ingot", 5))
    assert resolved[0] == "netherite_block"
    assert resolved[1] == ""
    assert resolved[4] == 405

    # A block sign must not publish the leftover ingot's price as an ingot offer.
    sold_out = resolve_offer([c("netherite_ingot", 5)], sign, c("netherite_ingot", 5))
    assert sold_out[0] == "netherite_block"
    assert sold_out[1] == "sold_out"
    assert sold_out[4] is None

    # The one-word alias remains an ingot when the sign explicitly says "слиток".
    ingot_sign = [["Незеритовый", "слиток", "1 шт - 64 алм", "Seller"]]
    ingot = resolve_offer([c("netherite_block", 2), c("netherite_ingot", 1)],
                          ingot_sign, c("netherite_block", 2))
    assert ingot[0] == "netherite_ingot"
    assert ingot[1] == ""
    assert ingot[4] == 64


def test_audit_cases_sold_out() -> None:
    from app.matching import detect_sold_out

    def sold(barrel, sign, chosen):
        return detect_sold_out(barrel, [sign], chosen)

    # found by the audit: leftovers recorded with the price of a sold-out product
    assert sold([c("wheat_seeds", 1)], ["★ Починка ★", "1 шт - 8 алм", "(не в наличии)", "KarPled"],
                "wheat_seeds") == "enchanted_book"
    assert sold([c("string", 1)], ["★    Удача 3    ★", "1 шт - 9 алм", "(не в наличии)", "KarPled"],
                "string") == "enchanted_book"
    assert sold([c("raw_gold", 1)], ["Удача 3", "10 алм - шт", "", "LacyMacaroon570"], "raw_gold") == "enchanted_book"
    assert sold([c("paper", 9)], ["Шёлк", "Прочность 3", "1шт - 4 алм", "DEDU__"], "paper") == "enchanted_book"
    assert sold([c("cobbled_deepslate", 10), c("amethyst_block", 6), c("spruce_leaves", 6)],
                ["булава", "6АБ", "FoxLoveUwU31", "нет пока"], "cobbled_deepslate") == "mace"
    # books in stock / normal shops are untouched
    books = [c("enchanted_book", 9, "fortune=3", 1), c("enchanted_book", 12, "silk_touch=1", 1)]
    assert sold(books, ["Удача/Шёлк", "1 шт - 6 алм", "", ""], "enchanted_book") is None
    assert sold([c("redstone", 640)], ["Редстоун", "1 ст - 1 алм", "", "x"], "redstone") is None
    assert sold([c("andesite", 64)], ["Андезит", "1 ст - 1 алм", "", "Пустовалов"], "andesite") is None


def test_enchanted_tools_are_not_sold_out_books() -> None:
    from app.matching import detect_sold_out

    tools = [
        ([c("diamond_pickaxe", 1, max_stack=1)], ["Кирки на", "удачу", "1шт - 2аб", "Nim04ka"]),
        ([c("diamond_pickaxe", 1, max_stack=1)], ["Алм кирка 15алм", "удача 3 проч 3", "починка ефф5", ""]),
        ([c("iron_boots", 1, max_stack=1)], ["Ж ботинки на", "скорость души", "слот - 5 алм", "3NOX"]),
        ([c("diamond_spear", 1, max_stack=1), c("ominous_trial_key", 1)], ["Чар копья", "на рывок 3", "1 шт - 10 алм", ""]),
    ]
    for barrel, sign in tools:
        assert detect_sold_out(barrel, [sign], barrel[0]["item"]) is None, sign


def test_trade_phrases() -> None:
    from app.matching import detect_sold_out

    def sold(barrel, *sign):
        return detect_sold_out(barrel, [list(sign)], barrel[0]["item"])

    # real cases: the named product isn't in the barrel, only leftovers
    assert sold([c("nether_wart_block", 3)], "Незеритовое ", "улучшение", "1 шт - 9 алм", "shift400") \
        == "netherite_upgrade_smithing_template"
    assert sold([c("oak_sign", 1), c("netherite_scrap", 1)], "НЕЗЕРИТ", "", "1 слит - 46 алм", "Gehehh") \
        == "netherite_ingot"
    assert sold([c("amethyst_shard", 8)], "НЕЗЕРИТОВЫЙ", "ОБЛОМОКИ", "1 шт - 8 а", "Stepan1411") == "netherite_scrap"
    # the product is there
    upgrade = [c("netherite_upgrade_smithing_template", 5)]
    assert sold(upgrade, "Незеритовое", "улучшение", "1 шт - 9 алм", "") is None
    scrap = [c("netherite_scrap", 20)]
    assert sold(scrap, "незерит обломки", "3шт - 18алм", "", "") is None
    assert sold([c("ancient_debris", 20)], "незерит обломки", "3шт - 18алм", "", "") is None
    mixed = [c("netherite_scrap", 9), c("netherite_ingot", 2)]
    sign = ["НЕЗЕРИТ", "1 слит - 46 алм", "", ""]
    assert choose(mixed, [sign])["item"] == "netherite_ingot"
    assert sold(mixed, *sign) is None
    # another product of the same sign is in stock
    assert sold([c("quartz", 64)], "Незерит слиток", "Кварц", "1 шт - 2 алм", "") is None
    # scrap shops are untouched
    assert sold(scrap, "незерит. лом", "1шт - 9 алм", "", "") is None


@pytest.mark.parametrize(("label", "description", "filler", "product"), [
    ("Трезубец", "Фул чар", "nautilus_shell", "trident"),
    ("фулл трезубец", "14 аб - шт", "wind_charge", "trident"),
    ("Булава-1 шт.", "8 АБ", "wind_charge", "mace"),
    ("Незеритовые ", "мечи", "spruce_sapling", "netherite_sword"),
])
def test_title_weapon_is_not_its_filler(label: str, description: str, filler: str, product: str) -> None:
    signs = [[label, description, "1 шт - 8 алм", "Seller"]]
    empty_shop = [c(filler, 23)]
    assert detect_sold_out(empty_shop, signs, filler) == product
    stocked = empty_shop + [c(product, 1, max_stack=1)]
    assert choose(stocked, signs)["item"] == product
    assert detect_sold_out(stocked, signs, product) is None


@pytest.mark.parametrize("label", ["ЖБ железо", "Фулл Нагрудник", "Фулл - шлем", "Фулл меч"])
def test_glass_panes_are_not_priced_as_displayed_gear(label: str) -> None:
    pane = "magenta_stained_glass_pane"
    signs = [[label, "1 шт - 8 алм", "", "Seller"]]
    assert detect_sold_out([c(pane, 23)], signs, pane) == pane


def test_curated_titles_ignore_seller_names_and_keep_explicit_secondary_goods() -> None:
    pane = "magenta_stained_glass_pane"
    real_panes = [["Пурпурные панели", "1 стак - 1 алм", "", "Трезубец"]]
    assert detect_sold_out([c(pane, 64)], real_panes, pane) is None
    shell = "nautilus_shell"
    two_products = [["Трезубец / Раковина наутилуса", "1 шт - 1 алм", "", "Seller"]]
    assert detect_sold_out([c(shell, 4)], two_products, shell) is None


def test_enchanted_apples_are_not_priced_as_barrel_filler() -> None:
    signs = [["Зачарованные ", "яблоки", "1-шт 15алм", "Seller"]]
    filler = [c("breeze_rod", 8), c("golden_apple", 12)]
    assert detect_sold_out(filler, signs, "golden_apple") == "enchanted_golden_apple"
    stocked = filler + [c("enchanted_golden_apple", 1)]
    assert choose(stocked, signs)["item"] == "enchanted_golden_apple"
    assert detect_sold_out(stocked, signs, "enchanted_golden_apple") is None
    ordinary = [["Золотые яблоки", "1 шт - 2 алм", "", "Seller"]]
    assert choose(stocked, ordinary)["item"] == "golden_apple"
    assert detect_sold_out(stocked, ordinary, "golden_apple") is None


@pytest.mark.parametrize(("title", "filler", "status"), [
    ("Обсидиан", "tuff", "sold_out"),
    ("Бирка", "paper", "sold_out"),
    ("Аметист", "quartz", "unresolved"),
    ("Пластинка", "netherrack", "unresolved"),
    ("Булавау", "netherite_scrap", "sold_out"),
    ("Сет для новичков", "emerald", "unresolved"),
])
def test_offer_does_not_attribute_the_price_to_another_item(title: str, filler: str, status: str) -> None:
    candidate = c(filler, 8)
    _, variant, count, _, price, _ = resolve_offer([candidate], [[title, "1 шт - 1 алм", "", "Seller"]], candidate)
    assert (variant, count, price) == (status, 0, None)


@pytest.mark.parametrize(("sign", "leftovers"), [
    # bought-out weapon/armor shops: only the filler is left, and it must not get the gear's price
    (["мечи/копье", "фулл чар", "1шт 6аб", "step_p"], [c("netherrack", 6)]),
    (["Топовая фулл", "Незер. Броня", "1 сет - 36АБ", "Baget235"],
     [c("netherrack", 9), c("golden_carrot", 9), c("wind_charge", 5)]),
])
def test_bought_out_gear_shop_is_not_priced_as_filler(sign: list[str], leftovers: list[dict]) -> None:
    _, variant, count, _, price, _ = resolve_offer(leftovers, [sign], leftovers[0])
    assert (variant, count, price) == ("sold_out", 0, None)


@pytest.mark.parametrize("item", ["golden_apple", "enchanted_golden_apple", "golden_carrot"])
def test_bare_gold_title_does_not_price_food(item: str) -> None:
    food = c(item, 4)
    _, variant, _, _, price, _ = resolve_offer([food], [["ЗОЛОТО", "1 слот - 2 алм.", "", "Seller"]], food)
    assert (variant, price) == ("unresolved", None)


def test_explicit_experience_bottle_title_does_not_price_carrots() -> None:
    sign = [["Пузырьки опыта", "32 шт - 10 алм", "", "Seller"]]
    carrot, bottles = c("golden_carrot", 32), c("experience_bottle", 32)
    item, variant, _, _, price, _ = resolve_offer([carrot], sign, carrot)
    assert (item, variant, price) == ("experience_bottle", "sold_out", None)
    item, _, _, _, price, _ = resolve_offer([carrot, bottles], sign, carrot)
    assert (item, price) == ("experience_bottle", 0.3125)


@pytest.mark.parametrize(("title", "item"), [
    ("Золото", "gold_ingot"), ("Золотые яблоки", "golden_apple"),
])
def test_gold_and_explicit_golden_apple_titles_still_price(title: str, item: str) -> None:
    product = c(item, 4)
    resolved, _, _, _, price, _ = resolve_offer([product], [[title, "1 шт - 2 алм", "", "Seller"]], product)
    assert (resolved, price) == (item, 2)


def test_netherite_set_signs_are_never_priced() -> None:
    sign = [["Топовая фулл", "Незер. Броня", "1 сет - 38АБ", "Baget235"]]
    rack = c("netherrack", 9)
    parts = [c(f"netherite_{part}", 1, max_stack=1)
             for part in ("helmet", "chestplate", "leggings", "boots")]
    # a set is a lot, not an item: even a complete set is not published as a product
    for candidates in ([rack, *parts], [rack, *parts[:-1]]):
        _, variant, _, _, price, _ = resolve_offer(candidates, sign, rack)
        assert (variant, price) == ("unresolved", None)


@pytest.mark.parametrize(("title", "subtitle", "item"), [
    ("Фулл алм сет", "1шт - 10аб", "diamond_chestplate"),
    ("Фулл алм сет", "1шт - 10аб", "light_blue_stained_glass_pane"),
    ("Головы мобов", "1 слот - 10аб", "gunpowder"),
    ("Конь/Лошадь", "9 аб - штука", "totem_of_undying"),
    ("Алмазный", "сет", "diamond_helmet"),
    ("Настольная игра", '"Кости"', "bone"),
    ("Настольная игра", "Кости", "bone"),
])
def test_composite_products_are_not_priced_as_components(title: str, subtitle: str, item: str) -> None:
    candidate = c(item, 16)
    signs = [[title, subtitle, "1шт - 10аб" if "10аб" not in subtitle else "=-=-=-=-", "Seller"]]
    for candidates in ([], [candidate], [candidate, c("paper", 1)]):
        _, variant, count, _, price, _ = resolve_offer(candidates, signs, candidate)
        assert (variant, count, price) == ("unresolved", 0, None)


def test_book_price_requires_the_enchantment_named_on_the_sign() -> None:
    signs = [["Порыв ветра 3", "1 шт - 96 АБ", "", "ki_Paris"]]
    mending = dict(c("enchanted_book", 22), variant="mending=1")
    wind = dict(c("enchanted_book", 2), variant="wind_burst=3")
    assert resolve_offer([mending], signs, mending)[1:5] == ("unresolved", 0, 64, None)
    assert resolve_offer([wind], signs, wind)[1:5] == ("wind_burst=3", 2, 64, 864)
    assert resolve_offer([mending, wind], signs, mending)[1:5] == ("wind_burst=3", 2, 64, 864)


def test_wool_shulker_price_never_belongs_to_the_boxes():
    signs = [["шерсть", "1шалкер-5аб", "cat_fishman", ""]]
    boxes = [c(f"{color}_shulker_box", 1) for color in ("blue", "yellow", "white")]
    assert resolve_offer(boxes, signs, boxes[0])[1:5] == ("unresolved", 0, 64, None)
    wool = c("white_wool", 1728)
    assert resolve_offer([*boxes, wool], signs, boxes[0])[4] == 45 / 1728


def test_potion_price_never_belongs_to_shulker_without_observed_contents():
    signs = [["Огнестойкость", "8мин взрывное", "27шт - 5алм", "Luk_o_vka"]]
    box = c("shulker_box", 6, max_stack=1)
    assert resolve_offer([box], signs, box)[1:5] == ("unresolved", 0, 1, None)


def test_observers_are_not_priced_as_barrel_filler() -> None:
    signs = [["Наблюдатели", "1 слот - 10 алм", "Они нас видят", "Ne_Elena"]]
    filler = c("light_blue_stained_glass_pane", 9)
    observer = c("observer", 32)
    assert resolve_offer([filler], signs, filler)[:5] == ("observer", "sold_out", 0, 64, None)
    item, variant, count, _, price, _ = resolve_offer([filler, observer], signs, filler)
    assert (item, variant, count) == ("observer", "", 32)
    assert price is not None


def test_netherite_set_signs_are_not_scrap() -> None:
    for title in ("Фулловый / незеритовый сет", "Фулл незер сет / с проворством"):
        sign = [[*title.split(" / "), "1 сет - 32аб", "spumapumachey"]]
        scrap = c("netherite_scrap", 1)
        parts = [c(f"netherite_{part}", 2, max_stack=1)
                 for part in ("helmet", "chestplate", "leggings", "boots")]
        for candidates in ([scrap], [scrap, *parts]):
            _, variant, _, _, price, _ = resolve_offer(candidates, sign, scrap)
            assert (variant, price) == ("unresolved", None)
    # a set of tools is not an armor set and must not be priced either
    pick = c("netherite_pickaxe", 2, max_stack=1)
    _, variant, _, _, price, _ = resolve_offer([pick], [["Фулл незер сет", "", "1 сет - 32аб", "Seller"]], pick)
    assert (variant, price) == ("unresolved", None)


def test_one_word_title_of_a_bought_out_barrel() -> None:
    sign = [["Блок света", "16 шт - 12 алм", "Tucih", ""]]
    left = c("netherite_ingot", 9)
    assert resolve_offer([left], sign, left)[:2] == ("light", "sold_out")
    light = c("light", 64)
    assert resolve_offer([light, c("lantern", 1)], sign, light)[4] == 0.75
    # the product is on the sign in another form: a second one-word item in the title is no proof
    for title, item in (("аметисты / кальцит", "amethyst_block"), ("Уголь факельный", "charcoal"),
                        ("Пироги обси", "pumpkin_pie")):
        stock = c(item, 64)
        assert resolve_offer([stock], [[title, "1 стак - 2алм", "", "Seller"]], stock)[1] == ""


def test_gear_shops_in_stock_and_netherrack_shops_stay_priced() -> None:
    spear = c("diamond_spear", 8, max_stack=1)
    stocked = [spear, c("netherrack", 6), c("diamond_sword", 3, max_stack=1)]
    sign = [["мечи/копье", "фулл чар", "1шт 6аб", "step_p"]]
    assert resolve_offer(stocked, sign, spear)[4] is not None
    rack = c("netherrack", 1664)
    for title in ("Незерак", "Незер. блоки"):  # "незер." as netherrack shorthand still finds it
        assert resolve_offer([rack], [[title, "9 стаков - 1алм", "", "Baget235"]], rack)[4] is not None


def test_single_renamed_item_and_clear_shorthand_remain_priced() -> None:
    ingot = c("iron_ingot", 10)
    result = resolve_offer([c("gold_ingot", 64), ingot], [["Железо", "1 шт - 1 алм"]], ingot)
    assert result[:5] == ("iron_ingot", "", 10, 64, 1.0)
    map_art = c("filled_map", 1)
    result = resolve_offer([map_art], [["Портрет", "", "1 шт - 9 алм", "Кварц"]], map_art)
    assert result[:5] == ("filled_map", "", 1, 64, 9.0)


def test_map_art_sign_selects_only_explicit_bundle_variant() -> None:
    ordinary = c("bundle", 12, max_stack=1)
    map_art = c("bundle", 3, variant="map_art", max_stack=1)
    signs = [["Мап-Арт «Пейзаж» / 1 мешок - 7 алм", "", "", "Seller"]]

    offer = resolve_offer([ordinary, map_art], signs, ordinary)
    assert offer[:5] == ("bundle", "map_art", 3, 1, 7)

    # Legacy plain bundle candidates are not inferred to be map art from sign text.
    legacy = resolve_offer([ordinary], signs, ordinary)
    assert legacy[:2] == ("bundle", "")


def test_two_explicit_products_do_not_share_one_price() -> None:
    coal, paper = c("coal", 64), c("paper", 8)
    offer = resolve_offer([coal, paper], [["Уголь / Бумага", "1 шт - 1 алм"]], coal)
    assert offer[1] == "unresolved" and offer[4] is None


def test_catalog_labels_preserve_species_and_material_shorthand() -> None:
    oak, paper = c("pale_oak_log", 10), c("paper", 64)
    offer = resolve_offer([paper, oak], [["Бледный дуб", "64 шт - 1 алм"]], paper)
    assert offer[:5] == ("pale_oak_log", "", 10, 64, 1 / 64)
    deepslate = c("deepslate_diamond_ore", 8)
    offer = resolve_offer([deepslate], [["Алмазная руда", "1 шт - 2 алм"]], deepslate)
    assert offer[:5] == ("deepslate_diamond_ore", "", 8, 64, 2.0)


@pytest.mark.parametrize(("first", "second"), [
    ("Настольная игра", '"Кости"'),
    ("«Кости»", ""),
    ("Игра „Кости“", ""),
])
def test_quoted_product_is_not_priced_as_the_vanilla_item(first: str, second: str) -> None:
    bones = c("bone", 16)
    sign = [first, second, "1шт - 10аб", "Luk_o_vka"]
    _, variant, count, _, price, _ = resolve_offer([bones], [sign], bones)
    assert (variant, count, price) == ("unresolved", 0, None)


def test_plain_title_with_the_item_name_keeps_its_price() -> None:
    bones = c("bone", 832)
    _, variant, _, _, price, error = resolve_offer([bones], [["Кости", "64 шт - 7 алм", "", "Maharishi_F"]], bones)
    assert variant == "" and error is None and price is not None


def test_music_disc_song_on_sign_picks_that_record() -> None:
    discs = [{"item": f"music_disc_{song}", "variant": "", "count": 1, "maxStack": 1}
             for song in ("cat", "pigstep", "lava_chicken")]
    for sign, expected in ((["Пластинка", "Pigstep", "10 аб", ""], "music_disc_pigstep"),
                           (["Pigstep", "Пластинка", "10 аб", ""], "music_disc_pigstep"),
                           (["Пластинка Cat", "1 шт - 5 алм", "", ""], "music_disc_cat"),
                           (["Пластинка", "Lava Chicken", "5 алм", ""], "music_disc_lava_chicken")):
        item, _, _, _, price, error = resolve_offer(discs, [sign], discs[0])
        assert (item, error) == (expected, None) and price is not None, sign
    # a bare "Пластинка" over several records does not say which one is sold
    assert resolve_offer(discs, [["Пластинка", "1 шт - 5 алм", "", ""]], discs[0])[4] is None
