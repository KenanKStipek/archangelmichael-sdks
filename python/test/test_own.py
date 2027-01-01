"""What only this language can get wrong. Everything else is in cases."""

import asyncio
import json
import os
import pickle
import socket
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from archangelmichael import ArchangelError, ArchangelMichael, AsyncArchangelMichael, _safe


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_POST(self):
        asked = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        time.sleep(self.server.takes)
        self.server.came.append((self.client_address[1], [m["content"] for m in asked["messages"]]))
        nothing = {
            "found": [],
            "attack": False,
            "secrets": [],
            "not_in_answers": [],
            "not_in_tools": [],
            "not_in_links": [],
        }
        known = asked.get("known", {"values": {}, "state": ""})
        answer = {"id": "chk_1", "ok": True, "messages": asked["messages"], "known": known, **nothing}
        data = json.dumps(answer).encode()
        self.send_response(500 if self.server.broken else 200)
        self.send_header("Check-Nonce", self.headers["Check-Nonce"])
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *_):
        pass


class Server(ThreadingHTTPServer):
    request_queue_size = 128  # with 5, a busy computer turns away some of 20 connections at once


@pytest.fixture
def server():
    with Server(("127.0.0.1", 0), Handler) as server:
        server.daemon_threads = True
        server.came = []
        server.broken = False
        server.takes = 0
        threading.Thread(target=server.serve_forever, daemon=True).start()
        yield server
        server.shutdown()


def settings(server):
    return {"key": f"am_test_{os.urandom(4).hex()}", "url": f"http://127.0.0.1:{server.server_port}"}


def test_a_fork_doesnt_share_a_connection(server):
    """Two processes on one connection could read each other's answers: one person's values in another's chat."""
    am = ArchangelMichael(**settings(server))
    am.check("before")
    child = os.fork()
    if child == 0:
        try:
            am.check("in the child")
        finally:
            os._exit(0)
    os.waitpid(child, 0)
    am.check("after")
    ports = {contents[0]: port for port, contents in server.came}
    assert ports["before"] == ports["after"] != ports["in the child"]


def test_a_list_that_changes_while_the_check_is_under_way(server):
    async def main():
        am = AsyncArchangelMichael(**settings(server))
        chat = [{"role": "user", "content": "Hello"}]
        first = asyncio.create_task(am.check(chat))
        await asyncio.sleep(0)
        chat[0]["content"] = "not checked"
        chat.append({"role": "user", "content": "nor this"})
        return (await first).messages

    assert asyncio.run(main()) == [{"role": "user", "content": "Hello"}]


def test_many_threads(server):
    am = ArchangelMichael(**settings(server))
    wrong = []

    def one(n):
        for turn in range(20):
            text = f"{n} {turn}"
            safe = am.check(text, known={"values": {"EMAIL_1": text}, "state": ""})
            if safe.text != text or safe.restore("EMAIL_1") != text:
                wrong.append(text)

    threads = [threading.Thread(target=one, args=(n,)) for n in range(20)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    assert not wrong and len(server.came) == 400


def test_what_isnt_a_message(server):
    am = ArchangelMichael(**settings(server))
    for given in (b"Hello", 5, {"role": "user", "content": "Hello"}, iter([])):
        with pytest.raises(ArchangelError) as e:
            am.check(given)
        assert e.value.code == "invalid_request"
    assert not server.came


def test_an_error_can_be_sent_to_another_process():
    """concurrent.futures and Celery do it with every error."""
    error = pickle.loads(pickle.dumps(ArchangelError("timeout", "No answer", 0, "chk_1", "known")))
    assert (error.code, error.status, error.id, error.field) == ("timeout", 0, "chk_1", "known")
    assert str(error) == ("No answer (timeout, chk_1)")


def report_of(call):
    """What a crash report with local variables says of its error."""
    try:
        call()
    except ArchangelError as error:
        return "".join(traceback.TracebackException.from_exception(error, capture_locals=True).format())


def test_a_crash_report_gets_no_value(server):
    """Sentry and rich take the variables of each frame. What only the SDK holds mustn't be among them."""
    known = {"values": {"EMAIL_1": "jane-canary@example.com"}, "state": ""}
    safe = ArchangelMichael(**settings(server)).check("Hi", known=known)
    slow = asyncio.run(AsyncArchangelMichael(**settings(server)).check("Hi", known=known))
    server.broken = True
    for call in (lambda: safe.check("More"), lambda: asyncio.run(slow.check("More"))):
        report = report_of(call)
        assert "http_error" in report
        assert "canary" not in report and "_service.py" not in report
        assert "More" not in report.split("_error.py")[1]  # the one frame of ours that is left


def test_the_time_counts_while_no_thread_is_free(monkeypatch):
    """150 people and 64 threads: the last one waited three times as long as we say."""
    monkeypatch.setattr(_safe, "LIMIT", 2.0)
    with socket.create_server(("127.0.0.1", 0), backlog=512) as silent:
        am = AsyncArchangelMichael("k", url=f"http://127.0.0.1:{silent.getsockname()[1]}")

        async def one():
            began = time.monotonic()
            with pytest.raises(ArchangelError) as e:
                await am.check("Hi")
            return e.value.code, time.monotonic() - began

        async def everybody():
            return await asyncio.gather(*(one() for _ in range(150)))

        for code, took in asyncio.run(everybody()):
            assert code == "timeout" and took < 5


def test_a_long_queue_in_one_chat_holds_up_nobody_else(server):
    """Whoever waited for their turn in a chat held one of the 64 threads: another guest waited for 37 seconds."""
    server.takes = 0.05

    async def main():
        am = AsyncArchangelMichael(**settings(server))
        greedy = await am.check("Hi", known={"values": {}, "state": ""})
        queue = [asyncio.create_task(greedy.check(f"{n}")) for n in range(150)]
        await asyncio.sleep(0.1)
        began = time.monotonic()
        await am.check("And me?")
        took = time.monotonic() - began
        assert [safe.text for safe in await asyncio.gather(*queue)] == [f"{n}" for n in range(150)]
        return took

    assert asyncio.run(main()) < 3
