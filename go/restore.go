package archangel

import (
	"encoding/json"
	"iter"
	"maps"
	"regexp"
	"slices"
	"strings"
)

// valueOf gives the value to put in for a name, or false: leave the name. inLink: it stands in a web address. inQuery:
// in the query of one.
type valueOf func(name string, inLink, inQuery bool) (string, bool)

// finds is a word, or before it an escape that code has in a text (`\nEMAIL_1`, `%20EMAIL_1`), whose letters aren't the
// word's; what a web address begins or ends with; and all that leads into a query or out of it.
var finds = regexp.MustCompile(`\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[A-Za-z0-9_]+` +
	`|[:/>"'?&=;$\[\]\\\x00-\x20]|[^:/>"'?&=;$\[\]\\\x00-\x20A-Za-z0-9_\-.~#%@+]+`)

var jsonString = regexp.MustCompile(`"(?:[^"\\]|\\.)*"`)

const wordLetters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_"

// longest: no name is as long as this, with an escape before it and three underscores on each side.
const longest = 300

// restorer puts the values back into one text, whole or part by part.
//
// It knows whether it is inside of a web address: from http: or https:, or from // without a : before it, to the next
// space, and over spaces too if it stands in angle brackets or quotes. An attacker's page can tell the AI to end with a
// picture whose address holds a name. With the value in it, the browser would carry it away without a click.
type restorer struct {
	value   valueOf
	plain   bool            // in an address that a space ends
	awaited map[string]bool // the signs that end the others: each address with a sign waits for its own
	place   int             // see placeBehind
	before  string          // the last three characters of the part before
}

// placeBehind says where it goes on behind a sign, or behind a row of those that mean nothing in a query.
//
// 0: in no address. 1: in one, before its `?`. 2: in its query, before the `=` of a field. 6: in that field's
// value. 3 and 4: before the `?` and behind it, but a sign came that can stand in an address and behind one, such
// as a comma. 5: the name of a field has begun that leads back into the query with its `=`. Brackets and `$` belong
// to a field's name (`filter[email]=`, `$filter=`), never to its value.
func placeBehind(sign string, place int) int {
	switch {
	case place == 0 || strings.ContainsAny(sign, "\"'<>`\\"):
		return 0
	case sign == "?" && place == 1 || sign == "&" && place == 6:
		return 2
	case sign == "?" && (place == 3 || place == 4) || sign == "&" && place == 4:
		return 5
	case sign == "=" && (place == 2 || place == 5):
		return 6
	case sign == "?" || sign == "&" || sign == "=":
		return place
	case (sign == "[" || sign == "$") && (place == 2 || place == 5) || sign == "]" && place == 5:
		return 5
	case place == 1 || place == 3:
		return 3
	}
	return 4
}

// isQuery says whether a + is read as a space there.
func isQuery(place int) bool { return place == 2 || place == 6 }

// put gives the part with the values back in it, in one pass: what was put in isn't looked at again.
func (r *restorer) put(part string) string {
	var out strings.Builder
	all, done := r.before+part, len(r.before)
	for _, at := range finds.FindAllStringIndex(part, -1) {
		from, to := at[0]+len(r.before), at[1]+len(r.before)
		switch find := all[from:to]; {
		case find == "\n" || find == "\r":
			r.plain, r.place = false, 0
			clear(r.awaited)
		case find <= " ":
			r.plain, r.place = false, 0
		case find == ":":
			if word := strings.ToLower(all[max(0, from-5):from]); word == "https" {
				r.begin(all[:from-5])
			} else if strings.HasSuffix(word, "http") {
				r.begin(all[:from-4])
			}
		case find == "/":
			if before, isSecond := strings.CutSuffix(all[:from], "/"); isSecond && !strings.HasSuffix(before, ":") {
				r.begin(before)
			}
		case find == ">" || find == `"` || find == "'":
			delete(r.awaited, signAt(all, from))
			r.place = 0
		case find == ";" && strings.HasSuffix(all[:from], "&amp"):
		case strings.IndexByte(wordLetters+"%", find[0]) < 0:
			r.place = placeBehind(find, r.place)
		default:
			name := find
			for range 3 { // Markdown's _EMAIL_1_
				name = strings.TrimPrefix(name, "_")
			}
			from = to - len(name)
			for range 3 {
				name = strings.TrimSuffix(name, "_")
			}
			if value, ok := r.value(name, r.plain || len(r.awaited) > 0, isQuery(r.place)); ok {
				out.WriteString(all[done:from] + value)
				done = from + len(name)
			}
		}
	}
	out.WriteString(all[done:])
	r.pass(part)
	return out.String()
}

