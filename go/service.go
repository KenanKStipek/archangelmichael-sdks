package archangel

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	version  = "0.1.0"
	limit    = 10 * time.Second // for a whole call: the lookup of the name, both tries and the wait between them
	largest  = 32 * 1024 * 1024
	accepted = 1024 * 1024 // as much as the service takes at once, today
)

type service struct{ address, key string }

// client is one for the whole process, so that a second Client uses the connections of the first.
var client = http.Client{
	Transport: transport(),
	// A redirect would take the key and the text to somebody else.
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

func transport() *http.Transport {
	// In HTTP/2 all calls share one connection: if it's dead, the second try would meet it again.
	var one http.Protocols
	one.SetHTTP1(true)
	return &http.Transport{
		Protocols:           &one,
		Proxy:               http.ProxyFromEnvironment,
		MaxIdleConnsPerHost: 32,
		IdleConnTimeout:     90 * time.Second,
		DisableCompression:  true,
		// What a server sends behind its answer, net/http writes to the program's log, as much as is in its buffer.
		ReadBufferSize: 32,
	}
}

// addressOf takes https, or this computer: a key and a text go over nothing else.
func addressOf(address string) (string, error) {
	u, err := url.Parse(address)
	if err == nil && u.Hostname() != "" && u.User == nil && strings.Trim(u.Path, "/") == "" && !strings.ContainsAny(address, "?#") {
		switch host := u.Hostname(); {
		case u.Scheme == "https", u.Scheme == "http" && (host == "localhost" || host == "127.0.0.1" || host == "::1"):
			return u.Scheme + "://" + u.Host, nil
		}
	}
	return "", &Error{Code: "bad_address", sentence: "The address has to be https://, a name, and no more"}
}

type message struct {
	Role    string `json:"role"`
	Content string `json:"content"`
}

func bodyOf(messages []Message, known Known) []byte {
	body := struct {
		Messages []message `json:"messages"`
		Known    *Known    `json:"known,omitempty"`
	}{Messages: make([]message, len(messages))}
	for i, m := range messages {
		body.Messages[i] = message{m.Role, m.Content}
	}
	if known.k != nil {
		body.Known = &known
	}
	return toJSON(body)
}

// behind is an empty message at the end of a part. Only the last `user` message of a request can refuse all of it, and
// where one comes in a later part, an old one shouldn't.
var behind = Message{Role: "user"}

// fitting says how many of the messages the service takes at once; at least one, whose size is the service's matter.
func fitting(messages []Message, known Known) int {
	if len(messages) <= 1000 && len(bodyOf(messages, known)) <= accepted {
		return len(messages)
	}
	size := len(bodyOf([]Message{behind}, known))
	for i, m := range messages {
		size += len(toJSON(message{m.Role, m.Content})) + 1
		if size > accepted || i == 999 {
			return max(i, 1)
		}
	}
	return len(messages) - 1 // without the empty one all of them would fit, but for a few bytes
}

// mostRounds: they end by themselves; our service seldom needs a third or a fourth. What is known never goes out in
// clear instead.
const mostRounds = 5

func badAnswer(id any) error {
	return &Error{Code: "bad_answer", Status: 200, ID: matching(id, isID), sentence: "The answer isn't a finished check"}
}

// checkAll sends messages in parts, if they are more than the service takes at once. before is the chat with the first of
// them, if it was checked: those don't go. A value that a part gives away can stand in one before it: then all of them go
// once more, with all that is known, and it says so.
func (s service) checkAll(ctx context.Context, messages []Message, known Known, before *checked) (*checked, bool, error) {
	count := 0
	if before != nil {
		count = len(before.contents)
	}
	c, isClean, err := s.checkOnce(ctx, messages[count:], known, count)
	if err == nil && c.contents != nil && before != nil && givesAway(c, before, messages) {
		isClean = false
	}
	rounds := 1
	for ; err == nil && !isClean; rounds++ {
		if rounds == mostRounds {
			return nil, false, badAnswer(c.id)
		}
		c, isClean, err = s.checkOnce(ctx, messages, c.known, 0)
	}
	if err == nil && c.contents == nil {
		c.known = known // after a refusal the chat still knows what it knew before
	}
	return c, rounds > 1 || before == nil, err
}

func (s service) checkOnce(ctx context.Context, messages []Message, known Known, skipped int) (*checked, bool, error) {
	var all *checked
	var parts []*checked
	for at := 0; at < len(messages); {
		given := known
		if all != nil {
			given = all.known
		}
		end := at + fitting(messages[at:], given)
		part := messages[at:end:end]
		if slices.ContainsFunc(messages[end:], func(m Message) bool { return m.Role == "user" }) {
			part = append(part, behind)
		}
		c, err := s.check(ctx, part, given, skipped+at)
		if err != nil {
			return nil, false, err
		}
		if c.contents != nil {
			c.contents = c.contents[:end-at]
		}
		parts = append(parts, c)
		if all != nil {
			c = all.and(c, messages[at:end])
		}
		if all, at = c, end; c.contents == nil {
			return all, true, nil
		}
	}
	for _, part := range parts[:len(parts)-1] {
		if givesAway(all, part, messages) {
			return all, false, nil
		}
		messages = messages[len(part.contents):]
	}
	return all, true, nil
}

// and is the chat with what came next, which was checked now.
func (c *checked) and(next *checked, messages []Message) *checked {
	all := *next
	if next.contents != nil {
		all.contents = slices.Concat(c.contents, next.contents)
	}
	all.found = slices.Concat(c.found, next.found)
	// Attack is about all that came after the AI's last message.
	isAnswer := func(m Message) bool { return m.Role == "assistant" }
	all.attack = next.attack || c.attack && !slices.ContainsFunc(messages, isAnswer)
	return &all
}

// check is one request, tried once more where that can help. skipped: messages before these that the service has seen.
func (s service) check(ctx context.Context, messages []Message, known Known, skipped int) (*checked, error) {
	answer, text, err := s.ask(ctx, bodyOf(messages, known))
	if err != nil {
		return nil, err
	}
	read := readJSON(text)
	if answer.StatusCode != http.StatusOK {
		return nil, errorOf(answer.StatusCode, read, answer.Header.Get("X-Request-Id"), skipped)
	}
	c := checkedOf(read, messages, known)
	if c == nil {
		fields, _ := read.(map[string]any)
		return nil, badAnswer(fields["id"])
	}
	for i := range c.found {
		c.found[i].Message += skipped
	}
	return c, nil
}

var isSeconds = regexp.MustCompile(`\A[0-9]+\z`)

func (s service) ask(ctx context.Context, body []byte) (*http.Response, []byte, error) {
	for last := false; ; last = true {
		answer, text, err := s.askOnce(ctx, body)
		if ctx.Err() != nil {
			return nil, nil, contextError(ctx)
		}
		wait := 0.0
		if ours := (*Error)(nil); errors.As(err, &ours) {
			return nil, nil, err
		} else if err == nil {
			again := answer.StatusCode == http.StatusTooManyRequests || answer.StatusCode == http.StatusServiceUnavailable
			wait = 1
			if said := answer.Header.Get("Retry-After"); isSeconds.MatchString(said) {
				wait, _ = strconv.ParseFloat(said, 64)
			}
			if end, _ := ctx.Deadline(); last || !again || wait >= time.Until(end).Seconds() {
				return answer, text, nil
			}
		} else if err == errBroken && len(body) > accepted {
			// The service says 413 and closes while we still send, so we can't read it.
			return nil, nil, &Error{Code: "body_too_large", sentence: tooMuch}
		} else if last {
			return nil, nil, &Error{Code: "no_connection", sentence: "The service can't be reached"}
		} else {
			client.CloseIdleConnections() // they may be dead too, so the next try takes a new one
		}
		select {
		case <-time.After(time.Duration(wait * float64(time.Second))):
		case <-ctx.Done():
			return nil, nil, contextError(ctx)
		}
	}
}

const noNonce = "This isn't an answer to this check. If it says so each time, something on the way takes the header " +
	"Check-Nonce away"

// errBroken: a new connection was there, and broke. A used one can have been dead before.
var errBroken = errors.New("broken")

func random(n int) []byte {
	bytes := make([]byte, n)
	_, _ = rand.Read(bytes) // it never fails
	return bytes
}

func (s service) askOnce(ctx context.Context, body []byte) (*http.Response, []byte, error) {
	var connection httptrace.GotConnInfo
	ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{
		GotConn: func(got httptrace.GotConnInfo) { connection = got },
	})
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, s.address+"/v1/check", bytes.NewReader(body))
	if err != nil {
		return nil, nil, err
	}
	request.Header.Set("Authorization", "Bearer "+s.key)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("User-Agent", "archangelmichael-go/"+version)
	nonce := base64.RawURLEncoding.EncodeToString(random(16))
	request.Header.Set("Check-Nonce", nonce)
	answer, err := client.Do(request)
	if err != nil && connection.Conn != nil && !connection.Reused {
		return nil, nil, errBroken
	}
	if err != nil {
		return nil, nil, err
	}
	defer answer.Body.Close()
	if given := answer.Header.Values("Check-Nonce"); answer.StatusCode == http.StatusOK && !slices.Equal(given, []string{nonce}) {
		// It answers another question, and could hold another person's values. The connection ends with it: newer versions
		// of net/http would go on with it, though nobody read the answer.
		connection.Conn.Close()
		return nil, nil, &Error{Code: "bad_answer", Status: 200, sentence: noNonce}
	}
	text, err := io.ReadAll(io.LimitReader(answer.Body, largest+1)) // an error if a part is missing
	if len(text) > largest {
		return answer, nil, nil
	}
	if err != nil && !connection.Reused {
		return nil, nil, errBroken
	}
	return answer, text, err
}

