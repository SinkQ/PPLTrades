"""Resolve the advertised product and price from a shop sign and barrel contents.

Barrels often contain filler or leftovers in larger quantity than the product (a barrel of wind
charges selling one "Wind Burst" book). The client sends every distinct item of the barrel as a
candidate; explicitly named items take precedence over filler. A mixed barrel without a unique
match is recorded for later inspection without publishing a price.

Word matching (sign word vs a word of an item name):
  * 1.0 — equal, or one is a prefix of the other ("незерит." ~ "незеритовый", "редстоун" ~ "редстоуновая");
  * 0.6 — same word with a different ending ("слитки" ~ "слиток"): common prefix >= 4 letters and
    the endings differ by at most 2 letters on each side;
  * otherwise 0.
"Незерак" vs "незеритовый" is only a 0.6 match, so a sign "Незеритовый слиток" names the ingot
(1.0), not netherrack.
"""

from __future__ import annotations

import json
import os
import re
from functools import lru_cache
from typing import Any

from .parser import normalize, parse_actual_offer, parse_price, shulker_size

_WORD_RE = re.compile(r"[a-zа-я]{3,}")
PREFIX = 1.0
INFLECTION = 0.75
MIN_SCORE = 0.35  # "ТОП КИРКИ" ~ "Алмазная кирка": one of two words with another ending
CURRENCY_ITEMS = frozenset({"diamond", "diamond_block"})  # "1 алмаз" is the price, never the product
# Trade slang: a one-word sign means this item ("Незерит / 1шт - 40алм" sells an ingot).
# Used only when no full item name is on the sign ("незерит. лом" stays scrap).
ALIASES: dict[str, str] = {
    "незерит": "netherite_ingot",  # not "незер": it is also the start of "незерак"
}
# Trade phrases that name a product by words other than its in-game name ("Кузнечный шаблон"), or name it
# unambiguously although something similar may lie in the barrel ("НЕЗЕРИТ / 1 слит" + one netherite scrap).
# Value: acceptable items, the first one is recorded when none of them is in the barrel.
# Matched on the normalized sign text (lowercase, lines joined with spaces).
PHRASES: list[tuple[re.Pattern[str], tuple[str, ...]]] = [
    (re.compile(r"(?<![а-я])незерит[а-я]*[^а-я]+слит[а-я]*"), ("netherite_ingot",)),
    (re.compile(r"(?<![а-я])слит[а-я]*[^а-я]+незерит[а-я]*"), ("netherite_ingot",)),  # "Слиток Незерита"
    (re.compile(r"(?<![а-я])незерит[а-я]*[^а-я]+улучшен[а-я]*"), ("netherite_upgrade_smithing_template",)),
    (re.compile(r"(?<![а-я])незерит[а-я]*[^а-я]+обломо?к[а-я]*"), ("netherite_scrap", "ancient_debris")),
]
# Explicit labels read only at the start of the first two sign lines, never in the seller's signature.
_TITLE_PREFIX = r"^\W*(?:(?:фулл?|full|чар(?:ованн(?:ый|ая|ые))?|зачарованн(?:ый|ая|ые))[\W_]+)*"
_PRODUCT_TITLES = (
    (re.compile(_TITLE_PREFIX + r"трезуб(?:ец|цы|ца|цов)\b"), "trident"),
    (re.compile(_TITLE_PREFIX + r"булав(?:ау?|ы|у|ой)\b"), "mace"),
    (re.compile(_TITLE_PREFIX + r"наблюдател(?:ь|и|я|ей)\b"), "observer"),
    (re.compile(_TITLE_PREFIX + r"(?:пузыр[её]к|пузырьк|бутыл(?:ка|ки|ок))"
                r"(?:и|а|ов)?[\W_]+опыт[а-я]*\b"), "experience_bottle"),
    # "Незеритовый бл" is a common abbreviation for a block, not the one-word ingot slang.
    # Some signs repeat "Незерит" on their second title line; consume it as part of this label.
    (re.compile(_TITLE_PREFIX + r"незеритов(?:ый|ые|ого|ых)[\W_]+бл(?:ок[а-я]*|\.?)\b"
                r"(?:[\W_]+незерит[а-я]*(?=$))?"), "netherite_block"),
    (re.compile(_TITLE_PREFIX + r"незеритов(?:ый|ые|ого|ых)[\W_]+меч(?:и|а|ей)?\b"), "netherite_sword"),
    (re.compile(_TITLE_PREFIX + r"(?:чар|зачарованн(?:ое|ые|ого|ых))[\W_]+"
                r"(?:золот(?:ое|ые|ого|ых)[\W_]+)?яблок(?:о|и|а)?\b"), "enchanted_golden_apple"),
)
# For these titles we can't reliably guess the precise material/item, but they aren't glass panes.
_NON_GLASS_TITLE = re.compile(
    _TITLE_PREFIX + r"(?:меч(?:и|а|ей)?|шлем(?:ы|а|ов)?|нагрудник(?:и|а|ов)?|понож[ияи]"
    r"|жб[\W_]+железо)\b"
)
_GLASS_TITLE_WORD = re.compile(r"\b(?:стекл[а-я]*|панел[а-я]*|glass|panes?)\b")
SOLD_OUT = "sold out: product from the sign is not in the barrel"
# stored as the variant of a sold-out observation: the barrel's state then differs from the stocked
# state with the same sign, so older prices at this barrel stop counting (see stats.current_state)
SOLD_OUT_VARIANT = "sold_out"
UNRESOLVED_VARIANT = "unresolved"
UNRESOLVED_PRODUCT = "ambiguous product: the sign does not identify one item in the barrel"
EMPTY_ITEM = "air"  # stored as the item of a completely empty barrel (with SOLD_OUT_VARIANT)
# Song titles of records as the game prints them (jukebox_song.*), without the author.
DISC_SONGS = {"lava_chicken": "Lava Chicken", "creator_music_box": "Creator Music Box"}


