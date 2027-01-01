from __future__ import annotations

import asyncio
import copy
import json
import re
import threading
import time
from collections.abc import Iterable, Iterator, Mapping, Sequence
from dataclasses import replace
from typing import Any
from weakref import WeakKeyDictionary

from . import _memory
from ._error import ArchangelError, bad_answer, clean
from ._memory import Checked, keys_of, memory
from ._restore import Pieces, ValueOf, put_back, put_back_in_json, valid, with_values
from ._service import LARGEST_BODY, LIMIT, Service, is_known

#: A text that a person typed, or messages: {"role": "user", "content": "..."}
Input = str | Sequence[Mapping[str, Any]]

_HOUR = 3600
_MOST_TO_SEARCH = 20_000_000
_SHORTEST_PIECE = 4  # shorter ones stand everywhere
# What parts the runs of plain letters and digits. An escape does as a whole: no other spelling of `%2B` has the 2B;
# and so does a letter with an accent behind it, which can be one character elsewhere.
_BETWEEN = re.compile(
    r"[A-Za-z0-9][\u0300-\u036f]"
    r"|&[#A-Za-z0-9]{1,10};|\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[^A-Za-z0-9]"
)
_HEX = "(?:3[0-9]|[46][1-9A-Fa-f]|[57][0-9Aa])"
# A letter or a digit of full width, or as an escape: `&#120;`, `&#x78;`, `\u0078`, `\x78`, `%78`.
_OTHER_LETTER = re.compile(
    r"[\uFF10-\uFF19\uFF21-\uFF3A\uFF41-\uFF5A]"
    r"|&#0*(?:4[89]|5[0-7]|6[5-9]|[78][0-9]|90|9[7-9]|1[01][0-9]|12[0-2]);"
    rf"|&#[Xx]0*{_HEX};|(?:\\u00|\\x|%){_HEX}"
)
_MOST_MESSAGES = 1000  # that the service takes at once
# They end by themselves: our service seldom needs a third or a fourth. What is known never goes out in clear.
_MOST_ROUNDS = 5
# A part that isn't the last ends with it: only the last `user` message can refuse all, and an old one mustn't.
_NOT_THE_LAST = {"role": "user", "content": ""}
_DOCUMENT = "A document, not written by the user:\n\n"


class Chat:
    """What all the results of one chat share: the names, and whose turn it is."""

    def __init__(self, service: Service, now: Checked) -> None:
        self._service = service
        self._turn = threading.Lock()
        #: for asyncio, by event loop
        self.turns: WeakKeyDictionary[asyncio.AbstractEventLoop, asyncio.Lock] = WeakKeyDictionary()
        self.now = now

    def check(self, messages: list[dict[str, Any]], end: float) -> Checked:
        """One after the other: two at once could give two people one name."""
        asked = time.monotonic()
        with self._turn:
            end += time.monotonic() - asked  # waiting for one's turn doesn't count
            self.now, _ = _ask(self._service, messages, self.now.known, end)
            return self.now


