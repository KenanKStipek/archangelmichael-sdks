from __future__ import annotations

import functools
import re
from collections.abc import Callable, Coroutine
from typing import Any, ParamSpec, TypeVar

_P = ParamSpec("_P")
_T = TypeVar("_T")


class ArchangelError(Exception):
    """The one error. Never a text, a value or the key in it.

    code:   what went wrong, for your program: "refused", "timeout", "rate_limited" ...
    status: the HTTP status of the answer; 0 if there was none.
    id:     the id of the check, to name when you write to us; "" if there is none.
    field:  what it is about, as "messages[3].content", numbered as in the list that you gave to this check; or "".
    """

    def __init__(self, code: str, sentence: str, status: int = 0, id: str = "", field: str = "") -> None:
        super().__init__(code, sentence, status, id, field)  # all of it, so that it can go to another process
        self.code = code
        self.status = status
        self.id = id
        self.field = field
        self._sentence = sentence

    def __str__(self) -> str:
        about = [self.code, f"HTTP {self.status}" if self.status else "", self.id]
        return f"{self._sentence} ({', '.join(filter(None, about))})"


def clean(call: Callable[_P, _T]) -> Callable[_P, _T]:
    """An error leaves the SDK without its frames: crash reports take their variables, the texts and values in them."""

    @functools.wraps(call)
    def cleaned(*args: _P.args, **kwargs: _P.kwargs) -> _T:
        try:
            return call(*args, **kwargs)
        except ArchangelError as error:
            del args, kwargs  # this frame stays
            raise error.with_traceback(None) from None

    return cleaned


def clean_async(call: Callable[_P, Coroutine[Any, Any, _T]]) -> Callable[_P, Coroutine[Any, Any, _T]]:
    @functools.wraps(call)
    async def cleaned(*args: _P.args, **kwargs: _P.kwargs) -> _T:
        try:
            return await call(*args, **kwargs)
        except ArchangelError as error:
            del args, kwargs
            raise error.with_traceback(None) from None

    return cleaned


TOO_MUCH = "Cut the long text into several messages and check them in one list: this is too much at once"

_SAYS = {
    "unauthorized": "The service doesn't know this key",
    "plan_required": "The account has no plan and no trial",
    "hosted_paused": "The account's trial is used up, or its plan has ended",
    "scope_missing": "This key may not check texts: make one in the console that may",
    "known_too_large": "More names than one chat may have: leave that message out of the chat",
    "body_too_large": TOO_MUCH,
    "too_many_messages": TOO_MUCH,
    "text_too_long": "Take a live key: one for testing checks short texts only",
    "sdk_outdated": "This version of the SDK has a mistake: install the newest",
    "rate_limited": "Too many checks: wait, and try again",
    "http_error": "This wasn't an answer of the service's",
}


def id_of(value: object) -> str:
    return _matching(value, r"[A-Za-z0-9_-]{1,64}")


def _matching(value: object, form: str) -> str:
    return value if isinstance(value, str) and re.fullmatch(form, value) else ""


def bad_answer(id: str) -> ArchangelError:
    return ArchangelError("bad_answer", "The answer isn't a finished check of this text", 200, id)


def error_of(status: int, body: Any, id_of_header: str | None, skipped: int) -> ArchangelError:
    """What the service said instead of a finished check.

    Its own words aren't passed on, since they could repeat the text: only what has the form of a code, a place, a
    number or an id.
    """
    said = body if isinstance(body, dict) else {}
    code = _matching(said.get("code"), r"[a-z][a-z0-9_]{0,39}") or "http_error"
    field = _matching(said.get("field"), r"(messages|known)(\[[0-9]{1,6}\])?(\.[A-Za-z0-9_-]{1,40})?")
    # Messages that weren't sent again count too: the program's list has them.
    field = re.sub(r"[0-9]+(?=\])", lambda n: str(int(n[0]) + skipped), field)
    limit = f"at most {said['limit']}" if type(said.get("limit")) is int else ""
    says = _SAYS.get(code, "The text was not checked")
    sentence = ", ".join(filter(None, [says, field, limit]))
    return ArchangelError(code, sentence, status, id_of(said.get("id")) or id_of(id_of_header), field)