def disc_song(item: str) -> str | None:
    """"music_disc_pigstep" -> "pigstep"; None for anything that is not a music disc."""
    if not item.startswith("music_disc_"):
        return None
    song = item.removeprefix("music_disc_")
    return DISC_SONGS.get(song, song.replace("_", " "))


_NAMES_PATH = os.path.join(os.path.dirname(__file__), "names_ru.json")


@lru_cache(maxsize=1)
def _names() -> dict[str, Any]:
    try:
        with open(_NAMES_PATH, encoding="utf-8") as f:
            return json.load(f)
    except FileNotFoundError:
        return {"items": {}, "enchantments": {}, "potions": {}}


def _words(text: str) -> list[str]:
    return _WORD_RE.findall(normalize(text))


def _common_prefix(a: str, b: str) -> int:
    n = 0
    for x, y in zip(a, b):
        if x != y:
            break
        n += 1
    return n


# Russian inflectional endings: "слиток"/"слитки" (ок/ки), "медный"/"медные" (ый/ые), "кирка"/"кирки".
# Two words with the same stem match only if BOTH tails are endings: "незерак"/"незерит" (ак/ит) don't.
_ENDINGS = frozenset("""
 а я о е ы и у ю ь й
 ая яя ое ее ые ие ый ий ой ую юю ом ем ам ям ах ях ов ев ей ок ек ки ка ку ке ко ца цы ца ец
""".split()) | {""}


def word_score(name_word: str, sign_word: str) -> float:
    if len(name_word) >= 4 and len(sign_word) >= 4 and (
            name_word.startswith(sign_word) or sign_word.startswith(name_word)):
        return PREFIX
    if name_word == sign_word:
        return PREFIX
    common = _common_prefix(name_word, sign_word)
    # "слиток"/"слитки": the stem "слит" + ок/ки; a shared "к" before the tail is part of the ending too
    for cut in (common, common - 1):
        if cut >= 4 and name_word[cut:] in _ENDINGS and sign_word[cut:] in _ENDINGS:
            return INFLECTION
    return 0.0


def name_score(name: str, sign_words: list[str]) -> float:
    """Mean over the name's words of the best match on the sign (0..1)."""
    words = _words(name)
    if not words:
        return 0.0
    return sum(max((word_score(w, s) for s in sign_words), default=0.0) for w in words) / len(words)


def candidate_names(item: str, variant: str) -> list[str]:
    """Names a seller would write on the sign for this candidate."""
    names = _names()
    out = []
    if item == "bundle" and variant == "map_art":
        # This client-only variant identifies the map-art product; don't infer it for legacy bundles.
        out.append("Мап-Арт")
    if item == "enchanted_book" and variant:
        # the sign names the enchantment(s), not "Чародейская книга"
        enchants = [names["enchantments"].get(part.split("=")[0].split(":")[-1]) for part in variant.split(",")]
        out.extend(e for e in enchants if e)
    elif variant and item in ("potion", "splash_potion", "lingering_potion", "tipped_arrow"):
        base = variant.split(":")[-1].removeprefix("long_").removeprefix("strong_")
        potion = names["potions"].get(base, {}).get(item)
        if potion:
            out.append(potion)
    if (song := disc_song(item)) and item in names["items"]:
        # every record is just "Пластинка" in the game: the song tells them apart ("Пластинка Pigstep")
        out.append(f'{names["items"][item]} {song}')
    if item in names["items"]:
        out.append(names["items"][item])
        if item.endswith("terracotta") and "glazed" not in item:
            # the game calls plain terracotta "Терракота" but dyed ones "Белая керамика": sellers mix both
            name = names["items"][item]
            other = re.sub(r"(?i)терракот", "керамик", name)
            out.append(other if other != name else re.sub(r"(?i)керамик", "терракот", name))
    out.extend(alias for alias, target in ALIASES.items() if target == item and not variant)
    return out


