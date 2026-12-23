# land_number_parse — 法院拍賣公告解析器（PDF、txt）

解析台灣各地方法院民事執行處的**不動產拍賣公告 PDF**（法拍屋、土地），擷取每個**標別**的地號、建號、權利範圍、最低拍賣價格、保證金、點交、凶宅、持分、分割變價等欄位。

也解析**金拍屋**（台灣金融資產服務股份有限公司，TFASC，受法院囑託拍賣；https://www.tfasc.com.tw/Product/BuzRealEstate/?id=6）的公告，兩種格式：
- `.txt`：Big5（CP950）編碼、框線字元（│ ─ ┼）畫的表格，有 `~T40X0L2` 這種排版控制碼。
- PDF：版面和法院公告類似，但表格資料**置中**、價格不寫「元」、地號建號補零（`0062-0002`、`08242-000`）、標別寫成「1標：」、頁尾「第 三 頁 九 組」。

**兩個資料來源，同一種案件（2026-12-13）**：法院公告和金拍屋公告只是兩個資料來源，案件都是各地方法院的強制執行案，同一案件可能兩邊都有。所以：
- 輸出同一份 JSON、同一套判斷規則；只有「讀檔案」的前端依格式不同（`pdfNoticeText`、`txtNoticeText`、`extractTfascCells`）。
- 不要為某個來源另開一套規則或測試；測試依「格式／規則」分層（見「測試」）。
- 同一案件兩邊的 `court` + `caseNumber` 必須相同（見「案號、股別、法院」）。

- 單一 Kotlin 檔：`src/main/kotlin/Main.kt`（PDFBox 2.0.31 讀 PDF，沒有其他執行期相依）。
- 下游：**`api-core`**（另一個 repo）用 subprocess 執行 `dist/parser.jar --json <pdf 或 txt>`，讀 stdout 的 JSON。**JSON 欄位就是對外契約**：改名、刪欄位、改型別都會影響 api-core，務必先問使用者。新增欄位可以。
- 對話用繁體中文。程式註解以中文為主，夾英文。

## 指令

```bash
./gradlew test                     # 全部測試：單元 + 每個 fixture 的 expected/snapshot 回歸
./gradlew test --tests RulesTest   # 只跑某一組
./gradlew test -PupdateSnapshots   # 有意改變輸出時，重產 tests/snapshots，再看 git diff
./gradlew test -PdraftExpected     # 為還沒有 expected 的 fixture 產生草稿（需使用者確認）
./gradlew parserJar                # 重編 dist/parser.jar（改完 Main.kt 一定要做並 commit）
./scripts/check-parser-jar.sh      # 確認 dist/parser.jar 和原始碼行為一致（CI 也跑）
./gradlew run --args="--json tests/fixtures/<檔名>.pdf"   # 看單一 PDF (或 .txt) 的 JSON
./gradlew run --args="tests/fixtures/<檔名>.pdf"          # 看人看的雙語報告；不給檔名則跑 tests/fixtures 全部
```

IntelliJ：從 `build.gradle.kts` 匯入成 Gradle 專案（不要用舊的 `.iml` 模組設定，那會讓 `src/test` 找不到 JUnit）。

`dist/parser.jar` 必須是 Java 8 bytecode（api-core 的 JVM），測試則編成 Java 17（JUnit 6）。見 `build.gradle.kts`。

## 解析流程（`Main.kt`）

