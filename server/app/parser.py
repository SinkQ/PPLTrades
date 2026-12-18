"""Price parser for PepeLand shop signs.

Turns raw sign lines like ["Редстоун", "2 ст - 1 алм", "", "MrGrand434"]
into a price in diamonds per single item.
"""

from __future__ import annotations

from fractions import Fraction
import math
import re
from typing import NamedTuple

MAX_AMOUNT = 100_000


class SaleTerms(NamedTuple):
    """Whole-item/whole-diamond sale terms from one unambiguous sign offer."""

    pack_size: int
    pack_price: int
    sign_index: int


class _ParsedOffer(NamedTuple):
    quantity: str
    price: str
    currency_multiplier: int
    unit_multiplier: int
    uses_slot: bool
    payment_span: tuple[int, int]


_L = "а-яa-z"  # letters for word boundaries
_NB = rf"(?![{_L}])"  # not followed by a letter
_PB = rf"(?<![{_L}])"  # not preceded by a letter

_NUM = r"(?<![\w.])\d+(?:\.\d+)?"

# Units (quantity part). Multiplier: "piece" = 1, "stack" = max_stack, etc.
_UNIT_FORMS: dict[str, list[str]] = {
    "piece": ["штучка", "штучки", "штуки", "штука", "штук", "шт",
              "блоков", "блока", "блок", "бл", "ед", "мешков", "мешка", "мешок"],
    "stack": ["стаков", "стака", "стак", "стеков", "стека", "стек", "стк", "ст"],
    # "слот" = what one barrel slot actually holds (sellers fill slots with e.g. 8 blocks);
    # equals a full stack unless the client reports a uniform smaller slot size
    "slot": ["слотов", "слота", "слот", "сл"],
    # 27 stacks; "шб" = "шалкер-бокс" ("1 шб. - 3 аб.")
    "shulker": ["шалкеров", "шалкера", "шалкер", "шалк",
                "шулкеров", "шулкера", "шулкер", "шулькеров", "шулькера", "шулькер", "шульк", "шлк", "шб"],
    "dc": ["дк"],
}

# Currency (price part). Diamond-block forms must be tried before diamond forms.
_CURRENCY_BLOCK = [
    r"алмазн[а-я]*\s*блок[а-я]*",
    r"алм\.?\s*блок[а-я]*",
    r"алм\.?\s*бл\.?",
    r"ал\.?\s*бл\.?",
    r"блок[а-я]*\s+алм[а-я]*\.?",
    r"[аa]\.?\s*[бb]\.?",  # "аб", "а.б.", "а. б." — a dotted "а" alone is diamonds
]
_CURRENCY_DIAMOND = [
    r"алмазов", r"алмаза", r"алмазы", r"алмаз", r"аламаз[а-я]*", r"алм\.?", r"ал", r"[аa]",
]


def _alt(forms: list[str]) -> str:
    return "|".join(forms)


_UNIT_RE = "|".join(
    rf"(?P<u_{kind}{{side}}>{_alt(sorted(forms, key=len, reverse=True))})"
    for kind, forms in _UNIT_FORMS.items()
)


def _unit(side: str) -> str:
    # known unit ("шт", "стака", ...) with an optional abbreviation dot, or any other single word
    # after the number ("1 саженец - 1 алм") which then means pieces
    return (
        rf"{_PB}(?:(?:{_UNIT_RE.format(side=side)}){_NB}|(?P<u_word{side}>[{_L}]+)){_NB}[.,!]?"
    )


def _currency(side: str) -> str:
    return (
        rf"(?:(?P<c_block{side}>{_alt(_CURRENCY_BLOCK)})|(?P<c_dia{side}>{_alt(_CURRENCY_DIAMOND)})){_NB}"
    )


_SEP = rf"\s*(?:-|/|{_PB}за{_NB})\s*"

# Quantity: number and/or unit. At least one must be present (checked in code,
# Python's re does not allow repeating group names across alternatives).
def _quantity(side: str) -> str:
    return rf"(?:(?P<n{side}>{_NUM})\s*)?(?P<unit{side}>{_unit(side)})?"


def _price(side: str) -> str:
    return rf"(?P<m{side}>{_NUM})\s*{_currency(side)}"


# A: quantity first, then price. B: price first, then quantity.
_OFFER_RE = re.compile(
    rf"(?P<a>{_quantity('A')}{_SEP}{_price('A')})"
    rf"|(?P<b>{_price('B')}{_SEP}{_quantity('B')}(?![\w.]))"
)