// readJSON gives nil if it can't be read, and not the parser's error, which quotes the text. It fills no struct: that
// would take OK for ok, and say nothing of what is missing.
func readJSON(text []byte) any {
	if !utf8.Valid(text) || !json.Valid(text) {
		return nil
	}
	from := json.NewDecoder(bytes.NewReader(text))
	from.UseNumber()
	var read any
	if from.Decode(&read) != nil {
		return nil
	}
	return read
}

// toJSON writes letters as they are: json.Marshal alone would send < as <.
func toJSON(value any) []byte {
	var text bytes.Buffer
	to := json.NewEncoder(&text)
	to.SetEscapeHTML(false)
	if err := to.Encode(value); err != nil {
		panic("archangel: a value of ours that can't be written") // and not err, which could quote it
	}
	return bytes.TrimSuffix(text.Bytes(), []byte("\n"))
}

// checkedOf gives nil if it isn't what the contract says, for these messages.
func checkedOf(answer any, sent []Message, before Known) *checked {
	fields, _ := answer.(map[string]any)
	id, hasID := fields["id"].(string)
	ok, hasOK := fields["ok"].(bool)
	attack, hasAttack := fields["attack"].(bool)
	found, hasFound := foundOf(fields["found"], len(sent))
	secrets, hasSecrets := listOf(fields["secrets"], text)
	inAnswers, hasInAnswers := listOf(fields["not_in_answers"], text)
	inTools, hasInTools := listOf(fields["not_in_tools"], text)
	inLinks, hasInLinks := listOf(fields["not_in_links"], text)
	known, hasKnown := knownOf(fields["known"])
	if !hasID || !hasOK || !hasAttack || !hasFound || !hasSecrets || !hasInAnswers || !hasInTools || !hasInLinks || !hasKnown {
		return nil
	}
	c := &checked{id, nil, found, attack, secrets, inAnswers, inTools, inLinks, known, 0}
	messages, hasMessages := fields["messages"]
	if !ok {
		if !hasMessages || messages != nil {
			return nil
		}
		return c
	}
	for name, value := range before.values() { // a name keeps its value as long as the chat lasts
		if known.values()[name] != value {
			return nil
		}
	}
	list, _ := messages.([]any)
	if len(list) != len(sent) {
		return nil
	}
	for i, m := range list {
		m, _ := m.(map[string]any)
		content, hasContent := m["content"].(string)
		if !hasContent || m["role"] != sent[i].Role {
			return nil
		}
		if !isTrue(sent[i].Content, content, i, found, known) {
			return nil
		}
		c.contents = append(c.contents, content)
	}
	return c
}