```
parseNoticeFile(file)：依副檔名選前端，產生 NoticeText(format, fullText, sortedText, landCells, buildingCells)

PDF 前端 pdfNoticeText
 ├─ PDFTextStripper().getText           → fullText（找投標日時 extractBiddingDateTime）
 ├─ extractPositionSortedText            → 依座標排序的文字（去掉左邊行號、頁碼 PAGE_MARK_LINE）
 └─ positionedLines (Glyph 帶 x,y)
      ├─ 法院：extractLandCells / extractBuildingCells   依表頭 x 座標 (資料靠左) 切出格子
      └─ 金拍屋：extractTfascCells       tokens 切段，每段歸給中心最近的表頭欄位 (資料置中)
txt 前端 txtNoticeText(decodeNoticeText(bytes))
 └─ gridCells 依「│」切欄；表格各欄以空白接成 sortedText，格子直接依欄位取 (土地 10 欄、建物 8 欄)

共用後端 parseNotice(NoticeText)
 ├─ isTfascNotice → 法院案號與股別取主旨 (extractSubjectCourtCase)、tfascCaseNumber、source；價格補「元」(withYuan)；
 │                  建號去補零比對 (normalizeTfascNumber)，輸出換回原字串
 ├─ getAttachmentText                    → 從「附表：」開始
 ├─ splitBatches                         → 依「標別: X」或「1標：」切成 BatchSection（沒標別 → 1 段，batchNumber = null）
 └─ 格子放進 CellPool，各標別依序 take，處理跨行/跨頁的格子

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

JSON 頂層 `caseSource`：案件來源，`court`（地方法院拍賣）或 `tfasc`（金拍屋），網頁前端靠它把兩種案件分開顯示；`court`：執行法院（「臺灣臺北地方法院」，extractCourt）；`source`：`court-pdf` / `tfasc-pdf` / `tfasc-txt`；`tfascCaseNumber`：金拍屋自己的案號（發文字號，「115北金職九字第133號」），法院公告是 null；`tfascGroup`：金拍屋的組別（「九」，見「金拍屋組別」），法院公告是 null。

```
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
- 標別建物面積（`buildingAreaSqm`）= 已登記建物的（樓層面積合計 + 陽台 + 平台）× 權利範圍（實際持有面積）。建物列的 `areaSqm` 另有規則，見下一節。
- 未登記建物不算（第一層未登記部分、未登記建物查封、使用情形說未辦理第一次登記）；**標別內全是未登記建物時**才用未登記建物的面積。
- 權利範圍：全部、1分之1、公同共有1分之1 都是 1；10000分之467（車位）、100分之4（持分）照比例。
- 「X建號為Y建號之增建，因未辦理…」只有主詞 X 是未登記。
- 表格建號帶「暫編」(「暫編449」) 時，內文「暫編449建號建物，係未辦理建築物所有權第一次登記」也算它未登記：比對時去掉「暫編」前綴，輸出的建號仍是「暫編449」(2026-12-12，114-冬山鄉：標別面積 196.78，不含暫編449 的 3.26)。
- 內文用表格「編號」指稱未登記建物（「編號 2建物為編號 1主建物之增建部分，係未辦保存登記之建物」）也算：編號是標別內建物表的列序，只有主詞（編號 2）算（2026-12-13，金拍屋 542 甲標：標別面積 197.61，不含增建 349.93）。`unregisteredItemNumbers`。
- 公設列不算面積（`commonArea: true`、`areaSqm: null`）：建物列寫「共同使用部分」「公設」，或金拍屋樓層面積欄「共有部分：6593.44」（冒號後直接是面積）。備考的「共有部分：新泰段 322建號」是本建物附帶的公設，不是公設列（2026-12-13，金拍屋 344：847 建號含停車位，標別面積 185.54）。`COMMON_AREA_ROW`。
- 「一層」和「夾層一層」是同一層：所在樓層「1」，不是「1~1」（金拍屋 344）。
- 範例：113-信義區，一層 61.27 + 平台 8.19 = 69.46，不含第一層未登記部分 68.49。
- 相關：`Batch.areaBuildings`、`BuildingInfo.owned`、`scopeRatio`、`unregisteredBuildingNumbers`。

### 建物面積的輸出：透天取一層、未登記另記、主要建物（2026-12-19，**契約變更**）
- **`areaSqm` 的意義改了**（使用者確認，api-core 讀到的數字會變）：
  - 透天（`house`）= 面積欄標示「一層」「第一層」（「1層」）那一行的面積，**不乘權利範圍**；不含騎樓、陽台、「第一層未登記部分」。沒有那一行時為 null。
  - 其他型態照舊：（樓層面積合計 + 陽台 + 平台）× 權利範圍。
  - 未登記建物（增建、頂樓加蓋，不論型態）一律 null；公設列 null。
