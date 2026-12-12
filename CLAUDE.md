# land_number_parse — 法院拍賣公告 PDF 解析器

解析台灣各地方法院民事執行處的**不動產拍賣公告 PDF**（法拍屋、土地），擷取每個**標別**的地號、建號、權利範圍、最低拍賣價格、保證金、點交、凶宅、持分、分割變價等欄位。

- 單一 Kotlin 檔：`src/main/kotlin/Main.kt`（PDFBox 2.0.31 讀 PDF，沒有其他執行期相依）。
- 下游：**`api-core`**（另一個 repo）用 subprocess 執行 `dist/parser.jar --json <pdf>`，讀 stdout 的 JSON。**JSON 欄位就是對外契約**：改名、刪欄位、改型別都會影響 api-core，務必先問使用者。新增欄位可以。
- 對話用繁體中文。程式註解以中文為主，夾英文。

## 指令

```bash
./gradlew test                     # 全部測試：單元 + 每個 fixture 的 expected/snapshot 回歸
./gradlew test --tests RulesTest   # 只跑某一組
./gradlew test -PupdateSnapshots   # 有意改變輸出時，重產 tests/snapshots，再看 git diff
./gradlew test -PdraftExpected     # 為還沒有 expected 的 fixture 產生草稿（需使用者確認）
./gradlew parserJar                # 重編 dist/parser.jar（改完 Main.kt 一定要做並 commit）
./scripts/check-parser-jar.sh      # 確認 dist/parser.jar 和原始碼行為一致（CI 也跑）
./gradlew run --args="--json tests/fixtures/<檔名>.pdf"   # 看單一 PDF 的 JSON
./gradlew run --args="tests/fixtures/<檔名>.pdf"          # 看人看的雙語報告；不給檔名則跑 tests/fixtures 全部
```

IntelliJ：從 `build.gradle.kts` 匯入成 Gradle 專案（不要用舊的 `.iml` 模組設定，那會讓 `src/test` 找不到 JUnit）。

`dist/parser.jar` 必須是 Java 8 bytecode（api-core 的 JVM），測試則編成 Java 17（JUnit 6）。見 `build.gradle.kts`。

## 解析流程（`Main.kt`）

```
PDF
 ├─ PDFTextStripper().getText           → fullText（找投標日時 extractBiddingDateTime）
 ├─ extractPositionSortedText            → 依座標排序的文字（去掉左邊行號、頁碼）
 │    ├─ getAttachmentText               → 從「附表：」開始
 │    └─ splitBatches                    → 依「標別: X」切成 BatchSection（沒標別 → 1 段，batchNumber = null）
 └─ positionedLines (Glyph 帶 x,y)
      ├─ extractLandCells                → 依欄位 x 座標切出土地表格的格子（地號/權利範圍/價格）
      └─ extractBuildingCells            → 建物表格的格子
           （放進 CellPool，各標別依序 take，處理跨行/跨頁的格子）

每個 BatchSection → parseBatch：
  parseLandLocations   土地：地號、權利範圍、最低價
  parseBuildings       建物：建號、門牌、樓層 (extractFloorInfo)、型態 (determineBuildingTypeWithRule)、面積 (extractBuildingArea)
  unregisteredBuildingNumbers  使用情形/備註說是未登記的建號
  extractDeposit / extractMinimalPriceTotal / extractCaseNumberAndOwner
  determineHandover    點交（整體 / 停車位 / 共有部分）
  scanUnnaturalDeath   凶宅
  findStatement(PARTITION_SALE) + partitionSaleType   分割變價拍賣
  findShareSaleStatements + shareSaleTargets          持分拍賣
  computeBatchWarnings 給人工檢查的警示（缺值、合計對不上…）

Notice（整份公告）→ noticeJson（`--json`）/ renderReport（主控台雙語報告，也放在 JSON 的 `report`）
```

資料模型：`Notice` → `batches: List<Batch>` → `landResults: List<LandLocation>`、`buildingResults: List<BuildingInfo>`。JSON 中土地和建物是兩個獨立陣列，**不輸出**建物與土地的對應（`linkBuildingsToLand` 只給主控台顯示用）。

## 判斷規則（使用者確認過的，改動前先問）

每條都有 `RulesTest` 或 fixture expected 守著。