def score(item: str, variant: str, sign_words: list[str]) -> float:
    """How well the sign names this candidate (0..1)."""
    return max((name_score(n, sign_words) for n in candidate_names(item, variant)), default=0.0)


def _sign_words(signs: list[list[str]]) -> list[str]:
    return _words(" ".join(line for sign in signs for line in sign))


def _named_by_phrase(signs: list[list[str]]) -> list[tuple[str, ...]]:
    text = normalize(" ".join(line for sign in signs for line in sign))
    return [items for pattern, items in PHRASES if pattern.search(text)]


def _sign_titles(signs: list[list[str]]) -> list[str]:
    return [normalize(" ".join(sign[:2])) for sign in signs]


def _titled_products(titles: list[str]) -> tuple[set[str], list[str]]:
    items = set()
    rest = []
    for title in titles:
        for pattern, item in _PRODUCT_TITLES:
            if match := pattern.match(title):
                items.add(item)
                rest.append(title[match.end():])
                break
        else:
            rest.append(title)
    return items, _words(" ".join(rest))


def missing_product(candidates: list[dict], signs: list[list[str]]) -> str | None:
    """Item id the sign clearly names while the barrel doesn't contain it (sold out, decoration left).

    Only when NOTHING in the barrel is mentioned on the sign (not even one word with another ending) —
    otherwise the barrel holds a variant ("медные сундуки" + an oxidized copper chest) or a partial match.
    Outside curated labels and trade slang, "clearly names" requires a 2+ word item name.
    Generic one-word names ("Лук", "Сера") and currency items don't trigger it.
    """
    if not candidates:
        return None
    words = _sign_words(signs)
    present = {c["item"] for c in candidates}
    titled, remainder = _titled_products(_sign_titles(signs))
    if len(titled) == 1:
        item = next(iter(titled))
        if item in present:
            return None
        # A second product explicitly named alongside the weapon can still be in stock.
        if not any(_head_mentioned(c, remainder) for c in candidates):
            return item
    phrases = _named_by_phrase(signs)
    if phrases:
        if any(item in present for items in phrases for item in items):
            return None
        # another product of the same sign is in the barrel ("незерит слиток / кварц"): look at the sign
        # without the phrase itself and without price words ("40 алмазов" must not match diamond tools)
        rest = normalize(" ".join(line for sign in signs for line in sign))
        for pattern, _ in PHRASES:
            rest = pattern.sub(" ", rest)
        rest_words = [w for w in _words(rest) if not w.startswith("алм")]
        if all(score(c["item"], c.get("variant", ""), rest_words) == 0 for c in candidates):
            return phrases[0][0]
        return None
    if any(_head_mentioned(c, words) for c in candidates):
        return None
    candidate_words = [_words(n) for c in candidates for n in candidate_names(c["item"], c.get("variant", ""))]
    best_item, best_key = None, (0, 0.0)
    for item, name in _names()["items"].items():
        name_words = _words(name)
        if len(name_words) < 2 or item in present or item in CURRENCY_ITEMS:
            continue
        # every word of the name is on the sign (at least with another ending: "незеритовые слитки")
        if not _covers(words, name_words):
            continue
        # the barrel holds a variant of it ("медный сундук" vs a waxed oxidized copper chest)
        if any(_covers(cw, name_words) for cw in candidate_words):
            continue
        key = (len(name_words), name_score(name, words))  # the longest, then the closest named item
        if key > best_key:
            best_item, best_key = item, key
    if best_item is None:
        # one-word trade slang ("Незерит") — only exact words, a full name above always wins
        for alias, target in ALIASES.items():
            if target not in present and alias in words:
                return target
        best_item = _missing_one_word_title(signs, present, candidate_words)
    return best_item


# One-word names too generic to prove a product on their own.
_GENERIC_ONE_WORD = frozenset({"лук", "сера", "книга", "карта", "бутылочка", "пучок", "блок", "свеча"})


def _missing_one_word_title(signs: list[list[str]], present: set[str],
                            candidate_words: list[list[str]]) -> str | None:
    """A one-word item name in a sign TITLE ("Блок света" = light) that isn't in the barrel, while nothing
    in the barrel is mentioned (checked by the caller): the leftover of a bought-out barrel."""
    sign_words = _sign_words(signs)
    # Stricter than the caller's check: any word of a candidate's name, even loosely ("пироги" for
    # "Тыквенный пирог", "уголь" for "Древесный уголь", "аметисты" for "Аметистовый блок").
    if any(word_score(w, s) >= INFLECTION or _common_prefix(w, s) >= 5
           for cw in candidate_words for w in cw for s in sign_words):
        return None
    title_words = _words(" ".join(_sign_titles(signs)))
    found = None
    for item, name in _names()["items"].items():
        name_words = _words(name)
        if (len(name_words) != 1 or len(name_words[0]) < 4 or name_words[0] in _GENERIC_ONE_WORD
                or item in present or item in CURRENCY_ITEMS):
            continue
        if not any(word_score(name_words[0], w) >= PREFIX for w in title_words):
            continue
        if any(_covers(cw, name_words) for cw in candidate_words):
            continue
        if found is not None:
            return None  # several items fit ("Свет" / "Светокамень"): not sure which one sold out
        found = item
    return found