- **未登記部分另外記**：建物的 `unregisteredAreaSqm` / `unregisteredAreaPing` = 該列的一層面積（含「第一層未登記部分」），沒有一層（頂樓加蓋「5層頂: 92.82」）時用樓層面積合計；不乘權利範圍。標別的 `unregisteredAreaSqm` 是加總。
- **主要建物**：標別內第一筆有登記、不是公設的建物（`role: main`），其他有登記的是 `registered`，未登記 `unregistered`，公設 `common-area`。標別 `property` 帶主要建物的 `buNumber`、`scope`、`areaSqm`、樓層、型態。全是未登記時用第一筆未登記建物。
- 標別的 `buildingAreaSqm` **不變**，仍依上面「建物面積」規則（內部用 `ownedAreaSqm`）。
- 範例：115-38240 清水區：556 建號 `main`、一層 48.90；2500 建號（556 的增建）`areaSqm` null、`unregisteredAreaSqm` 25.36；標別面積仍 136.82。114 新莊：507 一層 102.99；1049 只有「第一層未登記部分 28.40」→ 未登記記 28.40。
- 「第二層頂一層未登記部分」的「頂一層」不是房屋層數（114 新莊 1049 原本誤判成 1 層）。
- 相關：`BuildingInfo.areaSqm`、`ownedAreaSqm`、`unregisteredAreaSqm`、`extractFirstFloorArea`、`FIRST_FLOOR_LABEL`、`mainBuilding`、`buildingRole`、`propertyJson`。

### 建物型態：面積欄的項目名稱不算型態關鍵字（2026-12-12）
- 型態依序判斷：關鍵字（透天/別墅 → 透天；電梯/華廈/大廈 → 大樓；公寓）→ 總樓層 ≥ 6 → 大樓 → 總樓層 ≤ 5 時，跨樓層（所在樓層 1~2、面積欄列出多層）→ 透天，單層 → 公寓。
- 關鍵字**不看**面積欄的項目（`名稱: 面積`，例如「電梯樓梯間: 6.14」「騎樓: 15.12」）：那是空間用途，不是建物型態。兩層樓透天常有「電梯樓梯間」。
- 附屬建物欄的空間名稱（電梯樓梯間、電梯間、電梯機房、電梯廳）也不算：名稱和「（15.10平方公尺）」常折成不同行，所以直接比對名稱（2026-12-13，金拍屋 542 甲標 174 建號：4 層樓、1~4 樓 → 透天）。`SPACE_USE_NAME`。
- 範例：115-38240 清水區 556 建號、115 大肚區 25 建號，都是 2 層、所在 1~2 樓、面積欄有電梯樓梯間 → 透天（舊版誤判成電梯大樓）。
- 相關：`determineBuildingTypeWithRule`、`AREA_ITEM`。

### 樓層與型態：第N層未登記部分、整幢／整棟（2026-12-19）
- 面積欄的「第一層未登記部分:」「第1樓層未登記部分:」「第二層未登記部分:」算樓層 N，和「N層:」一樣（所在樓層、跨樓層判斷都用）。
- 使用情形或備註說某建號「整幢」「整棟」（以句為單位，句中指名的建號；句中沒建號且標別只有一筆建物時就是它），那筆建物判為**透天**；但總樓層**超過 5 層且有電梯**（建物列或使用情形、備註寫到電梯）時判為**大樓**。「非整棟」不算。
- 範例：113台北市中正區只有未登記部分.pdf：1491 建號（第一層未登記部分、「列為整幢違建」）→ 透天、所在 1；1492 建號（第一、二層未登記部分、「整棟房屋為木造」）→ 透天、2 層、1~2。舊版沒有任何依據，預設成大樓。
- 未登記建物（增建、頂樓加蓋）自己沒有建築式樣（總樓層）時，**沿用主要建物的總樓層**；它仍是 `unregistered`，不是主要建物。例：114新北市新莊透天二層樓.pdf 的 1049 建號，建築式樣空白，是 507 建號（2 層樓透天）的增建 → 總樓層 2、所在樓層 1。「第二層頂一層」「第二層頂二層」是二樓上的增建，不算 3、4 樓。
- 相關：`UNREGISTERED_FLOOR_SUFFIX`、`wholeBuildingNumbers`、`wholeBuildingType`、`extractFloorInfo`、`inheritMainTotalFloors`。

