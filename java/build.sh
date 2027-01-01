#!/bin/sh
# Makes build/archangelmichael-0.1.0.jar with the JDK alone. The same source and the same JDK, 17 or later, make the same
# bytes, so everybody can compare the checksum; an older one writes the time into it. Nothing publishes it: there is no
# Maven project, and it's a download.
set -e
cd "$(dirname "$0")"
out=${1:-build}
rm -rf "$out" && mkdir -p "$out/classes"
javac -encoding UTF-8 --release 11 -Xlint:all -Werror -g -d "$out/classes" src/module-info.java src/app/archangelmichael/*.java
jar --help | grep -q -e '--date' && date='--date 2026-01-01T00:00:00Z' || date=
jar --create --file "$out/archangelmichael-0.1.0.jar" --module-version 0.1.0 $date \
  -C "$out/classes" . -C . LICENSE -C . NOTICE