# The seller marked the barrel as empty: "(не в наличии)", "нет пока", "временно пусто", "распродано".
_SOLD_OUT_RE = re.compile(
    r"(?<![а-я])(?:нет|не)\s+в\s+наличи|(?<![а-я])нет\s+пока(?![а-я])|(?<![а-я])пусто(?![а-я])"
    r"|(?<![а-я])распродан|(?<![а-я])законч[иа]л|(?<![а-я])нет\s+товар")


def has_sold_out_phrase(signs: list[list[str]]) -> bool:
    return bool(_SOLD_OUT_RE.search(normalize(" ".join(line for sign in signs for line in sign))))


def _named_enchantment(words: list[str]) -> bool:
    """The sign names an enchantment ("Удача 3", "Починка", "Шёлк / Прочность 3")."""
    for name in _names()["enchantments"].values():
        name_words = _words(name)
        if not name_words:
            continue
        # the whole name, or its first word as a short form ("Шёлк" for "Шёлковое касание")
        if _covers(words, name_words) or any(word_score(name_words[0], s) >= PREFIX for s in words):
            return True
    return False


def _explicit_book_enchantments(titles: list[str]) -> set[str]:
    """Canonical enchantment labels, optionally prefixed by 'Книга' and followed by a level or price."""
    names = _names()["enchantments"]
    result = set()
    for title in titles:
        heading = re.sub(r"^(?:чародейская\s+)?книга\s+", "", _label(title))
        for key, name in names.items():
            label = _label(name)
            if label and re.match(re.escape(label) + r"(?=$|\s+(?:\d|[ivx]+\b|шт\b|ст\b|слот\b))", heading):
                result.add(key)
    return result


def detect_sold_out(candidates: list[dict], signs: list[list[str]], chosen_item: str) -> str | None:
    """Item id to record as sold out, or None if the barrel really holds the product.

    1. the sign names a product that isn't in the barrel (see missing_product);
    2. the sign names an enchantment, there is no enchanted book in the barrel and nothing else
       in the barrel is mentioned (a leftover string/seed in a sold-out book shop);
    3. the seller wrote "не в наличии"/"нет пока"/"пусто" on the sign.
    """
    missing = missing_product(candidates, signs)
    if missing:
        return missing
    if candidates and all(c["item"].endswith("_stained_glass_pane") for c in candidates):
        titles = _sign_titles(signs)
        if (any(_NON_GLASS_TITLE.match(title) for title in titles)
                and not any(_GLASS_TITLE_WORD.search(title) for title in titles)):
            return chosen_item  # no confirmed product; never publish the price of a display pane
    if candidates and not any(c["item"] == "enchanted_book" for c in candidates):
        words = _sign_words(signs)
        # nothing in the barrel is mentioned at all — "Кирки на удачу" with a pickaxe inside is an
        # enchanted tool for sale, not a sold-out book
        if all(score(c["item"], c.get("variant", ""), words) == 0 for c in candidates) \
                and _named_enchantment(words):
            return "enchanted_book"
    if candidates and _sells_absent_gear(candidates, signs):
        return chosen_item
    if has_sold_out_phrase(signs):
        return chosen_item
    return None


# Weapon/armor words in a sign title ("мечи/копье", "Незер. Броня", "Фулл кирка") and the item ids they
# can mean. Material words vary ("алмазный", "незер."), so the family is enough.
_GEAR_TITLE_WORD = re.compile(
    r"(?<![а-я])(?:меч|копь|копи[ея]|кирк|топор|лопат|мотыг|шлем|нагрудник|понож|ботин|брон[яиюе]|булав"
    r"|трезуб|арбалет|элитр|щит)")
_GEAR_SUFFIXES = ("_sword", "_spear", "_pickaxe", "_axe", "_shovel", "_hoe", "_helmet", "_chestplate",
                  "_leggings", "_boots")
_GEAR_ITEMS = frozenset({"mace", "trident", "bow", "crossbow", "elytra", "shield"})


def _is_gear(item: str) -> bool:
    return item in _GEAR_ITEMS or item.endswith(_GEAR_SUFFIXES)


def _sells_absent_gear(candidates: list[dict], signs: list[list[str]]) -> bool:
    """The title sells weapons/armor, the barrel holds none and nothing in it is named on the sign:
    a bought-out gear shop with only its filler left (netherrack, carrots, wind charges)."""
    if any(_is_gear(c["item"]) for c in candidates):
        return False
    if not any(_GEAR_TITLE_WORD.search(title) for title in _sign_titles(signs)):
        return False
    # "незер." next to gear abbreviates netherite, not "незерак"
    words = [w for w in _sign_words(signs) if w != "незер"]
    return all(score(c["item"], c.get("variant", ""), words) == 0 for c in candidates)


