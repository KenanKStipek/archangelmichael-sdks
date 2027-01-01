"""Your AI goes here. This one is anything that speaks OpenAI's format, at AI_URL."""

import json
import os
import urllib.request


def _send(body):
    data = json.dumps({"model": "made-up", **body}).encode()
    headers = {"Content-Type": "application/json"}
    return urllib.request.urlopen(
        urllib.request.Request(f"{os.environ['AI_URL']}/v1/chat/completions", data, headers), timeout=60
    )


def ask_for_reply(messages):
    with _send({"messages": messages}) as response:
        return json.load(response)["choices"][0]["message"]


def ask(messages):
    return ask_for_reply(messages)["content"]


def ask_in_pieces(messages):
    """The answer in pieces, as the AI writes them."""
    with _send({"messages": messages, "stream": True}) as response:
        for line in response:
            if line.startswith(b"data: {"):
                yield json.loads(line[6:])["choices"][0]["delta"].get("content") or ""
