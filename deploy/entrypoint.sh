#!/bin/sh
set -eu
if [ -z "${DASHSCOPE_API_KEY:-}" ]; then
    echo "DASHSCOPE_API_KEY must be supplied as a runtime secret." >&2
    exit 1
fi
mkdir -p "${FILE_STORAGE_DIR:-/app/data}"
exec java -jar /app/app.jar "$@"
