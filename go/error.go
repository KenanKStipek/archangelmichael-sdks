package archangel

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"strings"
)

// Error is the one error of this package. A text, a value or the key is never in it.
type Error struct {
	// Code says what went wrong, for your program: "refused", "timeout", "rate_limited" ...
	Code string
	// Status is the HTTP status of the answer; 0 if there was none.
	Status int
	// ID is the id of the check, to name when you write to us; empty if there is none.
	ID string
	// Field is what it is about, as "messages[3].content", numbered as in the list that you gave to this check; or empty.
	Field string

	sentence string
	context  error // context.Canceled, context.DeadlineExceeded, or nil. No other error: it could quote the text.
}

// ErrRefused is for errors.Is: your guardrails refuse the text.
var ErrRefused error = &Error{Code: "refused", sentence: "The text was refused"}

func (e *Error) Error() string {
	about := []string{e.Code}
	if e.Status != 0 {
		about = append(about, fmt.Sprint("HTTP ", e.Status))
	}
	if e.ID != "" {
		about = append(about, e.ID)
	}
	return fmt.Sprintf("archangel: %s (%s)", e.sentence, strings.Join(about, ", "))
}

// Is makes every refusal an ErrRefused.
func (e *Error) Is(target error) bool { return target == ErrRefused && e.Code == "refused" }

// Unwrap makes a check that ran out of time a context.DeadlineExceeded, and one that you stopped a context.Canceled.
func (e *Error) Unwrap() error { return e.context }

func contextError(ctx context.Context) error {
	if errors.Is(ctx.Err(), context.Canceled) {
		return &Error{Code: "canceled", sentence: "The check was stopped", context: context.Canceled}
	}
	return &Error{Code: "timeout", sentence: "No answer in time", context: context.DeadlineExceeded}
}

func wrong(field, sentence string) error {
	return &Error{Code: "invalid_request", Field: field, sentence: sentence}
}

const tooMuch = "Cut the long text into several messages and check them in one list: this is too much at once"

var says = map[string]string{
	"unauthorized":      "The service doesn't know this key",
	"plan_required":     "The account has no plan and no trial",
	"hosted_paused":     "The account's trial is used up, or its plan has ended",
	"scope_missing":     "This key may not check texts: make one in the console that may",
	"known_too_large":   "More names than one chat may have: leave that message out of the chat",
	"body_too_large":    tooMuch,
	"too_many_messages": tooMuch,
	"text_too_long":     "Take a live key: one for testing checks short texts only",
	"sdk_outdated":      "This version of the SDK has a mistake: install the newest",
	"rate_limited":      "Too many checks: wait, and try again",
	"http_error":        "This wasn't an answer of the service's",
}

var (
	isID    = regexp.MustCompile(`\A[A-Za-z0-9_-]{1,64}\z`)
	isCode  = regexp.MustCompile(`\A[a-z][a-z0-9_]{0,39}\z`)
	isField = regexp.MustCompile(`\A(?:messages|known)(?:\[[0-9]{1,6}\])?(?:\.[A-Za-z0-9_-]{1,40})?\z`)
	number  = regexp.MustCompile(`[0-9]+\]`)
)

func matching(value any, form *regexp.Regexp) string {
	if text, isText := value.(string); isText && form.MatchString(text) {
		return text
	}
	return ""
}

// errorOf is what the service said instead of a finished check. Its own words aren't passed on, since they could repeat
// the text: only what has the form of a code, a place, a number or an id. skipped: how many messages before these the
// service has seen; the program's list has them too.
func errorOf(status int, body any, idOfHeader string, skipped int) error {
	said, _ := body.(map[string]any)
	e := &Error{Code: matching(said["code"], isCode), Status: status, ID: matching(said["id"], isID)}
	if e.Code == "" {
		e.Code = "http_error"
	}
	if e.ID == "" {
		e.ID = matching(idOfHeader, isID)
	}
	e.Field = number.ReplaceAllStringFunc(matching(said["field"], isField), func(n string) string {
		i, _ := strconv.Atoi(strings.TrimSuffix(n, "]"))
		return fmt.Sprintf("%d]", i+skipped)
	})
	e.sentence = says[e.Code]
	if e.sentence == "" {
		e.sentence = "The text was not checked"
	}
	if e.Field != "" {
		e.sentence += ", " + e.Field
	}
	if limit, isNumber := said["limit"].(json.Number); isNumber {
		if n, err := limit.Int64(); err == nil {
			e.sentence += fmt.Sprint(", at most ", n)
		}
	}
	return e
}