### 一層樓是透天、建築式樣空白、使用鄰地、頂樓增建（2026-12-23）
- **總樓層只有 1 層的建物判為透天**（平房、1 層鐵皮屋），有沒有登記都一樣。例：`11512_桃園市中壢區.txt` 的 1682 建號（「住家用、1層樓房鋼筋混凝土造」，有登記、主要建物）；`113淡水區pattern旁和未登記建物.pdf` 的 265 建號（1 層鐵皮，239 建號一樓後方的廚房增建，未登記）。舊版依「單層 → 公寓」判成公寓。`buildingTypeRule` 是 `floors=1`。
- **建築式樣沒填（「空白、1層」）時，總樓層以面積欄列出的最高樓層為準**：`11512_桃園市中壢區.txt` 的 1763 建號，面積欄有一到四層、使用情形寫「四樓神明桌」→ 4 層。**建築式樣有寫結構時照建築式樣**：`115-38240台中市清水區發生非自然死亡.pdf` 的 2500 建號「2 層 加強磚造、鐵架造、烤漆板頂」，面積欄雖有「三層: 53.52」，仍是 2 層（使用者確認）。`BLANK_STRUCTURE_FLOORS`。
- **面積欄「第N層使用鄰地○○地號土地部分 面積」算第 N 層**（所在樓層、一層面積、未登記面積都算）。名稱和面積常折行、沒有冒號，比對前先去掉空白（含全形「　」）。例：1763 建號未登記面積 = 一層 13.42 + 第一層使用鄰地86地號 171.33 + 第一層使用鄰地31-6地號 5.73 = **190.48**。`NEIGHBOR_LAND_FLOOR`。
- **頂樓增建：所在樓層一律寫它下面那一層的數字（「5」），另用 `rooftopAddition: true` 標記**（使用者確認，取代舊的「5樓頂未登記」寫法）。理由：`locatedFloor` 其他值都是「3」「1~2」「B1」這種格式，api-core 好比對；「未登記」已由 `unregistered` 表示；但頂樓增建是違建、常無室內樓梯，和五樓那一戶不同，`unregistered` 也分不出是頂樓加蓋還是一樓增建，所以另加欄位。
  - 判斷只看建物列（建築式樣、樓層面積、門牌），不看使用情形：「第五層頂未登記」「5層頂」「第二層頂一層」「頂層:」「頂層增建」「五樓頂樓」。「屋頂突出物」不算。`isRooftopAddition`、`ROOFTOP_ADDITION`。
  - 目前 4 筆：`special_case_只有一個標卻還分標別例如甲標.pdf` 4598（「第五層頂未登記: 81.55」→ 5，舊版「5樓頂未登記」）、`114-新店區建物建號剛好換頁換行_頂層增建部分.pdf` 4126（「頂層: 74.77」→ 5）、`115北金職87_(甲4).pdf` 2431（「第五層頂樓未登記部分」、門牌「五樓頂樓」→ 5，舊版讀成「五樓頂樓頂未登記」）、`114新北市新莊透天二層樓.pdf` 1049（一樓增建加二樓頂上加蓋兩層「第二層頂一層」「第二層頂二層」，所在樓層照先前決定是 1）。
- `115北金職87_(甲4).pdf`：使用情形寫 2015、2016、2017 建號一樓打通、「有兩部電梯」，**型態仍照建物列判**（2015、2017 公寓；2016 在 1~5 樓 → 透天，`areaSqm` 只取一層 8.57），使用情形的電梯不改判大樓（使用者確認維持）。
- 相關：`determineBuildingTypeWithRule`、`extractFloorInfo`、`extractFirstFloorArea`、`BLANK_STRUCTURE_FLOORS`、`NEIGHBOR_LAND_FLOOR`、`isRooftopAddition`、`BuildingInfo.rooftopAddition`。

### 拍賣持分，以標別為單位（2026-11-01）
- 沒有標別編號的公告就是一個標別。
- 只看該標別的使用情形、備註、表格備考：描述中有「應有部分」才算。
- 不算：法條/程序宣告（優先承買「依共有人之應有部分比例共同承買」、「拍賣之應有部分，於核發權利移轉證書前…撤銷拍定」、民法/土地法條文）、假設（如/若/是否）、「全部持分/全部應有部分」（= 整筆拍賣）。
- 備考裡單純的「持分」通常是公設/基地持分，不算；「16174建號基地之應有部分」也是基地持分，不算（`BUILDING_BASE_SHARE`）。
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

