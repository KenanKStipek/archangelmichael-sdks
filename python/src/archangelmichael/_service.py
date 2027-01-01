from __future__ import annotations

import http.client
import json
import os
import re
import secrets
import selectors
import socket
import ssl
import threading
import time
from typing import Any
from urllib.parse import urlsplit

from ._error import TOO_MUCH, ArchangelError, bad_answer, error_of, id_of
from ._restore import put_back_all, read_json

VERSION = "0.1.0"
LIMIT = 10.0
_LARGEST = 32 * 1024 * 1024
LARGEST_BODY = 1024 * 1024  # what the service takes today
_MOST_IDLE = 32
_NOT_OURS = (
    "This isn't an answer to this check. If it says so each time, "
    "something on the way takes the header Check-Nonce away"
)


_is_name = re.compile(r"[A-Z][A-Z0-9_]*_[1-9][0-9]*").fullmatch


def is_known(x: Any) -> bool:
    """Whether it can be what `known` gave: the value behind each name, and a text of ours."""
    if not isinstance(x, dict) or not isinstance(x.get("values"), dict) or not isinstance(x.get("state"), str):
        return False
    return all(isinstance(n, str) and _is_name(n) and isinstance(v, str) and v for n, v in x["values"].items())


def _is_answer(x: Any, sent: list[dict[str, Any]]) -> bool:
    """Whether it is what the contract says, for these messages."""

    def is_place(p: Any) -> bool:
        return type(p) is int and p >= 0

    def are_texts(texts: Any) -> bool:
        return isinstance(texts, list) and all(isinstance(t, str) for t in texts)

    def is_found(f: Any) -> bool:
        return (
            isinstance(f, dict)
            and all(is_place(f.get(p)) for p in ("message", "start", "end"))
            and f["message"] < len(sent)
            and are_texts(f.get("names"))
            and "text" in f
            and (f["text"] is None or isinstance(f["text"], str))
        )

    def are_sent(messages: Any) -> bool:
        return (
            isinstance(messages, list)
            and len(messages) == len(sent)
            and all(isinstance(m, dict) for m in messages)
            and all(m.get("role") == s["role"] and isinstance(m.get("content"), str) for m, s in zip(messages, sent))
        )

    if not isinstance(x, dict) or "messages" not in x:
        return False
    ok, messages, found = x.get("ok"), x["messages"], x.get("found")
    return (
        isinstance(x.get("id"), str)
        and (are_sent(messages) if ok is True else ok is False and messages is None)
        and isinstance(found, list)
        and all(map(is_found, found))
        and isinstance(x.get("attack"), bool)
        and are_texts(x.get("secrets"))
        and are_texts(x.get("not_in_answers"))
        and are_texts(x.get("not_in_tools"))
        and are_texts(x.get("not_in_links"))
        and is_known(x.get("known"))
    )


def _is_true(answer: dict[str, Any], sent: list[dict[str, Any]]) -> bool:
    """Whether what `found` says, put into what was sent, gives what came back, byte for byte."""
    places: dict[int, list[dict[str, Any]]] = {}
    for f in answer["found"]:
        if f["text"] is not None:  # None: it was left
            places.setdefault(f["message"], []).append(f)
    for i, message in enumerate(answer["messages"] or []):
        given = sent[i]["content"].encode()
        made = bytearray()
        behind_names = []
        at = 0
        for f in places.get(i, []):
            if not at <= f["start"] <= f["end"] <= len(given):
                return False
            made += given[at : f["start"]] + f["text"].encode("utf-8", "replace")
            at = f["end"]
            if _is_name(f["text"]):
                values = answer["known"]["values"]
                if f["text"] not in values:
                    return False
                # Its value stood there, or it is somebody else's. The place can hold names, as the AI's texts do. With
                # one of these signs in it the value can be written with escapes there: `bob%40example.com`, `&#64;`.
                place, value = given[f["start"] : f["end"]].decode("utf-8", "replace"), values[f["text"]]
                stood = value in place or value in put_back_all(place, values)
                if not stood and not re.search(r"[\\%&]", place):
                    return False
                behind_names.append(len(made))
        made += given[at:]
        if made != message["content"].encode("utf-8", "replace"):
            return False
        if any(made[b : b + 1].isdigit() for b in behind_names):  # SECRET_1 with a 5 behind it would be another name
            return False
    return True


class _Response(http.client.HTTPResponse):
    """http.client passes over a 100, but takes a 103 for the answer. Then the real one would be the next person's."""

    def _read_status(self) -> tuple[str, int, str]:
        version, status, reason = super()._read_status()  # type: ignore[misc]
        return version, 100 if 100 <= status < 200 else status, reason


class _Connection(http.client.HTTPSConnection):
    """One whose greeting can be stopped too: `sock` is there before it begins."""

    def __init__(self, host: str, port: int | None, timeout: float, context: ssl.SSLContext) -> None:
        super().__init__(host, port, timeout=timeout, context=context)
        self._tls = context

    def connect(self) -> None:
        http.client.HTTPConnection.connect(self)
        self.sock = self._tls.wrap_socket(self.sock, server_hostname=self.host, do_handshake_on_connect=False)
        self.sock.do_handshake()


