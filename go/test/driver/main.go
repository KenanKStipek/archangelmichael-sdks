// Does with the SDK what cases/run.mjs says, line by line (cases/README.md).
package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"iter"
	"log/slog"
	"os"
	"slices"
	"strings"
	"sync"
	"time"
	_ "unsafe" // for linkname

	archangel "archangelmichael.app/go"
)

//go:linkname now archangelmichael.app/go.now
var now func() time.Time

type order struct {
	Nr         int
	Do         string
	On, As     string
	Key, URL   *string
	Text       *string
	Messages   *[]archangel.Message
	Known      *archangel.Known
	Secrets    bool
	Links      bool
	LeaveNames bool `json:"leave_names"`
	Pieces     []string
	Seconds    int
	Chats      int
	Letters    int
}

type object = map[string]any

type result struct {
	safe    *archangel.Safe
	refused error
}

var (
	ctx   = context.Background()
	held  sync.Map
	later time.Duration
	out   sync.Mutex
)

func on[T any](o order) T {
	value, _ := held.Load(o.On)
	return value.(T)
}

func printed(x any) string {
	var logged bytes.Buffer
	slog.New(slog.NewJSONHandler(&logged, nil)).Error("x", "x", x)
	slog.New(slog.NewTextHandler(&logged, nil)).Error("x", "x", x)
	hidden := struct{ x any }{x}
	return fmt.Sprintf("%v %+v %#v %s %q %x\n%+v %#v\n%s", x, x, x, x, x, x, hidden, hidden, &logged)
}

func told(err error) object {
	all := printed(err)
	for e := errors.Unwrap(err); e != nil; e = errors.Unwrap(e) {
		all += printed(e)
	}
	var e *archangel.Error
	if !errors.As(err, &e) {
		return object{"other": true, "printed": all}
	}
	return object{"code": e.Code, "status": e.Status, "id": e.ID, "field": e.Field, "message": e.Error(), "printed": all}
}

// look gives the error of a refused text for what it lacks, but only if the result really lacks it.
func look(r result) object {
	s := r.safe
	gives := object{"ok": s.OK, "text": s.Text(), "messages": s.Messages(), "found": s.Found, "attack": s.Attack, "known": s.Known(),
		"printed": printed(s) + printed(*s) + printed(s.Known())}
	if r.refused != nil && s.Text() == "" && s.Messages() == nil {
		gives["text"], gives["messages"] = object{"error": told(r.refused)}, object{"error": told(r.refused)}
	}
	return gives
}

type checker interface {
	Check(context.Context, []archangel.Message) (*archangel.Safe, error)
}

func check(o order) (any, error) {
	messages := archangel.Text("")
	if o.Text != nil {
		messages = archangel.Text(*o.Text)
	} else if o.Messages != nil {
		messages = *o.Messages
	}
	var safe *archangel.Safe
	var err error
	value, _ := held.Load(o.On)
	switch from := value.(type) {
	case *archangel.Client:
		var options []archangel.CheckOption
		if o.Known != nil {
			options = append(options, archangel.WithKnown(*o.Known))
		}
		safe, err = from.Check(ctx, messages, options...)
	case result:
		safe, err = from.safe.Check(ctx, messages)
	}
	if err != nil && !errors.Is(err, archangel.ErrRefused) {
		if safe != nil {
			return "a result beside the error", nil
		}
		return nil, err
	}
	r := result{safe, err}
	held.Store(o.As, r)
	return look(r), nil
}

func choices(o order) (all []archangel.Choice) {
	for choice, isMade := range map[archangel.Choice]bool{
		archangel.WithSecrets: o.Secrets, archangel.WithLinks: o.Links, archangel.LeaveNames: o.LeaveNames,
	} {
		if isMade {
			all = append(all, choice)
		}
	}
	return all
}

func stream(o order, pieces []string, each func(read int, piece string)) {
	read := 0
	var from iter.Seq2[string, error] = func(yield func(string, error) bool) {
		for _, piece := range pieces {
			read++
			if !yield(piece, nil) {
				return
			}
		}
	}
	for piece, err := range on[result](o).safe.RestoreStream(from, choices(o)...) {
		if err != nil {
			panic(err)
		}
		each(read, piece)
	}
}