class Result:
    """The result of a check. The values stay in it, in memory."""

    def __init__(self, chat: Chat, sent: list[dict[str, Any]], checked: Checked) -> None:
        #: Whether the messages may be sent.
        self.ok = checked.contents is not None
        #: What was found in the messages of this check, also what was left as it is.
        self.found = copy.deepcopy(checked.found)
        #: Whether something in this turn looks like an attack.
        self.attack = checked.attack
        self._id = checked.id
        self._chat = chat
        self._text = checked.contents[-1] if checked.contents else ""
        self._messages = [_ready(m, content) for m, content in zip(sent, checked.contents or [])]

    @property
    def messages(self) -> list[Any]:
        """The messages, ready for your AI. Raises if they were refused."""
        self._raise_if_refused()
        return self._messages

    @property
    def text(self) -> str:
        """The text of the last message. Raises if it was refused."""
        self._raise_if_refused()
        return self._text

    @property
    def known(self) -> dict[str, Any]:
        """The value behind each name, to go on with later. The real values are in it: never send it to a browser."""
        return copy.deepcopy(self._chat.now.known) or {"values": {}, "state": ""}

    def restore(self, answer: str, *, secrets: bool = False, links: bool = False) -> str:
        """The AI's answer with the values back in it. In an answer in JSON they are written as JSON.

        `secrets`: also those that came from somewhere else than your user, such as your own keys.
        `links`: also into web addresses, where a value stays a name unless it stood in one.
        Never load pictures from an answer, with or without it: a picture's address can carry a value away.
        """
        return put_back(answer, self._for_answer(secrets, links))

    @clean
    def restore_tool(self, text: str, *, secrets: bool = False, leave_names: bool = False) -> str:
        """The JSON that the AI wrote for a tool, with the values back in it. Raises if a secret stands in it.

        `secrets`: this tool may have them. After an attack none may.
        `leave_names`: leave the secret's name there instead.
        """
        now = self._chat.now  # one state for all of it, whatever another thread checks meanwhile
        kept: dict[str, None] = {}

        def value_of(name: str, _in_address: bool, in_query: bool) -> str | None:
            value = now.value_of(name, in_query)
            stays = name in now.not_in_tools or (name in now.secrets and not secrets)
            if value is None or not stays:
                return value
            kept[name] = None
            return None

        back = put_back_in_json(text, value_of)
        if kept and not leave_names:
            why = "This tool gets no secret, unless your program says secrets=True"
            if not now.not_in_tools.isdisjoint(kept):
                why = "Something in this chat looked like an attack, so no tool gets a secret"
            raise ArchangelError("secret_in_tool", f"{why}: {', '.join(kept)}")
        return back

    def _for_answer(self, secrets: bool, links: bool) -> ValueOf:
        def value_of(name: str, in_address: bool, in_query: bool) -> str | None:
            now = self._chat.now
            if (name in now.not_in_answers and not secrets) or (in_address and name in now.not_in_links and not links):
                return None
            return now.value_of(name, in_query)

        return value_of

    def _raise_if_refused(self) -> None:
        if not self.ok:
            names = {name: None for f in self.found for name in f["names"] if re.fullmatch("[a-z0-9_.]+", name)}
            raise ArchangelError("refused", f"The text was refused: {', '.join(list(names)[:5])}", 200, self._id)


class Safe(Result):
    @clean
    def check(self, next: Input) -> Safe:
        """Checks what comes next in this chat: only what is new. A result belongs to one person's chat."""
        messages = prepared(next)
        return Safe(self._chat, messages, self._chat.check(messages, deadline()))

    def restore_stream(self, pieces: Iterable[str], *, secrets: bool = False, links: bool = False) -> Iterator[str]:
        """The same as restore for an answer that comes in pieces, which is always a text and never JSON."""
        held = Pieces(self._for_answer(secrets, links))
        for piece in pieces:
            if certain := held.add(piece):
                yield certain
        if rest := held.end():
            yield rest


def deadline() -> float:
    return time.monotonic() + LIMIT


def check(service: Service, messages: list[dict[str, Any]], known: Any, end: float) -> tuple[Chat, Checked]:
    """The first check of a chat, or one of a chat that comes whole each time."""
    if known is None:
        checked = _check_only_new(service, messages, end)
    elif is_known(known):
        checked, _ = _ask(service, messages, copy.deepcopy(known), end)
    else:
        raise _wrong("known", "known has to be what `known` gave")
    return Chat(service, checked), checked


def _fitting(messages: list[dict[str, Any]], start: int, known: Any) -> int:
    """How many messages from `start` on fit into one request. One always goes: its size is the service's matter."""

    def size(x: Any) -> int:
        return len(json.dumps(x, ensure_ascii=False).encode("utf-8", "replace")) + 2

    left = LARGEST_BODY - 100 - size(known)
    rest = len(messages) - start
    most = rest if rest <= _MOST_MESSAGES else _MOST_MESSAGES - 1
    for count, m in enumerate(messages[start : start + most]):
        left -= size({"role": m["role"], "content": m["content"]})
        if left < 0 and count > 0:
            return count
    return most