def _covers(have: list[str], need: list[str]) -> bool:
    """Every word of `need` matches some word of `have` (at least with another ending)."""
    return all(max((word_score(w, h) for h in have), default=0.0) >= INFLECTION for w in need)


def _head_mentioned(candidate: dict, sign_words: list[str]) -> bool:
    """The main (first) word of the candidate's name is on the sign: "золотой слиток" is not mentioned
    by a sign about a netherite ingot even though "слиток" is."""
    for name in candidate_names(candidate["item"], candidate.get("variant", "")):
        name_words = _words(name)
        if name_words and max((word_score(name_words[0], s) for s in sign_words), default=0.0) >= INFLECTION:
            return True
    return False


def choose(candidates: list[dict], signs: list[list[str]]) -> dict | None:
    """Pick the product among candidates ({item, variant, count, maxStack}); None if no candidates."""
    if not candidates:
        return None
    by_count = sorted(candidates, key=lambda c: -c["count"])
    # "Мешок" is both the vanilla bundle name and the explicit price unit in map-art signs.
    # Match the product-specific title first, so that unit text cannot make a legacy plain bundle
    # tie with the explicit map-art variant (or be inferred as map art on its own).
    title_words = _words(" ".join(_sign_titles(signs)))
    map_art = [c for c in candidates if c["item"] == "bundle" and c.get("variant") == "map_art"
               and score(c["item"], c.get("variant", ""), title_words) >= MIN_SCORE]
    if len(map_art) == 1:
        return map_art[0]
    titled, _ = _titled_products(_sign_titles(signs))
    if len(titled) == 1:
        for candidate in by_count:
            if candidate["item"] in titled:
                return candidate
    for items in _named_by_phrase(signs):
        for item in items:
            for c in by_count:
                if c["item"] == item:
                    return c
    words = _sign_words(signs)
    scored = sorted(((score(c["item"], c.get("variant", ""), words), c) for c in by_count),
                    key=lambda sc: -sc[0])
    best_score, best = scored[0]
    runner_up = scored[1][0] if len(scored) > 1 else 0.0
    if best_score >= MIN_SCORE and best_score > runner_up:
        return best
    return by_count[0]


def _label(text: str) -> str:
    """Normalize a heading, removing inline price/quantity text, not looking at the signature."""
    return " ".join(re.findall(r"[a-zа-я]+", re.split(r"\d", normalize(text), maxsplit=1)[0]))


@lru_cache(maxsize=1)
def _product_labels() -> dict[str, frozenset[str]]:
    labels: dict[str, set[str]] = {}
    for item, name in _names()["items"].items():
        title = _label(name)
        # Too ambiguous as standalone titles: crops/materials, generic containers, etc.
        if item in CURRENCY_ITEMS or title in {"лук", "книга", "карта", "бутылочка", "пучок"}:
            continue
        if title:
            labels.setdefault(title, set()).add(item)
            if item.endswith("_ore") and not item.startswith("deepslate_"):
                deeper = "deepslate_" + item
                if deeper in _names()["items"]:
                    labels[title].add(deeper)
    item_ids = _names()["items"]
    # "Пластинка Pigstep", "Pigstep / Пластинка": the song names one record; a bare "Пластинка" stays generic.
    for item, name in item_ids.items():
        song = _label(disc_song(item) or "")
        if song:
            labels.setdefault(f"{_label(name)} {song}", set()).add(item)
            labels.setdefault(f"{song} {_label(name)}", set()).add(item)
    # Known shorthand may describe a family; it never proves which family member was sold.
    labels.update({
        "аметист": {"amethyst_shard", "amethyst_block", "budding_amethyst", "amethyst_cluster"},
        "азалия": {"azalea", "flowering_azalea"},
        "базальт": {"basalt", "smooth_basalt", "polished_basalt"},
        "глубинный сланец": {"deepslate", "cobbled_deepslate"},
        "губки": {"sponge"},
        "мокрые губки": {"wet_sponge"},
        "кварц": {"quartz", "quartz_block", "nether_quartz_ore"},
        "железо": {"iron_ingot", "iron_block", "raw_iron", "raw_iron_block"},
        "медь": {"copper_ingot", "copper_block", "raw_copper", "raw_copper_block"},
        "уголь": {"coal", "coal_block", "charcoal"},
        "лазурит": {"lapis_lazuli", "lapis_block", "lapis_ore", "deepslate_lapis_ore"},
        "блоки лазурита": {"lapis_block"},
        "рудная медь": {"raw_copper", "raw_copper_block"},
        "рудное железо": {"raw_iron", "raw_iron_block"},
        "рудное золото": {"raw_gold", "raw_gold_block"},
        "кирпичи": {"brick", "bricks"},
        "изумруды": {"emerald", "emerald_block"},
        "слизь": {"slime_ball", "slime_block"},
        "поршни": {"piston", "sticky_piston"},
        "дуб": {"oak_log", "oak_wood"},
        "темный дуб": {"dark_oak_log", "dark_oak_wood"},
        "бледный дуб": {"pale_oak_log", "pale_oak_wood"},
        "береза": {"birch_log", "birch_wood"},
        "тополиные листья": {item for item in item_ids if item.endswith("poplar_leaves")},
        "терракота": {item for item in item_ids if item.endswith("terracotta") and "glazed" not in item},
        # dyed terracotta is "<цвет> керамика" in game; "глазурованная керамика" is also a kind of it
        "керамика": {item for item in item_ids if item.endswith("terracotta")},
    })
    return {title: frozenset(items) for title, items in labels.items()}


