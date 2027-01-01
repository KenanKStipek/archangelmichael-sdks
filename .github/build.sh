#!/bin/sh
# .github/build.sh typescript|python|csharp|java DIR : builds the file that people get from a release into the empty
# folder DIR. The same source gives the same bytes. Go, PHP and Ruby need none: they take the repository by its tag.
# The images it runs in stand in workflows/test.yml.
set -eu
cd "$(dirname "$0")/.."
what=$1
mkdir -p "$2"
out=$(cd "$2" && pwd)
work=$(mktemp -d)
export SOURCE_DATE_EPOCH=1767225600
case $what in
typescript)
  cd typescript
  npm ci --ignore-scripts --no-audit --no-fund
  rm -rf dist
  npm run build
  npm pack --pack-destination "$out"
  ;;
python)
  uv venv --quiet "$work"
  uv pip install --quiet --python "$work" --require-hashes -r .github/python-build.txt
  uv build --quiet --wheel --no-build-isolation --python "$work" --out-dir "$out" python
  rm -f "$out/.gitignore"
  ;;
csharp)
  export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
  work=/tmp/archangelmichael-build # the compiler puts its name into what it signs, so it is always the same
  rm -rf "$work"
  dotnet build csharp/src -c Release -warnaserror --artifacts-path "$work"
  cp "$work"/bin/ArchangelMichael/release/ArchangelMichael.dll "$work"/bin/ArchangelMichael/release/ArchangelMichael.xml "$out/"
  ;;
java)
  java/build.sh "$work"
  cp "$work"/*.jar "$out/"
  ;;
*)
  sed -n 2,4p "$0" >&2
  exit 2
  ;;
esac
ls -l "$out"
