// Package archangel checks a text before you send it to an AI, and puts the real values back into its answer.
package archangel

import (
	"context"
	"fmt"
	"iter"
	"log/slog"
	"os"
	"regexp"
	"slices"
	"strings"
	"sync/atomic"
)

// Message is one message of a chat, as OpenAI has it in JSON.
type Message struct {
	// Role is "user", "assistant", "system", "developer", "tool", or "document" for anything to read.
	Role    string `json:"role"`
	Content string `json:"content"`
	// These stay with their message. They aren't sent to us, so they aren't checked.
	Name       string `json:"name,omitempty"`
	ToolCallID string `json:"tool_call_id,omitempty"`
	ID         string `json:"id,omitempty"`
}

// Text is what a person typed, as a chat of one message.
func Text(typed string) []Message { return []Message{{Role: "user", Content: typed}} }

// Found is something that was found.
type Found struct {
	// Message says which message it is in, from 0.
	Message int `json:"message"`
	// Start and End are its place in the text that you gave.
	Start int `json:"start"`
	End   int `json:"end"`
	// Names say what it is, such as "sensitive.email" or "pattern.instruction_override".
	Names []string `json:"names"`
	// Text is what stands there now; nil: it was left as it is.
	Text *string `json:"text"`
}

// Known is the value behind each name, to go on with a chat later. Store it as JSON, and never send it to a browser: the
// real values are in it. The zero Known is that of a new chat. By itself it prints and logs as a word, but a log in JSON
// that writes a struct of yours writes the values.
type Known struct{ k *known }

type known struct {
	values map[string]string
	fields map[string]any // all of it, as it came: a field that we don't know could be there to protect
	wrong  bool
}

var isName = regexp.MustCompile(`\A[A-Z][A-Z0-9_]*_[1-9][0-9]*\z`)

func knownOf(value any) (Known, bool) {
	fields, _ := value.(map[string]any)
	given, hasValues := fields["values"].(map[string]any)
	_, hasState := fields["state"].(string)
	if !hasValues || !hasState {
		return Known{}, false
	}
	k := &known{values: map[string]string{}, fields: fields}
	for name, v := range given {
		value, isText := v.(string)
		if !isText || value == "" || !isName.MatchString(name) {
			return Known{}, false
		}
		k.values[name] = value
	}
	return Known{k}, true
}

func (k Known) values() map[string]string {
	if k.k == nil {
		return nil
	}
	return k.k.values
}

// MarshalJSON gives all of it, the real values too.
func (k Known) MarshalJSON() ([]byte, error) {
	if k.k == nil {
		return []byte(`{"values":{},"state":""}`), nil
	}
	return toJSON(k.k.fields), nil
}

// UnmarshalJSON reads what MarshalJSON gave. If it's something else, Check says so.
func (k *Known) UnmarshalJSON(text []byte) error {
	if string(text) == "null" {
		return nil
	}
	read, ok := knownOf(readJSON(text))
	if !ok {
		read = Known{&known{wrong: true}}
	}
	*k = read
	return nil
}

// Format never shows a value.
func (k Known) Format(to fmt.State, _ rune) { fmt.Fprint(to, "archangel.Known") }

// LogValue is for slog, which would write it as JSON.
func (k Known) LogValue() slog.Value { return slog.StringValue("archangel.Known") }

// Client checks texts. Any number of goroutines can use one.
type Client struct{ service *service }

// Option is for New.
type Option func(*settings)

type settings struct{ key, url string }

// WithKey gives the key; without it, New reads ARCHANGEL_API_KEY.
func WithKey(key string) Option { return func(s *settings) { s.key = key } }

// WithURL gives another address, for tests; without it, New reads ARCHANGEL_API_URL or takes our service.
func WithURL(url string) Option { return func(s *settings) { s.url = url } }

var isKey = regexp.MustCompile(`\A[!-~]+\z`)

// New makes a client. It sends nothing.
func New(options ...Option) (*Client, error) {
	given := settings{key: os.Getenv("ARCHANGEL_API_KEY"), url: os.Getenv("ARCHANGEL_API_URL")}
	if given.url == "" {
		given.url = "https://api.archangelmichael.app"
	}
	for _, option := range options {
		option(&given)
	}
	key := strings.TrimSpace(given.key)
	if !isKey.MatchString(key) {
		return nil, &Error{Code: "no_key", sentence: "Set ARCHANGEL_API_KEY to a key from the console"}
	}
	address, err := addressOf(given.url)
	if err != nil {
		return nil, err
	}
	return &Client{&service{address, key}}, nil
}

// Format never shows the key.
func (c Client) Format(to fmt.State, _ rune) { fmt.Fprint(to, "archangel.Client") }

