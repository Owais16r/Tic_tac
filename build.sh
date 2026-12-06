#!/usr/bin/env bash
# Compiles the server (needs a JDK 17+). Output: out/  and  dist/tictactoe.jar
set -euo pipefail
cd "$(dirname "$0")"
rm -rf out dist && mkdir -p out dist
javac --release 17 -encoding UTF-8 -Xlint:all -d out $(find src/main/java -name '*.java')
jar cfe dist/tictactoe.jar tictactoe.Main -C out .
echo "Build OK  ->  out/  and  dist/tictactoe.jar"
