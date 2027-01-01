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
	am, err := archangel.New()
	if err != nil {
		log.Fatal(err)
	}

	safe, err := am.Check(ctx, archangel.Text("Is jane@example.com right?"))
	if err != nil {
		log.Fatal(err)
	}
	pieces := askInPieces(ctx, safe.Messages())
	for piece, err := range safe.RestoreStream(pieces) {
		if err != nil {
			log.Fatal(err)
		}
		fmt.Print(piece)
	}
	fmt.Println()
}
