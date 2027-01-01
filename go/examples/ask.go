//go:build ignore

// Your AI goes here. This one is anything that speaks OpenAI's format, at AI_URL.
package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"iter"
	"net/http"
	"os"
	"strings"

	archangel "archangelmichael.app/go"
)

type Call struct {
	ID       string `json:"id"`
	Type     string `json:"type"`
	Function struct {
		Name      string `json:"name"`
		Arguments string `json:"arguments"`
	} `json:"function"`
}

type Reply struct {
	Role      string `json:"role"`
	Content   string `json:"content"`
	ToolCalls []Call `json:"tool_calls,omitempty"`
}

type choices struct {
	Choices []struct{ Message, Delta Reply }
}

func send(ctx context.Context, body map[string]any) (*http.Response, error) {
	body["model"] = "made-up"
	data, err := json.Marshal(body)
	if err != nil {
		return nil, err
	}
	url := os.Getenv("AI_URL") + "/v1/chat/completions"
	request, err := http.NewRequestWithContext(ctx, "POST", url, bytes.NewReader(data))
	if err != nil {
		return nil, err
	}
	request.Header.Set("Content-Type", "application/json")
	response, err := http.DefaultClient.Do(request)
	if err == nil && response.StatusCode != http.StatusOK {
		response.Body.Close()
		return nil, fmt.Errorf("the AI said %s", response.Status)
	}
	return response, err
}

func askForReply(ctx context.Context, messages []any) (reply Reply, err error) {
	response, err := send(ctx, map[string]any{"messages": messages})
	if err != nil {
		return reply, err
	}
	defer response.Body.Close()
	var read choices
	if err := json.NewDecoder(response.Body).Decode(&read); err != nil {
		return reply, err
	}
	return read.Choices[0].Message, nil
}

func ask(ctx context.Context, messages []archangel.Message) (string, error) {
	var all []any
	for _, message := range messages {
		all = append(all, message)
	}
	reply, err := askForReply(ctx, all)
	return reply.Content, err
}

type pieces = iter.Seq2[string, error]

// askInPieces gives the answer in pieces, as the AI writes them.
func askInPieces(ctx context.Context, messages []archangel.Message) pieces {
	return func(yield func(string, error) bool) {
		body := map[string]any{"messages": messages, "stream": true}
		response, err := send(ctx, body)
		if err != nil {
			yield("", err)
			return
		}
		defer response.Body.Close()
		lines := bufio.NewScanner(response.Body)
		for lines.Scan() {
			data, isData := strings.CutPrefix(lines.Text(), "data: ")
			if !isData || data == "[DONE]" {
				continue
			}
			var read choices
			if err := json.Unmarshal([]byte(data), &read); err != nil {
				yield("", err)
				return
			}
			if !yield(read.Choices[0].Delta.Content, nil) {
				return
			}
		}
		if err := lines.Err(); err != nil {
			yield("", err)
		}
	}
}