def _catalog_products(signs: list[list[str]]) -> list[frozenset[str]]:
    labels = _product_labels()
    result = []
    for first, second in ((sign + ["", ""])[:2] for sign in signs):
        # Prefer the full two-line title. The second line alone may be a seller's name.
        heading = first if _label(first) else second
        exact = labels.get(_label(f"{first} {second}"))
        if not exact and not re.search(r"\b(?:и|в)\W*$", normalize(heading)):
            exact = labels.get(_label(heading))
        if exact:
            result.append(exact)
        elif "/" in heading:
            parts = [labels.get(_label(part)) for part in heading.split("/")]
            if all(parts):
                result.extend(parts)
    return result


_BUNDLE_TITLE = re.compile(
    r"\bсет(?:ы|ов)?\s+(?:(?:[а-я]+\s+)?брони\b|для\s+новичков\b)"
    # "Незер. Броня", "Фулл незер сет с проворством", "Фулловый / незеритовый сет":
    # a set is a lot, not an item, so its price is never attributed to one thing in the barrel.
    r"|(?=.*\bнезер(?:ит[а-я]*)?\b)(?=.*\b(?:сет[а-я]*|брон[а-я]*)\b)"
)
_COMPOSITE_PRODUCT_TITLE = re.compile(
    r"(?=.*\bалм(?:аз[а-я]*)?\b)(?=.*\bсет(?:ы|ов)?\b)"
    r"|\bнастольн(?:ая\s+игра|ые\s+игры|ой\s+игры)\b"
    r"|\b(?:шахмат(?:ы|ный\s+набор|ная\s+доска)|набор\s+шахмат)\b"
    r"|\bголов(?:а|ы|ок|ки)?\s+моб(?:а|ов)\b"
    r"|^(?:конь|лошадь)(?:\s+(?:конь|лошадь))?(?=$|\s+\d)"
)
# «Настольная игра "Кости"»: a name in quotes is the seller's own product (a renamed item, a set, a game).
# The vanilla item whose word it contains is only the material, so its price must not count for that item.
_QUOTED_PRODUCT = re.compile(r"[\"«„“”][^\"«»„“”]{2,40}[\"»“”]")
_MIXED_LOT_TITLE = re.compile(r"(?:разные рудные блоки|(?:редкие )?руды|руда|цветы)")


_COLORS = ("white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "light_gray",
           "cyan", "purple", "blue", "brown", "green", "red", "black")
# Dyed families sold as one assorted product ("Керамика / разная" + shulkers of several colors):
# (item suffix after the color, undyed base item recorded for the mix or None, title word stems).
# Without a base the most numerous color is recorded: plain glass or a plain candle is another product.
_DYED_FAMILIES: tuple[tuple[str, str | None, tuple[str, ...]], ...] = (
    ("_terracotta", "terracotta", ("терракот", "керамик")),
    ("_glazed_terracotta", None, ("глазур",)),
    ("_concrete", None, ("бетон",)),
    ("_concrete_powder", None, ("бетон", "сух", "цемент")),
    ("_wool", None, ("шерст",)),
    ("_carpet", None, ("ковер", "ковр")),
    ("_stained_glass", None, ("стекл",)),
    ("_stained_glass_pane", None, ("стекл", "панел")),
    ("_candle", None, ("свеч",)),
    ("_bed", None, ("кроват",)),
    ("_banner", None, ("флаг", "знам")),
    ("_shulker_box", None, ("шалкер", "шулкер")),
)
# "разная", "разноцветная", "любая", "микс", "ассорти", "цветная", "все цвета"
_MIX_WORD = re.compile(r"(?<![а-яa-z])(?:разн|микс|mix|люб[аоыу]|ассорт|цветн|все\s+цвет|радуж)")
# A named color means the seller sells that one color ("Белая терракота"): its exact item is kept.
_COLOR_WORD = re.compile(
    r"(?<![а-я])(?:бел|оранж|пурпур|голуб|желт|лайм|салат|розов|сер[аыоу]|светло|бирюз|фиолет|син[яиеь]"
    r"|коричн|зелен|красн|черн)")


def _family_of(item: str) -> int | None:
    for index, (suffix, _, _) in enumerate(_DYED_FAMILIES):
        color = item.removesuffix(suffix)
        if color != item and color in _COLORS:
            return index
    return None


