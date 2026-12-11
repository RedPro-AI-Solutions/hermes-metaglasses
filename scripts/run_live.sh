#!/bin/sh
# Gemini Live voice front for the glasses (port 8791). Runs in the Hermes venv.
set -eu
project_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$project_dir"
set -a
. "$project_dir/.env"
GEMINI_API_KEY=$(grep '^GEMINI_API_KEY=' "$HOME/.hermes/.env" | cut -d= -f2- | tr -d "'\"")
set +a
exec "$HOME/.hermes/hermes-agent/venv/bin/python" -m hermes_voice_bridge.live_relay
