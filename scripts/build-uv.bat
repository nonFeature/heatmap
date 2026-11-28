@echo off
cd /d "%~dp0.."
uv run --python 3.11 build.py --no-lint %*