def merge_dyed_families(candidates: list[dict], signs: list[list[str]]) -> list[dict]:
    """Merge several colors of one dyed family into one assorted product when the sign title names the
    family generically ("Керамика / разная") and no single color. The merged candidate is the family's
    undyed base (terracotta) or else its most numerous color; its count is the whole family's."""
    title = " ".join(_sign_titles(signs))
    if _COLOR_WORD.search(title):
        return candidates
    mixed = bool(_MIX_WORD.search(title))
    groups: dict[int, list[dict]] = {}
    for c in candidates:
        family = _family_of(c["item"])
        if family is not None and not c.get("variant"):
            groups.setdefault(family, []).append(c)
    merged: dict[int, dict] = {}
    for family, members in groups.items():
        _, base, stems = _DYED_FAMILIES[family]
        if len({m["item"] for m in members}) < 2:
            continue
        if not mixed and not any(re.search(r"(?<![а-я])" + stem, title) for stem in stems):
            continue
        top = max(members, key=lambda m: m["count"])
        entry = {"item": base or top["item"], "variant": "",
                 "count": sum(m["count"] for m in members),
                 "maxStack": max(m["maxStack"] for m in members)}
        if any(m.get("inShulker") for m in members):
            entry["inShulker"] = True
        merged[family] = entry
    if not merged:
        return candidates
    result, placed = [], set()
    for c in candidates:
        family = _family_of(c["item"]) if not c.get("variant") else None
        if family in merged:
            if family not in placed:
                placed.add(family)
                result.append(merged[family])
            continue
        result.append(c)
    return result


def resolve_offer(candidates: list[dict], signs: list[list[str]], fallback: dict, *, empty: bool = False
                  ) -> tuple[str, str, int, int, float | None, str | None]:
    """Resolve the same observation on ingest and on reparse. Never publish a guessed mixed lot."""
    item = fallback["item"]
    variant = fallback.get("variant", "")
    count = fallback["count"]
    max_stack = fallback["maxStack"]
    if empty:
        return EMPTY_ITEM, SOLD_OUT_VARIANT, 0, max_stack, None, SOLD_OUT
    if not candidates:
        if variant in (SOLD_OUT_VARIANT, UNRESOLVED_VARIANT):
            # Old rows without a candidate list cannot be resolved again.
            error = SOLD_OUT if variant == SOLD_OUT_VARIANT else UNRESOLVED_PRODUCT
            return item, variant, count, max_stack, None, error
        if count > 0:
            candidates = [fallback]
    titles = _sign_titles(signs)
    headings = [_label(title) for title in titles]
    box_ids = {c["item"] for c in candidates
               if c["item"] == "shulker_box" or c["item"].endswith("_shulker_box")}
    generic_box_title = bool(box_ids) and any(title in {"шалкер", "шулкер"} for title in headings)
    catalog = None
    if box_ids and not generic_box_title:
        # A quantity written in shulkers is not evidence that the container is for sale.
        catalog = _catalog_products(signs)
        named_boxes = box_ids.intersection(item for group in catalog for item in group)
        candidates = [c for c in candidates if c["item"] not in box_ids or c["item"] in named_boxes]
    if not candidates and (item == "shulker_box" or item.endswith("_shulker_box")):
        return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    candidates = merge_dyed_families(candidates, signs)

    # A kit/game is not a vanilla item, even if a component has a catalog name.
    # Check before catalog fallback or sold-out detection can attribute its price/stock.
    if (any(_COMPOSITE_PRODUCT_TITLE.search(heading) for heading in headings)
            or any(re.search(r"\b(?:\d+|за)\s+(?:набор|комплект)\b", normalize(" ".join(sign)))
                   for sign in signs)):
        return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    curated, _ = _titled_products(titles)
    phrases = _named_by_phrase(signs)
    labels = (catalog if catalog is not None else _catalog_products(signs)) if not curated and not phrases else []
    if generic_box_title and not curated and not phrases:
        labels.append(frozenset(box_ids))
    pool = candidates
    if labels:
        named = set().union(*labels)
        pool = [c for c in candidates if c["item"] in named]
        if not pool:
            # A unique canonical item is out of stock; an absent product family is unresolved.
            if len(named) == 1:
                return next(iter(named)), SOLD_OUT_VARIANT, 0, max_stack, None, SOLD_OUT
            return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
        # Different named products do not establish which one the quoted price belongs to.
        shared = frozenset.intersection(*labels)
        if not shared or len({c["item"] for c in pool}) > 1:
            return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    picked = choose(pool, signs) or fallback
    item, variant, count, max_stack = (picked["item"], picked.get("variant", ""), picked["count"], picked["maxStack"])
    # "Порыв ветра" names the enchantment, not the "Заряд ветра" used as decoration.
    # Their shared word "ветра" would otherwise defeat the generic missing-book check.
    if item == "wind_charge" and "wind_burst" in _explicit_book_enchantments(titles):
        return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    if item == "enchanted_book" and (expected := _explicit_book_enchantments(titles)):
        actual = {part.split("=")[0].split(":")[-1] for part in variant.split(",")}
        if not expected.intersection(actual):
            return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    # A bare "Золото" names the material, not a golden food item left in a slot.
    if (not curated and not phrases and not labels and "золото" in headings
            and item not in {"gold_ingot", "gold_block", "gold_nugget", "raw_gold", "raw_gold_block"}):
        return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    # Map arts are named products by nature («Закат»): their title is the picture, not a material.
    if (item not in ("filled_map", "bundle")
            and any(_QUOTED_PRODUCT.search(" ".join(sign[:2])) for sign in signs)):
        return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    missing = detect_sold_out(candidates, signs, item)
    if missing:
        return missing, SOLD_OUT_VARIANT, 0, max_stack, None, SOLD_OUT
    # A spare sign is often the last item in a barrel. Its stack size must not
    # be used to price the advertised goods, even when it is the only candidate.
    if item.endswith("_sign") and not any(
        re.search(r"\b(?:табличк(?:а|и|у|ами|ам|ах|ой)|табличек|signs?)\b", title)
        for title in titles
    ):
        return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    if not labels and (any(_BUNDLE_TITLE.search(heading) for heading in headings) or
                       (len(pool) > 1 and any(_MIXED_LOT_TITLE.fullmatch(heading) for heading in headings))):
        return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    if len(pool) > 1:
        # Evaluate only product headings: a price or a seller name does not confirm a candidate.
        words = _words(" ".join(headings))
        scores = sorted((score(c["item"], c.get("variant", ""), words) for c in pool), reverse=True)
        curated_picks = [c for c in pool if c["item"] in curated] if len(curated) == 1 else []
        phrase_picks = [c for c in pool if any(c["item"] in ids for ids in phrases)] if len(phrases) == 1 else []
        strong_picks = curated_picks or phrase_picks
        picked_score = score(item, variant, words)
        if (len(strong_picks) != 1 and
                (scores[0] < MIN_SCORE or scores[0] - scores[1] < 0.1 or picked_score != scores[0])):
            return item, UNRESOLVED_VARIANT, 0, max_stack, None, UNRESOLVED_PRODUCT
    price, error = parse_price(signs, max_stack, picked.get("slotSize"), shulker_size(item, max_stack))
    return item, variant, count, max_stack, price, error


