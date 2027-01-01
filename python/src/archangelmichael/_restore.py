from __future__ import annotations

import json
import re
from collections.abc import Callable
from typing import Any

from ._error import ArchangelError

#: The value to put in for a name, which stands in a web address or in its query or not; None: leave the name.
ValueOf = Callable[[str, bool, bool], "str | None"]

# A word, or before it an escape that code has in a text (`\nEMAIL_1`, `%20EMAIL_1`), whose letters aren't the word's.
_FINDS = re.compile(r"\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[A-Za-z0-9_]+")
_WORD_LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_"
_JSON_STRING = re.compile(r'"[^"\\]*(?:\\.[^"\\]*)*"')

# No name is as long as this, with an escape before it and three underscores on each side.
_LONGEST = 300

# Where a web address can begin or end. A plain one ends at a space or a character below it. One in angle brackets or
# quotes goes on over spaces until the sign that closes it, or to the end of the line. Then all that leads into a query
# or out of it. (re.IGNORECASE would take U+017F for an s.)
_EVENTS = re.compile(
    r"""[\x00-\x20]+|["'>/?&=;$\[\]]|[Hh][Tt][Tt][Pp][Ss]?:|[^\x00-\x20"'>/?A-Za-z0-9_\-.~:#=&%@+;$\[\]]+"""
)
_ENDS = frozenset("\"'<>`\\")  # signs that stand in no address
_CLOSING = {"<": ">", '"': '"', "'": "'"}


def _escape_of(text: str, at: int) -> str:
    """The backslash before a sign, if there is one: `\\"` closes only what `\\"` opened, as HTML in JSON has it."""
    return "\\" if at > 0 and text[at - 1] == "\\" else ""


_QUERY = (2, 6)  # places where a + is read as a space


def _place_behind(sign: str, place: int) -> int:
    """Where it goes on behind a sign, or behind a row of those that mean nothing in a query.

    0: in no address. 1: in one, before its `?`. 2: in its query, before the `=` of a field. 6: in that field's
    value. 3 and 4: before the `?` and behind it, but a sign came that can stand in an address and behind one, such
    as a comma. 5: the name of a field has begun that leads back into the query with its `=`. Brackets and `$`
    belong to a field's name (`filter[email]=`, `$filter=`), never to its value.
    """
    if place == 0 or not _ENDS.isdisjoint(sign):
        return 0
    if sign == "?":
        return {1: 2, 3: 5, 4: 5}.get(place, place)
    if sign == "&":
        return {4: 5, 6: 2}.get(place, place)
    if sign == "=":
        return {2: 6, 5: 6}.get(place, place)
    if (place == 5 and sign in "[]$") or (place == 2 and sign in "[$"):
        return 5
    return 3 if place in (1, 3) else 4


class _Restorer:
    """Puts the values back in one pass: what was put in isn't looked at again.

    The text may come in parts, cut between words.
    """

    def __init__(self, value_of: ValueOf) -> None:
        self._value_of = value_of
        self._plain = False  # in a plain address
        self._awaited: set[str] = set()  # the signs at which other addresses end
        self._place = 0  # see _place_behind
        self._before = ""  # the three characters before, since `\"//` can be cut in pieces

    def next(self, part: str) -> str:
        text = self._before + part
        done = len(self._before)
        out = []
        for event in _EVENTS.finditer(text, done):
            sign, at = event[0], event.start()
            was_in_address, was_in_query = self._in_address(), self._place in _QUERY
            if sign < "!":
                self._plain = False
                self._place = 0
                if "\n" in sign or "\r" in sign:
                    self._awaited.clear()
            elif sign.endswith(":") or (
                sign == "/" and text[max(at - 1, 0) : at] == "/" and text[max(at - 2, 0) : at] != ":/"
            ):
                opening = (at - 1 if sign == "/" else at) - 1
                closing = _CLOSING.get(text[opening]) if opening >= 0 else None
                if closing:
                    self._awaited.add(_escape_of(text, opening) + closing)
                else:
                    self._plain = self._plain or not self._awaited
                self._place = self._place if self._place in _QUERY else 1
            else:
                self._awaited.discard(_escape_of(text, at) + sign)
                if sign != "/" and not (sign == ";" and text[max(at - 4, 0) : at] == "&amp"):
                    self._place = _place_behind(sign, self._place)
            is_same = self._in_address() == was_in_address
            if not is_same or (self._place in _QUERY) != was_in_query:
                # Before a backslash that ends a query, since a name can stand behind it (`\nEMAIL_1`).
                end = at if is_same else event.end()
                out.append(self._put(text[done:end], was_in_address, was_in_query))
                done = end
        self._before = text[-3:]
        return "".join(out) + self._put(text[done:], self._in_address(), self._place in _QUERY)

    def _in_address(self) -> bool:
        return self._plain or bool(self._awaited)

    def _put(self, text: str, in_address: bool, in_query: bool) -> str:
        def one(found: re.Match[str]) -> str:
            find = found[0]
            name = re.sub(r"\A_{1,3}|_{1,3}\Z", "", find)  # Markdown's _EMAIL_1_
            value = self._value_of(name, in_address, in_query)
            return find if value is None else find.replace(name, value, 1)

        return _FINDS.sub(one, text)


