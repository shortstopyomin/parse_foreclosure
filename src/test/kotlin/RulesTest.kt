import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

/**
 * The domain rules in CLAUDE.md ("判斷規則"), each pinned with sentences from real notices.
 * If one of these fails, the rule changed: confirm with the user before editing the test.
 */
class RulesTest {

    // ---- 案號、股別、法院：同一案件不論從哪個來源來，caseNumber 都一樣 (2026-12-13) ----
    // 法院 PDF「114年司執字184796號」+「股別：公股」；金拍屋「114年度司執公字第184796號」(字別 = 法院字別 + 股別)

    @Test
    fun `court case number comes from the subject, written like court PDFs`() {
        val subject = "主旨：公告以投標方法拍賣本公司 115 北金職九字第 133 號（臺灣臺\n北地方法院案號：114 年度司執助申字第 19489 號）給付票款"
        // 字別「司執助申」= 法院字別「司執助」(囑託) + 申股：案號和法院 PDF 一樣不含股別，股別另外放
        assertEquals(Pair("114年司執助字019489號", "申"), extractSubjectCourtCase(subject))
        assertEquals("115北金職九字第133號", extractTfascCaseNumber("發 文 字 號 ： 115北金職九字第 133號"))
    }

    @Test
    fun `the 股 in a TFASC case word is split off`() {
        // 同一案件：法院 PDF「114年司執字184796號」、金拍屋「114年度司執公字第184796號」
        assertEquals(Pair("司執", "公"), splitCaseWord("司執公"))
        assertEquals(Pair("司執助", "申"), splitCaseWord("司執助申"))
        assertEquals(Pair("司執", ""), splitCaseWord("司執"))
        assertEquals("114年司執字184796號", normalizeCaseNumber("114", splitCaseWord("司執公").first, "184796"))
    }

    @Test
    fun `court is written in full`() {
        assertEquals("臺灣臺北地方法院", extractCourt("臺灣臺北地方法院公告（稿）", tfasc = false))
        assertEquals("臺灣臺中地方法院", extractCourt("臺 灣 臺 中 地 方 法 院 不動產拍賣公告", tfasc = false))
        assertEquals("臺灣新北地方法院", extractCourt("本公司115板金職二字第151號（新北地方法院案號：114年度司執凌字第176422號）", tfasc = true))
        assertEquals("臺灣臺北地方法院", extractCourt("（台北地方法院案號：114年度", tfasc = true))
        // 133 號主旨：法院名稱在「臺灣臺」和「北地方法院」之間換行
        assertEquals("臺灣臺北地方法院", extractCourt("號（臺灣臺\n北地方法院案號：114 年度司執助申字第 19489 號）", tfasc = true))
        assertEquals("福建金門地方法院", extractCourt("福建金門地方法院公告", tfasc = false))
        assertEquals("", extractCourt("台灣金融資產服務股份有限公司公告", tfasc = true))
    }

    // ---- 案件來源：金拍屋 vs 地方法院 (網頁前端分開顯示，2026-12-13) ----

    @Test
    fun `案件來源 - decided by the issuer in the heading, not by any mention in the body`() {
        assertEquals(CaseSource.TFASC, caseSourceOf("例稿：3-3-TFASC-001 拍賣公告(1-3拍)\n台灣金融資產服務股份有限公司公告（第一次拍賣）\n發 文 字 號 ： 115北金職九字第 133號\n主旨：公告以投標方法拍賣本公司"))
        assertEquals(CaseSource.TFASC, caseSourceOf("例稿名稱：台灣金融資產服務股份有限公司拍賣不動產公告\n（特別變賣程序）\n主旨：應買人得自本公告之日"))
        assertEquals(CaseSource.TFASC, caseSourceOf("台灣金融資產服務股份有限公司南部分公司拍賣不動產公告（特別變賣程序）發文字號：115橋金職申字第344號主旨："))
        assertEquals(CaseSource.COURT, caseSourceOf("臺灣臺北地方法院公告（稿）\n發文字號：北院信111司執辰字第144264號\n主旨：公告以現場投標方法拍賣本院"))
        // 法院公告內文提到這家公司，仍是法院拍賣
        assertEquals(CaseSource.COURT, caseSourceOf("臺灣臺北地方法院公告（稿）\n主旨：公告拍賣本院案件。\n說明：本件前經本院囑託台灣金融資產服務股份有限公司拍賣未拍定。"))
    }

