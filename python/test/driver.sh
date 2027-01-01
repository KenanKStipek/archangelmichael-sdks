#!/bin/sh
# The driver with the Python that PYTHON names, or 3.11, the oldest one we promise.
here=$(dirname "$0")
export PYTHONPATH="$here/../src" PYTHONDONTWRITEBYTECODE=1
exec uv run --quiet --no-project --python "${PYTHON:-3.11}" python "$here/driver.py" "$@"