### 案號、股別、法院：同一案件不論來源都一樣（2026-12-13）
- 法院案號在**同一法院內**唯一；`court` + `caseNumber` 才是唯一鍵。同一個執行案可能同時出現在法院公告和金拍屋公告，兩邊輸出必須相同。
- `caseNumber` 只有一種寫法：「114年司執字184796號」「113年司執助字002577號」（去「度」「第」，號碼補到 6 位，**不含股別**；「助」是囑託案的字別，要保留）。
- 金拍屋的字別 = 法院字別 + 股別：「司執公字」= 司執 + 公股、「司執助申字」= 司執助 + 申股。股別拿掉放進 `section`（`splitCaseWord`）。（取代 2026-12-12「保留凌」的決定。）
- `section`（股別）必須有值：法院公告取結尾「股別：仁股」，金拍屋取案號字別。
- `court` 統一寫成「臺灣臺北地方法院」（台 → 臺，補「臺灣」；金門、連江是「福建」）。法院公告取標題，金拍屋取主旨的「臺北地方法院案號」。
- 這些由每份 fixture 的 **contract** 測試守著（`RegressionTest.contractProblems`）。相關：`extractSubjectCourtCase`、`splitCaseWord`、`extractCourt`。

### 案件來源要明確區分：金拍屋 vs 地方法院（2026-12-13）
- 網頁前端會把金拍屋和一般地方法院的法拍屋**分開顯示**，所以每份輸出都必須有 `caseSource`：`court` 或 `tfasc`，不能猜、不能空。
- 判斷只看公告標頭（「主旨」之前）的發文機關：「台灣金融資產服務股份有限公司（南部分公司）（拍賣不動產）公告」→ `tfasc`；「臺灣○○地方法院公告」→ `court`。法院公告內文提到這家公司不算。
- `source`（`court-pdf` / `tfasc-pdf` / `tfasc-txt`）是來源加檔案格式，開頭必須和 `caseSource` 一致；`tfascCaseNumber` 只有 `tfasc` 有值。
- 每份 expected 都寫了 `caseSource`，contract 測試檢查上面這些一致性。新增 fixture 時要確認它的來源。
- 相關：`CaseSource`、`caseSourceOf`、`RulesTest` 的「案件來源」。

### 金拍屋組別 `tfascGroup`（2026-12-22）
- 金拍屋投標書要填「組別」。組別就在公告裡，同一份公告寫三次：
  - 發文字號：「115北金職**二**字第71號」，「金職」和「字」中間那個字。
  - PDF 每頁頁尾：「第 一 頁　二 組」。
  - txt 結尾：「組別：二」。
- 為什麼確定這就是組別（使用者 2026-12-22 同意）：
  - 三處寫的都一樣：9 個金拍屋 fixture 全部一致，金拍屋網站實際案件「115士金職二字第7號」的案號欄、公告發文字號、頁尾「二 組」也一致。
  - 「二 組」「二組」「組別：二」是同一個意思：字之間的空格只是排版（頁尾「第 一 頁」也是這樣）。
  - 金拍屋網站的案號欄（列表、案件明細）就是發文字號，帶組別；網站沒有單獨的「組別」欄。放大鏡打開的公告檔名（`115士金職7_(3).pdf`）沒有組別。
  - 2026-12-22 再到網站抽查 5 筆（都是 txt 公告），發文字號和「組別：」全部一致：115士金職九字第5號（九）、115中金職日字第171號（日）、115中金職雨字第176號（雨）、115中金職方字第184號（方）、115中金職平字第199號（平）。網站列表的案號會補零（「第000176號」），公告裡不補。
- 組別不一定是數字（一、二、四、七、九，也有申、巳、未、酉、戌、亥、日、雨、方、平、同、土、正、仁），**存原字**，不轉數字。
- **組別不是股別**：股別（`section`）是法院案號的承辦股（「司執勇字」→ 勇），組別是金拍屋自己的承辦組。同一筆案件組別「二」、股別「勇」。
- 以發文字號為準；取不到才用頁尾或「組別：」。頁尾或「組別：」和發文字號不一致、或完全取不到時，出公告層級警示。
- 法院公告是 null。contract 測試：`tfasc` 必須有組別、`court` 必須是 null、組別要和 `tfascCaseNumber` 的「金職X字」（或「清算X字」）一致。
- 2026-12-22 第二次抽查：新北市 10、桃園市 10、臺中市 10 份公告（16 份 txt、14 份 PDF），**30 份全部一致**，沒有例外寫法：
  - 新北：九、二、四、一、七（士金職、板金職），加清算案仁（士清算、基清算）。
  - 桃園：一、七、九（桃金職）。
  - 臺中：同、土、平、日、雨、方、正（中金職）。臺中的 PDF 抬頭是「台灣金融資產服務股份有限公司**中部分公司**公告」，仍判為金拍屋。
  - 臺北市：網站上（拍賣日在今後 3 個月內）沒有「北金職」案件，用案號搜尋（勾「查案號忽略日期」）也查不到，已結束的案件似乎會下架；臺北以 4 個「北金職」fixture 為準。
  - 頁尾只是「第 一 頁」+ 右下角「X 組」，同一份公告每頁都一樣；txt 一律在最後「組別：X」，沒有頁尾。
  - 同一案號有多個標別時，公告檔名帶標別（`115桃金職89_(甲2).pdf`、`115桃金職97_(乙1).pdf`），組別仍只看發文字號。
