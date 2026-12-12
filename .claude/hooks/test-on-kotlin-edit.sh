#!/usr/bin/env bash
# PostToolUse hook: after Claude edits a .kt/.kts file, run the test suite.
# On failure, exit 2 so the list of failed tests is fed back to Claude.
f=$(jq -r '.tool_input.file_path // .tool_response.filePath // empty')
case "$f" in *.kt|*.kts) ;; *) exit 0 ;; esac
cd "${CLAUDE_PROJECT_DIR:-$(dirname "$0")/../..}" || exit 0
out=$(./gradlew test 2>&1) && exit 0
{
  echo "./gradlew test failed after editing $f:"
  echo "$out" | grep -E " FAILED$|^e: |tests completed|: expected .*, was |items, was " | head -60
  echo "Details: build/reports/tests/test/index.html"
} >&2
exit 2
