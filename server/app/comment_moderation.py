"""Small, intentionally non-authoritative comment word filter."""

from __future__ import annotations

import re
import unicodedata
from collections.abc import Iterable

# A minimal set of unambiguous discriminatory slurs. This is not an exhaustive
# or authoritative list; operators can add individual words with the env var.
_BUILTIN_BLOCKED_WORDS = frozenset({
    "nigger",
    "nigga",
    "faggot",
    "жид",
    "хач",
    "пидор",
    "пидорас",
    "педик",
})
_WORD_RE = re.compile(r"\w+", re.UNICODE)


def _normalise(value: str) -> str:
    value = unicodedata.normalize("NFKC", value).casefold()
    # Format controls include zero-width space/joiners and directional marks.
    return "".join(char for char in value if unicodedata.category(char) != "Cf")


def contains_blocked_word(text: str, extra_words: Iterable[str] = ()) -> bool:
    """Match configured and built-in words as whole Unicode word tokens."""
    blocked = set(_BUILTIN_BLOCKED_WORDS)
    for word in extra_words:
        normalised = _normalise(word.strip())
        if normalised and _WORD_RE.fullmatch(normalised):
            blocked.add(normalised)
    tokens = (match.group(0) for match in _WORD_RE.finditer(_normalise(text)))
    return any(token in blocked for token in tokens)
