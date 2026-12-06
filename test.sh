#!/usr/bin/env bash
# Runs all Java unit + integration tests (no external libraries needed).
set -euo pipefail
cd "$(dirname "$0")"
./build.sh >/dev/null
rm -rf out-test && mkdir out-test
javac --release 17 -encoding UTF-8 -cp out -d out-test $(find src/test/java -name '*.java')
java -cp out:out-test tictactoe.AllTests
