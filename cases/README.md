# The shared cases

What every SDK here must do, in files that any language can be run against. Where a rule can be read in two ways, the case decides, and its `why` says the reason.

```sh
node cases/run.mjs                         # every language that is installed here (Node 24)
node cases/run.mjs python --only=emoji     # one language, the cases with this in their name
.github/test.sh typescript                 # a language's own tests and formatting too, as the checks run them
```

| File | Holds |
|---|---|
| `restore.json` | a text, values → what comes out, whole and in pieces, in web addresses, and in an answer that is JSON |
| `tool.json` | the same for a tool's JSON |
| `talks.json` | whole conversations: what the program calls, what must go out, what comes back, what the program sees |
| `errors.json` | every status, every broken answer, what a client and a check refuse by themselves |
| `service.mjs` | the made-up service. It also looks at each request's headers, letters and order |
| `run.mjs` | the runner |
| `languages.json` | how each language's driver starts, and what the language can't do |

Each language has a driver: a program that reads one JSON object for each line from its input, does with its SDK what it says, and writes one for each to its output, with the same `nr`. It never hears which case is under way, so it can't leave one out. What a language can't do stands in `cannot` with its reason, and is counted and printed as missing:

| Word | Means | Who may lack it |
|---|---|---|
| `memory` | what was checked is remembered between two calls | PHP |
| `clock` | a test can move the memory's clock | PHP, since it has none |
| `at_once` | two calls at the same time | PHP |
| `keep_alive` | a connection is used again | nobody |
| `loose` | a message can have any field, of any type | Go, C#, Java, where the compiler refuses it. PHP and Ruby can't lack it |

## The orders

An answer is `{"nr", "got": …}`, or `{"nr", "error": {code, status, id, field, message, printed}}` for an error of the SDK's, or `{"nr", "error": {"other": true, "printed"}}` for any other. `printed` is everything that the language prints of it: as text, for debugging, with its cause and its stack. The runner looks for texts, values and the key in there.

| `do` | With | Does, and gives |
|---|---|---|
| `begin` | | forgets all objects, sets the clock right. The memory of the SDK stays: each case has a key of its own |
| `client` | `as`, `key`, `url` | makes a client and keeps it as `as`. What is missing or null isn't given to it, and the SDK looks into the environment |
| `check` | `on`, `as`, `text` or `messages`, `known` | calls `check` of a client or of a result, keeps the result, gives `look` |
| `look` | `on` | `{ok, text, messages, found, attack, known, printed}`; `text` and `messages` are `{"error": …}` where reading them fails |
| `restore` | `on`, `text`, `secrets`, `links` | the text |
| `restore_stream` | `on`, `pieces`, `secrets`, `links` | `[[pieces read so far, what came out], …]` |
| `restore_cuts` | `on`, `text`, `secrets`, `links` | the stream for one piece per character, then for every cut into two and into three: `{results: [each different result], cuts: how many}` |
| `restore_tool` | `on`, `text`, `secrets`, `leave_names` | the JSON |
| `clock` | `seconds` | moves the memory's clock forward |
| `fill` | `on`, `chats`, `letters` | checks so many texts, one after the other, each a chat of its own: the number from 0, a space, so many `x` |
| `people` | `count`, `again_ms` | nothing for the driver: the runner orders so many checks, and the service says each answer twice |
| `spoil` | `on` | changes what it can of the result's messages, found and known |

Characters are Unicode's (code points), also where a language counts something else.
