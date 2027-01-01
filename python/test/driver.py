"""Does with the SDK what cases/run.mjs says, line by line (cases/README.md). --async: for asyncio."""

import asyncio
import inspect
import json
import sys
import threading
import time
import traceback

from archangelmichael import ArchangelError, ArchangelMichael, AsyncArchangelMichael, _memory

ASYNC = "--async" in sys.argv
held = {}
later = 0.0
_memory.now = lambda: time.time() + later


def printed(x):
    return "\n".join([repr(x), str(x), f"{x}"])


def told(e):
    if not isinstance(e, ArchangelError):
        return {"other": True, "printed": "".join(traceback.format_exception(e))}
    tied = [repr(x) for x in (e.__cause__, e.__context__) if x]
    everything = [printed(e), repr(vars(e)), *traceback.format_exception(e), *tied]
    return {
        "code": e.code,
        "status": e.status,
        "id": e.id,
        "field": e.field,
        "message": str(e),
        "printed": "\n".join(everything),
    }


def or_error(read):
    try:
        return read()
    except ArchangelError as e:
        return {"error": told(e)}


def look(safe):
    return {
        "ok": safe.ok,
        "text": or_error(lambda: safe.text),
        "messages": or_error(lambda: safe.messages),
        "found": safe.found,
        "attack": safe.attack,
        "known": safe.known,
        "printed": printed(safe) + repr(vars(safe)["_chat"]),
    }


async def wait_for(x):
    return await x if inspect.isawaitable(x) else x


async def check(o):
    given = o["messages"] if "messages" in o else o["text"]
    more = {"known": o["known"]} if "known" in o else {}
    on = held[o["on"]]
    safe = await on.check(given, **more) if ASYNC else on.check(given, **more)
    held[o["as"]] = safe
    return look(safe)


def choices(o):
    return {name: True for name in ("secrets", "links", "leave_names") if o.get(name)}


async def stream(o, pieces):
    options = choices(o)
    if not ASYNC:
        for piece in held[o["on"]].restore_stream(pieces, **options):
            yield piece
        return

    async def each():
        for piece in pieces:
            yield piece

    async for piece in held[o["on"]].restore_stream(each(), **options):
        yield piece


async def restore_stream(o):
    read = 0

    def count():
        nonlocal read
        for piece in o["pieces"]:
            read += 1
            yield piece

    return [[read, piece] async for piece in stream(o, count())]


async def restore_cuts(o):
    """As one piece for each letter, and cut at every place into two and into three."""
    text = o["text"]
    n = len(text)
    ways = [list(text)] + [[text[:i], text[i:]] for i in range(1, n)]
    ways += [[text[:i], text[i:j], text[j:]] for i in range(1, n) for j in range(i + 1, n)]
    results = {"".join([piece async for piece in stream(o, pieces)]) for pieces in ways}
    return {"results": list(results), "cuts": len(ways)}


async def fill(o):
    for i in range(o["chats"]):
        await wait_for(held[o["on"]].check(f"{i} {'x' * o['letters']}"))


def spoil(o):
    safe = held[o["on"]]
    safe.messages[0]["content"] = "spoilt"
    safe.messages.append({"role": "assistant", "content": "spoilt"})
    for f in safe.found:
        f["names"][0] = f["text"] = "spoilt"
    safe.found.append({"names": ["spoilt"]})
    safe.known["values"]["EMAIL_1"] = "spoilt"


def begin(o):
    global later
    held.clear()
    later = 0.0


def clock(o):
    global later
    later += o["seconds"]


def client(o):
    made = AsyncArchangelMichael if ASYNC else ArchangelMichael
    more = {"url": o["url"]} if "url" in o else {}
    held[o["as"]] = made(o.get("key"), **more)


orders = {
    "begin": begin,
    "client": client,
    "check": check,
    "look": lambda o: look(held[o["on"]]),
    "restore": lambda o: held[o["on"]].restore(o["text"], **choices(o)),
    "restore_stream": restore_stream,
    "restore_cuts": restore_cuts,
    "restore_tool": lambda o: held[o["on"]].restore_tool(o["text"], **choices(o)),
    "clock": clock,
    "fill": fill,
    "spoil": spoil,
}


async def obey(line):
    o = json.loads(line)
    if o["do"] not in orders:
        reply = {"unknown": True}
    else:
        try:
            got = await wait_for(orders[o["do"]](o))
            reply = {"got": {} if got is None else got}
        except Exception as e:
            reply = {"error": told(e)}
    sys.stdout.write(json.dumps({"nr": o["nr"], **reply}) + "\n")
    sys.stdout.flush()


async def main():
    loop = asyncio.get_running_loop()
    under_way = set()
    while line := await loop.run_in_executor(None, sys.stdin.readline):
        under_way.add(asyncio.create_task(obey(line)))


if ASYNC:
    asyncio.run(main())
else:
    # Each order in a thread of its own, as a web server does it.
    for line in sys.stdin:
        threading.Thread(target=lambda line=line: asyncio.run(obey(line)), daemon=True).start()