### 權利範圍會跨行（2026-10-15）
附表的權利範圍格子常被折成好幾行（「公同共有7」/「91000分之」/「1528」、「4分之1(公」/「同共有)」、「9600分之1」/「35」），要讀**整格**，包括「公同共有」，不能只取 X分之Y。舊版曾把 9600分之135 讀成 9600分之1。相關：`extractSplitRightScope`、`isCompleteRightScope`、`extractLandCells`。改這裡要跑全部 fixture，比對有變的列。

**「萬」寫法（2026-12-12）**：權利範圍可能寫成「96萬分之462」(= 960000分之462，114-新店區)。輸出的權利範圍**保留原字串**「96萬分之462」，只有換算比例 (`scopeRatio` / `scopeNumber`) 時才把萬當 10000。

### 凶宅：無法明確確認就是「否」（2026-10-15）
- **不是凶宅**：只是疑似/傳聞（疑似、聽說、傳聞、未經證實）；查證死亡地點在別處（死亡地點係…療養院非本件拍賣標的）；事件在別戶（7樓(非本件拍賣標的)曾有自殺事件）；例行說明（並無發生非自然死亡）。
- **是凶宅**：明確陳述，包括當事人用「稱」的陳述（大肚：據現住人稱…燒炭自殺），或法院說明（苓雅：本件標的房屋曾發生過非自然死亡情事）。
- 被推翻或無法確認的句子要放進警示。冬山、清水、大肚、苓雅四個 fixture 必須維持是凶宅；中山（非本拍賣標的）、松山（查證推翻）必須是否。
- 相關：`scanUnnaturalDeath`。

### 建物面積（2026-10-21）
- 標別建物面積 = 已登記建物的（樓層面積合計 + 陽台 + 平台）× 權利範圍（實際持有面積）。
- 未登記建物不算（第一層未登記部分、未登記建物查封、使用情形說未辦理第一次登記）；**標別內全是未登記建物時**才用未登記建物的面積。
- 權利範圍：全部、1分之1、公同共有1分之1 都是 1；10000分之467（車位）、100分之4（持分）照比例。
- 「X建號為Y建號之增建，因未辦理…」只有主詞 X 是未登記。
- 表格建號帶「暫編」(「暫編449」) 時，內文「暫編449建號建物，係未辦理建築物所有權第一次登記」也算它未登記：比對時去掉「暫編」前綴，輸出的建號仍是「暫編449」(2026-12-12，114-冬山鄉：標別面積 196.78，不含暫編449 的 3.26)。
- 範例：113-信義區，一層 61.27 + 平台 8.19 = 69.46，不含第一層未登記部分 68.49。
- 相關：`Batch.areaBuildings`、`BuildingInfo.owned`、`scopeRatio`、`unregisteredBuildingNumbers`。

### 建物型態：面積欄的項目名稱不算型態關鍵字（2026-12-12）
- 型態依序判斷：關鍵字（透天/別墅 → 透天；電梯/華廈/大廈 → 大樓；公寓）→ 總樓層 ≥ 6 → 大樓 → 總樓層 ≤ 5 時，跨樓層（所在樓層 1~2、面積欄列出多層）→ 透天，單層 → 公寓。
- 關鍵字**不看**面積欄的項目（`名稱: 面積`，例如「電梯樓梯間: 6.14」「騎樓: 15.12」）：那是空間用途，不是建物型態。兩層樓透天常有「電梯樓梯間」。
- 範例：115-38240 清水區 556 建號、115 大肚區 25 建號，都是 2 層、所在 1~2 樓、面積欄有電梯樓梯間 → 透天（舊版誤判成電梯大樓）。
- 相關：`determineBuildingTypeWithRule`、`AREA_ITEM`。

