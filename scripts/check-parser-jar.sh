#!/usr/bin/env bash
# Checks that the committed dist/parser.jar behaves exactly like the current source:
# builds a fresh jar into build/ and compares both jars' --json output on every fixture.
# Fails (exit 1) if dist/parser.jar is stale: run ./gradlew parserJar and commit it.
set -euo pipefail
cd "$(dirname "$0")/.."

LIBS="libs/pdfbox-2.0.31.jar:libs/fontbox-2.0.31.jar:libs/commons-logging-1.2.jar"
FRESH=build/check/parser.jar
mkdir -p build/check
cp dist/parser.jar build/check/committed.jar
./gradlew -q parserJar
mv dist/parser.jar "$FRESH"
cp build/check/committed.jar dist/parser.jar   # leave the working tree untouched

stale=0
for pdf in tests/fixtures/*.pdf tests/fixtures/*.txt; do
  a=$(java -cp "dist/parser.jar:$LIBS" MainKt --json "$pdf" 2>&1 || true)
  b=$(java -cp "$FRESH:$LIBS" MainKt --json "$pdf" 2>&1 || true)
  if [[ "$a" != "$b" ]]; then echo "differs: $pdf"; stale=1; fi
done

if [[ $stale -ne 0 ]]; then
  echo "dist/parser.jar is out of date with src/: run ./gradlew parserJar and commit dist/parser.jar"
  exit 1
fi
echo "dist/parser.jar matches src/ on all fixtures"
