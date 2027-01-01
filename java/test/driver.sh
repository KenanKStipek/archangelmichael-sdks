#!/bin/sh
# The driver (or, with `own`, the tests of this language's own), compiled first if this source wasn't yet.
# JAR=…: with this file instead of the source.
here=$(cd "$(dirname "$0")" && pwd)
java=$(java -version 2>&1 | cksum | cut -d ' ' -f 1)
sum=$(cat $JAR "$here"/../src/app/archangelmichael/*.java "$here"/app/archangelmichael/*.java | cksum | tr ' ' -)
out=${TMPDIR:-/tmp}/am-java-$(id -u)-$java-$sum
until [ -e "$out/built" ]; do
  if mkdir "$out" 2>/dev/null; then
    [ -n "$JAR" ] || source=$(echo "$here"/../src/app/archangelmichael/*.java)
    javac -encoding UTF-8 --release 11 -Xlint:all -Werror -cp "$JAR" -d "$out/classes" $source \
      "$here"/app/archangelmichael/*.java >"$out/log" 2>&1 || touch "$out/failed"
    touch "$out/built"
  else
    sleep 0.2
  fi
done
[ ! -e "$out/failed" ] || { cat "$out/log" >&2; exit 1; }
main=Driver
[ "$1" != own ] || main=Own
exec java $JAVA_OPTIONS -XX:TieredStopAtLevel=1 -XX:-UsePerfData -cp "$out/classes:$JAR" app.archangelmichael.$main