_CURRENCY_ANY = rf"(?:{_alt(_CURRENCY_BLOCK)}|{_alt(_CURRENCY_DIAMOND)})"
_KNOWN_UNIT = _alt(sorted((f for forms in _UNIT_FORMS.values() for f in forms), key=len, reverse=True))

# Без разделителя, но с явной единицей: "1 стак 1 алм", "2 слота 1 алмаз" / "1 алмаз 2 стака"
_NOSEP_A_RE = re.compile(
    rf"(?:(?P<n>{_NUM})\s*)?{_PB}(?P<unit>{_KNOWN_UNIT}){_NB}[.,!]?\s+(?P<m>{_NUM})\s*(?P<cur>{_CURRENCY_ANY}){_NB}"
)
_NOSEP_B_RE = re.compile(
    rf"(?P<m>{_NUM})\s*(?P<cur>{_CURRENCY_ANY}){_NB}\s+(?:(?P<n>{_NUM})\s*)?{_PB}(?P<unit>{_KNOWN_UNIT}){_NB}"
)
# Только цена ("Починка / 15 алмазов", "19 аб") — для нестакающихся предметов это цена за 1 шт
_PRICE_ONLY_RE = re.compile(rf"(?P<m>{_NUM})\s*(?P<cur>{_CURRENCY_ANY}){_NB}")
_CURRENCY_BLOCK_RE = re.compile(_alt(_CURRENCY_BLOCK))

_FORMAT_RE = re.compile(r"§.", re.S)
_DECIMAL_COMMA_RE = re.compile(r"(?<=\d),(?=\d)")
_NUMBER_DOT_RE = re.compile(r"(?<=\d)\.(?=[а-яa-z])")  # "1.шт - 4.алм"
_DASH_RE = re.compile(r"[—–−‐‑=→]")
_ARROW_RE = re.compile(r"-+>?")  # "->", "=>", "-=-=-" -> "-"
_WS_RE = re.compile(r"\s+")
# Latin look-alikes typed inside a Russian word ("cт" with a Latin "c" = "ст")
_MIXED_WORD_RE = re.compile(r"[a-zа-я]*[а-я][a-zа-я]*")
_LATIN_TO_CYRILLIC = str.maketrans("aceopxyk", "асеорхук")


def _fix_mixed_script(match: re.Match[str]) -> str:
    word = match.group(0)
    return word.translate(_LATIN_TO_CYRILLIC) if re.search(r"[a-z]", word) else word


def normalize(text: str) -> str:
    text = _FORMAT_RE.sub("", text)
    text = text.lower().replace("ё", "е")
    text = _MIXED_WORD_RE.sub(_fix_mixed_script, text)
    text = _DECIMAL_COMMA_RE.sub(".", text)
    text = _NUMBER_DOT_RE.sub(" ", text)
    text = _DASH_RE.sub("-", text)
    text = _ARROW_RE.sub("-", text)
    return _WS_RE.sub(" ", text).strip()


RENTAL = "rental offer: the sign rents the item for a time, it does not sell it"
# "губки аренда / 1 час = 1 алм", "Прокат элитр 1 алм в час", "1 алм / сутки": a time-based fee is not a price
# per item and must never mix with sale prices.
_RENTAL_WORD_RE = re.compile(rf"{_PB}(?:аренд|прокат)[а-я]*")
# No minutes: "Ночное зрение / 8 мин / 2 алм" is a potion's duration, not a rental period.
_TIME = (rf"(?:{_NUM}\s*)?{_PB}(?:час(?:а|ов)?|ч|сутки|суток|сут|день|дня|дней|недел[а-я]*)"
         rf"{_NB}\.?")
_TIME_SEP = rf"\s*(?:-|/|{_PB}(?:за|в){_NB})?\s*"
_RENTAL_PRICE_RE = re.compile(
    rf"{_TIME}{_TIME_SEP}{_NUM}\s*{_CURRENCY_ANY}{_NB}|{_NUM}\s*{_CURRENCY_ANY}{_NB}{_TIME_SEP}{_TIME}"
)


def is_rental(text: str) -> bool:
    """A rental sign (normalized text): a rental keyword or a price per unit of time."""
    return bool(_RENTAL_WORD_RE.search(text) or _RENTAL_PRICE_RE.search(text))


def has_rental_sign(signs: list[list[str]]) -> bool:
    """Rental conditions can be on a different face than the numeric price."""
    return any(is_rental(normalize(" ".join(sign))) for sign in signs)


def shulker_size(item: str, max_stack: int) -> int:
    """Items in "1 шалкер" of this product: 27 stacks, but a shulker box sold as such is one box."""
    return 1 if item == "shulker_box" or item.endswith("_shulker_box") else 27 * max_stack