// withValues is only to look into: it gives a text with these values in it, whatever stands around their names, or false
// if that would be longer than most.
func withValues(values map[string]string) func(text string, most int) (string, bool) {
	// By their kinds, such as EMAIL, of which there are few: a look for each word takes much longer.
	kinds := map[string]bool{}
	for name := range values {
		kinds[name[:strings.LastIndex(name, "_")]] = true
	}
	names := regexp.MustCompile("(?:" + strings.Join(slices.Collect(maps.Keys(kinds)), "|") + ")_[1-9][0-9]*")
	return func(text string, most int) (string, bool) {
		left := most - len(text)
		whole := names.ReplaceAllStringFunc(text, func(name string) string {
			value, isKnown := values[name]
			if left -= len(value); !isKnown || left < 0 {
				return name
			}
			return value
		})
		return whole, left >= 0
	}
}

// forQuery gives the value for a name. In the query of a web address the + of an email address is %2B: a server reads a
// + there as a space.
func forQuery(name, value string, inQuery bool) string {
	if inQuery && strings.HasPrefix(name, "EMAIL_") {
		return strings.ReplaceAll(value, "+", "%2B")
	}
	return value
}

// signAt gives a sign, with the backslash before it: \" ends only what began behind \", as in HTML that stands in JSON.
func signAt(text string, at int) string {
	if at > 0 && text[at-1] == '\\' {
		return text[at-1 : at+1]
	}
	return text[at : at+1]
}

// begin is for an address behind this text.
func (r *restorer) begin(before string) {
	if !isQuery(r.place) {
		r.place = 1
	}
	if before != "" && strings.Contains("<\"'", before[len(before)-1:]) {
		if r.awaited == nil {
			r.awaited = map[string]bool{}
		}
		r.awaited[strings.Replace(signAt(before, len(before)-1), "<", ">", 1)] = true
	} else if len(r.awaited) == 0 { // one without a sign doesn't count within one that waits for its own
		r.plain = true
	}
}

// pass is for a part in which there is nothing to put back.
func (r *restorer) pass(part string) {
	all := r.before + part
	r.before = all[max(0, len(all)-3):]
}

// inFence is an answer that is nothing but one fence of code, as most AIs write JSON.
var inFence = regexp.MustCompile("(?s)\\A([ \\t\\r\\n]*```(?:[Jj][Ss][Oo][Nn])?\\r?\\n)(.*)(```[ \\t\\r\\n]*)\\z")

// putBack gives the text with the values back in it. Into JSON they are written as JSON, or a value with a quote in it
// would become fields that the program believes.
func putBack(text string, value valueOf) string {
	before, inner, after := "", text, ""
	if parts := inFence.FindStringSubmatch(text); parts != nil {
		before, inner, after = parts[1], parts[2], parts[3]
	}
	if start := strings.TrimLeft(inner, " \t\r\n"); strings.HasPrefix(start, "{") || strings.HasPrefix(start, "[") {
		if back, err := putBackInJSON(inner, value); err == nil {
			return before + back + after
		}
	}
	return (&restorer{value: value}).put(text)
}

// putBackInStream does the same for a text in pieces. A word at the end of a piece waits: it may go on in the next.
func putBackInStream(pieces iter.Seq2[string, error], value valueOf) iter.Seq2[string, error] {
	return func(yield func(string, error) bool) {
		held, to := "", restorer{value: value}
		for piece, err := range pieces {
			if err != nil {
				yield("", err)
				return
			}
			held += piece
			word := len(strings.TrimRight(held, wordLetters))
			if word > 0 && strings.ContainsRune(`\%`, rune(held[word-1])) {
				word-- // or it is an escape
			}
			// A longer word is no name, so its beginning passes as it is.
			cut := max(word, len(held)-longest)
			certain := to.put(held[:word]) + held[word:cut]
			to.pass(held[word:cut])
			held = held[cut:]
			if certain != "" && !yield(certain, nil) {
				return
			}
		}
		if held != "" {
			yield(to.put(held), nil)
		}
	}
}

// putBackInJSON does the same inside each string of a JSON text. Everything else stays as it is written, long numbers too.
func putBackInJSON(text string, value valueOf) (string, error) {
	if strings.TrimSpace(text) == "" {
		return text, nil
	}
	if !json.Valid([]byte(text)) { // and not the parser's error, which quotes the text
		return "", &Error{Code: "not_json", sentence: "The tool's input isn't JSON"}
	}
	return jsonString.ReplaceAllStringFunc(text, func(written string) string {
		var read string
		if json.Unmarshal([]byte(written), &read) != nil {
			return written
		}
		if back := (&restorer{value: value}).put(read); back != read {
			return string(toJSON(valid(back)))
		}
		return written
	}), nil
}

// valid makes half a character, as a cut emoji leaves one, U+FFFD: it can't be sent.
func valid(text string) string { return strings.ToValidUTF8(text, "\ufffd") }
