#!/bin/sh
# .github/test.sh LANGUAGE : one language's own tests, its formatting where the language has a tool for it, and the shared
# cases. The runner of the cases needs Node 24, whatever the language; SDK_NODE names the folder of another Node, which
# the TypeScript SDK then runs on.
set -eu
cd "$(dirname "$0")/.."
runner=$(command -v node)
cases=$1
case $1 in
typescript)
  PATH=${SDK_NODE:+$SDK_NODE:}$PATH
  echo "The SDK on Node $(node --version)"
  (
    cd typescript
    npm ci --ignore-scripts --no-audit --no-fund
    npx prettier --check . '!**/*.md'
    npx prettier --config .prettierrc --check '../cases/*.{json,mjs}'
    npm run typecheck
    npx vitest run
  )
  ;;
python)
  (
    cd python
    export UV_PYTHON="${PYTHON:-3.11}"
    uv run --locked ruff check
    uv run --locked ruff format --check
    uv run --locked mypy
    uv run --locked pytest -q
  )
  cases='python python-async'
  ;;
go)
  export GOTOOLCHAIN=local
  export GOFLAGS=-buildvcs=false # in a container the clone is another user's: go build asks git, which refuses, and stops
  (
    cd go
    test -z "$(gofmt -l . | tee /dev/stderr)"
    go vet ./...
    go test -race -count=1 ./test
  )
  ;;
csharp)
  export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
  dotnet format csharp/test/Test.csproj --verify-no-changes
  csharp/test/driver.sh own
  ;;
java)
  java/test/driver.sh own
  # Six drivers at once: each takes a quarter of the computer's memory if nobody says otherwise, and Java 27 uses it.
  export JAVA_OPTIONS=-Xmx384m
  ;;
php)
  # The images of PHP come without it, and one test forks.
  php -m | grep -qx pcntl || docker-php-ext-install pcntl >/dev/null
  find php -name '*.php' -exec php -l {} \; | grep -v '^No syntax errors' && exit 1
  php php/test/own.php
  ;;
ruby)
  ruby -w ruby/test/own_test.rb
  ;;
*)
  sed -n 2,4p "$0" >&2
  exit 2
  ;;
esac
# shellcheck disable=SC2086 # two words for Python
"$runner" cases/run.mjs $cases