def _unit_multiplier(match: re.Match[str], side: str, max_stack: int, slot: int,
                     shulker: int | None = None) -> int:
    if match.group(f"u_stack{side}"):
        return max_stack
    if match.group(f"u_slot{side}"):
        return slot
    if match.group(f"u_shulker{side}"):
        return shulker or 27 * max_stack
    if match.group(f"u_dc{side}"):
        return 54 * max_stack
    return 1  # explicit pieces or missing unit


def _find_offer(text: str) -> re.Match[str] | None:
    """First offer whose quantity part is non-empty (number or unit)."""
    pos = 0
    while pos <= len(text):
        match = _OFFER_RE.search(text, pos)
        if match is None:
            return None
        side = "A" if match.group("a") is not None else "B"
        if match.group(f"n{side}") or match.group(f"unit{side}"):
            return match
        pos = match.start() + 1
    return None


def _unit_multiplier_from_text(unit: str, max_stack: int, slot: int, shulker: int | None = None) -> int:
    for kind, forms in _UNIT_FORMS.items():
        if unit in forms:
            return {"piece": 1, "stack": max_stack, "slot": slot, "shulker": shulker or 27 * max_stack,
                    "dc": 54 * max_stack}[kind]
    return 1


def _currency_multiplier_from_text(currency: str) -> int:
    return 9 if _CURRENCY_BLOCK_RE.fullmatch(currency) else 1


def _fallback_offer(text: str, max_stack: int, slot: int,
                    shulker: int | None = None) -> tuple[float, float, int, int] | None:
    """Форматы без разделителя. Returns (n, m, currency_mult, unit_mult) or None."""
    for regex in (_NOSEP_A_RE, _NOSEP_B_RE):
        match = regex.search(text)
        if match:
            n = float(match.group("n")) if match.group("n") else 1.0
            return (n, float(match.group("m")),
                    _currency_multiplier_from_text(match.group("cur")),
                    _unit_multiplier_from_text(match.group("unit"), max_stack, slot, shulker))
    if max_stack == 1:
        prices = _PRICE_ONLY_RE.findall(text)
        if len(prices) == 1:
            m, cur = prices[0]
            return 1.0, float(m), _currency_multiplier_from_text(cur), 1
    return None


def _parse_sign(lines: list[str], max_stack: int, slot: int,
                shulker: int | None = None) -> tuple[float | None, str | None]:
    text = normalize(" ".join(lines))
    if not text:
        return None, "empty sign"
    if is_rental(text):
        return None, RENTAL
    match = _find_offer(text)
    if match is not None:
        side = "A" if match.group("a") is not None else "B"
        n_raw = match.group(f"n{side}")
        n = float(n_raw) if n_raw else 1.0
        m = float(match.group(f"m{side}"))
        currency_mult = 9 if match.group(f"c_block{side}") else 1
        unit_mult = _unit_multiplier(match, side, max_stack, slot, shulker)
    else:
        fallback = _fallback_offer(text, max_stack, slot, shulker)
        if fallback is None:
            return None, "no offer found"
        n, m, currency_mult, unit_mult = fallback
    if not (0 < n <= MAX_AMOUNT) or not (0 < m <= MAX_AMOUNT):
        return None, "amount out of range"
    price = m * currency_mult / (n * unit_mult)
    if not math.isfinite(price) or price <= 0:
        return None, "invalid price"
    return price, None


def parse_price(signs: list[list[str]], max_stack: int,
                slot_size: int | None = None, shulker: int | None = None) -> tuple[float | None, str | None]:
    """Return (diamonds per item, None) or (None, error). First parsable sign wins.

    slot_size: how many items each barrel slot holds when the seller filled all slots alike
    (e.g. 8 redstone blocks per slot); "слот" on the sign then means that amount. None = a full stack.
    shulker: items in "1 шалкер"/"1 шб" (see shulker_size); None = 27 stacks.
    """
    if type(max_stack) is not int or max_stack < 1:
        return None, "invalid max stack"
    if len(signs) > 1 and has_rental_sign(signs):
        return None, RENTAL
    slot = slot_size if slot_size and 1 <= slot_size <= max_stack else max_stack
    first_error: str | None = None
    for sign in signs:
        price, error = _parse_sign(sign, max_stack, slot, shulker)
        if price is not None:
            return price, None
        first_error = first_error or error
    return None, first_error or "no signs"


