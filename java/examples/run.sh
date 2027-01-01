#!/bin/sh
# examples/run.sh first (or chat, stream, agent). Makes the JAR if it isn't there yet, or old.
set -e
cd "$(dirname "$0")"
jar=../build/archangelmichael-0.1.0.jar
[ -e "$jar" ] && [ -z "$(find ../src -newer "$jar")" ] || ../build.sh >&2
case $1 in first) main=First ;; chat) main=Chat ;; stream) main=Stream ;; agent) main=Agent ;; esac
javac -encoding UTF-8 --release 11 -cp "$jar" -d ../build/examples ./*.java
exec java -cp "$jar:../build/examples" "$main"
