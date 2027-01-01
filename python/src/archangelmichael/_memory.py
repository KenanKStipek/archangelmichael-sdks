from __future__ import annotations

import hashlib
import json
import os
import threading
import time
from collections import OrderedDict
from dataclasses import dataclass
from typing import Any

now = time.time

_MOST_STATES = 2000  # two for each chat
_MOST_BYTES = 32 * 1024 * 1024


@dataclass(frozen=True, repr=False)
class Checked:
    """What a check gave, and with it a chat as it stood then."""

    id: str
    contents: list[str] | None  #: each message's text; None: refused
    found: list[dict[str, Any]]
    attack: bool
    secrets: frozenset[str]
    not_in_answers: frozenset[str]
    not_in_tools: frozenset[str]
    not_in_links: frozenset[str]
    known: Any  #: None: the chat has none yet
    whole: float = 0.0  #: when all of it was sent
    came_from: bytes | None = None  #: the key of the state before

    def value_of(self, name: str, in_query: bool) -> str | None:
        value: str | None = self.known["values"].get(name) if self.known else None
        if value and in_query and name.startswith("EMAIL_"):
            return value.replace("+", "%2B")  # a server reads a bare + there as a space
        return value


def keys_of(address: str, key: str, messages: list[dict[str, Any]]) -> list[bytes]:
    """A key for each beginning of the chat: the first message, the first two, and so on."""
    sha256 = hashlib.sha256()

    def add(text: str) -> None:
        data = text.encode("utf-8", "replace")
        sha256.update(b"%d:" % len(data) + data)

    add(address)
    add(key)
    keys = []
    for message in messages:
        add(message["role"])
        add(message["content"])
        keys.append(sha256.digest())
    return keys


class Memory:
    def __init__(self) -> None:
        self._kept: OrderedDict[bytes, tuple[Checked, int]] = OrderedDict()
        self._bytes = 0
        self._lock = threading.Lock()

    def recall(self, key: bytes) -> Checked | None:
        with self._lock:
            if key not in self._kept:
                return None
            self._kept.move_to_end(key)  # so the first one is the one that wasn't used for longest
            return self._kept[key][0]

    def remember(self, key: bytes, checked: Checked) -> None:
        everything = [checked.contents, checked.found, checked.known]
        size = len(json.dumps(everything, ensure_ascii=False).encode("utf-8", "replace"))
        with self._lock:
            # Two states of a chat are enough, this one and the one it came from, for a message that is edited.
            before = self._kept.get(checked.came_from or b"")
            for old in (key, before and before[0].came_from):
                self._bytes -= self._kept.pop(old or b"", (None, 0))[1]
            self._bytes += size
            self._kept[key] = checked, size
            while len(self._kept) > _MOST_STATES or self._bytes > _MOST_BYTES:
                self._bytes -= self._kept.popitem(last=False)[1][1]


# For the whole process, since some programs make a client for each request they get. In memory alone.
memory = Memory()

if hasattr(os, "register_at_fork"):
    # A fork copies the lock as it is, held or not.
    os.register_at_fork(after_in_child=memory.__init__)  # type: ignore[misc]