def _offer_matches(text: str, max_stack: int, slot: int, shulker: int | None = None) -> list[_ParsedOffer]:
    """Return all recognized terms, retaining exact raw amounts and payment spans."""
    found: list[_ParsedOffer] = []

    # Main grammar. Continue after each match rather than stopping at its first offer.
    pos = 0
    while pos <= len(text):
        match = _OFFER_RE.search(text, pos)
        if match is None:
            break
        side = "A" if match.group("a") is not None else "B"
        n_raw = match.group(f"n{side}")
        if not (n_raw or match.group(f"unit{side}")):
            pos = match.start() + 1
            continue
        currency_group = f"c_block{side}" if match.group(f"c_block{side}") else f"c_dia{side}"
        found.append(_ParsedOffer(
            n_raw or "1",
            match.group(f"m{side}"),
            9 if match.group(f"c_block{side}") else 1,
            _unit_multiplier(match, side, max_stack, slot, shulker),
            bool(match.group(f"u_slot{side}")),
            (match.start(f"m{side}"), match.end(currency_group)),
        ))
        pos = match.end()

    # Also scan no-separator offers even when an explicit offer was found above. This catches an
    # independent secondary offer after a comma, for example "1 стак - 1 алм, 16 шт 1 алм".
    for regex in (_NOSEP_A_RE, _NOSEP_B_RE):
        for match in regex.finditer(text):
            unit = match.group("unit")
            found.append(_ParsedOffer(
                match.group("n") or "1",
                match.group("m"),
                _currency_multiplier_from_text(match.group("cur")),
                _unit_multiplier_from_text(unit, max_stack, slot, shulker),
                unit in _UNIT_FORMS["slot"],
                (match.start("m"), match.end("cur")),
            ))

    # Both no-separator orientations can match the same offer in unusual text.
    found = list(dict.fromkeys(found))
    if not found and max_stack == 1:
        matches = list(_PRICE_ONLY_RE.finditer(text))
        if len(matches) == 1:
            match = matches[0]
            found.append(_ParsedOffer(
                "1", match.group("m"), _currency_multiplier_from_text(match.group("cur")),
                1, False, match.span(),
            ))
    return found


def parse_actual_offer(
    signs: list[list[str]], max_stack: int, slot_size: int | None = None,
    expected_price: float | None = None, shulker: int | None = None,
) -> SaleTerms | None:
    """Return exact pack terms only when every parsed sign agrees on one whole-unit offer.

    Unlike :func:`parse_price`, this rejects ambiguous or fractional terms and requires an explicit,
    valid stored slot size for "слот". If expected_price is supplied, the exact terms must reproduce
    the stored diamonds-per-item value within the parser's existing relative tolerance.
    """
    if type(max_stack) is not int or max_stack < 1:
        return None
    valid_slot = type(slot_size) is int and 1 <= slot_size <= max_stack
    slot = slot_size if valid_slot else max_stack
    unique: dict[tuple[int, int], int] = {}

    for sign_index, sign in enumerate(signs):
        text = normalize(" ".join(sign))
        if is_rental(text):
            return None
        if not text:
            continue
        # Only trust terms the legacy parser accepts, preserving its price-only restriction.
        parsed_price, _ = _parse_sign(sign, max_stack, slot, shulker)
        offers = _offer_matches(text, max_stack, slot, shulker)
        payments = [match.span() for match in _PRICE_ONLY_RE.finditer(text)]
        if any(not any(start <= payment[0] and end >= payment[1]
                       for start, end in (offer.payment_span for offer in offers))
               for payment in payments):
            return None
        if parsed_price is None:
            if offers:
                return None
            continue
        if not offers:
            return None
        for offer in offers:
            if offer.uses_slot and not valid_slot:
                return None
            quantity = Fraction(offer.quantity)
            price = Fraction(offer.price)
            if (quantity <= 0 or quantity > MAX_AMOUNT or price <= 0 or price > MAX_AMOUNT):
                return None
            effective_size = quantity * offer.unit_multiplier
            effective_price = price * offer.currency_multiplier
            if effective_size.denominator != 1 or effective_price.denominator != 1:
                return None
            pack_size, pack_price = int(effective_size), int(effective_price)
            if pack_size > MAX_AMOUNT * 54 * max_stack or pack_price > MAX_AMOUNT * 9:
                return None
            unique.setdefault((pack_size, pack_price), sign_index)

    if len(unique) != 1:
        return None
    (pack_size, pack_price), sign_index = next(iter(unique.items()))
    ratio = pack_price / pack_size
    if expected_price is not None:
        if (isinstance(expected_price, bool) or not isinstance(expected_price, (int, float))
                or not math.isfinite(expected_price)
                or not math.isclose(ratio, expected_price, rel_tol=1e-9, abs_tol=1e-12)):
            return None
    return SaleTerms(pack_size, pack_price, sign_index)