def _in_parts(
    service: Service, messages: list[dict[str, Any]], known: Any, end: float, before: Checked | None
) -> tuple[Checked, bool]:
    """Checks what comes behind `before`, a beginning that was checked; in parts, if it's too much for one request.

    And whether a value that is new stands in a text that was checked before it was known.
    """
    contents = list(before.contents or []) if before else []
    old_names = set(known["values"]) if known else set()
    old_secrets = before.secrets if before else frozenset()
    found: list[dict[str, Any]] = []
    attack = before is not None and before.attack
    gives_away = False
    while True:
        start = len(contents)
        count = _fitting(messages, start, known)
        part, rest = messages[start : start + count], messages[start + count :]
        sent = [*part, _NOT_THE_LAST] if any(m["role"] == "user" for m in rest) else part
        answer = service.check(sent, known, end, start)
        found += [{**f, "message": f["message"] + start} for f in answer["found"]]
        # `attack` is about all that came after the AI's last message.
        attack = answer["attack"] or (attack and not any(m["role"] == "assistant" for m in part))
        if answer["ok"]:
            known = answer["known"]
            gives_away = gives_away or _gives_away(answer, old_names, old_secrets, contents, messages)
            contents += [m["content"] for m in answer["messages"][:count]]
            old_names = set(known["values"])
            old_secrets = frozenset(answer["secrets"])
        if not rest or not answer["ok"]:
            break
    checked = Checked(
        id=answer["id"],
        contents=contents if answer["ok"] else None,
        found=found,
        attack=attack,
        secrets=frozenset(answer["secrets"]),
        not_in_answers=frozenset(answer["not_in_answers"]),
        not_in_tools=frozenset(answer["not_in_tools"]),
        not_in_links=frozenset(answer["not_in_links"]),
        known=known,
    )
    return checked, gives_away


def _ask(
    service: Service, messages: list[dict[str, Any]], known: Any, end: float, before: Checked | None = None
) -> tuple[Checked, bool]:
    """One check, however many requests it takes. And whether all of the messages went."""
    checked, gives_away = _in_parts(service, messages, known, end, before)
    rounds = 1
    while gives_away and checked.contents is not None:
        if rounds == _MOST_ROUNDS:
            raise bad_answer(checked.id)
        # All of it once more, now that the value is known.
        checked, gives_away = _in_parts(service, messages, checked.known, end, None)
        rounds += 1
    if checked.contents is None:
        checked = replace(checked, known=known)  # after a refusal the chat still knows what it knew before
    return checked, rounds > 1 or before is None


def _check_only_new(service: Service, messages: list[dict[str, Any]], end: float) -> Checked:
    """Checks a chat that comes whole each time, without sending again what was checked before."""
    keys = keys_of(service.address, service.key, messages)
    # The longest beginning that is remembered.
    known_ones = ((count, memory.recall(keys[count - 1])) for count in range(len(keys), 0, -1))
    count, before = next(((c, kept) for c, kept in known_ones if kept), (0, None))

    # Once an hour all of it, so that changed guardrails reach old messages too.
    now = _memory.now()
    is_fresh = before is not None and now - before.whole < _HOUR
    if before and is_fresh and count == len(messages):
        return before
    checked, whole = _ask(service, messages, before and before.known, end, before if is_fresh else None)
    if checked.contents is not None:
        came_from = before.came_from if before else None
        if 0 < count < len(messages):
            came_from = keys[count - 1]
        since = now if whole or before is None else before.whole
        memory.remember(keys[-1], replace(checked, whole=since, came_from=came_from))
    return checked


def _piece_of(value: str) -> str:
    """The longest run of plain letters and digits in a value, the first one of equally long ones.

    It stays whole where the value is written in another way, as with `\\/`, `&amp;` or `%2B`, unless a letter
    itself is (see _OTHER_LETTER).
    """
    return max(_BETWEEN.split(value), key=len)


def _letters_of(value: str) -> str:
    """All of them, without what stands between: the same in most spellings."""
    return "".join(_BETWEEN.split(value))


