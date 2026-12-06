#!/usr/bin/env bash
# Verifies your GEMINI_API_KEY with one real request and tells you exactly what happens.
set -euo pipefail
cd "$(dirname "$0")"
[ -d out ] || ./build.sh
java -cp out tictactoe.GeminiCheck