    // ---- 金拍屋組別：發文字號、頁尾、txt「組別：」三處一致 (2026-12-22) ----

    @Test
    fun `組別 - taken from the 發文字號, kept as the character`() {
        assertEquals("二", extractTfascGroup("115北金職二字第71號", ""))
        assertEquals("九", extractTfascGroup("115北金職九字第133號", ""))
        assertEquals("申", extractTfascGroup("115橋金職申字第344號", ""))
        assertEquals("巳", extractTfascGroup("115南金職巳字第542號", ""))
        // 金拍屋網站 2026-12-22 抽查的案件：組別也有日、雨、方、平
        assertEquals("日", extractTfascGroup("115中金職日字第171號", ""))
        assertEquals("雨", extractTfascGroup("115中金職雨字第000176號", ""))
        assertEquals("九", extractTfascGroup("115士金職九字第5號", ""))
        // 2026-12-22 抽查新北、桃園、台中 30 份公告：還有四、七、同、土、正；清算案「115基清算仁字第1號」頁尾「仁 組」
        assertEquals("七", extractTfascGroup("115桃金職七字第55號", ""))
        assertEquals("同", extractTfascGroup("114中金職同字第122號", ""))
        assertEquals("仁", extractTfascGroup("115基清算仁字第1號", ""))
        assertEquals("酉", extractTfascGroup("115雄金職酉字第359號", ""))
        assertEquals("戌", extractTfascGroup("115南金職戌字第451號", ""))
        assertEquals("亥", extractTfascGroup("115南金職亥字第459號", "第 一 頁 亥 組"))
        assertEquals("未", extractTfascGroup("", "第 一 頁                未 組"))
        // 發文字號取不到時，用頁尾 (字之間的空格只是排版) 或 txt 結尾的「組別：」
        assertEquals("九", extractTfascGroup("", "第 一 頁 九 組"))
        assertEquals("二", extractTfascGroup("", "組別：二"))
    }

    @Test
    fun `組別 - footer and 組別 line must agree with the 發文字號`() {
        assertEquals(emptyList<String>(), tfascGroupWarnings("二", "發文字號：115士金職二字第7號\n第 一 頁　　二 組\n組別：二"))
        assertTrue(tfascGroupWarnings("二", "第 一 頁 九 組").single().contains("不一致"))
        assertTrue(tfascGroupWarnings("", "").single().contains("組別"))
        // 「第 一 頁」本身不是組別
        assertEquals(listOf("申"), tfascGroupMarks("第 一 頁 申 組\n第 二 頁 申 組"))
    }

    @Test
    fun `全部(1分之1) is a complete whole scope`() {
        assertTrue(isCompleteRightScope("全部(1分之1)"))
        assertTrue(isWholeScope("全部(1分之1)"))
        assertEquals(0, BigDecimal.ONE.compareTo(scopeRatio("全部(1分之1)")))
    }