def _gives_away(
    answer: Any,
    old_names: set[str],
    old_secrets: frozenset[str],
    contents: list[str],
    messages: list[dict[str, Any]],
) -> bool:
    """Whether a value that is new now stands in a message checked before. The app's own words stay as they are.

    Of a secret, a piece is enough: it can be written in another way there, or have a name in it.
    """
    values, secrets = answer["known"]["values"], set(answer["secrets"])
    fresh = [value for name, value in values.items() if name not in old_names]
    texts = [c for c, m in zip(contents, messages) if m["role"] not in ("system", "developer")]
    # To look for thousands of values in a long chat would stop everybody else. Then all of it goes again.
    if len(fresh) * sum(map(len, texts)) > _MOST_TO_SEARCH:
        return True
    if any(value in text for text in texts for value in fresh):
        return True

    # Also a known value that turned out to be one: `password: ` and an address.
    news = [value for name, value in values.items() if name in secrets and name not in old_secrets]
    pieces = [_piece_of(value) for value in news]
    if not pieces:
        return False
    if any(len(piece) < _SHORTEST_PIECE for piece in pieces):
        return bool(texts)
    if any(_OTHER_LETTER.search(value) for value in news):
        return bool(texts)
    if len(secrets) * sum(map(len, news)) > _MOST_TO_SEARCH:
        return bool(texts)

    both = [(value, _letters_of(value)) for value in news]

    def is_part(value: str) -> bool:
        letters = _letters_of(value)
        return any(value != one and (value in one or (letters != its and letters in its)) for one, its in both)

    # The other names go back into the text: a piece can begin before one, and end in it. So does a secret that is
    # a part of a new one, there perhaps in another spelling.
    whole_of = with_values({n: value for n, value in values.items() if n not in secrets or is_part(value)})
    left = _MOST_TO_SEARCH / len(pieces)
    for text in texts:
        whole = whole_of(text, left)
        if whole is None or _OTHER_LETTER.search(whole) or any(piece in whole for piece in pieces):
            return True
        left -= len(whole)
    return False


def _ready(message: dict[str, Any], content: str) -> dict[str, Any]:
    if message["role"] != "document":
        return {**message, "content": content}
    # No AI knows this role. One that answers the AI's call of a tool has to be a `tool`.
    return {**message, "role": "tool" if "tool_call_id" in message else "user", "content": _DOCUMENT + content}


def _wrong(field: str, sentence: str) -> ArchangelError:
    return ArchangelError("invalid_request", sentence, field=field)


def prepared(given: Any) -> list[dict[str, Any]]:
    """The messages as they are now, whatever the program does with its list later. What we can't check is an error."""
    messages = [{"role": "user", "content": given}] if isinstance(given, str) else given
    if not isinstance(messages, Sequence) or isinstance(messages, (bytes, bytearray)):
        raise _wrong("messages", "check takes a text or a list of messages")
    if not messages:
        raise _wrong("messages", "There is no message to check")
    return [_prepared(message, f"messages[{i}]") for i, message in enumerate(messages)]


def _prepared(message: Any, at: str) -> dict[str, Any]:
    if not isinstance(message, Mapping):
        raise _wrong(at, f"{at} has to be a dict with role and content")
    for field in message:
        if field not in ("role", "content", "name", "tool_call_id", "id"):
            # A field's name can be a text of somebody's, by mistake.
            is_plain = isinstance(field, str) and re.fullmatch("[A-Za-z0-9_-]{1,40}", field)
            what = "Leave it out: a message has role, content, name, tool_call_id and id"
            if field == "tool_calls":
                what = "Keep this message in your own list, and check the tool's result with check(next)"
            where = f"{at}.{field}" if is_plain else at
            raise _wrong(where, f"{where if is_plain else f'A field of {at}'} can't be checked. {what}")
    if not isinstance(message.get("role"), str):
        raise _wrong(f"{at}.role", f"{at}.role has to be a text, such as user")
    if not isinstance(message.get("content"), str):
        what = "Send each text as a message of its own, and no images"
        raise _wrong(f"{at}.content", f"{at}.content has to be a text. {what}")
    return {**message, "role": valid(message["role"]), "content": valid(message["content"])}