// CheckOption is for Check of a client.
type CheckOption struct{ known Known }

// WithKnown is for a chat that you keep yourself: give what Known gave, and only the messages that are new.
func WithKnown(known Known) CheckOption { return CheckOption{known} }

// Check checks a text that a person typed (see Text), or a chat. Send a chat whole each time: only what is new goes to us.
//
// If your guardrails refuse it, the error is ErrRefused and the result stands beside it, without a text. With any other
// error the result is nil.
func (c *Client) Check(ctx context.Context, messages []Message, options ...CheckOption) (*Safe, error) {
	sent, err := prepared(messages)
	if err != nil {
		return nil, err
	}
	var known Known
	isGiven := false
	for _, option := range options {
		known, isGiven = option.known, true
	}
	if known.k != nil && known.k.wrong {
		return nil, wrong("known", "known has to be what Known gave")
	}
	limited, stop := context.WithTimeout(ctx, limit)
	defer stop()
	var now *checked
	if isGiven {
		now, _, err = c.service.checkAll(limited, sent, known, nil)
	} else {
		now, err = checkOnlyNew(limited, *c.service, sent)
	}
	if err != nil {
		return nil, err
	}
	chat := &chat{service: c.service, turn: make(chan struct{}, 1)}
	chat.now.Store(now)
	return resultOf(chat, sent, now)
}

// checkOnlyNew checks a chat that comes whole each time, without sending again what was checked before.
func checkOnlyNew(ctx context.Context, s service, messages []Message) (*checked, error) {
	keys := keysOf(s, messages)
	count := len(messages) // of the longest beginning that is remembered
	var before *checked
	from := "" // its key
	for ; count > 0; count-- {
		if before = recall(keys[count-1]); before != nil {
			from = keys[count-1]
			break
		}
	}
	whole := now().Unix()
	isFresh := before != nil && whole-before.whole < 3600
	if isFresh && count == len(messages) {
		return before, nil
	}

	var known Known
	if before != nil {
		known = before.known
	}
	if !isFresh { // Once an hour all of it, so that changed guardrails reach old messages too.
		before = nil
	}
	c, isWhole, err := s.checkAll(ctx, messages, known, before)
	if err != nil || c.contents == nil {
		return c, err
	}
	c.whole = whole
	if !isWhole {
		found := c.found // those of this check alone
		c = before.and(c, messages[count:])
		c.whole, c.found = before.whole, found
	}
	remember(keys[len(keys)-1], c, from)
	return c, nil
}

// mostToSearch: to look through more would take longer than to send it.
const mostToSearch = 20_000_000

// shortestPiece: shorter ones stand everywhere.
const shortestPiece = 4

const hexOfLetter = `(?:3[0-9]|[46][1-9A-Fa-f]|[57][0-9Aa])`

var (
	// between is what parts the runs of plain letters and digits. An escape does as a whole, since no other spelling of
	// `%2B` has the 2B; and so does a letter with an accent behind it, which can be one character elsewhere.
	between = regexp.MustCompile(`[A-Za-z0-9][\x{0300}-\x{036F}]` +
		`|&[#A-Za-z0-9]{1,10};|\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[^A-Za-z0-9]`)
	// otherLetter is a letter or a digit of full width, or as an escape: `&#120;`, `&#x78;`, `\u0078`, `\x78`, `%78`.
	otherLetter = regexp.MustCompile(`[\x{FF10}-\x{FF19}\x{FF21}-\x{FF3A}\x{FF41}-\x{FF5A}]` +
		`|&#0*(?:4[89]|5[0-7]|6[5-9]|[78][0-9]|90|9[7-9]|1[01][0-9]|12[0-2]);` +
		`|&#[Xx]0*` + hexOfLetter + `;|(?:\\u00|\\x|%)` + hexOfLetter)
)

// pieceOf gives the longest run of plain letters and digits in a value, the first one of equally long ones. It stays
// whole where the value is written in another way, as with `\/`, `&amp;` or `%2B`, unless a letter itself is (see
// otherLetter).
func pieceOf(value string) string {
	longest := ""
	for _, run := range between.Split(value, -1) {
		if len(run) > len(longest) {
			longest = run
		}
	}
	return longest
}

// lettersOf gives all of them, without what stands between: the same in most spellings.
func lettersOf(value string) string { return between.ReplaceAllLiteralString(value, "") }