class Service:
    def __init__(self, address: str, key: str) -> None:
        self.address, self.key = address, key
        self._https, self._host, self._port = _parts(address)
        self._tls = ssl.create_default_context()
        self._idle: list[http.client.HTTPConnection] = []
        self._process = os.getpid()

    def check(self, messages: list[dict[str, Any]], known: Any, end: float, skipped: int = 0) -> dict[str, Any]:
        """One request, tried once more where that can help. `skipped`: how many came before these."""
        body: dict[str, Any] = {"messages": [{"role": m["role"], "content": m["content"]} for m in messages]}
        if known is not None:
            body["known"] = known
        answer, text = self._ask(json.dumps(body, ensure_ascii=False).encode("utf-8", "replace"), end)
        if text is None:
            raise ArchangelError("bad_answer", _NOT_OURS, 200)
        read = read_json(text)
        if answer.status != 200:
            raise error_of(answer.status, read, answer.headers.get("X-Request-Id"), skipped)
        if _is_answer(read, messages):
            if not read["ok"] or (_keeps(read["known"], known) and _is_true(read, messages)):
                return dict(read)
        raise bad_answer(id_of(read.get("id")) if isinstance(read, dict) else "")

    def _ask(self, body: bytes, end: float) -> tuple[http.client.HTTPResponse, bytes | None]:
        for last in (False, True):
            answer = self._ask_once(body, end) if time.monotonic() < end else None
            if answer:
                said = answer[0].headers.get("Retry-After") or ""
                wait = float(said) if re.fullmatch("[0-9]+", said) else 1.0
                again = answer[0].status in (429, 503)
                if last or not again or time.monotonic() + wait >= end:
                    return answer
                time.sleep(wait)
            elif time.monotonic() >= end:
                raise ArchangelError("timeout", "No answer within 10 seconds")
            elif len(body) > LARGEST_BODY:
                # The service says 413 and closes while we still send: then its answer is lost.
                raise ArchangelError("body_too_large", TOO_MUCH)
        raise ArchangelError("no_connection", "The service can't be reached")

    def _ask_once(self, body: bytes, end: float) -> tuple[http.client.HTTPResponse, bytes | None] | None:
        """None: the connection broke, or the time was up. An answer to another question has no text."""
        nonce = secrets.token_urlsafe(16)
        left = max(0.001, end - time.monotonic())
        connection = self._connection(left)
        # A limit for each read isn't enough: an answer that comes letter by letter would never end.
        stop = threading.Timer(left, _stop, [connection])
        stop.daemon = True
        stop.start()
        try:
            headers = {
                "Authorization": f"Bearer {self.key}",
                "Content-Type": "application/json",
                "Check-Nonce": nonce,
                "User-Agent": f"archangelmichael-python/{VERSION}",
            }
            connection.request("POST", "/v1/check", body, headers)
            answer = connection.getresponse()  # a redirect isn't followed
            # An answer to another question: a proxy that says something twice would give each person the one before.
            nonces = [n.strip(" \t") for n in answer.headers.get_all("Check-Nonce", [])]
            is_ours = answer.status != 200 or nonces == [nonce]
            text = answer.read(_LARGEST + 1) if is_ours else b""
            # http.client doesn't say when a part is missing.
            if time.monotonic() >= end or (is_ours and answer.length and len(text) <= _LARGEST):
                raise ConnectionError
            if not is_ours or len(text) > _LARGEST:
                connection.close()
                return answer, b"" if is_ours else None
            if answer.will_close or len(self._idle) >= _MOST_IDLE:
                connection.close()
            else:
                self._idle.append(connection)
            return answer, text
        except (OSError, http.client.HTTPException, UnicodeError):
            # The others may be dead too, so the next try takes a new one.
            idle, self._idle = self._idle, []
            for c in (connection, *idle):
                c.close()
            return None
        finally:
            stop.cancel()

    def _connection(self, timeout: float) -> http.client.HTTPConnection:
        if self._process != os.getpid():  # after a fork, the parent's connections aren't ours
            self._process, self._idle = os.getpid(), []
        while self._idle:
            try:
                connection = self._idle.pop()
            except IndexError:  # another thread took it
                break
            if _is_quiet(connection.sock):
                connection.sock.settimeout(timeout)
                return connection
            connection.close()
        if self._https:
            connection = _Connection(self._host, self._port, timeout, self._tls)
        else:
            connection = http.client.HTTPConnection(self._host, self._port, timeout=timeout)
        connection.response_class = _Response
        return connection


def _is_quiet(sock: socket.socket) -> bool:
    """Nothing can be read: neither that it was closed, nor an answer that nobody asked for."""
    with selectors.DefaultSelector() as selector:
        selector.register(sock, selectors.EVENT_READ)
        return not selector.select(0) and not (isinstance(sock, ssl.SSLSocket) and sock.pending())


def _stop(connection: http.client.HTTPConnection) -> None:
    try:
        socket.socket.shutdown(connection.sock, socket.SHUT_RDWR)
    except (OSError, TypeError):
        pass  # not connected yet, or not any more


def _keeps(now: dict[str, Any], before: Any) -> bool:
    """A name keeps its value as long as the chat lasts."""
    return before is None or now["values"].items() >= before["values"].items()


def _parts(address: str) -> tuple[bool, str, int | None]:
    """https, or this computer: a key and a text go over nothing else."""
    try:
        url = urlsplit(address if re.fullmatch("[!-~]+", address) else "")
        host, port = url.hostname, url.port
    except ValueError:
        host = None
    here = host in ("localhost", "127.0.0.1", "::1")
    if host and "@" not in url.netloc and url.path in ("", "/") and not url.query and not url.fragment:
        if url.scheme == "https" or (url.scheme == "http" and here):
            return url.scheme == "https", host, port
    raise ArchangelError("bad_address", "The address has to be https://, a name, and no more")