// restoreCuts restores the text as one piece for each letter, and cut at every place into two and into three.
func restoreCuts(o order) (any, error) {
	letters := strings.Split(*o.Text, "")
	part := func(from, to int) string { return strings.Join(letters[from:to], "") }
	var results []string
	cuts, n := 0, len(letters)
	attempt := func(pieces ...string) {
		cuts++
		var all strings.Builder
		stream(o, pieces, func(_ int, piece string) { all.WriteString(piece) })
		if !slices.Contains(results, all.String()) {
			results = append(results, all.String())
		}
	}
	attempt(letters...)
	for i := 1; i < n; i++ {
		attempt(part(0, i), part(i, n))
		for j := i + 1; j < n; j++ {
			attempt(part(0, i), part(i, j), part(j, n))
		}
	}
	return object{"results": results, "cuts": cuts}, nil
}

var orders = map[string]func(order) (any, error){
	"begin": func(order) (any, error) {
		held.Clear()
		later = 0
		return object{}, nil
	},
	"client": func(o order) (any, error) {
		var options []archangel.Option
		if o.Key != nil {
			options = append(options, archangel.WithKey(*o.Key))
		}
		if o.URL != nil {
			options = append(options, archangel.WithURL(*o.URL))
		}
		am, err := archangel.New(options...)
		if err != nil {
			return nil, err
		}
		held.Store(o.As, am)
		return object{"printed": printed(am) + printed(*am)}, nil
	},
	"check":   check,
	"look":    func(o order) (any, error) { return look(on[result](o)), nil },
	"restore": func(o order) (any, error) { return on[result](o).safe.Restore(*o.Text, choices(o)...), nil },
	"restore_stream": func(o order) (any, error) {
		all := [][]any{}
		stream(o, o.Pieces, func(read int, piece string) { all = append(all, []any{read, piece}) })
		return all, nil
	},
	"restore_cuts": restoreCuts,
	"restore_tool": func(o order) (any, error) {
		return on[result](o).safe.RestoreTool(*o.Text, choices(o)...)
	},
	"clock": func(o order) (any, error) {
		later += time.Duration(o.Seconds) * time.Second
		return object{}, nil
	},
	"fill": func(o order) (any, error) {
		for i := range o.Chats {
			text := fmt.Sprintf("%d %s", i, strings.Repeat("x", o.Letters))
			if _, err := on[*archangel.Client](o).Check(ctx, archangel.Text(text)); err != nil {
				return nil, err
			}
		}
		return object{}, nil
	},
	"spoil": func(o order) (any, error) {
		safe := on[result](o).safe
		messages := safe.Messages()
		messages[0].Content = "spoilt"
		_ = append(messages[:0], archangel.Message{Role: "assistant", Content: "spoilt"})
		for i := range safe.Found {
			safe.Found[i].Names[0] = "spoilt"
			*safe.Found[i].Text = "spoilt"
		}
		safe.Found = append(safe.Found, archangel.Found{Names: []string{"spoilt"}})
		known := safe.Known()
		return object{}, json.Unmarshal([]byte(`{"values":{"EMAIL_1":"spoilt"},"state":""}`), &known)
	},
}

func obey(line string) {
	var o order
	if err := json.Unmarshal([]byte(line), &o); err != nil {
		panic(err)
	}
	// No JSON can hold half a character: it comes as U+E000.
	half := func(text *string) { *text = strings.ReplaceAll(*text, "\ue000", "\xf0\x9f") }
	if o.Text != nil {
		half(o.Text)
	}
	if o.Messages != nil {
		for i := range *o.Messages {
			half(&(*o.Messages)[i].Content)
		}
	}
	reply := object{"unknown": true}
	if do := orders[o.Do]; do != nil {
		if got, err := do(o); err != nil {
			reply = object{"error": told(err)}
		} else {
			reply = object{"got": got}
		}
	}
	reply["nr"] = o.Nr
	written, err := json.Marshal(reply)
	if err != nil {
		panic(err)
	}
	out.Lock()
	defer out.Unlock()
	fmt.Println(string(written))
}

func main() {
	_ = os.RemoveAll(os.Getenv("DRIVER"))
	now = func() time.Time { return time.Now().Add(later) }
	from := bufio.NewReader(os.Stdin)
	for {
		line, err := from.ReadString('\n')
		if err != nil {
			return
		}
		go obey(line)
	}
}