# Nothing but one code fence, as AIs write JSON.
_FENCE = re.compile(r"([ \t\r\n]*```(?:[Jj][Ss][Oo][Nn])?\r?\n)(.*)(```[ \t\r\n]*)", re.S)


def put_back(text: str, value_of: ValueOf) -> str:
    """The text with the values back in it. In a JSON object or list they are written as JSON, in a code fence too."""
    fence = _FENCE.fullmatch(text)
    before, inside, behind = fence.groups() if fence else ("", text, "")
    if inside.lstrip(" \t\r\n").startswith(("{", "[")) and _is_json(inside):
        return before + _put_back_in_strings(inside, value_of) + behind
    return _Restorer(value_of).next(text)


def put_back_all(text: str, values: dict[str, str]) -> str:
    """A piece of a text with all values in it, wherever it stands."""
    return _Restorer(lambda name, _in_address, _in_query: values.get(name)).next(text)


def with_values(values: dict[str, str]) -> Callable[[str, float], str | None]:
    """Only to look into: gives a text with these values in it, whatever stands around their names.

    None if it would be longer than `most`.
    """
    # By their kinds, such as EMAIL, of which there are few: a look for each word takes much longer.
    kinds = {name.rpartition("_")[0] for name in values}
    names = re.compile(f"(?:{'|'.join(kinds)})_[1-9][0-9]*")

    def whole_of(text: str, most: float) -> str | None:
        left = most - len(text)

        def one(found: re.Match[str]) -> str:
            nonlocal left
            value = values.get(found[0])
            left -= len(value or "")
            return found[0] if value is None or left < 0 else value

        whole = names.sub(one, text)
        return whole if left >= 0 else None

    return whole_of


class Pieces:
    """The same for a text in pieces. A word at the end of a piece waits: it may go on in the next."""

    def __init__(self, value_of: ValueOf) -> None:
        self._restorer = _Restorer(value_of)
        self._held = ""

    def add(self, piece: str) -> str:
        """What is certain now."""
        held = self._held + piece
        word = len(held.rstrip(_WORD_LETTERS))
        if held[:word].endswith(("\\", "%")):
            word -= 1  # or it is an escape
        # A longer word is no name, so its beginning passes as it is.
        cut = max(word, len(held) - _LONGEST)
        self._held = held[cut:]
        return self._restorer.next(held[:word]) + held[word:cut]

    def end(self) -> str:
        return self._restorer.next(self._held)


def put_back_in_json(text: str, value_of: ValueOf) -> str:
    """The JSON that an AI wrote for a tool, with the values in its strings."""
    if not text.strip():
        return text
    if not _is_json(text):
        raise ArchangelError("not_json", "The tool's input isn't JSON")
    return _put_back_in_strings(text, value_of)


def _put_back_in_strings(text: str, value_of: ValueOf) -> str:
    """Each string is a text of its own. Everything else stays as it is written, long numbers too."""

    def one(found: re.Match[str]) -> str:
        written = found[0]
        string = json.loads(written)
        back = _Restorer(value_of).next(string)
        return written if back == string else json.dumps(valid(back), ensure_ascii=False)

    return _JSON_STRING.sub(one, text)


def _is_json(text: str) -> bool:
    # A number stays a text: Python refuses one of 5,000 digits, which the browser that gets the JSON reads.
    return read_json(text, parse_int=str) is not None or text.strip() == "null"


def read_json(text: str | bytes, **options: Any) -> Any:
    """None if it can't be read, and not the parser's error, which holds the text."""
    try:
        return json.loads(text if isinstance(text, str) else text.decode(), **options)
    except (ValueError, RecursionError):
        return None


def valid(text: str) -> str:
    """Half a character, as a cut emoji leaves one, becomes U+FFFD: it can't be sent."""
    return text.encode("utf-16", "surrogatepass").decode("utf-16", "replace")