- 2026-12-22 第三次抽查：高雄市 10 份（全是 PDF，`115雄金職354_(3).pdf` 等），**全部一致**，組別只有未、酉（「115雄金職未字第354號」頁尾「未 組」、「115雄金職酉字第359號」頁尾「酉 組」）；抬頭是「台灣金融資產服務股份有限公司南部分公司公告」。新竹市、新竹縣：網站字別選單有「竹金職」，但當時列表（拍賣日在今後 3 個月內，共 3007 筆）沒有任何新竹的案件，無法抽查。
- 2026-12-22 第四次抽查：臺南市 10 份（9 份 PDF、1 份 txt），**全部一致**：南金職戌字（451、453、455 號，頁尾「戌 組」）、亥字（459、460、467 號，「亥 組」）、巳字（464、466、472 號，「巳 組」），抬頭「台灣金融資產服務股份有限公司南部分公司公告」；清算案 txt「115士清算仁字第2號」（標的在臺南，士林辦事處承辦）結尾「組別：仁」。桃園市網站上只有 12 件，前次測過 10 件，這次補測另外 2 件（115桃金職七字第79、86號，頁尾「七 組」），12 件全數一致。
- **清算案也有組別**：「115基清算仁字第1號」頁尾「仁 組」，txt「115士清算仁字第6號」結尾「組別：仁」。所以組別是發文字號中「金職」**或「清算」**後面、「字第」前面那個字。清算案（例稿「拍賣公告不動產(清算)」）目前沒有 fixture；其他內容（法院案號、股別）可能不適用，遇到時先問使用者要不要收。
- 相關：`extractTfascGroup`、`TFASC_GROUP_IN_CASE`、`tfascGroupMarks`、`tfascGroupWarnings`。

### 金拍屋網站：案件與公告檔在哪裡（2026-12-22 實際查看）
- 案件列表：https://www.tfasc.com.tw/Product/BuzRealEstate/?id=6 。列表由 JavaScript 載入，要按「搜尋」才有資料；欄位是案號、標別、地址、類別、最低拍價、拍次、日期、點交、點閱數、公告、停拍/更正。**案號欄就是發文字號**（帶組別，號碼補零到 6 位）。
- 案件明細：`/Product/BuzRealEstate/Detail?id=<數字>`。「公告事項」有案號、開標日、點交情形；「公告文件」的放大鏡連到公告檔。
- 公告檔放在 `https://tfasc.blob.core.windows.net/importbulletin/<檔名>`，兩種：
  - PDF：檔名像 `115士金職7_(3).pdf`（案號去掉組別，括號是第幾次拍賣）。
  - txt：檔名像 `11512_16120344.019`，**副檔名不是 .txt**（是數字；觀察到同一組別的副檔名都一樣，像 .001 一、.002 二、.004 四、.013 仁、.019 九、.206 土、.208 雨、.211 方、.212 平、.215 同、.216 日，但這只是觀察，parser 不用它），內容是 Big5 框線文字，和 `tests/fixtures/*.txt` 同一種格式。存成 fixture 時要改成 `.txt`，parser 才會走 txt 前端（`parseNoticeFile` 依副檔名判斷）。
- 這些網址和檔名格式是觀察到的現況，網站改版可能會變；網站資料「僅供參考，如與拍賣公告不符，以公告為準」，所以 parser 只讀公告檔，不讀網站。

