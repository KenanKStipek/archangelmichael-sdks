#!/bin/sh
# The driver (or, with `own`, the tests of this language's own), built first if this source wasn't yet.
here=$(cd "$(dirname "$0")" && pwd)
export DOTNET_NOLOGO=1 DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_SKIP_FIRST_TIME_EXPERIENCE=1
sum=$(cat "$here"/../src/*.cs "$here"/*.cs "$here"/*.csproj | cksum | tr ' ' -)
out=${TMPDIR:-/tmp}/am-csharp-$(id -u)-$(dotnet --version)-$sum
until [ -e "$out/built" ]; do
  if mkdir "$out" 2>/dev/null; then
    # Not in the source's folder, and by one of the processes alone.
    dotnet build "$here/Test.csproj" --artifacts-path "$out/work" -c Release -v quiet -clp:NoSummary --disable-build-servers \
      -p:UseSharedCompilation=false >"$out/log" 2>&1 || touch "$out/failed"
    touch "$out/built"
  else
    sleep 0.2
  fi
done
[ ! -e "$out/failed" ] || { cat "$out/log" >&2; exit 1; }
exec dotnet "$out/work/bin/Test/release/Test.dll" "$@"
