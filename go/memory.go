package archangel

import (
	"container/list"
	"crypto/sha256"
	"fmt"
	"sync"
	"time"
)

// checked is what a check gave, and with it a chat as it stood then. It is never changed.
type checked struct {
	id           string
	contents     []string // each message's text; nil: refused
	found        []Found
	attack       bool
	secrets      []string
	notInAnswers []string
	notInTools   []string
	notInLinks   []string
	known        Known // zero: the chat has none yet
	whole        int64 // when all of it was sent, in seconds
}

var now = time.Now

const (
	mostStates = 2000 // two for each chat: before a turn and behind it
	mostBytes  = 32 * 1024 * 1024
)

// keysOf gives a key for each beginning of the chat: the first message, the first two, and so on.
func keysOf(s service, messages []Message) []string {
	hash := sha256.New()
	add := func(text string) { fmt.Fprintf(hash, "%d:%s", len(text), text) }
	add(s.address)
	add(s.key)
	keys := make([]string, len(messages))
	for i, m := range messages {
		add(m.Role)
		add(m.Content)
		keys[i] = string(hash.Sum(nil))
	}
	return keys
}

type entry struct {
	key     string
	from    string // the key of the state that it came from
	checked *checked
	bytes   int
}

// memory is for the whole process, since some programs make a client for each request they get. It is nowhere else.
var memory = struct {
	sync.Mutex
	kept  map[string]*list.Element
	order *list.List // of entries; the first one is the one that wasn't used for longest
	bytes int
}{kept: map[string]*list.Element{}, order: list.New()}

func recall(key string) *checked {
	memory.Lock()
	defer memory.Unlock()
	at := memory.kept[key]
	if at == nil {
		return nil
	}
	memory.order.MoveToBack(at)
	return at.Value.(entry).checked
}

// remember keeps a state, and of the chat the one that it came from: a program can check its last turn once more. The one
// before that goes.
func remember(key string, c *checked, from string) {
	size := len(toJSON([]any{c.contents, c.found, c.known}))
	memory.Lock()
	defer memory.Unlock()
	if at := memory.kept[from]; at != nil && from != key {
		if older := memory.kept[at.Value.(entry).from]; older != nil {
			forget(older)
		}
	}
	if at := memory.kept[key]; at != nil {
		if from == key {
			from = at.Value.(entry).from
		}
		forget(at)
	}
	memory.kept[key] = memory.order.PushBack(entry{key, from, c, size})
	memory.bytes += size
	for memory.order.Len() > mostStates || memory.bytes > mostBytes {
		forget(memory.order.Front())
	}
}

func forget(at *list.Element) {
	gone := memory.order.Remove(at).(entry)
	memory.bytes -= gone.bytes
	delete(memory.kept, gone.key)
}
