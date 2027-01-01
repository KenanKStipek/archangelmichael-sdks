# Archangel Michael for Java and Kotlin

Check a text before you send it to an AI. Secrets and personal data become names such as `EMAIL_1`, attacks in pages and files are cut out, and the real values go back into what the AI answers.

```sh
curl -fLO https://github.com/KenanKStipek/archangelmichael-sdks/releases/download/v0.1.0/archangelmichael-0.1.0.jar
export ARCHANGEL_API_KEY=…   # from the console; am_test_… keys cost nothing
```

For your server, with Java 11 or later. It needs no other package. To check the file: `curl -fsSL https://github.com/KenanKStipek/archangelmichael-sdks/releases/download/v0.1.0/SHA256SUMS | sha256sum --check --ignore-missing`. On a Mac, use `shasum -a 256` instead of `sha256sum`. Put the JAR on your class path; in Gradle, with the file in `libs/`: `implementation(files("libs/archangelmichael-0.1.0.jar"))`. **Not on Maven Central.** A package of this name there isn't ours. One client is enough for the whole program: any number of threads can use it, virtual ones too.

**Early access:** accounts are by invitation for now; ask for one at [archangelmichael.app](https://archangelmichael.app). **Not found** are people's names and passwords that are plain words: your AI gets them as they are ([the whole list](https://archangelmichael.app/docs/#found)).

## The first check

```java
import app.archangelmichael.ArchangelMichael;

class First {
    public static void main(String[] args) {
        var am = new ArchangelMichael(); // reads ARCHANGEL_API_KEY

        var safe = am.check("Write to jane@example.com: her bread is ready.");
        // Your AI reads: Write to EMAIL_1: her bread is ready.
        var answer = Ai.ask(safe.messages());
        System.out.println(safe.restore(answer));
    }
}
```

`Ai.ask` is your own call of your AI. `messages()` is a list of `Message`, with its `role()`, its `content()` and, for a tool's result, its `toolCallId()`. Anthropic takes your instructions apart from the rest, as `system`. Kotlin reads the same, without the class: [`First.kt`](examples/First.kt).

OpenAI wants `role`, `content` and `tool_call_id`, spelled like that. Gson would write `toolCallId`, and Jackson can't read a `Message`, so write the three yourself (`quoted` makes a string of JSON):

```java
var id = m.toolCallId();
return "{\"role\":" + quoted(m.role()) + ",\"content\":" + quoted(m.content())
        + (id == null ? "" : ",\"tool_call_id\":" + quoted(id)) + "}";
```

`safe.ok()` is `false` if your guardrails refuse the text. Reading `safe.messages()` or `safe.text()` then throws, so a refused text can't slip through. `safe.found()` says what was found, `safe.attack()` whether something looks like an attack.

## A chat

Keep what people see and check all of it on each turn. Only what is new goes to us; once an hour all of it, so that new guardrails reach old messages too.

```java
// Each chat has a list of its own. What didn't work isn't added to it.
static String turn(List<Message> chat, String typed, String page) {
    var all = new ArrayList<>(chat);
    if (page != null) all.add(new Message("document", page));
    all.add(new Message("user", typed));
    // All of it, each time: only what is new goes to us.
    var safe = am.check(all);
    if (!safe.ok())
        return "I can't work with this message. Please put it another way.";
    var answer = safe.restore(Ai.ask(safe.messages()));
    chat.addAll(all.subList(chat.size(), all.size()));
    chat.add(new Message("assistant", answer));
    return answer;
}
```

- **Roles:** `user`, `assistant`, `system`, `developer`, `tool`, and `document` for anything to read: a page, an email, a file. Your AI gets a document as `user`, with a line that says what it is (as `tool`, if it has a `toolCallId`).
- **In pieces:** `safe.restoreStream(pieces)`, from a `Stream<String>` to another. Close it, and the AI's is closed too.
- **Don't cut off the beginning of the list:** then all of it goes again, on each turn. To keep less, use `known`.
- **Chats in a database:** store `safe.known()`, a text, with the chat and give it back with only the new messages: `am.check(added, known)`. Save it only if it is still the one you read. The real values are in it, so never send it to a browser. One chat, one `known`. Here nothing goes to us twice, not even after an hour.

## A chat with tools

Keep two things with each chat, in your database too: `seen`, what your AI has seen, and `known`. `safe.check(next)` goes on in the same chat. A result belongs to one person's chat: never check two people's texts with the same one. `safe.restoreTool(json)` puts the values into a tool's input, and a secret only if the program says that this tool may have it.

```java
static final Message RULES = new Message("system", "You help in a bakery.");
static final Set<String> MAY_HAVE_SECRETS = Set.of("log_in");

// Keep both with each chat, in your database too. known has the real values in it.
static class Chat {
    List<Object> seen = List.of(); // what your AI has seen: names, no values
    String known;
}

static String turn(Chat chat, String typed) {
    var user = new Message("user", typed);
    var added = chat.known == null ? List.of(RULES, user) : List.of(user);
    var safe = am.check(added, chat.known);
    var seen = new ArrayList<>(chat.seen);
    while (safe.ok()) {
        seen.addAll(safe.messages());
        var reply = Ai.askForReply(seen);
        seen.add(reply);
        if (reply.calls.isEmpty()) {
            // Only now: all of it worked.
            chat.seen = seen;
            chat.known = safe.known();
            return safe.restore(reply.content);
        }
        var results = new ArrayList<Message>();
        for (var call : reply.calls)
            results.add(use(call, safe).withToolCallId(call.id));
        // Only what is new, all of one step at once.
        safe = safe.check(results);
    }
    return "I can't work with this message. Please put it another way.";
}

static Message use(Ai.Call call, Safe safe) {
    try {
        var input = MAY_HAVE_SECRETS.contains(call.name)
                ? safe.restoreTool(call.input, Also.SECRETS)
                : safe.restoreTool(call.input);
        var content = run(call.name, input);
        // What a stranger wrote is a document. The rest is what your tool says.
        var role = call.name.equals("read_page") ? "document" : "tool";
        return new Message(role, content);
    } catch (ArchangelException error) {
        return new Message("tool", "Not done. " + error.getMessage());
    }
}
```

- **A secret goes only into a tool that you name for it,** with `Also.SECRETS`. Otherwise `restoreTool` throws, and once something in the chat looked like an attack, it does so for every tool. `restoreToolLeavingNames` gives you the input with the secret's name in it. Personal data goes into every tool.
- `restore` leaves the names of secrets that came from somewhere other than your user, such as a key in your instructions (a user who types it later doesn't change that). `restore(answer, Also.SECRETS)` puts them in too.
- **Don't load pictures from an answer.** Names in web addresses stay names, unless the value stood in one and is no secret (behind a `[`, a `,` or a `(` in that address the name can stay all the same). But that only makes it harder to carry a value away. `restore(answer, Also.LINKS)` puts them in too.
- **An answer in JSON:** take it whole, `safe.restore(json)`, with nothing around it but a code fence. The values are written as JSON. Safer: read the JSON first, then `restore` each text in it. `restoreStream` doesn't do that.
- **What is put in was written by somebody else.** Pass it on as a parameter, never as part of a command, and escape it when you show it.
- **A page or a tool's output that brings too much is withheld:** your AI reads `[withheld by Archangel Michael]` instead, `ok` stays `true`, and `found` says `message.too_much`.
- **Put nothing into the instructions that can be guessed,** such as a PIN: whoever types all of them sees which one comes back as a name.
- **Give your AI a tool's output without colors** (`NO_COLOR=1`), or most of it is cut.
- **An HTML comment in a `tool` message counts as hidden text,** and from then on no secret goes into a tool. Send a page as `document`, where comments are only cut.
- A message's `name`, `toolCallId` and `id` go to your AI as they are. They aren't checked.

## When it fails

Everything but a finished check throws an `ArchangelException`, and nothing comes back that you could send. It has a `code()`, a `status()` (0: no answer), the `id()` of the check and a `field()`, and never your text. `field()` is the place that it's about, such as `messages[3].content`, numbered as in the list that you gave to this check. It's empty if there is none. A call takes at most 10 seconds and is tried once more by itself where that can help.

| `code()` | What to do |
|---|---|
| `refused` | The text may not be sent. Look at `ok()` first |
| `rate_limited`, `not_ready`, `timeout`, `no_connection` | Try again later |
| `sdk_outdated` | This version of the SDK has a mistake: install the newest |
| `unauthorized`, `scope_missing`, `plan_required`, `hosted_paused` | Look at your key and plan in the console |
| `body_too_large`, `too_many_messages` | Too much at once: cut the long text into several messages, at empty lines, never within a line, and check them in one list |
| `text_too_long` | More than a key for testing may check at once, 20,000 characters: take a live key |
| `known_too_large` | Leave the message that `field()` names out of the chat, or send less of it |
| `invalid_request`, `no_key` | Your program's own mistake: `field()` says where, the sentence what is missing |
| `secret_in_tool`, `not_json` | Tell your AI that the tool didn't run, and why |
| `interrupted` | Somebody interrupted the thread. It still is |

## What we keep

We don't keep your texts or the values in them. The SDK remembers your last 1,000 chats, at most 32 MB, in your program's memory alone. It writes nothing to a disk or a log.

Apache-2.0. Examples that run: [`examples/`](examples).
