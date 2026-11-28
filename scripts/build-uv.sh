#!/usr/bin/env bash
set -e
cd "$(dirname "$0")/.."
uv run --python 3.11 build.py --no-lint "$@"
