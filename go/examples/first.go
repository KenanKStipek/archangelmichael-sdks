//go:build ignore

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