    @Test
    fun `the contract rejects a case number that still carries the 股`() {
        val notice = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"caseNumber":"114年司執公字184796號","court":"臺灣臺北地方法院","tfascCaseNumber":"115北金職一字第31號",
               "source":"tfasc-pdf","owner":null,"biddingDateTime":null,"openingPlace":null,"section":"公","warnings":[],"batches":[]}"""
        ).let { it as kotlinx.serialization.json.JsonObject }
        val problems = RegressionTest.contractProblems(notice)
        assertTrue(problems.any { it.startsWith("caseNumber") }, problems.toString())
    }

    // ---- 凶宅：無法明確確認的，一律判定為非凶宅 ----

    private fun isUnnaturalDeath(text: String) = scanUnnaturalDeath(text).evidence.isNotEmpty()

    @Test
    fun `凶宅 - explicit statements count, including a party's report with 稱`() {
        assert(isUnnaturalDeath("據現住人稱，曾有親屬在建物二樓房間服藥及燒炭自殺。"))
        assert(isUnnaturalDeath("五、本件標的房屋曾發生過非自然死亡情事，請投標人留意。"))
    }

    @Test
    fun `凶宅 - suspected or rumoured is not 凶宅`() {
        assert(!isUnnaturalDeath("該屋疑似有發生過非自然死亡情事。"))
        val scan = scanUnnaturalDeath("聽說是房屋內有人上吊。")
        assertEquals("", scan.evidence)
        assertNotEquals("", scan.uncertain, "an uncertain sentence is kept for a warning")
    }

    @Test
    fun `凶宅 - another unit or a death verified elsewhere is not 凶宅`() {
        assert(!isUnnaturalDeath("經訪查總幹事稱10幾年前7樓(非本件拍賣標的)曾有自殺事件。"))
        val scan = scanUnnaturalDeath(
            "另有其妹在屋內自殺身亡情事，惟經本院向戶政機關函查，死亡登記申請書上記載死亡地點係臺北市臺灣療養院非本件拍賣標的。"
        )
        assertEquals("", scan.evidence)
        assertNotEquals("", scan.rebutted, "a rebutted sentence is kept for a warning")
    }

    @Test
    fun `凶宅 - routine disclaimers are not 凶宅`() {
        assert(!isUnnaturalDeath("本件建物並無發生非自然死亡情形。"))
    }

    // ---- 分割變價拍賣：遺產分割 vs 共有物分割，只看使用情形/備註 ----

    @Test
    fun `分割變價 - 民法第830條 or 遺產 means estate`() {
        assertEquals(PartitionSaleType.ESTATE, partitionSaleType("本件係變價分割共有物，依民法第830條第2項準用第824條第7項規定"))
        assertEquals(PartitionSaleType.ESTATE, partitionSaleType("本件係分割遺產之變價拍賣"))
        assertEquals(PartitionSaleType.ESTATE, partitionSaleType("依民法第８３０條")) // full-width digits
    }

    @Test
    fun `分割變價 - otherwise co-ownership, and 遺產稅 is not an estate signal`() {
        assertEquals(PartitionSaleType.CO_OWNERSHIP, partitionSaleType("本件係變價分割共有物，依民法第824條，共有人有優先承買權"))
        assertEquals(PartitionSaleType.CO_OWNERSHIP, partitionSaleType("拍賣共有物全部持分，欠繳遺產稅由拍定人自理"))
    }

    // ---- 點交 ----

    @Test
    fun `點交 - parking and common area get their own verdict`() {
        val r = determineHandover("如備註或使用情形欄所示", "拍定後依現況點交，共有部分及停車位則均不點交。")
        assertEquals("點交", r.handover)
        assertEquals("不點交", r.parking)
        assertEquals("不點交", r.commonArea)
    }

    @Test
    fun `點交 - only part handed over is 部分點交`() {
        val r = determineHandover(
            "如備註或使用情形欄所示",
            "拍定後僅建物點交，但如有其他依法不能點交之情事，本院得不點交，其餘部分不點交。"
        )
        assertEquals("部分點交", r.handover)
    }

    // ---- 拍賣持分：說法講哪一種就只涵蓋哪一種 ----

    private fun shareTargetsOf(text: String) = shareSaleTargets(findShareSaleStatements(text))
    private val land = LandLocation("1", "臺北市", "中正區", "", "", "4", rightScope = "400分之4")
    private val building = BuildingInfo("1", "392", "", rightScope = "100分之4")

    @Test
    fun `持分 - 拍賣建物所有權之應有部分 covers buildings only, not land`() {
        // 114-台北市中正區公寓一樓：土地 400分之4 不是持分拍賣
        val t = shareTargetsOf("本件係拍賣建物所有權之應有部分，故拍定後不點交，建物共有人有優先承買權。")
        assert(t.coversBuilding(building))
        assert(!t.coversLand(land))
    }

    @Test
    fun `持分 - 不動產之應有部分 covers both, and a whole-scope row is never a share`() {
        val t = shareTargetsOf("本件係拍賣不動產之應有部分。")
        assert(t.coversBuilding(building))
        assert(t.coversLand(land))
        assert(!t.coversBuilding(building.copy(rightScope = "全部")))
    }

    @Test
    fun `持分 - 備考的某建號基地之應有部分 is the building's land share, not a share sale`() {
        // 金拍屋 133：土地備考說明這筆是 16174 建號的基地持分，使用者確認不是持分拍賣 (2026-12-13)
        assertEquals(emptyList<ShareSaleStatement>(), findShareSaleStatements("16174建號基地之應有部分"))
        assertEquals(emptyList<ShareSaleStatement>(), findShareSaleStatements("16189 建號基地應有部分"))
        // 法院公告的「本件係拍賣建物及其基地之應有部分」仍是持分拍賣
        assertEquals(1, findShareSaleStatements("二、本件係拍賣建物及其基地之應有部分，拍定後不點交。").size)
    }

    // ---- 建物型態 ----

    @Test
    fun `建物型態 - 電梯樓梯間 in the area column is not an elevator building`() {
        // 115-38240 清水區 556 建號：兩層樓透天，面積欄有「電梯樓梯間」
        val block = """
            1 556 臺中市清水區武 住 商 一層: 48.90 全部 1,588,000元 477,000元
            08-20地號 強 磚 騎樓: 15.12
            -------------- 造 、 2 電梯樓梯間: 6.14
            臺中市清水區秀 層樓 合計: 136.82
        """.trimIndent()
        assertEquals("house" to "floors<=5:multi-floor", determineBuildingTypeWithRule(2, "1~2", block))
    }

    @Test
    fun `建物型態 - 電梯 written as the building's description still counts`() {
        assertEquals("elevator" to "keyword:電梯", determineBuildingTypeWithRule(5, "3", "鋼筋混凝土造 電梯大樓 三層: 80.12"))
        assertEquals("elevator" to "keyword:華廈", determineBuildingTypeWithRule(4, "2", "住家用 華廈 二層: 70.00"))
    }

    @Test
    fun `建物型態 - 電梯樓梯間 in the annex column is not an elevator building`() {
        // 金拍屋 542 甲標 174 建號：4 層樓，附屬建物「電梯樓梯間（15.10平方公尺）」名稱與面積折成兩行 → 透天
        val block = """
            1 00174- 臺南市佳里區佛天 4層樓 一層：46.30 陽台（8.79 全部 13,900,000
            000 ---------------- 房、鋼 二層：47.02 平方公尺）
            臺南市佳里區文化 筋混凝 三層：47.75 電梯樓梯間
            路 607巷 3號 土造、 四層：47.75 （15.10平
        """.trimIndent()
        assertEquals("house" to "floors<=5:multi-floor", determineBuildingTypeWithRule(4, "1~4", block))
    }

    // ---- 樓層、公設列、未登記、車位點交 (金拍屋 344、542，2026-12-13) ----

    @Test
    fun `樓層 - 夾層一層 is the same floor as 一層`() {
        assertEquals(Pair(15, "1"), extractFloorInfo("15層鋼筋混凝土造\n一層：147.67\n夾層一層：37.87\n合計：185.54"))
    }

    @Test
    fun `公設列 - 共有部分 followed by an area is a common-area row, followed by a 建號 it is not`() {
        assertTrue(COMMON_AREA_ROW.containsMatchIn("2 00847- 高雄市仁武區慈惠 共有部分：6593.44 10000分 7,840,000"))
        assertTrue(!COMMON_AREA_ROW.containsMatchIn("(一)共有部分：新泰段 322建號含停車編號 333。"))
        assertTrue(!COMMON_AREA_ROW.containsMatchIn("共有部分：路東段 765建號 1528.32平方公尺"))
    }

    @Test
    fun `未登記 - 編號 N建物 in the text is the Nth building row`() {
        // 金拍屋 542 甲標：編號 1 是被增建的主建物，不算
        assertEquals(setOf("2"), unregisteredItemNumbers("七、編號 2建物為編號 1主建物之增建部分，係未辦保存登記之建物，拍定後就該增建部份…"))
        assertEquals(emptySet<String>(), unregisteredItemNumbers("六、編號 2建物為編號 1主建物之增建部分，為抵押權效力所及。"))
    }

    @Test
    fun `點交 - 不在…點交範圍 means not handed over`() {
        val r = determineHandover("點交", "七、若有車位，亦不在本公司及臺灣臺南地方法院點交範圍，請應買人注意。")
        assertEquals("不點交", r.parking)
    }

    @Test
    fun `點交 - 不涉及點交 is 不點交, also when the field itself is a wrapped sentence`() {
        val sentence = "又本件係拍賣系爭土地之應有部分，況本件非屬於強制執行法之拍賣程序，拍定後不涉及點交。"
        assertEquals("不點交", determineHandover("如備註或使用情形欄所示", sentence).handover)

        // 點交情形欄直接寫整句，折行斷在「點」「交」之間
        val field = extractHandover("點交情形 點交否: " + sentence.replace("點交。", "點\n交。") + "\n使用情形 一、空地。\n")
        assertEquals(sentence, field)
        assertEquals("不點交", determineHandover(field, "一、空地。").handover)
    }

    /** 欄位寫「如備註或使用情形欄所示」時，內文實際出現過的點交用語 (47 份 fixture 加其他公告，2026-12-29 統計)。 */
    @Test
    fun `點交 - every wording seen in real notices`() {
        val wordings = mapOf(
            "點交" to listOf(
                "拍定後點交", "拍後點交", "本件拍定後點交之", "故拍定後點交", "建物於拍定後點交", "故建物部分拍定後點交", "㈠2505建號拍定後點交",
                "拍定後依現況點交", "拍定後按現況點交", "是本件仍於拍定後依現況點交", "拍定後建物按債務人占有現況點交", "依法仍予點交", "方為點交"
            ),
            "不點交" to listOf(
                "拍定後不點交", "本件於拍定後不點交", "拍定後均不點交", "拍定後仍不點交", "其餘部分不點交", "反之則不點交",
                "土地：609-8地號土地為坐落基地不點交", "拍定後不涉及點交", "亦不在本公司及臺灣臺南地方法院點交範圍",
                // 尚未在樣本中看到，但意思明確的否定
                "拍定後不予點交", "拍定後無法點交", "拍定後無法依現況點交", "本院不負責點交", "拍定後毋庸點交", "拍定後不涉及點交問題"
            ),
            "部分點交" to listOf("拍定後僅建物點交", "拍定後部分點交")
        )
        for ((verdict, texts) in wordings) for (text in texts) {
            val r = determineHandover("如備註或使用情形欄所示", "一、$text。")
            assertEquals(verdict, r.handover, text)
            assertEquals(emptyList<String>(), r.warnings, text)
        }
    }

    @Test
    fun `點交 - unknown wording is never guessed as 點交`() {
        val r = determineHandover("如備註或使用情形欄所示", "一、本件拍定後另案處理點交。")
        assertEquals("", r.handover)
        assertTrue(r.warnings.any { "不認得的點交說法" in it })
    }

    @Test
    fun `點交 - questions, conditions, discretion and nouns are not verdicts`() {
        for (text in listOf("是否點交請自行查明", "但如有其他依法不能點交之情事", "本院得不點交", "點交與否請自行查明", "拍定後點交費用由拍定人負擔")) {
            val r = determineHandover("點交", "一、$text。")
            assertEquals(emptyList<String>(), r.evidence, text)
            assertEquals(emptyList<String>(), r.warnings, text)
        }
    }

    @Test
    fun `點交 - field without 點交否 is read too`() {
        // 115板金職324_新北市泰山區_金拍屋_有標別.pdf
        assertEquals("如備註或使用情形欄所示", extractHandover("備考 含增建\n點交情形 如備註或使用情形欄所示\n使用情形 一、空屋。"))
    }

    @Test
    fun `點交 - a plain field does not take in the following lines`() {
        assertEquals("不點交", extractHandover("點交情形 點交否: 不點交\n第三頁\n(續上頁)\n使用情形 一、空地。"))
        assertEquals("如備註或使用情形欄所示", extractHandover("點交情形 點交否: 如備註或使用情形欄所示\n第三頁\n使用情形 一、空地。"))
    }

    // ---- 建物面積：透天取一層、未登記另記、主要建物 (2026-12-19) ----

    @Test
    fun `面積 - 透天只取標示一層的那一行，不含騎樓、陽台、第一層未登記部分`() {
        // 115-38240 清水區 556 建號
        assertEquals(BigDecimal("48.90"), extractFirstFloorArea("一層: 48.90\n二層: 66.66\n騎樓: 15.12\n電梯樓梯間: 6.14\n合計: 136.82"))
        // 114-90563 桃園 515 建號、115 大肚 25 建號
        assertEquals(BigDecimal("8.15"), extractFirstFloorArea("第一層: 8.15 雨遮25.43\n合計: 8.15"))
        assertEquals(BigDecimal("59.79"), extractFirstFloorArea("1層: 59.79\n2層: 60.58\n合計: 126.77"))
        // 114 新莊 1049 建號：只有第一層未登記部分
        assertEquals(null, extractFirstFloorArea("第一層未登記部分: 28.40\n第二層頂一層未登記部分: 123.33\n合計: 215.48"))
        assertEquals(BigDecimal("28.40"), extractFirstFloorArea("第一層未登記部分: 28.40\n合計: 215.48", FIRST_FLOOR_UNREGISTERED_LABEL))
    }

    @Test
    fun `面積 - 第二層頂一層 is not the house's floor count`() {
        assertEquals(null, extractFloorInfo("第一層未登記部分: 28.40\n第二層頂一層未登記部分: 123.33\n合計: 215.48").first)
    }

    @Test
    fun `面積 - 透天 areaSqm is the first floor, unregistered rows are recorded apart, main is the first registered building`() {
        val main = BuildingInfo("1", "507", "", rightScope = "3分之1", buildingType = "house", floorAreaSqm = BigDecimal("217.20"),
            scopeRatio = BigDecimal("0.3333333333"), ownedAreaSqm = BigDecimal("72.40"), firstFloorSqm = BigDecimal("102.99"))
        val extension = BuildingInfo("2", "1049", "", rightScope = "全部", buildingType = "house", floorAreaSqm = BigDecimal("215.48"),
            scopeRatio = BigDecimal.ONE, ownedAreaSqm = BigDecimal("215.48"), unregisteredFirstFloorSqm = BigDecimal("28.40"), unregistered = true)
        val roofTop = BuildingInfo("3", "4126", "", buildingType = "walk-up", floorAreaSqm = BigDecimal("92.82"),
            ownedAreaSqm = BigDecimal("92.82"), unregistered = true)
        val apartment = BuildingInfo("4", "844", "", buildingType = "walk-up", floorAreaSqm = BigDecimal("105.78"), ownedAreaSqm = BigDecimal("105.78"))
        // 透天：一層面積，不乘權利範圍
        assertEquals(BigDecimal("102.99"), main.areaSqm)
        assertEquals(null, main.unregisteredAreaSqm)
        // 未登記：areaSqm 為 null，另記一層面積；沒有一層 (頂樓加蓋) 時記樓層面積合計
        assertEquals(null, extension.areaSqm)
        assertEquals(BigDecimal("28.40"), extension.unregisteredAreaSqm)
        assertEquals(BigDecimal("92.82"), roofTop.unregisteredAreaSqm)
        // 其他型態照舊是持有面積
        assertEquals(BigDecimal("105.78"), apartment.areaSqm)
        // 主要建物：第一筆有登記的建物，即使未登記建物排在前面
        assertEquals(main, mainBuilding(listOf(extension, main, apartment)))
        assertEquals("main", buildingRole(main, main))
        assertEquals("registered", buildingRole(apartment, main))
        assertEquals("unregistered", buildingRole(extension, main))
        // 全是未登記時用第一筆未登記建物
        assertEquals(extension, mainBuilding(listOf(extension, roofTop)))
    }

    // ---- 樓層與型態：第N層未登記部分、整幢/整棟 (2026-12-19，113 中正區 1491、1492) ----

    @Test
    fun `樓層 - 第N層未登記部分 counts as floor N`() {
        assertEquals(Pair(2, "1~2"), extractFloorInfo("第一層未登記部分: 75.06\n第二層未登記部分: 75.06\n合計: 150.12"))
        assertEquals("1", extractFloorInfo("第一層未登記部分: 103.05\n合計: 103.05").second)
        assertEquals("1", extractFloorInfo("7 層 樓 第1樓層未登記部分: 15.90\n合計: 15.90").second)
    }

    // ---- 2026-12-23：11512_桃園市中壢區.txt、115北金職87_(甲4).pdf ----

    @Test
    fun `型態 - a one-storey building is a house`() {
        // 中壢 1682 建號「住家用、1層樓房鋼筋混凝土造」「一層：25.08」；淡水 265 建號 1 層鐵皮增建
        assertEquals("house" to "floors=1", determineBuildingTypeWithRule(1, "1", "住家用、1層樓房鋼筋混凝土造 一層：25.08 合計：25.08"))
        assertEquals("walk-up", determineBuildingTypeWithRule(5, "3", "5層樓鋼筋混凝土造 三層：80.00").first)
    }

    @Test
    fun `樓層 - a blank 建築式樣 takes its floor count from the area column`() {
        // 中壢 1763 建號：建築式樣「空白、1層」，面積欄卻有一到四層 → 總樓層 4
        val text = "空白、1層\n第一層使用鄰地86地號土 地部分 　　　171.33 二層： 38.27 四層： 38.27 一層： 13.42 三層： 38.27 合計：537.9"
        assertEquals(Pair(4, "1~4"), extractFloorInfo(text))
        // 建築式樣有寫結構時照建築式樣：清水 2500「2 層 加強磚造」，面積欄有三層，仍是 2 層
        assertEquals(2, extractFloorInfo("2 層 加強磚造、鐵架造、烤漆板頂\n一層: 25.36 二層: 25.36 三層: 53.52 合計: 104.24").first)
    }

    @Test
    fun `面積 - 第N層使用鄰地 counts as floor N`() {
        // 中壢 1763 建號：一層 13.42 + 第一層使用鄰地86地號 171.33 + 第一層使用鄰地31-6地號 5.73 = 190.48
        val cell = "第一層使用鄰地86地號土 地部分 　　　171.33 二層： 38.27 四層： 38.27 第二層使用鄰地86地號土 地部分 　　　 83.04 " +
            "一層： 13.42 三層： 38.27 第一層使用鄰地31-6地號 土地部分 　　　  5.73 第四層使用鄰地86地號土 地部分 　　　 66.53 合計：537.9"
        assertEquals(0, BigDecimal("190.48").compareTo(extractFirstFloorArea(cell, FIRST_FLOOR_UNREGISTERED_LABEL)))
        assertEquals("1~4", extractFloorInfo("第一層使用鄰地86地號土地部分 171.33 第四層使用鄰地86地號土地部分 66.53").second)
    }

    @Test
    fun `頂樓增建 - floor is the number below, rooftopAddition marks it`() {
        // special_case 4598「第五層頂未登記: 81.55」→ 5 (舊版「5樓頂未登記」)；新店 4126「頂層: 74.77」、門牌「5樓暨頂層增建部分」
        assertEquals("5", extractFloorInfo("第五層頂未登記: 81.55\n合計: 81.55\n新北市永和區雙和街10弄2號五樓頂未登記").second)
        assertTrue(isRooftopAddition("第五層頂未登記: 81.55 合計: 81.55"))
        assertTrue(isRooftopAddition("頂層: 74.77\n新北市新店區○○路18號5樓暨頂層增建部分"))
        assertTrue(isRooftopAddition("第五層頂樓未登記部分：275.10\n政大三街117號五樓頂樓未登記部分"))
        assertTrue(isRooftopAddition("5層頂: 92.82"))
        // 114 新莊 1049：一樓增建加上二樓頂上加蓋兩層 (「第二層頂一層未登記部分: 123.33」)，也算頂樓增建
        assertTrue(isRooftopAddition("第一層未登記部分: 28.4 第二層頂一層未登記部 分: 123.33 第二層頂二層未登記部 分: 63.75"))
        // 不是頂樓增建：屋頂突出物、一般樓層
        assertFalse(isRooftopAddition("一層: 50.00 屋頂突出物: 5.61"))
        assertFalse(isRooftopAddition("五層: 80.00 合計: 80.00\n○○路3號5樓"))
    }

    @Test
    fun `樓層 - a rooftop door number in Chinese numerals is the floor below`() {
        // 87 號 2431 建號：「第五層頂樓未登記部分：275.10」，門牌「117號五樓頂樓未登記部分」→ 5
        assertEquals("5", extractFloorInfo("第五層頂樓未登記部分：275.10 合計：275.10\n臺北市文山區政大三街117號五樓頂樓未登記部分").second)
    }

    @Test
    fun `型態 - 整幢 or 整棟 named for a building makes it a house`() {
        val usage = "三、1491建號建物因未辦理建築物所有權第一次登記，於拍定後無法逕持不動產權利移轉證書\n辦理所有權移轉登記，且經臺北市建築管理工程處列為整幢違建，為既存違章建築。"
        assertEquals(setOf("1491"), wholeBuildingNumbers(usage))
        assertEquals(setOf("*"), wholeBuildingNumbers("在場人稱整棟房屋為木造，2樓已無法使用。"))
        assertEquals(emptySet<String>(), wholeBuildingNumbers("本件非整棟拍賣。"))
        assertEquals("house" to "whole-building:整幢", wholeBuildingType(2, "整幢違建"))
    }

    @Test
    fun `型態 - 整幢 over 5 floors with an elevator is still an elevator building`() {
        assertEquals("elevator", wholeBuildingType(7, "整棟大樓，設有電梯").first)
        assertEquals("house", wholeBuildingType(7, "整棟").first)
        assertEquals("house", wholeBuildingType(5, "整棟，設有電梯").first)
    }

    @Test
    fun `樓層 - an unregistered extension without its own floor count takes the main building's`() {
        // 114 新莊：507 建號 2 層樓透天；1049 建號是它的增建，建築式樣空白
        val main = BuildingInfo("1", "507", "", totalFloors = 2, locatedFloor = "1~2", buildingType = "house")
        val extension = BuildingInfo("2", "1049", "", locatedFloor = "1", buildingType = "house", unregistered = true)
        val result = inheritMainTotalFloors(listOf(main, extension))
        assertEquals(2, result[1].totalFloors)
        assertEquals("1", result[1].locatedFloor)
        assertEquals("unregistered", buildingRole(result[1], mainBuilding(result)))
        // 有登記的建物不沿用
        val other = BuildingInfo("3", "600", "", buildingType = "walk-up")
        assertEquals(null, inheritMainTotalFloors(listOf(main, other))[1].totalFloors)
    }

    // ---- regression-test matcher itself ----

    @Test
    fun `matchSubset checks only the keys in the expected file`() {
        val actual = kotlinx.serialization.json.Json.parseToJsonElement("""{"a":1,"b":[{"x":102.40,"y":2}],"c":"z"}""")
        val ok = mutableListOf<String>()
        RegressionTest.matchSubset(kotlinx.serialization.json.Json.parseToJsonElement("""{"b":[{"x":102.4}]}"""), actual, "", ok)
        assertEquals(emptyList<String>(), ok)
        val bad = mutableListOf<String>()
        RegressionTest.matchSubset(kotlinx.serialization.json.Json.parseToJsonElement("""{"a":2,"b":[]}"""), actual, "", bad)
        assertEquals(listOf("a: expected 2, was 1", "b: expected 0 items, was 1"), bad)
    }
}
