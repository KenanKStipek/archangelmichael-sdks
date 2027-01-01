# Archangel Michael for PHP

Check a text before you send it to an AI. Secrets and personal data become names such as `EMAIL_1`, attacks in pages and files are cut out, and the real values go back into what the AI answers.

```sh
composer config repositories.archangelmichael vcs https://github.com/KenanKStipek/archangelmichael-sdks &&
  composer require archangelmichael/archangelmichael:0.1.0
export ARCHANGEL_API_KEY=…   # from the console; am_test_… keys cost nothing
```

For your server, with PHP 8.2 or later and its curl. It needs no other package, and no `mbstring`. **Not on Packagist.** A package of this name there isn't ours, so keep the first line. In a new folder, `composer init` comes before it. In a library, don't require it: the app has to name the address itself. The key can stand in `$_ENV` too, where a `.env` file puts it.

**Early access:** accounts are by invitation for now; ask for one at [archangelmichael.app](https://archangelmichael.app). **Not found** are people's names and passwords that are plain words: your AI gets them as they are ([the whole list](https://archangelmichael.app/docs/#found)).

## The first check

```php
require 'vendor/autoload.php';

$am = new ArchangelMichael\Client(); // reads ARCHANGEL_API_KEY

$safe = $am->check('Write to jane@example.com: her bread is ready.');
// Your AI reads: Write to EMAIL_1: her bread is ready.
$answer = ask($safe->messages());
echo $safe->restore($answer), "\n";
```

`ask` is your own call of your AI. `messages()` is a list of arrays, as OpenAI and Anthropic take them. OpenAI takes `$safe->messages()` as they are; Anthropic takes your instructions apart from them, as `system`.

`$safe->ok` is `false` if your guardrails refuse the text. `messages()` and `text()` then throw, so a refused text can't slip through. `$safe->found` says what was found, `$safe->attack` whether something looks like an attack.

## A chat

PHP forgets everything after each request. So keep two things in the session: what your AI has seen, and `known()`, the value behind each name. Then check only what is new, so nothing is checked or counted twice.

```php
use ArchangelMichael\Client;

// $chat is $_SESSION['chat']. What didn't work isn't added to it.
function turn(Client $am, ?array &$chat, string $typed, ?string $page = null): string
{
    $added = [['role' => 'user', 'content' => $typed]];
    if ($page !== null) {
        array_unshift($added, ['role' => 'document', 'content' => $page]);
    }
    $seen = $chat['seen'] ?? []; // what your AI gets: names, no values
    if ($seen === []) {
        $rules = ['role' => 'system', 'content' => 'You help in a bakery.'];
        array_unshift($added, $rules);
    }
    // Only what is new, with what the chat knows already.
    $safe = $am->check($added, known: $chat['known'] ?? null);
    if (!$safe->ok) {
        return "I can't work with this message. Please put it another way.";
    }
    $seen = [...$seen, ...$safe->messages()];
    $answer = ask($seen);
    $seen[] = ['role' => 'assistant', 'content' => $answer];
    $chat = ['known' => $safe->known(), 'seen' => $seen];
    return $safe->restore($answer);
}
```

- **Roles:** `user`, `assistant`, `system`, `developer`, `tool`, and `document` for anything to read: a page, an email, a file. Your AI gets a document as `user`, with a line that says what it is (as `tool`, if it has a `tool_call_id`).
- **What people see:** `$safe->restore($text)` works for each text in `seen`, also an old one.
- **In pieces:** `foreach ($safe->restoreStream($pieces) as $piece)`.
- **One chat, one `known()`.** It is a text, for a session or a database. The real values are in it, so never send it to a browser. PHP's sessions are files on your server, and the values stand in them. They let one request of a person wait for the other. With a database, save it only if it is still the one you read.

## A chat with tools

The same two things in the session. `$safe->check($next)` goes on in the same chat. A result belongs to one person's chat: never check two people's texts with the same one. `$safe->restoreTool($json, secrets: …)` puts the values into a tool's input, and a secret only if you say that this tool may have it.

```php
use ArchangelMichael\Client;
use ArchangelMichael\Safe;

const RULES = ['role' => 'system', 'content' => 'You help in a bakery.'];
const MAY_HAVE_SECRETS = ['log_in'];

// $chat is $_SESSION['chat']: `seen`, what your AI has seen, and `known`.
function turn(Client $am, ?array &$chat, string $typed): string
{
    $user = ['role' => 'user', 'content' => $typed];
    $safe = $am->check($chat ? [$user] : [RULES, $user], known: $chat['known'] ?? null);
    $seen = $chat['seen'] ?? [];
    while ($safe->ok) {
        $seen = [...$seen, ...$safe->messages()];
        $reply = $seen[] = askForReply($seen);
        if (empty($reply['tool_calls'])) {
            // Only now: all of it worked.
            $chat = ['seen' => $seen, 'known' => $safe->known()];
            return $safe->restore($reply['content']);
        }
        $results = [];
        foreach ($reply['tool_calls'] as $call) {
            $results[] = useTool($call, $safe);
        }
        $safe = $safe->check($results); // only what is new, all of one step at once
    }
    return "I can't work with this message. Please put it another way.";
}

function useTool(array $call, Safe $safe): array
{
    ['name' => $name, 'arguments' => $json] = $call['function'];
    $role = 'tool';
    try {
        $secrets = in_array($name, MAY_HAVE_SECRETS, true);
        $input = json_decode($safe->restoreTool($json, secrets: $secrets), true);
        $content = run($name, $input);
        // What a stranger wrote is a document. The rest is what your tool says.
        $role = $name === 'read_page' ? 'document' : 'tool';
    } catch (Exception $e) {
        $content = "Not done. {$e->getMessage()}";
    }
    return ['role' => $role, 'content' => $content, 'tool_call_id' => $call['id']];
}
```

- **A secret goes only into a tool that you name for it,** with `secrets: true`. Otherwise `restoreTool` throws, and once something in the chat looked like an attack, it does so for every tool. `leaveNames: true` gives you the input with the secret's name in it. Personal data goes into every tool.
- `restore` leaves the names of secrets that came from somewhere other than your user, such as a key in your instructions (a user who types it later doesn't change that). `secrets: true` puts them in too.
- **Don't load pictures from an answer.** Names in web addresses stay names, unless the value stood in one and is no secret (behind a `[`, a `,` or a `(` in that address the name can stay all the same). But that only makes it harder to carry a value away. `$safe->restore($answer, links: true)` puts them in too.
- **An answer in JSON:** take it whole, `$safe->restore($json)`, with nothing around it but a code fence. The values are written as JSON. Safer: read the JSON first, then `restore` each text in it. `restoreStream` doesn't do that.
- **What is put in was written by somebody else.** Pass it on as a parameter, never as part of a command, and escape it when you show it.
- **A page or a tool's output that brings too much is withheld:** your AI reads `[withheld by Archangel Michael]` instead, `ok` stays `true`, and `found` says `message.too_much`.
- **Put nothing into the instructions that can be guessed,** such as a PIN: whoever types all of them sees which one comes back as a name.
- **Give your AI a tool's output without colors** (`NO_COLOR=1`), or most of it is cut.
- **An HTML comment in a `tool` message counts as hidden text,** and from then on no secret goes into a tool. Send a page as `document`, where comments are only cut.
- A message's `name`, `tool_call_id` and `id` go to your AI as they are. They aren't checked.

## When it fails

Everything but a finished check throws an `ArchangelMichael\ArchangelException`, and nothing comes back that you could send. It has a `getCode()`, which is a word, a `status` (0: no answer), the `id` of the check and a `field`, and never your text. `field` is the place that it's about, such as `messages[3].content`, numbered as in the list that you gave to this check. It's empty if there is none. A call takes at most 10 seconds and is tried once more by itself where that can help.

| `getCode()` | What to do |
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

We don't keep your texts or the values in them, and neither does the SDK: what a chat needs is in your session. It writes nothing to a disk or a log. A crash report that takes the arguments of calls takes your texts too, from your own functions: switch that off.

Apache-2.0. Examples that run: [`examples/`](examples).