// isTrue says whether what was found, put into the text that was sent, gives the text that came back. Without this, a
// value that `found` calls masked could still stand there, or another person's text.
func isTrue(sent, came string, message int, found []Found, known Known) bool {
	at := 0 // in sent; came is cut from its beginning
	for _, f := range found {
		if f.Message != message || f.Text == nil {
			continue
		}
		if f.Start < at || f.End < f.Start || f.End > len(sent) {
			return false
		}
		rest, isSame := strings.CutPrefix(came, sent[at:f.Start]+*f.Text)
		value, isKnown := known.values()[*f.Text]
		// With a digit behind it, SECRET_1 is another name.
		if !isSame || isName.MatchString(*f.Text) && !isKnown || isKnown && rest != "" && '0' <= rest[0] && rest[0] <= '9' {
			return false
		}
		there := sent[f.Start:f.End] // the value, or perhaps names of ours that stand for it
		// Or it is written with escapes there, which the service has read.
		if isKnown && !strings.ContainsAny(there, `\%&`) && !strings.Contains(there, value) &&
			!strings.Contains(putNames(there, known), value) {
			return false // the name stands for something else
		}
		at, came = f.End, rest
	}
	return came == sent[at:]
}

// putNames gives a text with the values for names of ours that stand in it.
func putNames(text string, known Known) string {
	value := func(name string, _, _ bool) (string, bool) { v, ok := known.values()[name]; return v, ok }
	return (&restorer{value: value}).put(text)
}

func listOf[T any](value any, one func(any) (T, bool)) ([]T, bool) {
	list, ok := value.([]any)
	all := make([]T, 0, len(list))
	for _, item := range list {
		read, isOne := one(item)
		ok = ok && isOne
		all = append(all, read)
	}
	return all, ok
}

func text(value any) (string, bool) {
	text, ok := value.(string)
	return text, ok
}

func foundOf(value any, messages int) ([]Found, bool) {
	return listOf(value, func(item any) (f Found, ok bool) {
		fields, _ := item.(map[string]any)
		places := []*int{&f.Message, &f.Start, &f.End}
		for i, name := range []string{"message", "start", "end"} {
			n, _ := fields[name].(json.Number)
			at, err := strconv.Atoi(n.String())
			if err != nil || at < 0 {
				return f, false
			}
			*places[i] = at
		}
		if text, isText := fields["text"].(string); isText {
			f.Text = &text
		}
		written, hasText := fields["text"]
		f.Names, ok = listOf(fields["names"], text)
		return f, ok && f.Message < messages && hasText && (written == nil) == (f.Text == nil)
	})
}
