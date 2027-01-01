from __future__ import annotations

import asyncio
import functools
import os
from collections.abc import AsyncIterable, AsyncIterator, Callable
from concurrent.futures import ThreadPoolExecutor
from typing import Any, TypeVar

from ._error import ArchangelError, clean, clean_async
from ._restore import Pieces
from ._safe import Chat, Input, Result, Safe, check, deadline, prepared
from ._service import Service

_T = TypeVar("_T")


class _Client:
    """key: else ARCHANGEL_API_KEY. url: for tests, else ARCHANGEL_API_URL or our service."""

    @clean
    def __init__(self, key: str | None = None, *, url: str | None = None) -> None:
        given = (key if key is not None else os.environ.get("ARCHANGEL_API_KEY", "")).strip()
        if not given or not all("!" <= letter <= "~" for letter in given):
            raise ArchangelError("no_key", "Set ARCHANGEL_API_KEY to a key from the console")
        address = url or os.environ.get("ARCHANGEL_API_URL") or "https://api.archangelmichael.app"
        self._service = Service(address, given)


class ArchangelMichael(_Client):
    @clean
    def check(self, messages: Input, *, known: dict[str, Any] | None = None) -> Safe:
        """Checks a text that a person typed, or a chat. Send a chat whole each time: only what is new goes to us.

        known: for a chat that you keep yourself. Then give only what is new.
        """
        sent = prepared(messages)
        chat, checked = check(self._service, sent, known, deadline())
        return Safe(chat, sent, checked)


class AsyncArchangelMichael(_Client):
    """The same for asyncio. The requests run in threads of their own, so nothing waits for them."""

    @clean_async
    async def check(self, messages: Input, *, known: dict[str, Any] | None = None) -> AsyncSafe:
        sent = prepared(messages)  # here, before the program can change its list
        end = deadline()  # and the time counts from here, also while no thread is free
        chat, checked = await _in_a_thread(lambda: check(self._service, sent, known, end))
        return AsyncSafe(chat, sent, checked)


class AsyncSafe(Result):
    @clean_async
    async def check(self, next: Input) -> AsyncSafe:
        """Checks what comes next in this chat: only what is new. A result belongs to one person's chat."""
        sent = prepared(next)
        async with _turn_in(self._chat):  # before a thread is taken: one long chat would hold up everybody else
            end = deadline()
            checked = await _in_a_thread(lambda: self._chat.check(sent, end))
        return AsyncSafe(self._chat, sent, checked)

    async def restore_stream(
        self, pieces: AsyncIterable[str], *, secrets: bool = False, links: bool = False
    ) -> AsyncIterator[str]:
        """The same as restore for an answer that comes in pieces, which is always a text and never JSON."""
        held = Pieces(self._for_answer(secrets, links))
        async for piece in pieces:
            if certain := held.add(piece):
                yield certain
        if rest := held.end():
            yield rest


def _turn_in(chat: Chat) -> asyncio.Lock:
    """One for each event loop, since a lock belongs to one. Between two of them the chat's own lock counts."""
    return chat.turns.setdefault(asyncio.get_running_loop(), asyncio.Lock())


@functools.cache
def _threads() -> ThreadPoolExecutor:
    return ThreadPoolExecutor(64, "archangelmichael")


if hasattr(os, "register_at_fork"):
    os.register_at_fork(after_in_child=_threads.cache_clear)  # threads don't live on in a fork


async def _in_a_thread(work: Callable[[], _T]) -> _T:
    return await asyncio.get_running_loop().run_in_executor(_threads(), work)