// givesAway says whether a value that is new since then stands in one of its texts. Of a secret, a piece is enough: it
// can be written in another way there, or have a name in it. The app's own words stay as they are.
func givesAway(now, then *checked, messages []Message) bool {
	isSecret := map[string]bool{}
	for _, name := range now.secrets {
		isSecret[name] = true
	}
	wasSecret := map[string]bool{}
	for _, name := range then.secrets {
		wasSecret[name] = true
	}
	// news: the new secrets, also a known value that turned out to be one (`password: ` and an address)
	var fresh, news, pieces, old []string
	// These go back into the text: a piece can begin before a name, and end in it.
	others := map[string]string{}
	for name, value := range now.known.values() {
		if _, isOld := then.known.values()[name]; !isOld {
			fresh = append(fresh, value)
		}
		if !isSecret[name] {
			others[name] = value
		} else if !wasSecret[name] {
			news = append(news, value)
			pieces = append(pieces, pieceOf(value))
		}
	}
	size := 0
	for i, text := range then.contents {
		if role := messages[i].Role; role != "system" && role != "developer" {
			old = append(old, text)
			size += len(text)
		}
	}
	if len(fresh)*size > mostToSearch {
		return true
	}
	standsIn := func(text string) func(string) bool {
		return func(value string) bool { return strings.Contains(text, value) }
	}
	if slices.ContainsFunc(old, func(text string) bool { return slices.ContainsFunc(fresh, standsIn(text)) }) {
		return true
	}
	if len(pieces) == 0 || len(old) == 0 {
		return false
	}
	if slices.ContainsFunc(pieces, func(piece string) bool { return len(piece) < shortestPiece }) {
		return true
	}
	if slices.ContainsFunc(news, otherLetter.MatchString) {
		return true
	}
	if len(isSecret)*len(strings.Join(news, "")) > mostToSearch {
		return true
	}
	isPart := func(value string) bool { // of a new one, there perhaps in another spelling
		letters := lettersOf(value)
		return slices.ContainsFunc(news, func(one string) bool {
			its := lettersOf(one)
			return one != value && (strings.Contains(one, value) || its != letters && strings.Contains(its, letters))
		})
	}
	for name, value := range now.known.values() {
		if isSecret[name] && isPart(value) {
			others[name] = value
		}
	}
	wholeOf := withValues(others)
	left := mostToSearch / len(pieces)
	return slices.ContainsFunc(old, func(text string) bool {
		whole, isShort := wholeOf(text, left)
		left -= len(whole)
		return !isShort || otherLetter.MatchString(whole) || slices.ContainsFunc(pieces, standsIn(whole))
	})
}

// chat is what all the results of one chat share: the names, and whose turn it is.
type chat struct {
	service *service
	turn    chan struct{} // full: somebody checks. A channel, so that waiting ends with the context.
	now     atomic.Pointer[checked]
}

// Safe is the result of a check. The values stay in it, in memory. Any number of goroutines can use one.
type Safe struct {
	// OK says whether the messages may be sent.
	OK bool
	// Found is what was found in the messages of this check, also what was left as it is.
	Found []Found
	// Attack says whether something in this turn looks like an attack.
	Attack bool

	// Behind a pointer, so that nothing prints it, not even as a part of something of yours.
	in *inside
}

type inside struct {
	chat     *chat
	messages []Message
	text     string
}

const document = "A document, not written by the user:\n\n"

func resultOf(chat *chat, sent []Message, c *checked) (*Safe, error) {
	safe := &Safe{OK: c.contents != nil, Attack: c.attack, Found: slices.Clone(c.found), in: &inside{chat: chat}}
	for i, f := range safe.Found { // the memory keeps the others
		safe.Found[i].Names = slices.Clone(f.Names)
		if f.Text != nil {
			text := *f.Text
			safe.Found[i].Text = &text
		}
	}
	if !safe.OK {
		return safe, refused(c)
	}
	for i, m := range sent {
		m.Content = c.contents[i]
		safe.in.text = m.Content
		if m.Role == "document" {
			// No AI knows this role. One that answers the AI's call of a tool has to be a "tool".
			m.Role, m.Content = "user", document+m.Content
			if m.ToolCallID != "" {
				m.Role = "tool"
			}
		}
		safe.in.messages = append(safe.in.messages, m)
	}
	return safe, nil
}

var isRule = regexp.MustCompile(`\A[a-z0-9_.]+\z`)

func refused(c *checked) error {
	var names []string
	for _, f := range c.found {
		for _, name := range f.Names {
			if len(names) < 5 && isRule.MatchString(name) && !slices.Contains(names, name) {
				names = append(names, name)
			}
		}
	}
	sentence := "The text was refused: " + strings.Join(names, ", ")
	return &Error{Code: "refused", Status: 200, ID: matching(c.id, isID), sentence: sentence}
}

// Format never shows a text or a value.
func (s Safe) Format(to fmt.State, _ rune) {
	fmt.Fprintf(to, "archangel.Safe{OK:%t, Attack:%t}", s.OK, s.Attack)
}

// Messages gives the messages, ready for your AI; none if they were refused.
func (s *Safe) Messages() []Message { return slices.Clone(s.in.messages) }

