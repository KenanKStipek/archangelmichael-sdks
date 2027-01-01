# Archangel Michael for Go

Check a text before you send it to an AI. Secrets and personal data become names such as `EMAIL_1`, attacks in pages and files are cut out, and the real values go back into what the AI answers.

```sh
go get archangelmichael.app/go
export ARCHANGEL_API_KEY=…   # from the console; am_test_… keys cost nothing
```

For your server, with Go 1.26 or later. It needs no other package. The address is ours, and leads to our repository at GitHub.

**Early access:** accounts are by invitation for now; ask for one at [archangelmichael.app](https://archangelmichael.app). **Not found** are people's names and passwords that are plain words: your AI gets them as they are ([the whole list](https://archangelmichael.app/docs/#found)).

## The first check

```go
package main

import (
	"context"
	"fmt"
	"log"

	archangel "archangelmichael.app/go"
)

func main() {
	ctx := context.Background()
	am, err := archangel.New() // reads ARCHANGEL_API_KEY
	if err != nil {
		log.Fatal(err)
	}

	typed := "Write to jane@example.com: her bread is ready."
	safe, err := am.Check(ctx, archangel.Text(typed))
	if err != nil {
		log.Fatal(err) // refused, or not checked: there is nothing to send
	}
	// Your AI reads: Write to EMAIL_1: her bread is ready.
	answer, err := ask(ctx, safe.Messages())
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println(safe.Restore(answer))
}
```

`ask` is your own call of your AI. `safe.Messages()` is a list of `Message`, which `encoding/json` writes for you. OpenAI takes `safe.Messages()` as they are; Anthropic takes your instructions apart from them, as `system`.

If your guardrails refuse the text, `Check` gives the error `archangel.ErrRefused`, and there is no text that could slip through. The result stands beside it: `safe.Found` says what was found, `safe.Attack` whether something looks like an attack. With any other error the result is `nil`.

## A chat

Keep what people see and check all of it on each turn. Only what is new goes to us; once an hour all of it, so that new guardrails reach old messages too.

```go
// Each chat has a list of its own. What didn't work isn't added to it.
type Chat struct {
	am       *archangel.Client
	messages []archangel.Message
}

func (c *Chat) turn(ctx context.Context, typed, page string) (string, error) {
	added := archangel.Text(typed)
	if page != "" {
		document := archangel.Message{Role: "document", Content: page}
		added = slices.Insert(added, 0, document)
	}
	// All of it, each time: only what is new goes to us.
	all := slices.Concat(c.messages, added)
	safe, err := c.am.Check(ctx, all)
	if errors.Is(err, archangel.ErrRefused) {
		return "I can't work with this message. Please put it another way.", nil
	}
	if err != nil {
		return "", err
	}
	answer, err := ask(ctx, safe.Messages())
	if err != nil {
		return "", err
	}
	answer = safe.Restore(answer)
	c.messages = append(all, archangel.Message{Role: "assistant", Content: answer})
	return answer, nil
}
```

- **Roles:** `user`, `assistant`, `system`, `developer`, `tool`, and `document` for anything to read: a page, an email, a file. Your AI gets a document as `user`, with a line that says what it is (as `tool`, if it has a `ToolCallID`).
- **In pieces:** `for piece, err := range safe.RestoreStream(pieces)`. `pieces` is an `iter.Seq2[string, error]`.
- **Many at once:** any number of goroutines can use one client and one result.
- **Don't cut off the beginning of the list:** then all of it goes again, on each turn. To keep less, use `Known`.
- **Chats in a database:** store `safe.Known()` as JSON with the chat and give it back with only the new messages: `am.Check(ctx, added, archangel.WithKnown(known))`. Save it only if it is still the one you read. The real values are in it, so never send it to a browser, and a log in JSON that writes a struct of yours writes them too. One chat, one `Known`. Here nothing goes to us twice, not even after an hour.

## A chat with tools

Keep two things with each chat, in your database too: `Seen`, what your AI has seen, and `Known`, which `encoding/json` writes. `safe.Check(ctx, next)` goes on in the same chat. A result belongs to one person's chat: never check two people's texts with the same one. `safe.RestoreTool(json)` puts the values into a tool's input, and a secret only if you say that this tool may have it.

```go
var am *archangel.Client // main makes it

var rules = archangel.Message{Role: "system", Content: "You help in a bakery."}

// Keep both with each chat, in your database too. Known has the real values in it.
type Chat struct {
	Seen  []any // what your AI has seen: names, no values
	Known archangel.Known
}

func (c *Chat) turn(ctx context.Context, typed string) (string, error) {
	added := archangel.Text(typed)
	if len(c.Seen) == 0 {
		added = append([]archangel.Message{rules}, added...)
	}
	safe, err := am.Check(ctx, added, archangel.WithKnown(c.Known))
	seen := append([]any{}, c.Seen...)
	for err == nil {
		for _, message := range safe.Messages() {
			seen = append(seen, message)
		}
		reply, failed := askForReply(ctx, seen)
		if failed != nil {
			return "", failed
		}
		seen = append(seen, reply)
		if len(reply.ToolCalls) == 0 {
			c.Seen, c.Known = seen, safe.Known() // only now: all of it worked
			return safe.Restore(reply.Content), nil
		}
		var results []archangel.Message
		for _, call := range reply.ToolCalls {
			results = append(results, use(call, safe))
		}
		// Only what is new, all of one step at once.
		safe, err = safe.Check(ctx, results)
	}
	if errors.Is(err, archangel.ErrRefused) {
		return "I can't work with this message. Please put it another way.", nil
	}
	return "", err
}

func use(call Call, safe *archangel.Safe) archangel.Message {
	name := call.Function.Name
	result := archangel.Message{Role: "tool", ToolCallID: call.ID}
	var choices []archangel.Choice
	if name == "log_in" { // no other tool may have a secret
		choices = append(choices, archangel.WithSecrets)
	}
	var input map[string]string
	text, err := safe.RestoreTool(call.Function.Arguments, choices...)
	if err == nil {
		err = json.Unmarshal([]byte(text), &input)
	}
	if err != nil {
		result.Content = "Not done. " + err.Error()
		return result
	}
	result.Content = run(name, input)
	if name == "read_page" {
		// What a stranger wrote is a document. The rest is what your tool says.
		result.Role = "document"
	}
	return result
}
```

- **A secret goes only into a tool that you name for it,** with `archangel.WithSecrets`. Otherwise `RestoreTool` gives an error, and once something in the chat looked like an attack, it does so for every tool. `archangel.LeaveNames` gives you the input with the secret's name in it. Personal data goes into every tool.
- `Restore` leaves the names of secrets that came from somewhere other than your user, such as a key in your instructions (a user who types it later doesn't change that). `archangel.WithSecrets` puts them in too.
- **Don't load pictures from an answer.** Names in web addresses stay names, unless the value stood in one and is no secret (behind a `[`, a `,` or a `(` in that address the name can stay all the same). But that only makes it harder to carry a value away. `safe.Restore(answer, archangel.WithLinks)` puts them in too.
- **An answer in JSON:** take it whole, `safe.Restore(json)`, with nothing around it but a code fence. The values are written as JSON. Safer: read the JSON first, then `Restore` each text in it. `RestoreStream` doesn't do that.
- **What is put in was written by somebody else.** Pass it on as a parameter, never as part of a command, and escape it when you show it.
- **A page or a tool's output that brings too much is withheld:** your AI reads `[withheld by Archangel Michael]` instead, `ok` stays `true`, and `found` says `message.too_much`.
- **Put nothing into the instructions that can be guessed,** such as a PIN: whoever types all of them sees which one comes back as a name.
- **Give your AI a tool's output without colors** (`NO_COLOR=1`), or most of it is cut.
- **An HTML comment in a `tool` message counts as hidden text,** and from then on no secret goes into a tool. Send a page as `document`, where comments are only cut.
- A message's `Name`, `ToolCallID` and `ID` go to your AI as they are. They aren't checked.

## When it fails

Everything but a finished check is an `*archangel.Error` (`errors.As`), and nothing comes back that you could send. It has a `Code`, a `Status` (0: no answer), the `ID` of the check and a `Field`, and never your text. `Field` is the place that it's about, such as `messages[3].content`, numbered as in the list that you gave to this check. It's empty if there is none. A call takes at most 10 seconds, or less if your context ends before, and is tried once more by itself where that can help.

| `Code` | What to do |
|---|---|
| `refused` | The text may not be sent. `errors.Is(err, archangel.ErrRefused)` |
| `rate_limited`, `not_ready`, `timeout`, `no_connection` | Try again later |
| `sdk_outdated` | This version of the SDK has a mistake: install the newest |
| `canceled` | Your context was canceled |
| `unauthorized`, `scope_missing`, `plan_required`, `hosted_paused` | Look at your key and plan in the console |
| `body_too_large`, `too_many_messages` | Too much at once: cut the long text into several messages, at empty lines, never within a line, and check them in one list |
| `text_too_long` | More than a key for testing may check at once, 20,000 characters: take a live key |
| `known_too_large` | Leave the message that `Field` names out of the chat, or send less of it |
| `invalid_request`, `no_key` | Your program's own mistake: `Field` says where, the sentence what is missing |
| `secret_in_tool`, `not_json` | Tell your AI that the tool didn't run, and why |

## What we keep

We don't keep your texts or the values in them. The SDK remembers your last 1,000 chats, at most 32 MB, in your program's memory alone. It writes nothing to a disk or a log.

Apache-2.0. Examples that run: [`examples/`](examples).