_MAP_CONTAINERS = {
    kind: frozenset({base, *(f"{color}_{base}" for color in _COLORS)})
    for kind, base in (("bundle", "bundle"), ("shulker", "shulker_box"))
}


def map_set_stock(metadata: object, slots: list[dict], item: str, variant: str,
                  count: int) -> tuple[str, int, int] | None:
    """Validate (kind, maps per container, containers for sale) against the collector's layout.

    The metadata applies to the whole offer, not an arbitrary slot in a mixed barrel.
    Bundles have no slot contents summary; their canonical map_art candidate establishes
    type, while maps per bundle are independently corroborated by the reporting accounts.
    Shulkers are flattened to filled_map in candidates; their physical slots prove the size.
    """
    if not isinstance(metadata, dict):
        return None
    kind, maps = metadata.get("kind"), metadata.get("count")
    if not isinstance(kind, str) or kind not in _MAP_CONTAINERS or type(maps) is not int:
        return None
    if not 1 <= maps <= (64 if kind == "bundle" else 27 * 64):
        return None
    stock = [slot for slot in slots if slot["item"] not in CURRENCY_ITEMS]
    if not stock or len({slot["slot"] for slot in slots}) != len(slots):
        return None
    if any(slot["item"] not in _MAP_CONTAINERS[kind] or slot["count"] != 1 for slot in stock):
        return None
    if kind == "bundle":
        if (item, variant, count) != ("bundle", "map_art", len(stock)):
            return None
    else:
        if (item, variant, count) != ("filled_map", "", maps * len(stock)):
            return None
        for slot in stock:
            contents = slot.get("contents")
            if (slot.get("contentsMore", 0) or not contents
                    or any(entry["item"] not in CURRENCY_ITEMS
                           and (entry["item"] != "filled_map" or entry.get("variant")) for entry in contents)
                    or sum(entry["count"] for entry in contents if entry["item"] == "filled_map") != maps):
                return None
    return kind, maps, len(stock)


def resolve_shulker_map_set(signs: list[list[str]], containers: int
                            ) -> tuple[str, str, int, int, float | None, str | None]:
    """A stocked map shulker is sold as one container, not 27 stacks of loose maps."""
    terms = parse_actual_offer(signs, 1, 1, shulker=1)
    if terms is None:
        return "shulker_box", "", containers, 1, None, "ambiguous map set price"
    return "shulker_box", "", containers, 1, terms.pack_price / terms.pack_size, None
