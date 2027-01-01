#!/bin/sh
# Builds the driver and becomes it. GOFLAGS=-race looks for two threads at one place.
cd "$(dirname "$0")/.." || exit
DRIVER=$(mktemp -d) # the driver removes it once it runs
export DRIVER
go build -o "$DRIVER/driver" ./test/driver && exec "$DRIVER/driver"
