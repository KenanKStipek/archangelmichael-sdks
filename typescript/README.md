# Archangel Michael for TypeScript and JavaScript

Check a text before you send it to an AI. Secrets and personal data become names such as `EMAIL_1`, attacks in pages and files are cut out, and the real values go back into what the AI answers.

```sh
npm install https://github.com/KenanKStipek/archangelmichael-sdks/releases/download/v0.1.0/archangelmichael-0.1.0.tgz
export ARCHANGEL_API_KEY=…   # from the console; am_test_… keys cost nothing
```

For your server, with Node 22 or later. It needs no other package. pnpm, Bun and Yarn 1 take the same address; a newer Yarn wants `archangelmichael@` right before it. **Not on npm.** A package of this name there isn't ours.

**Early access:** accounts are by invitation for now; ask for one at [archangelmichael.app](https://archangelmichael.app). **Not found** are people's names and passwords that are plain words: your AI gets them as they are ([the whole list](https://archangelmichael.app/docs/#found)).

## The first check

```ts
import { ArchangelMichael } from 'archangelmichael';

const am = new ArchangelMichael(); // reads ARCHANGEL_API_KEY

const safe = await am.check('Write to jane@example.com: her bread is ready.');
// Your AI reads: Write to EMAIL_1: her bread is ready.
const answer = await ask(safe.messages);
console.log(safe.restore(answer));
```

`ask` is your own call of your AI. `messages` fits OpenAI's and Anthropic's types. OpenAI takes `safe.messages` as they are; Anthropic takes your instructions apart from them, as `system`.

`safe.ok` is `false` if your guardrails refuse the text. Reading `safe.messages` or `safe.text` then throws, so a refused text can't slip through. `safe.found` says what was found, `safe.attack` whether something looks like an attack.

## A chat

Keep what people see and check all of it on each turn. Only what is new goes to us; once an hour all of it, so that new guardrails reach old messages too.

```ts
// Each chat has a list of its own. What didn't work isn't added to it.
async function turn(chat: Message[], typed: string, page?: string) {
  const added: Message[] = [{ role: 'user', content: typed }];
  if (page) added.unshift({ role: 'document', content: page });
  // All of it, each time: only what is new goes to us.
  const safe = await am.check([...chat, ...added]);
  if (!safe.ok) return "I can't work with this message. Please put it another way.";
  const answer = safe.restore(await ask(safe.messages));
  chat.push(...added, { role: 'assistant', content: answer });
  return answer;
}
```

- **Roles:** `user`, `assistant`, `system`, `developer`, `tool`, and `document` for anything to read: a page, an email, a file. Your AI gets a document as `user`, with a line that says what it is (as `tool`, if it has a `tool_call_id`).
- **In pieces:** `for await (const piece of safe.restoreStream(pieces))`.
- **Types:** `Message`, `Safe`, `Known` and `Found` come from the package too.
- **Don't cut off the beginning of the list:** then all of it goes again, on each turn. To keep less, use `known`.
- **Chats in a database:** store `safe.known` with the chat and give it back with only the new messages: `am.check(added, { known })`. Save it only if it is still the one you read. The real values are in it, so never send it to a browser. One chat, one `known`. Here nothing goes to us twice, not even after an hour.

## A chat with tools

Keep two things with each chat, in your database too: `seen`, what your AI has seen, and `known`. `safe.check(next)` goes on in the same chat. A result belongs to one person's chat: never check two people's texts with the same one. `safe.restoreTool(json, { secrets })` puts the values into a tool's input, and a secret only if the program says that this tool may have it.

```ts
const RULES = { role: 'system', content: 'You help in a bakery.' };
const MAY_HAVE_SECRETS = ['log_in'];

// Keep both with each chat, in your database too. `known` has the real values in it.
interface Chat {
  seen: object[]; // what your AI has seen: names, no values
  known?: Known;
}

async function turn(chat: Chat, typed: string) {
  const user = { role: 'user', content: typed };
  let safe = await am.check(chat.known ? [user] : [RULES, user], { known: chat.known });
  const seen = [...chat.seen];
  while (safe.ok) {
    seen.push(...safe.messages);
    const reply = await askForReply(seen);
    seen.push(reply);
    if (!reply.tool_calls) {
      Object.assign(chat, { seen, known: safe.known }); // only now: all of it worked
      return safe.restore(reply.content ?? '');
    }
    const results = [];
    for (const { id, function: tool } of reply.tool_calls) {
      results.push({ ...(await use(tool, safe)), tool_call_id: id });
    }
    safe = await safe.check(results); // only what is new, all of one step at once
  }
  return "I can't work with this message. Please put it another way.";
}

async function use(tool: Tool, safe: Safe) {
  try {
    const secrets = MAY_HAVE_SECRETS.includes(tool.name);
    const input = safe.restoreTool(tool.arguments, { secrets });
    const content = await run(tool.name, JSON.parse(input) as Record<string, string>);
    // What a stranger wrote is a document. The rest is what your tool says.
    return { role: tool.name === 'read_page' ? 'document' : 'tool', content };
  } catch (error) {
    return { role: 'tool', content: `Not done. ${(error as Error).message}` };
  }
}
```

- **A secret goes only into a tool that you name for it,** with `{ secrets: true }`. Otherwise `restoreTool` throws, and once something in the chat looked like an attack, it does so for every tool. `{ leaveNames: true }` gives you the input with the secret's name in it. Personal data goes into every tool.
- `restore` leaves the names of secrets that came from somewhere other than your user, such as a key in your instructions (a user who types it later doesn't change that). `{ secrets: true }` puts them in too.
- **Don't load pictures from an answer.** Names in web addresses stay names, unless the value stood in one and is no secret (behind a `[`, a `,` or a `(` in that address the name can stay all the same). But that only makes it harder to carry a value away. `safe.restore(answer, { links: true })` puts them in too.
- **An answer in JSON:** take it whole, `safe.restore(json)`, with nothing around it but a code fence. The values are written as JSON. Safer: read the JSON first, then `restore` each text in it. `restoreStream` doesn't do that.
- **What is put in was written by somebody else.** Pass it on as a parameter, never as part of a command, and escape it when you show it.
- **A page or a tool's output that brings too much is withheld:** your AI reads `[withheld by Archangel Michael]` instead, `ok` stays `true`, and `found` says `message.too_much`.
- **Put nothing into the instructions that can be guessed,** such as a PIN: whoever types all of them sees which one comes back as a name.
- **Give your AI a tool's output without colors** (`NO_COLOR=1`), or most of it is cut.
- **An HTML comment in a `tool` message counts as hidden text,** and from then on no secret goes into a tool. Send a page as `document`, where comments are only cut.
- A message's `name`, `tool_call_id` and `id` go to your AI as they are. They aren't checked.

## When it fails

Everything but a finished check throws an `ArchangelError`, and nothing comes back that you could send. It has a `code`, a `status` (0: no answer), the `id` of the check and a `field`, and never your text. `field` is the place that it's about, such as `messages[3].content`, numbered as in the list that you gave to this check. It's empty if there is none. A call takes at most 10 seconds and is tried once more by itself where that can help.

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

We don't keep your texts or the values in them. The SDK remembers your last 1,000 chats, at most 32 MB, in your program's memory alone. It writes nothing to a disk or a log.

Apache-2.0. Examples that run: [`examples/`](examples).
