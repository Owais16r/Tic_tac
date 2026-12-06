#!/usr/bin/env bash
# Starts the game server. Reads settings from .env (see .env.example).
set -euo pipefail
cd "$(dirname "$0")"
[ -d out ] || ./build.sh
exec java -cp out tictactoe.Main