### 金拍屋公告（2026-12-12）
- 金拍屋自己的案號（發文字號）放 `tfascCaseNumber`。
- 地號、建號**保留原字串**（「0062-0002」「08242-000」）；只有比對內文（「8242建號」）時去掉補零。
- 權利範圍保留原字串「全部(1分之1)」，換算時是 1。
- 附屬建物的地下層**不算**建物面積。「陽臺(面積：11.52平方公尺)」算陽台。
- 金額可能只有大寫（「玖佰柒拾捌萬元」），`chineseAmountToLong` 換算。開標地點「本公司」換成公司全名。
- 133 號：土地備考「16174建號基地之應有部分」只是說明這筆土地是該建號的基地持分，**不是持分拍賣**（`shareSale: false`，2026-12-13 使用者確認；取代先前算持分的決定）。
- 特別變賣公告（31 號）沒有投標日、開標地點，警示照出。
- 「若有車位，亦不在本公司及臺灣臺南地方法院點交範圍」是車位**不點交**（「不在…點交範圍」是否定，2026-12-13，金拍屋 542 乙、丙標）。`HANDOVER_STATEMENT`。
- PDF 表格的建號完整（「00692-000」）後，同欄位置再出現的數字是門牌折行（「14樓之」接「4」），歸門牌不歸建號（金拍屋 542 丙標）。
- 相關：`isTfascNotice`、`txtNoticeText`、`extractTfascCells`、`normalizeTfascNumber`、`withYuan`、`src/test/kotlin/FormatTest.kt`。

## 測試

| 層級 | 位置 | 用途 |
|---|---|---|
| 單元 | `src/test/kotlin/HelpersTest.kt` | 純函式（權利範圍換算、中文數字、日期、價格…） |
| 格式 | `src/test/kotlin/FormatTest.kt` | 輸入格式的前端：Big5 txt、框線表格、PDF 置中表格切段。**測試依「格式／規則」分層，不依來源分** |
| 規則 | `src/test/kotlin/RulesTest.kt` | 上面的判斷規則，用真實公告的句子 |
| Expected | `tests/expected/<名>.json` | **使用者確認過的規格**：只比對檔案裡寫到的欄位，陣列長度要一樣 |
| Snapshot | `tests/snapshots/<名>.json`、`.report.txt` | 完整輸出；任何改變都會被抓到 |
| Contract | `RegressionTest.contractProblems`（每份 fixture 都跑） | api-core 的契約，不分來源：各層欄位一樣、案號寫法、court/section 有值、價格加總 = 合計。新增 JSON 欄位要加進這裡 |

- **Expected 是規格**：沒有使用者同意，不准為了讓測試通過而改 expected。測試失敗代表 code 改壞了，除非使用者說新行為才是對的。
- **Snapshot 是變化偵測器**：有意的改動用 `-PupdateSnapshots` 重產，並在回報中列出哪些 fixture、哪些欄位變了。
- 每個 `tests/fixtures/*.pdf` 和 `*.txt` 都必須有 expected，否則測試失敗。
- **Contract 的價格加總**（土地＋建物 = 拍賣最低價額合計）目前所有 fixture 都成立。新 fixture 對不上時，先查是不是解析錯（漏列、價格拆行）；確定公告本身就對不上，才問使用者要不要把這條放寬成只出警示。

## 加新功能 / 修 bug 的流程

1. 先跑 `./gradlew test`，確認一開始是綠的。
2. 有新 PDF 或 txt 就用 `/add-case <檔案>`：放進 `tests/fixtures/`、產生草稿、**列給使用者確認**、寫入 expected。
3. 先寫會失敗的測試（新 fixture 的 expected，或 `RulesTest` 的句子），再改 `Main.kt`。
4. `./gradlew test`；snapshot 有變就逐一確認是不是預期的，然後 `-PupdateSnapshots`。
5. `./gradlew parserJar`，commit `dist/parser.jar`。
6. 新的判斷規則要寫進上面的「判斷規則」並加進 `RulesTest`。

## 檔案

- `tests/fixtures/`：樣本公告，檔名就寫著它測的邊界情況（例：`114-新店區建物建號剛好換頁換行_頂層增建部分.pdf`、`113-苓1雅區地下一樓和地下二樓B1B2.pdf`）。
- `docs/台北地方法院投標單Taipei_bidding_form.PDF`：投標單樣本（不是拍賣公告，不是 fixture）。根目錄的 png/jpeg 是 UI 與資料關係的說明圖。
- `libs/`：PDFBox jar，Gradle 編譯和 api-core 執行都用這裡的，版本必須一致。
- `.claude/skills/add-case/`：新增 fixture 的 skill。