### 拍賣持分，以標別為單位（2026-11-01）
- 沒有標別編號的公告就是一個標別。
- 只看該標別的使用情形、備註、表格備考：描述中有「應有部分」才算。
- 不算：法條/程序宣告（優先承買「依共有人之應有部分比例共同承買」、「拍賣之應有部分，於核發權利移轉證書前…撤銷拍定」、民法/土地法條文）、假設（如/若/是否）、「全部持分/全部應有部分」（= 整筆拍賣）。
- 備考裡單純的「持分」通常是公設/基地持分，不算。
- 持分比例：第一筆建物是持分就用它的權利範圍，否則用第一筆持分的列（先建物，再土地）。
- 每列的 `shareSale` 依說法講的種類：「拍賣**建物**所有權之應有部分」只涵蓋建物，土地即使權利範圍是分數也不算持分（2026-12-12，114-台北市中正區公寓一樓：土地 400分之4 否、建物 100分之4 是）；講土地/基地只涵蓋土地；「不動產之應有部分」兩者都算；指名地號/建號的只涵蓋那幾筆。相關：`shareSaleTargets`。
- 相關：`SHARE_SALE`、`SHARE_LEGAL_DECLARATION`、`findShareSaleStatements`、`Batch.shareScope`。

### 分割變價拍賣分兩種（2026-11-01）
- 遺產分割變價拍賣（`estate`）和共有物分割變價拍賣（`co-ownership`）要分開判斷。
- **只看該標別的使用情形和備註，不看主旨**（用主旨過濾會漏掉太多）。
- 是否為分割變價：變價分割共有物、拍賣共有物全部持分、裁判/判決分割、民法第823/824/830/1164條等（假設語氣不算）。
- 哪一種：出現民法第830/1151/1164條、遺產（不含遺產稅）、繼承人間、公同共有物 → 遺產分割；其餘 → 共有物分割。「本件係變價分割共有物，依民法第830條…」算遺產分割。
- 不是訊號：只有「共有人有優先承買權」（持分拍賣依土地法34條之1也會有）；權利範圍寫公同共有。
- 「繼承持分拍賣」（繼承人繼承來的應有部分被拍賣）是持分拍賣，不是分割變價。例：113 信義虎林，主旨寫分割遺產，但內文只有 824 + 共有物全部持分 → 共有物分割。
- 相關：`PARTITION_SALE`、`ESTATE_PARTITION`、`partitionSaleType`。

## 測試

| 層級 | 位置 | 用途 |
|---|---|---|
| 單元 | `src/test/kotlin/HelpersTest.kt` | 純函式（權利範圍換算、中文數字、日期、價格…） |
| 規則 | `src/test/kotlin/RulesTest.kt` | 上面的判斷規則，用真實公告的句子 |
| Expected | `tests/expected/<名>.json` | **使用者確認過的規格**：只比對檔案裡寫到的欄位，陣列長度要一樣 |
| Snapshot | `tests/snapshots/<名>.json`、`.report.txt` | 完整輸出；任何改變都會被抓到 |

- **Expected 是規格**：沒有使用者同意，不准為了讓測試通過而改 expected。測試失敗代表 code 改壞了，除非使用者說新行為才是對的。
- **Snapshot 是變化偵測器**：有意的改動用 `-PupdateSnapshots` 重產，並在回報中列出哪些 fixture、哪些欄位變了。
- 每個 `tests/fixtures/*.pdf` 都必須有 expected，否則測試失敗。

## 加新功能 / 修 bug 的流程

1. 先跑 `./gradlew test`，確認一開始是綠的。
2. 有新 PDF 就用 `/add-case <pdf>`：放進 `tests/fixtures/`、產生草稿、**列給使用者確認**、寫入 expected。
3. 先寫會失敗的測試（新 fixture 的 expected，或 `RulesTest` 的句子），再改 `Main.kt`。
4. `./gradlew test`；snapshot 有變就逐一確認是不是預期的，然後 `-PupdateSnapshots`。
5. `./gradlew parserJar`，commit `dist/parser.jar`。
6. 新的判斷規則要寫進上面的「判斷規則」並加進 `RulesTest`。

## 檔案

- `tests/fixtures/`：樣本公告，檔名就寫著它測的邊界情況（例：`114-新店區建物建號剛好換頁換行_頂層增建部分.pdf`、`113-苓1雅區地下一樓和地下二樓B1B2.pdf`）。
- `docs/台北地方法院投標單Taipei_bidding_form.PDF`：投標單樣本（不是拍賣公告，不是 fixture）。根目錄的 png/jpeg 是 UI 與資料關係的說明圖。
- `libs/`：PDFBox jar，Gradle 編譯和 api-core 執行都用這裡的，版本必須一致。
- `.claude/skills/add-case/`：新增 fixture 的 skill。