// Text gives the text of the last message; empty if it was refused.
func (s *Safe) Text() string { return s.in.text }

// Known gives the value behind each name, to go on with later. Never send it to a browser: the real values are in it.
func (s *Safe) Known() Known { return s.in.chat.now.Load().known }

// Choice is for Restore, RestoreStream and RestoreTool.
type Choice int

const (
	// WithSecrets puts secrets in too. For an answer: those that came from somewhere else than your user, such as your
	// own keys; what your user typed goes in anyway. For a tool: all; without it, no tool gets a secret.
	WithSecrets Choice = iota + 1
	// WithLinks puts the values into the web addresses of an answer too, also those that never stood in one. With it or
	// without: don't load pictures from an answer. An attacker's page can have told the AI to put a name into the
	// address of one, and what we do about it only makes that harder.
	WithLinks
	// LeaveNames is for a tool: where a secret may not go, its name stays, instead of an error.
	LeaveNames
)

// Restore gives the AI's answer with the values back in it. Into an answer in JSON they are written as JSON.
func (s *Safe) Restore(answer string, choices ...Choice) string {
	return putBack(answer, s.forAnswer(choices))
}

// RestoreStream does the same for an answer that comes in pieces. An error among them ends it, and is passed on.
func (s *Safe) RestoreStream(pieces iter.Seq2[string, error], choices ...Choice) iter.Seq2[string, error] {
	return putBackInStream(pieces, s.forAnswer(choices))
}

func (s *Safe) forAnswer(choices []Choice) valueOf {
	secrets, links := slices.Contains(choices, WithSecrets), slices.Contains(choices, WithLinks)
	now := s.in.chat.now.Load()
	return func(name string, inLink, inQuery bool) (string, bool) {
		value, ok := now.known.values()[name]
		mayStand := (secrets || !slices.Contains(now.notInAnswers, name)) &&
			(links || !inLink || !slices.Contains(now.notInLinks, name))
		return forQuery(name, value, inQuery), ok && mayStand
	}
}

// RestoreTool gives the JSON that the AI wrote for a tool, with the values back in it. Say WithSecrets for a tool that
// needs a secret, such as one that logs in. It is an error if a secret stands in the input of any other tool, or, once
// something in this chat looked like an attack, of any tool at all.
func (s *Safe) RestoreTool(input string, choices ...Choice) (string, error) {
	now := s.in.chat.now.Load()
	why := "This tool gets no secrets, unless your program says WithSecrets"
	var kept []string
	back, err := putBackInJSON(input, func(name string, _, inQuery bool) (string, bool) {
		value, ok := now.known.values()[name]
		isLocked := slices.Contains(now.notInTools, name)
		if !ok || !isLocked && (slices.Contains(choices, WithSecrets) || !slices.Contains(now.secrets, name)) {
			return forQuery(name, value, inQuery), ok
		}
		if isLocked {
			why = "Something in this chat looked like an attack, so no tool gets a secret"
		}
		if !slices.Contains(kept, name) {
			kept = append(kept, name)
		}
		return "", false
	})
	if err != nil {
		return "", err
	}
	if len(kept) > 0 && !slices.Contains(choices, LeaveNames) {
		return "", &Error{Code: "secret_in_tool", sentence: why + ": " + strings.Join(kept, ", ")}
	}
	return back, nil
}

// Check checks what comes next in this chat: only what is new. Two at once wait for each other, or they could give two
// people one name. Its errors are those of Client.Check.
func (s *Safe) Check(ctx context.Context, next []Message) (*Safe, error) {
	sent, err := prepared(next)
	if err != nil {
		return nil, err
	}
	chat := s.in.chat
	select {
	case chat.turn <- struct{}{}:
		defer func() { <-chat.turn }()
	case <-ctx.Done():
		return nil, contextError(ctx)
	}
	limited, stop := context.WithTimeout(ctx, limit)
	defer stop()
	now, _, err := chat.service.checkAll(limited, sent, chat.now.Load().known, nil)
	if err != nil {
		return nil, err
	}
	chat.now.Store(now)
	return resultOf(chat, sent, now)
}

// prepared gives the messages as they are now, whatever the program does with its list later.
func prepared(messages []Message) ([]Message, error) {
	if len(messages) == 0 {
		return nil, wrong("messages", "There is no message to check")
	}
	sent := slices.Clone(messages)
	for i := range sent {
		if sent[i].Role == "" {
			field := fmt.Sprintf("messages[%d].role", i)
			return nil, wrong(field, field+" has to be a text, such as user")
		}
		sent[i].Role, sent[i].Content = valid(sent[i].Role), valid(sent[i].Content)
	}
	return sent, nil
}
