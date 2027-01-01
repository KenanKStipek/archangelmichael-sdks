# Archangel Michael for Python

Check a text before you send it to an AI. Secrets and personal data become names such as `EMAIL_1`, attacks in pages and files are cut out, and the real values go back into what the AI answers.

```sh
pip install https://github.com/KenanKStipek/archangelmichael-sdks/releases/download/v0.1.0/archangelmichael-0.1.0-py3-none-any.whl
export ARCHANGEL_API_KEY=…   # from the console; am_test_… keys cost nothing
```

For your server, with Python 3.11 or later. It needs no other package. Poetry takes the same address, and so does a line in `requirements.txt`. uv needs `--raw`, or pip would ask PyPI for the name: `uv add --raw "archangelmichael @ https://github.com/KenanKStipek/archangelmichael-sdks/releases/download/v0.1.0/archangelmichael-0.1.0-py3-none-any.whl"`. **Not on PyPI.** A package of this name there isn't ours. For asyncio, take `AsyncArchangelMichael`: the same methods, with `await`.

**Early access:** accounts are by invitation for now; ask for one at [archangelmichael.app](https://archangelmichael.app). **Not found** are people's names and passwords that are plain words: your AI gets them as they are ([the whole list](https://archangelmichael.app/docs/#found)).

## The first check

```python
from archangelmichael import ArchangelMichael

am = ArchangelMichael()  # reads ARCHANGEL_API_KEY

safe = am.check("Write to jane@example.com: her bread is ready.")
# Your AI reads: Write to EMAIL_1: her bread is ready.
answer = ask(safe.messages)
print(safe.restore(answer))
```

`ask` is your own call of your AI. `messages` is a list of dicts, as OpenAI and Anthropic take them. OpenAI takes `safe.messages` as they are; Anthropic takes your instructions apart from them, as `system`.

`safe.ok` is `False` if your guardrails refuse the text. Reading `safe.messages` or `safe.text` then raises an error, so a refused text can't slip through. `safe.found` says what was found, `safe.attack` whether something looks like an attack.

## A chat

Keep what people see and check all of it on each turn. Only what is new goes to us; once an hour all of it, so that new guardrails reach old messages too.

```python
# Each chat has a list of its own. What didn't work isn't added to it.
def turn(chat, typed, page=None):
    added = [{"role": "user", "content": typed}]
    if page:
        added.insert(0, {"role": "document", "content": page})
    # All of it, each time: only what is new goes to us.
    safe = am.check(chat + added)
    if not safe.ok:
        return "I can't work with this message. Please put it another way."
    answer = safe.restore(ask(safe.messages))
    chat.extend([*added, {"role": "assistant", "content": answer}])
    return answer
```

- **Roles:** `user`, `assistant`, `system`, `developer`, `tool`, and `document` for anything to read: a page, an email, a file. Your AI gets a document as `user`, with a line that says what it is (as `tool`, if it has a `tool_call_id`).
- **In pieces:** `for piece in safe.restore_stream(pieces)`.
- **Don't cut off the beginning of the list:** then all of it goes again, on each turn. To keep less, use `known`.
- **Chats in a database:** store `safe.known` with the chat and give it back with only the new messages: `am.check(added, known=known)`. Save it only if it is still the one you read. The real values are in it, so never send it to a browser. One chat, one `known`. Here nothing goes to us twice, not even after an hour.

## A chat with tools

Keep two things with each chat, in your database too: `seen`, what your AI has seen, and `known`. `safe.check(next)` goes on in the same chat. A result belongs to one person's chat: never check two people's texts with the same one. `safe.restore_tool(json, secrets=...)` puts the values into a tool's input, and a secret only if the program says that this tool may have it.

```python
RULES = {"role": "system", "content": "You help in a bakery."}
MAY_HAVE_SECRETS = ["log_in"]


# Each chat keeps two things, in your database too. seen: what your AI has seen,
# names and no values. known: the real values are in it.
def new_chat():
    return {"seen": [], "known": None}


def turn(chat, typed):
    user = {"role": "user", "content": typed}
    safe = am.check([user] if chat["known"] else [RULES, user], known=chat["known"])
    seen = list(chat["seen"])
    while safe.ok:
        seen += safe.messages
        reply = ask_for_reply(seen)
        seen.append(reply)
        if not reply.get("tool_calls"):
            chat.update(seen=seen, known=safe.known)  # only now: all of it worked
            return safe.restore(reply["content"] or "")
        results = [use(call, safe) for call in reply["tool_calls"]]
        safe = safe.check(results)  # only what is new, all of one step at once
    return "I can't work with this message. Please put it another way."


def use(call, safe):
    tool = call["function"]
    role = "tool"
    try:
        secrets = tool["name"] in MAY_HAVE_SECRETS
        input = safe.restore_tool(tool["arguments"], secrets=secrets)
        content = run(tool["name"], json.loads(input))
        # What a stranger wrote is a document. The rest is what your tool says.
        role = "document" if tool["name"] == "read_page" else "tool"
    except Exception as error:
        content = f"Not done. {error}"
    return {"role": role, "content": content, "tool_call_id": call["id"]}
```

- **A secret goes only into a tool that you name for it,** with `secrets=True`. Otherwise `restore_tool` raises an error, and once something in the chat looked like an attack, it does so for every tool. `leave_names=True` gives you the input with the secret's name in it. Personal data goes into every tool.
- `restore` leaves the names of secrets that came from somewhere other than your user, such as a key in your instructions (a user who types it later doesn't change that). `secrets=True` puts them in too.
- **Don't load pictures from an answer.** Names in web addresses stay names, unless the value stood in one and is no secret (behind a `[`, a `,` or a `(` in that address the name can stay all the same). But that only makes it harder to carry a value away. `safe.restore(answer, links=True)` puts them in too.
- **An answer in JSON:** take it whole, `safe.restore(json)`, with nothing around it but a code fence. The values are written as JSON. Safer: read the JSON first, then `restore` each text in it. `restore_stream` doesn't do that.
- **What is put in was written by somebody else.** Pass it on as a parameter, never as part of a command, and escape it when you show it.
- **A page or a tool's output that brings too much is withheld:** your AI reads `[withheld by Archangel Michael]` instead, `ok` stays `true`, and `found` says `message.too_much`.
- **Put nothing into the instructions that can be guessed,** such as a PIN: whoever types all of them sees which one comes back as a name.
- **Give your AI a tool's output without colors** (`NO_COLOR=1`), or most of it is cut.
- **An HTML comment in a `tool` message counts as hidden text,** and from then on no secret goes into a tool. Send a page as `document`, where comments are only cut.
- A message's `name`, `tool_call_id` and `id` go to your AI as they are. They aren't checked.

## When it fails

Everything but a finished check raises an `ArchangelError`, and nothing comes back that you could send. It has a `code`, a `status` (0: no answer), the `id` of the check and a `field`, and never your text. `field` is the place that it's about, such as `messages[3].content`, numbered as in the list that you gave to this check. It's empty if there is none. A call takes at most 10 seconds and is tried once more by itself where that can help.

| `code` | What to do |
|---|---|
| `refused` | The text may not be sent. Look at `ok` first |
| `rate_limited`, `not_ready`, `timeout`, `no_connection` | Try again later |
| `sdk_outdated` | This version of the SDK has a mistake: install the newest |
| `unauthorized`, `scope_missing`, `plan_required`, `hosted_paused` | Look at your key and plan in the console |
| `body_too_large`, `too_many_messages` | Too much at once: cut the long text into several messages, at empty lines, never within a line, and check them in one list |
| `text_too_long` | More than a key for testing may check at once, 20,000 characters: take a live key |
| `known_too_large` | Leave the message that `field` names out of the chat, or send less of it |
| `invalid_request`, `no_key` | Your program's own mistake: `field` says where, the sentence what is missing |
| `secret_in_tool`, `not_json` | Tell your AI that the tool didn't run, and why |

## What we keep

We don't keep your texts or the values in them. The SDK remembers your last 1,000 chats, at most 32 MB, in your program's memory alone. It writes nothing to a disk or a log. A crash report that takes local variables takes your texts too: switch that off.

Apache-2.0. Examples that run: [`examples/`](examples).
