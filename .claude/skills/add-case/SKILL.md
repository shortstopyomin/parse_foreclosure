---
name: add-case
description: Add a new court-auction notice (PDF, or 金拍屋 .txt) as a regression fixture — parse it, show the user the extracted 標別/地號/建號/權利範圍/價格 to confirm, record the confirmed values as tests/expected, and fix the parser if anything is wrong. Use when the user gives a new 拍賣公告 PDF or txt, says one parses wrong, or types /add-case.
---

# /add-case `<pdf or txt path>` [`what is wrong`]

Turn one notice file (court PDF, 金拍屋 PDF, or 金拍屋 Big5 .txt) into a permanent regression case. The user's confirmation is the spec: never record values in `tests/expected/` the user has not confirmed.

## 1. Add the fixture

- Copy (don't move, unless it is already in the repo) the file into `tests/fixtures/`, keeping its extension (.pdf / .txt). Name it like the others: `<年度>-<地區><要測的情況>.pdf`, e.g. `115內湖區樓層parse錯誤.pdf`. Ask the user what the case is about if the name doesn't say.
- `./gradlew test` must be green before you start; if not, stop and report.

## 2. Draft and show

- `./gradlew test -PdraftExpected` writes `tests/expected/<name>.json` from the current output (the run fails only on the new snapshot, that's fine).
- Read the file yourself (a txt is Big5: `iconv -f CP950 -t UTF-8 <file>`) (the 附表 pages: 標別, 土地 rows, 建物 rows, 使用情形, 備註) and compare with the draft.
- Show the user a compact table per 標別: 保證金, 合計, 點交, 凶宅/持分/分割變價, then each 地號 (權利範圍, 最低價) and 建號 (權利範圍, 最低價, 樓層/總樓層, 型態, 面積, 未登記). Mark every value you think is wrong and why, citing the PDF text. Also show `warnings` from `./gradlew run --args="--json tests/fixtures/<name>.<pdf|txt>"`.
- Ask the user to confirm or correct. Do not continue until they answer.

## 3. Record the spec

- Edit `tests/expected/<name>.json` to the values the user confirmed (correct ones, not the parser's wrong ones). Keep only fields the user cares about; add fields if they mention others.
- If the user stated a new general rule (not just a fact about this PDF), add it to the 判斷規則 section of `CLAUDE.md` with the date, and a sentence-level case in `src/test/kotlin/RulesTest.kt`.

## 4. Fix the parser (if the expected test now fails)

- Change `src/main/kotlin/Main.kt` until `./gradlew test --tests RegressionTest` passes for the new case.
- Then run all tests. Other fixtures' **expected** tests must stay green — never edit another fixture's expected to make it pass; if a fix seems to require that, stop and ask.
- Snapshot differences in other fixtures: list each changed fixture and field, explain why, and only then `./gradlew test -PupdateSnapshots`.

## 5. Finish

- `./gradlew test -PupdateSnapshots` for the new fixture's snapshot, then `./gradlew test` green.
- If `Main.kt` changed: `./gradlew parserJar` and `./scripts/check-parser-jar.sh`.
- Summarize: fixture added, values confirmed, code changes, other fixtures whose snapshot changed. Commit only if the user asks.
