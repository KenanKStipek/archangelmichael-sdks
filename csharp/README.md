# Archangel Michael for C#

Check a text before you send it to an AI. Secrets and personal data become names such as `EMAIL_1`, attacks in pages and files are cut out, and the real values go back into what the AI answers.

```sh
curl -fL --create-dirs -o libs/ArchangelMichael.dll https://github.com/KenanKStipek/archangelmichael-sdks/releases/download/v0.1.0/ArchangelMichael.dll
# in your .csproj, inside an <ItemGroup>: <Reference Include="libs/ArchangelMichael.dll" />
export ARCHANGEL_API_KEY=…   # from the console; am_test_… keys cost nothing
```

For your server, with .NET 8 or later. It needs no other package. Keep `libs/` in your repository: then the build server has it too. To check the file: `curl -fsSL https://github.com/KenanKStipek/archangelmichael-sdks/releases/download/v0.1.0/SHA256SUMS | (cd libs && sha256sum --check --ignore-missing)`. On a Mac, use `shasum -a 256` instead of `sha256sum`. **Not on NuGet.** A package of this name there isn't ours. One client is enough for the whole program: any number of threads can use it.

**Early access:** accounts are by invitation for now; ask for one at [archangelmichael.app](https://archangelmichael.app). **Not found** are people's names and passwords that are plain words: your AI gets them as they are ([the whole list](https://archangelmichael.app/docs/#found)).

## The first check

```csharp
using ArchangelMichael;

var am = new ArchangelClient(); // reads ARCHANGEL_API_KEY

var safe = await am.CheckAsync("Write to jane@example.com: her bread is ready.");
// Your AI reads: Write to EMAIL_1: her bread is ready.
var answer = await Ai.AskAsync(safe.Messages);
Console.WriteLine(safe.Restore(answer));
```

`Ai.AskAsync` is your own call of your AI. `Messages` is a list of `Message`, which `System.Text.Json` writes as OpenAI takes it; Anthropic takes your instructions apart from the rest, as `system`.

`safe.Ok` is `false` if your guardrails refuse the text. Reading `safe.Messages` or `safe.Text` then throws, so a refused text can't slip through. `safe.Found` says what was found, `safe.Attack` whether something looks like an attack.

## A chat

Keep what people see and check all of it on each turn. Only what is new goes to us; once an hour all of it, so that new guardrails reach old messages too.

```csharp
// Each chat has a list of its own. What didn't work isn't added to it.
async Task<string> TurnAsync(List<Message> chat, string typed, string? page = null)
{
    List<Message> added = [new("user", typed)];
    if (page is not null) added.Insert(0, new("document", page));
    // All of it, each time: only what is new goes to us.
    var safe = await am.CheckAsync([.. chat, .. added]);
    if (!safe.Ok) return "I can't work with this message. Please put it another way.";
    var answer = safe.Restore(await Ai.AskAsync(safe.Messages));
    chat.AddRange([.. added, new("assistant", answer)]);
    return answer;
}
```

- **Roles:** `user`, `assistant`, `system`, `developer`, `tool`, and `document` for anything to read: a page, an email, a file. Your AI gets a document as `user`, with a line that says what it is (as `tool`, if it has a `tool_call_id`).
- **In pieces:** `await foreach (var piece in safe.RestoreStreamAsync(pieces))`.
- **Don't cut off the beginning of the list:** then all of it goes again, on each turn. To keep less, use `known`.
- **Chats in a database:** store `safe.GetKnown()`, a text, with the chat and give it back with only the new messages: `am.CheckAsync(added, known)`. Save it only if it is still the one you read. The real values are in it, so never send it to a browser. One chat, one `known`. Here nothing goes to us twice, not even after an hour.

## A chat with tools

Keep two things with each chat, in your database too: `Seen`, what your AI has seen, and `Known`. `safe.CheckAsync(next)` goes on in the same chat. A result belongs to one person's chat: never check two people's texts with the same one. `safe.RestoreTool(json, secrets)` puts the values into a tool's input, and a secret only if the program says that this tool may have it.

```csharp
// Keep both with each chat, in your database too. Known has the real values in it.
class Chat
{
    // What your AI has seen: names, no values.
    public List<object> Seen { get; set; } = [];
    public string? Known { get; set; }
}
```

```csharp
var rules = new Message("system", "You help in a bakery.");
string[] mayHaveSecrets = ["log_in"];

async Task<string> TurnAsync(Chat chat, string typed)
{
    var user = new Message("user", typed);
    Message[] added = chat.Known is null ? [rules, user] : [user];
    var safe = await am.CheckAsync(added, chat.Known);
    var seen = new List<object>(chat.Seen);
    while (safe.Ok)
    {
        seen.AddRange(safe.Messages);
        var reply = await Ai.AskForReplyAsync(seen);
        seen.Add(reply);
        if (reply["tool_calls"] is not JsonArray calls)
        {
            // Only now: all of it worked.
            (chat.Seen, chat.Known) = (seen, safe.GetKnown());
            return safe.Restore((string?)reply["content"] ?? "");
        }
        var results = new List<Message>();
        foreach (var call in calls)
        {
            var result = await UseAsync(call!["function"]!, safe);
            results.Add(result with { ToolCallId = (string?)call["id"] });
        }
        // Only what is new, all of one step at once.
        safe = await safe.CheckAsync(results);
    }
    return "I can't work with this message. Please put it another way.";
}

async Task<Message> UseAsync(JsonNode tool, Safe safe)
{
    try
    {
        var name = (string)tool["name"]!;
        var secrets = mayHaveSecrets.Contains(name);
        var json = safe.RestoreTool((string)tool["arguments"]!, secrets);
        var input = JsonSerializer.Deserialize<Dictionary<string, string>>(json)!;
        var content = await RunAsync(name, input);
        // What a stranger wrote is a document. The rest is what your tool says.
        return new(name == "read_page" ? "document" : "tool", content);
    }
    catch (Exception error)
    {
        return new("tool", $"Not done. {error.Message}");
    }
}
```

- **A secret goes only into a tool that you name for it,** with `secrets: true`. Otherwise `RestoreTool` throws, and once something in the chat looked like an attack, it does so for every tool. `leaveNames: true` gives you the input with the secret's name in it. Personal data goes into every tool.
- `Restore` leaves the names of secrets that came from somewhere other than your user, such as a key in your instructions (a user who types it later doesn't change that). `secrets: true` puts them in too.
- **Don't load pictures from an answer.** Names in web addresses stay names, unless the value stood in one and is no secret (behind a `[`, a `,` or a `(` in that address the name can stay all the same). But that only makes it harder to carry a value away. `links: true` puts them in too.
- **An answer in JSON:** take it whole, `safe.Restore(json)`, with nothing around it but a code fence. The values are written as JSON. Safer: read the JSON first, then `Restore` each text in it. `RestoreStreamAsync` doesn't do that.
- **What is put in was written by somebody else.** Pass it on as a parameter, never as part of a command, and escape it when you show it.
- **A page or a tool's output that brings too much is withheld:** your AI reads `[withheld by Archangel Michael]` instead, `ok` stays `true`, and `found` says `message.too_much`.
- **Put nothing into the instructions that can be guessed,** such as a PIN: whoever types all of them sees which one comes back as a name.
- **Give your AI a tool's output without colors** (`NO_COLOR=1`), or most of it is cut.
- **An HTML comment in a `tool` message counts as hidden text,** and from then on no secret goes into a tool. Send a page as `document`, where comments are only cut.
- A message's `Name`, `ToolCallId` and `Id` go to your AI as they are. They aren't checked.

## When it fails

Everything but a finished check throws an `ArchangelException`, and nothing comes back that you could send. It has a `Code`, a `Status` (0: no answer), the `Id` of the check and a `Field`, and never your text. `Field` is the place that it's about, such as `messages[3].content`, numbered as in the list that you gave to this check. It's empty if there is none. A call takes at most 10 seconds and is tried once more by itself where that can help. Only a `CancellationToken` of yours ends it with .NET's own `OperationCanceledException`.

| `Code` | What to do |
|---|---|
| `refused` | The text may not be sent. Look at `Ok` first |
| `rate_limited`, `not_ready`, `timeout`, `no_connection` | Try again later |
| `sdk_outdated` | This version of the SDK has a mistake: install the newest |
| `unauthorized`, `scope_missing`, `plan_required`, `hosted_paused` | Look at your key and plan in the console |
| `body_too_large`, `too_many_messages` | Too much at once: cut the long text into several messages, at empty lines, never within a line, and check them in one list |
| `text_too_long` | More than a key for testing may check at once, 20,000 characters: take a live key |
| `known_too_large` | Leave the message that `Field` names out of the chat, or send less of it |
| `invalid_request`, `no_key` | Your program's own mistake: `Field` says where, the sentence what is missing |
| `secret_in_tool`, `not_json` | Tell your AI that the tool didn't run, and why |

## What we keep

We don't keep your texts or the values in them. The SDK remembers your last 1,000 chats, at most 32 MB, in your program's memory alone. It writes nothing to a disk or a log.

Apache-2.0. Examples that run: [`examples/`](examples).
