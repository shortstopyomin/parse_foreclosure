import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.logging.Level
import java.util.logging.Logger

// 定義土地坐落結構
data class LandLocation(
    val id: String,
    val county: String,
    val district: String,
    val section: String,
    val subSection: String,
    val landNumber: String,
    val rightScope: String = "",
    val landMinimalPrice: String = "",
    val buildingNumbers: MutableList<String> = mutableListOf(),
    val shareSale: Boolean = false // 本筆是否只拍賣應有部分 (持分)，見 [shareSaleTargets]
)

// 定義建物結構
data class BuildingInfo(
    val id: String,
    val buildingNumber: String,
    val baseLocation: String,
    val rightScope: String = "",
    val buildingMinimalPrice: String = "",
    val totalFloors: Int? = null,
    val locatedFloor: String = "",
    val buildingType: String = "", // "house", "elevator", "walk-up"
    val buildingTypeRule: String = "", // which rule of determineBuildingType decided buildingType
    val commonArea: Boolean = false, // 共同使用部分 / 公設
    val floorAreaSqm: BigDecimal? = null, // 樓層面積合計 (平方公尺，整筆建物)
    val balconySqm: BigDecimal = BigDecimal.ZERO, // 附屬建物的陽台與平台 (平方公尺，整筆建物)，未含在樓層面積合計時才另加
    val scopeRatio: BigDecimal? = null, // 權利範圍換算的比例 (全部 = 1，10000分之467 = 0.0467)；無法換算時為 null
    val ownedAreaSqm: BigDecimal? = null, // 持有面積 = (樓層面積合計 + 陽台/平台) × 權利範圍 (平方公尺)；共同使用部分的列為 null。標別面積用它加總
    val firstFloorSqm: BigDecimal? = null, // 面積欄標示「一層」「第一層」那一行的面積 (平方公尺，整筆，不乘權利範圍)；沒有那一行時為 null
    val unregisteredFirstFloorSqm: BigDecimal? = null, // 同上，但也認「第一層未登記部分」；只用在未登記建物
    val unregistered: Boolean = false, // 未登記建物 (「第一層未登記部分」「未登記建物查封」)：不算進標別的建物面積
    val rooftopAddition: Boolean = false, // 頂樓增建 (「第五層頂未登記」「頂層:」「五樓頂樓」)；所在樓層記它下面那一層的數字，見 [isRooftopAddition]
    val shareSale: Boolean = false // 本筆是否只拍賣應有部分 (持分)，見 [shareSaleTargets]
) {
    /** 整筆建物的面積 (樓層面積合計 + 陽台/平台)；共同使用部分或沒有樓層面積時為 null。 */
    val wholeAreaSqm: BigDecimal?
        get() = if (ownedAreaSqm == null) null else floorAreaSqm?.add(balconySqm)

    /**
     * 輸出的建物面積 (JSON `areaSqm`)：透天是「一層」那一行的面積 (不乘權利範圍、不含第一層未登記部分、騎樓、陽台)，
     * 沒有那一行時為 null；其他型態是持有面積 [ownedAreaSqm]；共同使用部分為 null (2026-12-18)。
     */
    val areaSqm: BigDecimal?
        get() = when {
            commonArea || unregistered -> null
            buildingType == "house" -> firstFloorSqm
            else -> ownedAreaSqm
        }

    /**
     * 未登記建物 (增建、頂樓加蓋) 另外記的面積 (JSON `unregisteredAreaSqm`)：這一列的一層面積 (含「第一層未登記部分」)，
     * 沒有一層 (頂樓加蓋「5層頂: 92.82」) 時用樓層面積合計；不乘權利範圍。有登記的建物與公設為 null (2026-12-19)。
     */
    val unregisteredAreaSqm: BigDecimal?
        get() = if (!unregistered || commonArea) null else unregisteredFirstFloorSqm ?: floorAreaSqm

    /** 依權利範圍換算成實際持有的面積；權利範圍無法換算時以整筆計。 */
    fun owned(sqm: BigDecimal): BigDecimal = sqm.multiply(scopeRatio ?: BigDecimal.ONE)
}

/**
 * 權利範圍換算成比例：「全部」→ 1、「10000分之467」→ 0.0467、「1/2」→ 0.5、「96萬分之462」→ 462/960000，
 * 「公同共有」與括號不影響；無法換算 (欄位不完整) 時為 null。權利範圍本身仍保留原字串 (「96萬分之462」)，只有換算比例時才把萬換成數字。
 */
fun scopeRatio(scope: String): BigDecimal? {
    val s = scope.replace(Regex("""公同共有|[()（）\s]"""), "")
    if (s.startsWith("全部")) return BigDecimal.ONE // 「全部」「全部(1分之1)」
    val (numerator, denominator) = Regex("""^(\d+萬?)分之(\d+萬?)$""").matchEntire(s)?.let { it.groupValues[2] to it.groupValues[1] }
        ?: Regex("""^(\d+)/(\d+)$""").matchEntire(s)?.let { it.groupValues[1] to it.groupValues[2] }
        ?: return null
    val d = scopeNumber(denominator).takeIf { it.signum() > 0 } ?: return null
    return scopeNumber(numerator).divide(d, 10, RoundingMode.HALF_UP)
}

/** 權利範圍裡的數字，「萬」= 10000：「96萬」→ 960000、「462」→ 462。 */
fun scopeNumber(s: String): BigDecimal =
    if (s.endsWith("萬")) s.dropLast(1).toBigDecimal().multiply(BigDecimal(10000)) else s.toBigDecimal()

// 定義標別結構：一個標別是投標書上填一張的單位，底下有該標的土地、建物與金額
data class Batch(
    val batchNumber: String?,      // 標別 (例如 "1", "甲", "A")；PDF 未標示標別時為 null (即只有一個標)
    val caseNumber: String,        // 案號 (例如 "115年司執字125891號")
    val owner: String,             // 財產所有人 (同一案號的不同標別可能不同人)
    val deposit: String,           // 保證金 (例如 "12,828,000元")
    val minimalPriceTotal: String, // 拍賣最低價額合計 (例如 "42,760,000元")
    val handover: String,          // 點交情形的判定："點交" / "不點交" / "部分點交"；點交情形欄只寫「如備註或使用情形欄所示」時由內文推論
    val handoverField: String,     // 點交情形欄原文 (例如 "如備註或使用情形欄所示")
    val parkingHandover: String,   // 內文有提到停車位點交與否時為 "點交" / "不點交"，否則 ""
    val commonAreaHandover: String, // 內文有提到共有部分點交與否時為 "點交" / "不點交"，否則 ""
    val handoverEvidence: List<String>, // 內文中講到點交的句子
    val usage: String,             // 使用情形
    val unnaturalDeath: Boolean,   // 是否曾發生非自然死亡 (凶宅)
    val unnaturalDeathEvidence: String, // 判定為凶宅所依據的句子；不是凶宅時為 ""
    val isPartitionSale: Boolean,  // 是否為分割共有物或分割遺產的變價拍賣
    val partitionSaleEvidence: String, // 判定為分割變價拍賣所依據的句子；不是時為 ""
    val partitionSaleType: PartitionSaleType?, // 遺產分割或共有物分割的變價拍賣，見 [partitionSaleType]；不是分割變價拍賣時為 null
    val isShare: Boolean,          // 是否為持分拍賣 (僅拍賣所有權之應有部分)
    val shareEvidence: String,     // 判定為持分拍賣所依據的句子；不是時為 ""
    val remarks: String,           // 備註
    val landResults: List<LandLocation>,
    val buildingResults: List<BuildingInfo>,
    val warnings: List<String>
) {
    /** 本標別所有土地與建物最低拍賣價格的加總 (元)；未填價格的列以 0 計。 */
    val landBuildingPriceSum: Long
        get() = landResults.sumOf { priceToYuan(it.landMinimalPrice) ?: 0L } +
            buildingResults.sumOf { priceToYuan(it.buildingMinimalPrice) ?: 0L }

    /**
     * 算進標別建物面積的建物：共同使用部分不計，未登記建物也不計；
     * 但標別內的建物全是未登記時 (只拍賣未登記建物)，就以未登記建物的面積計。
     */
    private val areaBuildings: List<BuildingInfo>
        get() = buildingResults.filter { it.ownedAreaSqm != null }.let { rows ->
            rows.filter { !it.unregistered }.ifEmpty { rows }
        }

    /**
     * 拍賣持分的佔比：第一筆建物是持分時用它的權利範圍；第一筆建物是全部 (只拍賣土地應有部分) 或沒有建物時，
     * 用第一筆持分的建物或土地的權利範圍。不是持分拍賣時為 null。
     */
    val shareScope: String?
        get() = if (!isShare) null else (
            buildingResults.firstOrNull()?.takeIf { it.shareSale }?.rightScope
                ?: buildingResults.firstOrNull { it.shareSale }?.rightScope
                ?: landResults.firstOrNull { it.shareSale }?.rightScope
            )?.ifBlank { null }

    /** 本標別建物面積 (平方公尺)：各建物依權利範圍換算後的建物面積加總；沒有任何建物面積時為 null。 */
    val buildingAreaSqm: BigDecimal?
        get() = areaBuildings.takeIf { it.isNotEmpty() }?.fold(BigDecimal.ZERO) { acc, b -> acc.add(b.ownedAreaSqm) }

    /** 本標別未登記建物另外記的面積加總 (平方公尺，見 [BuildingInfo.unregisteredAreaSqm])；沒有未登記建物面積時為 null。 */
    val unregisteredAreaSqm: BigDecimal?
        get() = buildingResults.mapNotNull { it.unregisteredAreaSqm }.takeIf { it.isNotEmpty() }?.fold(BigDecimal.ZERO, BigDecimal::add)

    /** 本標別樓層面積合計 (平方公尺)：建物面積中樓層面積的部分 (依權利範圍換算)；沒有任何建物面積時為 null。 */
    val floorAreaSqm: BigDecimal?
        get() = areaBuildings.takeIf { it.isNotEmpty() }?.fold(BigDecimal.ZERO) { acc, b -> acc.add(b.owned(b.floorAreaSqm!!)) }

    /** 本標別陽台/平台面積 (平方公尺)：建物面積中另加的陽台與平台部分 (依權利範圍換算)；沒有任何建物面積時為 null。 */
    val balconySqm: BigDecimal?
        get() = areaBuildings.takeIf { it.isNotEmpty() }?.fold(BigDecimal.ZERO) { acc, b -> acc.add(b.owned(b.balconySqm)) }

    /**
     * 每坪單價 (元/坪)：拍賣最低價額合計 ÷ 建物面積 (坪，取顯示的小數 2 位)，四捨五入到小數 1 位；
     * 沒有合計或建物面積時為 null。
     */
    val pricePerPing: BigDecimal?
        get() {
            val total = priceToYuan(minimalPriceTotal) ?: return null
            val ping = buildingAreaSqm?.let { sqmToPing(it) }?.takeIf { it.signum() > 0 } ?: return null
            return BigDecimal(total).divide(ping, 1, RoundingMode.HALF_UP)
        }
}

// 定義拍賣公告結構：一份 PDF = 一個案號的拍賣公告，底下有一或多個標別
data class Notice(
    val caseNumber: String,
    val owner: String,             // 各標別財產所有人皆相同時為該人，否則為 ""
    val biddingDateTime: String,
    val openingPlace: String,      // 開標地點
    val section: String,           // 股別 (例如 "仁"，即「仁股」)；找不到為 ""
    val batches: List<Batch>,
    val warnings: List<String>,    // 整份公告層級的警示 (各標別的警示在 Batch.warnings)
    val tfascCaseNumber: String = "", // 金拍屋公告的發文字號 (例如 "115板金職二字第151號")；法院公告為 ""
    val tfascGroup: String = "",   // 金拍屋的組別 (例如 "二"、"申")，投標書要填；法院公告為 ""
    val source: String = "",       // 來源："court-pdf" / "tfasc-pdf" / "tfasc-txt" (tfasc = 台灣金融資產服務公司，金拍屋)
    val caseSource: CaseSource = CaseSource.COURT, // 案件來源：金拍屋或地方法院 (網頁前端分開顯示)
    val court: String = ""         // 執行法院 (例如 "臺灣臺北地方法院")；案號只在同一法院內唯一，court + caseNumber 才是唯一鍵
)

/** Minimal dependency-free JSON string escaper for the fixed `--json` output schema below. */
fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}

fun jsonString(s: String?): String = if (s == null) "null" else "\"${jsonEscape(s)}\""

/**
 * Emit the stable machine-readable contract for one PDF, layered like the notice itself:
 * the PDF-level fields (`caseNumber` (法院案號，不含股別), `court` (執行法院), `tfascCaseNumber` (金拍屋的發文字號, null for court notices),
 * `source` ("court-pdf" / "tfasc-pdf" / "tfasc-txt"), `owner`, `biddingDateTime`, `openingPlace`, `section` (股別, e.g. "仁"), `warnings`)
 * and `batches`, one per 標別 — the unit a bid form is filled in for. `batchNumber` is null
 * when the PDF has no 標別 label (a single-batch notice).
 *
 * Each batch carries its `deposit` (保證金) and `minimalPriceTotal` (拍賣最低價額合計) in whole
 * 元 (or null), `landBuildingPriceSum` (the sum of its rows' minimal prices, which should equal
 * `minimalPriceTotal`), `owner`, `handover` (點交判定: 點交 / 不點交 / 部分點交, inferred from
 * 使用情形 and 備註 when the 點交否 field only says 如備註或使用情形欄所示) with the raw field as `handoverField`,
 * `parkingHandover` / `commonAreaHandover` (停車位 / 共有部分 點交 or 不點交, or "" when the text doesn't say) —
 * these four handover fields are always strings, "" when there is nothing to report, never null —
 * the sentences they were decided from as `handoverEvidence`, `usage` (使用情形), `remarks` (備註),
 * `unnaturalDeath` (是否曾發生非自然死亡，即凶宅) with the sentence it was decided from as `unnaturalDeathEvidence` (or null),
 * `partitionSale` (分割變價拍賣：分割共有物或分割遺產的變價拍賣) with the sentence it was decided from as `partitionSaleEvidence` ("" when not)
 * and its kind as `partitionSaleType` ("estate" 遺產分割變價拍賣 / "co-ownership" 共有物分割變價拍賣, null when not),
 * `shareSale` (持分拍賣：僅拍賣所有權之應有部分) with the sentence it was decided from as `shareSaleEvidence` ("" when not)
 * — each land parcel and building unit also has its own `shareSale` for the rows that statement covers —
 * `buildingAreaSqm` / `buildingAreaPing` (建物面積 in 平方公尺 / 坪, or null) and its parts
 * `floorAreaSqm` / `floorAreaPing` (樓層面積合計) and `balconySqm` / `balconyPing` (陽台與平台) — 依權利範圍換算成實際持有的面積；未登記建物不算，除非標別內全是未登記建物 —
 * `pricePerPing` (每坪單價 = minimalPriceTotal ÷ buildingAreaPing in 元, 1 decimal, or null), its own `warnings`, and
 * two independent arrays (land parcels, building units) with no field linking one to the other —
 * the in-memory building-to-land cross-join (used only for the human-readable display) is
 * intentionally NOT reflected here. See openspec/changes/replace-land-building-parser-with-kotlin/design.md D9.
 * Each row carries its `minimalPrice` (最低拍賣價格) in whole 元, or null; each building its
 * floors and type (with the rule that decided it), and `property` summarises the batch's main building.
 *
 * `report` is the same human-readable text console mode prints for this file.
 */
fun printJson(notice: Notice, report: String) = println(noticeJson(notice, report))

/** The `--json` document for one PDF as a string (see [printJson]); the regression tests compare it against snapshots. */
fun noticeJson(notice: Notice, report: String): String {
    val sb = StringBuilder()
    sb.append("{")
    sb.append("\"caseSource\":${jsonString(notice.caseSource.json)},")
    sb.append("\"caseNumber\":${jsonString(notice.caseNumber.ifBlank { null })},")
    sb.append("\"tfascCaseNumber\":${jsonString(notice.tfascCaseNumber.ifBlank { null })},")
    sb.append("\"tfascGroup\":${jsonString(notice.tfascGroup.ifBlank { null })},")
    sb.append("\"source\":${jsonString(notice.source.ifBlank { null })},")
    sb.append("\"court\":${jsonString(notice.court.ifBlank { null })},")
    sb.append("\"owner\":${jsonString(notice.owner.ifBlank { null })},")
    sb.append("\"biddingDateTime\":${jsonString(notice.biddingDateTime.ifBlank { null })},")
    sb.append("\"openingPlace\":${jsonString(notice.openingPlace.ifBlank { null })},")
    sb.append("\"section\":${jsonString(notice.section.ifBlank { null })},")
    sb.append("\"batches\":[")
    sb.append(notice.batches.joinToString(",") { batchJson(it) })
    sb.append("],")
    sb.append("\"warnings\":[${notice.warnings.joinToString(",") { jsonString(it) }}],")
    sb.append("\"report\":${jsonString(report)}")
    sb.append("}")
    return sb.toString()
}

/** One 標別 as a JSON object (see [printJson]). */
fun batchJson(batch: Batch): String {
    val sb = StringBuilder()
    sb.append("{")
    sb.append("\"batchNumber\":${jsonString(batch.batchNumber)},")
    sb.append("\"owner\":${jsonString(batch.owner.ifBlank { null })},")
    sb.append("\"deposit\":${priceToYuan(batch.deposit) ?: "null"},")
    sb.append("\"minimalPriceTotal\":${priceToYuan(batch.minimalPriceTotal) ?: "null"},")
    sb.append("\"landBuildingPriceSum\":${batch.landBuildingPriceSum},")
    sb.append("\"buildingAreaSqm\":${areaJson(batch.buildingAreaSqm)},")
    sb.append("\"buildingAreaPing\":${areaJson(batch.buildingAreaSqm?.let { sqmToPing(it) })},")
    sb.append("\"unregisteredAreaSqm\":${areaJson(batch.unregisteredAreaSqm)},")
    sb.append("\"unregisteredAreaPing\":${areaJson(batch.unregisteredAreaSqm?.let { sqmToPing(it) })},")
    sb.append("\"floorAreaSqm\":${areaJson(batch.floorAreaSqm)},")
    sb.append("\"floorAreaPing\":${areaJson(batch.floorAreaSqm?.let { sqmToPing(it) })},")
    sb.append("\"balconySqm\":${areaJson(batch.balconySqm)},")
    sb.append("\"balconyPing\":${areaJson(batch.balconySqm?.let { sqmToPing(it) })},")
    sb.append("\"pricePerPing\":${batch.pricePerPing?.toPlainString() ?: "null"},")
    sb.append("\"handover\":${jsonString(batch.handover)},")
    sb.append("\"handoverField\":${jsonString(batch.handoverField)},")
    sb.append("\"parkingHandover\":${jsonString(batch.parkingHandover)},")
    sb.append("\"commonAreaHandover\":${jsonString(batch.commonAreaHandover)},")
    sb.append("\"handoverEvidence\":[${batch.handoverEvidence.joinToString(",") { jsonString(it) }}],")
    sb.append("\"usage\":${jsonString(batch.usage.ifBlank { null })},")
    sb.append("\"unnaturalDeath\":${batch.unnaturalDeath},")
    sb.append("\"unnaturalDeathEvidence\":${jsonString(batch.unnaturalDeathEvidence.ifBlank { null })},")
    sb.append("\"partitionSale\":${batch.isPartitionSale},")
    sb.append("\"partitionSaleEvidence\":${jsonString(batch.partitionSaleEvidence)},")
    sb.append("\"partitionSaleType\":${jsonString(batch.partitionSaleType?.json)},")
    sb.append("\"shareSale\":${batch.isShare},")
    sb.append("\"shareSaleEvidence\":${jsonString(batch.shareEvidence)},")
    sb.append("\"remarks\":${jsonString(batch.remarks.ifBlank { null })},")
    sb.append("\"landParcels\":[")
    sb.append(batch.landResults.mapIndexed { index, item ->
        "{\"diNumber\":${jsonString(item.landNumber)},\"scope\":${jsonString(item.rightScope.ifBlank { null })}," +
            "\"minimalPrice\":${priceToYuan(item.landMinimalPrice) ?: "null"},\"sortOrder\":$index,\"shareSale\":${item.shareSale}}"
    }.joinToString(","))
    sb.append("],")
    val main = mainBuilding(batch.buildingResults)
    sb.append("\"buildingUnits\":[")
    sb.append(batch.buildingResults.mapIndexed { index, item ->
        "{\"buNumber\":${jsonString(item.buildingNumber)},\"scope\":${jsonString(item.rightScope.ifBlank { null })}," +
            "\"minimalPrice\":${priceToYuan(item.buildingMinimalPrice) ?: "null"},\"sortOrder\":$index,\"shareSale\":${item.shareSale}," +
            "\"role\":${jsonString(buildingRole(item, main))},"  +
            "${floorAndTypeJson(item)},\"commonArea\":${item.commonArea}," +
            "\"floorAreaSqm\":${areaJson(item.floorAreaSqm)},\"floorAreaPing\":${areaJson(item.floorAreaSqm?.let { sqmToPing(it) })}," +
            "\"balconySqm\":${areaJson(item.balconySqm)},\"balconyPing\":${areaJson(sqmToPing(item.balconySqm))}," +
            "\"wholeAreaSqm\":${areaJson(item.wholeAreaSqm)},\"wholeAreaPing\":${areaJson(item.wholeAreaSqm?.let { sqmToPing(it) })}," +
            "\"areaSqm\":${areaJson(item.areaSqm)},\"areaPing\":${areaJson(item.areaSqm?.let { sqmToPing(it) })}," +
            "\"unregisteredAreaSqm\":${areaJson(item.unregisteredAreaSqm)},\"unregisteredAreaPing\":${areaJson(item.unregisteredAreaSqm?.let { sqmToPing(it) })}," +
            "\"unregistered\":${item.unregistered},\"rooftopAddition\":${item.rooftopAddition}}"
    }.joinToString(","))
    sb.append("],")
    sb.append("\"property\":${if (main == null) "null" else "{${propertyJson(main)}}"},")
    sb.append("\"warnings\":[${batch.warnings.joinToString(",") { jsonString(it) }}]")
    sb.append("}")
    return sb.toString()
}

/** A 最低拍賣價格 like "11,500,000元" as whole 元 (11500000), or null when there is none. */
fun priceToYuan(price: String): Long? = price.replace(Regex("""[,\s元]"""), "").toLongOrNull()

/** 1 平方公尺 = 0.3025 坪 (台灣坪)。 */
val PING_PER_SQM = BigDecimal("0.3025")

/** 平方公尺換算成坪，四捨五入到小數 2 位。 */
fun sqmToPing(sqm: BigDecimal): BigDecimal = sqm.multiply(PING_PER_SQM).setScale(2, RoundingMode.HALF_UP)

/** An area as a JSON number with 2 decimals, or null. */
fun areaJson(area: BigDecimal?): String = area?.setScale(2, RoundingMode.HALF_UP)?.toPlainString() ?: "null"

/** An area for the report, 坪 first, like "30.90 坪 (102.16 平方公尺)". */
fun formatArea(sqm: BigDecimal): String =
    "${sqmToPing(sqm).toPlainString()} 坪 (${sqm.setScale(2, RoundingMode.HALF_UP).toPlainString()} 平方公尺)"

/** Whole 元 formatted like the PDF (42760000 -> "42,760,000元"). */
fun formatYuan(amount: Long): String = "%,d元".format(amount)

/** `totalFloors`, `locatedFloor`, `buildingType`, `buildingTypeRule` of one building as JSON members. */
fun floorAndTypeJson(item: BuildingInfo): String =
    "\"totalFloors\":${item.totalFloors ?: "null"}," +
        "\"locatedFloor\":${jsonString(item.locatedFloor.ifBlank { null })}," +
        "\"buildingType\":${jsonString(item.buildingType.ifBlank { null })}," +
        "\"buildingTypeRule\":${jsonString(item.buildingTypeRule.ifBlank { null })}"

/**
 * 標別的主要建物：第一筆有登記、不是公設 (共同使用部分) 的建物，它的面積和權利範圍就是標別的主要面積與權利範圍；
 * 標別內全是未登記建物時用第一筆未登記建物 (2026-12-19)。
 */
fun mainBuilding(buildingResults: List<BuildingInfo>): BuildingInfo? =
    buildingResults.firstOrNull { !it.commonArea && !it.unregistered } ?: buildingResults.firstOrNull { !it.commonArea }

/**
 * 未登記建物 (增建、頂樓加蓋) 自己沒有建築式樣 (總樓層) 時，沿用主要建物的總樓層：增建屬於同一棟
 * (2026-12-19，114 新莊 1049 建號：建築式樣空白，是 507 建號 2 層樓透天的增建 → 總樓層 2、所在樓層 1)。
 */
fun inheritMainTotalFloors(buildings: List<BuildingInfo>): List<BuildingInfo> {
    val main = mainBuilding(buildings)?.takeIf { !it.unregistered && it.totalFloors != null } ?: return buildings
    return buildings.map { if (it.unregistered && !it.commonArea && it.totalFloors == null) it.copy(totalFloors = main.totalFloors) else it }
}

/**
 * 建物在標別裡的角色 (JSON `role`)：`main` 主要建物 (第一筆有登記的建物)、`registered` 其他有登記的建物、
 * `unregistered` 未登記建物 (增建、頂樓加蓋)、`common-area` 公設。
 */
fun buildingRole(item: BuildingInfo, main: BuildingInfo?): String = when {
    item.commonArea -> "common-area"
    item.unregistered -> "unregistered"
    item === main -> "main"
    else -> "registered"
}

/** 標別的 `property`：主要建物的建號、權利範圍、面積 (同 `areaSqm`)、樓層與型態。 */
fun propertyJson(main: BuildingInfo): String =
    "\"buNumber\":${jsonString(main.buildingNumber)},\"scope\":${jsonString(main.rightScope.ifBlank { null })}," +
        "\"areaSqm\":${areaJson(main.areaSqm)},\"areaPing\":${areaJson(main.areaSqm?.let { sqmToPing(it) })}," +
        floorAndTypeJson(main)

/**
 * Things a reviewer should check for one 標別: missing values, a 拍賣最低價額合計 that doesn't
 * match the rows' prices (rows missing, or rows from another 標別), and building types that
 * were guessed rather than read.
 */
fun computeBatchWarnings(
    landResults: List<LandLocation>,
    buildingResults: List<BuildingInfo>,
    deposit: String,
    minimalPriceTotal: String,
    owner: String
): List<String> {
    val warnings = mutableListOf<String>()
    if (landResults.isEmpty() && buildingResults.isEmpty()) {
        warnings.add("未解析到任何土地或建物標的 (No land or building rows found)")
    }
    if (owner.isBlank()) {
        warnings.add("未解析到財產所有人 (No property owner found)")
    }
    if (deposit.isBlank()) {
        warnings.add("未解析到保證金 (No deposit amount found)")
    }
    val total = priceToYuan(minimalPriceTotal)
    if (total == null) {
        warnings.add("未解析到拍賣最低價額合計 (No minimal price total found)")
    } else {
        val sum = landResults.sumOf { priceToYuan(it.landMinimalPrice) ?: 0L } +
            buildingResults.sumOf { priceToYuan(it.buildingMinimalPrice) ?: 0L }
        if (sum != total) {
            warnings.add(
                "土地+建物最低拍賣價格加總 = ${formatYuan(sum)}，但拍賣最低價額合計 = ${formatYuan(total)} " +
                    "(Land + building prices sum to ${formatYuan(sum)}, but the minimal price total is ${formatYuan(total)})"
            )
        }
    }
    for (l in landResults.filter { it.section.isBlank() }) {
        warnings.add("${l.landNumber}地號未解析到段別等坐落欄位 (No section/location found for land ${l.landNumber})")
    }
    val areaRows = buildingResults.filter { it.ownedAreaSqm != null }
    if (areaRows.isNotEmpty() && areaRows.all { it.unregistered }) {
        warnings.add("本標別建物全是未登記建物，建物面積以未登記建物計 (Every building is unregistered; the batch area uses them)")
    }
    for (b in buildingResults.filter { it.ownedAreaSqm != null && it.scopeRatio == null }) {
        warnings.add("${b.buildingNumber}建號權利範圍無法換算，建物面積以整筆計 (Could not convert the ownership scope of building ${b.buildingNumber}; used the whole area)")
    }
    for (b in buildingResults.filter { it.floorAreaSqm == null }) {
        warnings.add("${b.buildingNumber}建號未解析到樓層面積合計 (No floor area total found for building ${b.buildingNumber})")
    }
    val main = mainBuilding(buildingResults)
    if (buildingResults.isNotEmpty() && main == null) {
        warnings.add("所有建物皆為共同使用部分，無主建物 (Every building row is a common area; no main building)")
    }
    if (main != null) {
        when (main.buildingTypeRule) {
            "default" -> warnings.add("主建物型態無任何依據，預設為大樓 (Main building type had no evidence; defaulted to elevator)")
            "inherited" -> warnings.add("主建物型態沿用前一建物 (Main building type was inherited from an earlier building)")
        }
        if (main.totalFloors == null && main.locatedFloor.isBlank()) {
            warnings.add("主建物未解析到樓層資訊 (No floor information found for the main building)")
        } else if (main.totalFloors == null) {
            warnings.add("主建物未解析到總樓層 (No total floor count found for the main building)")
        }
    }
    return warnings
}

/** Things a reviewer should check for the PDF as a whole (each 標別 has its own, see [computeBatchWarnings]). */
fun computeNoticeWarnings(
    sortedText: String,
    biddingDateTime: String,
    openingPlace: String,
    batches: List<Batch>,
    caseNumber: String = ""
): List<String> {
    val warnings = mutableListOf<String>()
    if (!sortedText.contains("附表")) {
        warnings.add("找不到「附表」區塊，已解析全文 (No 附表 section found; parsed the whole document)")
    }
    if (biddingDateTime.isBlank()) {
        warnings.add("未解析到投標日時間 (No bidding date/time found)")
    }
    if (openingPlace.isBlank()) {
        warnings.add("未解析到開標地點 (No bid opening place found)")
    }
    val caseNumbers = batches.map { it.caseNumber }.filter { it.isNotBlank() }.distinct()
    if (caseNumbers.isEmpty() && caseNumber.isBlank()) {
        warnings.add("未解析到案號 (No case number found)")
    } else if (caseNumbers.size > 1) {
        warnings.add("各標別的案號不一致: ${caseNumbers.joinToString(", ")} (Batches have different case numbers)")
    }
    val dupBatches = batches.mapNotNull { it.batchNumber }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    if (dupBatches.isNotEmpty()) {
        warnings.add("同一標別出現多次: ${dupBatches.joinToString(", ")} (The same batch number appears more than once)")
    }
    return warnings
}

/** Link every building to every land row of the same 標別 for the console display (see printJson for why JSON omits it). */
fun linkBuildingsToLand(landResults: List<LandLocation>, buildingResults: List<BuildingInfo>) {
    if (landResults.isNotEmpty()) {
        for (building in buildingResults) {
            for (land in landResults) {
                if (!land.buildingNumbers.contains(building.buildingNumber)) {
                    land.buildingNumbers.add(building.buildingNumber)
                }
            }
        }
    }
}

/**
 * 解析一份拍賣公告 PDF：先依版面位置取文字，截取附表後依「標別」切段，
 * 每一段分別解析土地、建物、保證金、合計、點交情形與備註。
 */
fun parseNotice(document: PDDocument): Notice = parseNotice(pdfNoticeText(document))

/**
 * 一份公告解析前的樣子，不論來源是 PDF 或 txt：
 * `fullText` 是原文 (找投標日時)，`sortedText` 是依版面排好的文字 (附表每列各欄以空白隔開，同 PDF 的 [extractPositionSortedText])，
 * 土地與建物表格依欄位取出的格子，以及 `format` ("pdf" / "txt")。
 */
data class NoticeText(
    val format: String,
    val fullText: String,
    val sortedText: String,
    val landCells: List<LandCells>,
    val buildingCells: List<BuildingCells>
)

/**
 * PDF：文字依版面位置排序，土地與建物格子依字的 x 座標切欄。
 * 法院公告的資料靠左對齊表頭 ([extractLandCells]、[extractBuildingCells])；金拍屋公告的資料置中 ([extractTfascCells])。
 */
fun pdfNoticeText(document: PDDocument): NoticeText {
    val positioned = positionedLines(document)
    val fullText = PDFTextStripper().getText(document)
    val (landCells, buildingCells) = if (isTfascNotice(fullText)) extractTfascCells(positioned)
        else Pair(extractLandCells(positioned), extractBuildingCells(positioned))
    return NoticeText(
        format = "pdf",
        fullText = fullText,
        sortedText = extractPositionSortedText(document),
        landCells = landCells,
        buildingCells = buildingCells
    )
}

/** 一行裡連在一起的一段字，例如「臺北市」「0062-0002」「68120000分之」。 */
data class Token(val text: String, val left: Float, val right: Float) {
    val center: Float get() = (left + right) / 2
}

/**
 * 把一行字切成連在一起的段落。字的 x 是起點，中文字寬約 10、半形字約 5；
 * 和前一字的終點空出超過 3 就是新的一段 (「476 64,000,000」差 8、「15.02 全部」差 9，同一段內差 0~3)。
 */
fun tokens(line: List<Glyph>): List<Token> {
    fun width(g: Glyph) = if (g.text.all { it.code < 0x2E80 }) 5f * g.text.length else 10f * g.text.length
    val result = mutableListOf<Token>()
    var start = 0
    for (i in 1..line.size) {
        if (i == line.size || line[i].x - line[i - 1].x - width(line[i - 1]) > 3f) {
            val part = line.subList(start, i)
            result.add(Token(part.joinToString("") { it.text }, part.first().x, part.last().x))
            start = i
        }
    }
    return result
}

/** 表頭文字 `word` (例如「地號」) 在 `lines` 中第一次出現的中心 x 座標。 */
fun headerCenter(lines: List<List<Glyph>>, vararg words: String): Float? {
    for (word in words) for (line in lines) {
        val i = lineText(line).indexOf(word)
        if (i >= 0) return (line[i].x + line[i + word.length - 1].x) / 2
    }
    return null
}

/**
 * 金拍屋 PDF 的土地與建物格子。資料在欄內置中 (不像法院公告靠左對齊表頭)，所以每一段字歸給中心最近的表頭欄位。
 * - 土地：一列從地號欄有數字的那一行起 (編號「1」在該列的第二行)，到「備考」為止；
 *   例如「臺北市 松山區 民生 0062-0002 6,812.00 68120000分之 45,550,000」接「1 111205」→ 地號 0062-0002、權利範圍 68120000分之111205。
 * - 建物：一列從編號欄有數字的那一行起，到「備考」為止；建號「16174-」接「000」→ 16174-000。
 * 價格不寫「元」、號碼補零，在 [parseNotice] 統一 ([withYuan]、[normalizeTfascNumber])。
 */
fun extractTfascCells(lines: List<List<Glyph>>): Pair<List<LandCells>, List<BuildingCells>> {
    val landCells = mutableListOf<LandCells>()
    val buildingCells = mutableListOf<BuildingCells>()
    var table = ""                                      // "land" / "building" / ""
    var columns: List<Pair<String, Float>> = emptyList() // 欄名與中心 x
    var row: MutableMap<String, MutableList<String>>? = null
    var inRemark = false
    var batch: String? = null

    fun finishRow() {
        val r = row ?: return
        row = null
        fun joined(name: String) = r[name]?.joinToString("") ?: ""
        if (table == "land") {
            landCells.add(LandCells(joined("landNo"), joined("scope"), joined("price"), batch))
        } else if (table == "building") {
            buildingCells.add(
                BuildingCells(
                    buildingNumber = joined("bldgNo"),
                    floorArea = joinCellLines(r["floor"] ?: emptyList()),
                    annex = joinCellLines(r["annex"] ?: emptyList()),
                    location = joined("base"),
                    structure = joined("structure"),
                    scope = joined("scope"),
                    price = joined("price")
                )
            )
        }
    }

    for ((index, line) in lines.withIndex()) {
        val t = lineText(line)
        BATCH_HEADER_REGEX.find(t)?.let { finishRow(); table = ""; batch = batchLabel(it) }
        val header = lines.subList(maxOf(0, index - 3), minOf(lines.size, index + 4)).filter { l -> lineText(l).none { it.isDigit() } }
        if (t.contains("鄉鎮市區") && t.contains("地號")) {
            finishRow()
            table = "land"
            columns = listOfNotNull(
                "no" to line.first().x,
                headerCenter(header, "縣市")?.let { "county" to it },
                headerCenter(header, "鄉鎮市區")?.let { "district" to it },
                headerCenter(header, "小段")?.let { "subSection" to it },
                headerCenter(header, "地號")?.let { "landNo" to it },
                headerCenter(header, "平方公尺")?.let { "area" to it },
                headerCenter(header, "範圍")?.let { "scope" to it },
                headerCenter(header, "(新臺幣元)", "（新臺幣元）")?.let { "price" to it }
            )
            continue
        }
        if (t.contains("附屬建物主")) {
            finishRow()
            table = "building"
            columns = listOfNotNull(
                headerCenter(header, "編")?.let { "no" to it },
                headerCenter(header, "建號")?.let { "bldgNo" to it },
                headerCenter(header, "基地座落", "基地坐落")?.let { "base" to it },
                headerCenter(header, "樣主要", "建築材")?.let { "structure" to it },
                headerCenter(header, "樓層面積")?.let { "floor" to it },
                headerCenter(header, "附屬建物主")?.let { "annex" to it },
                headerCenter(header, "權利")?.let { "scope" to it },
                headerCenter(header, "最低拍賣價格", "應買價格")?.let { "price" to it }
            )
            continue
        }
        if (table.isEmpty()) continue
        if (PAGE_MARK_LINE.matches(t)) continue
        if (Regex("""點交|使用情形|備註""").containsMatchIn(t)) { finishRow(); table = ""; continue }
        // 表頭的其他行 (沒有數字)
        if (t.none { it.isDigit() } && !t.startsWith("備")) continue
        if (t.startsWith("備考") || t.startsWith("備")) { inRemark = true; continue }

        // 建號和基地座落連在一起 (「16174-臺北市松山區民生」)：拆出建號
        val lineTokens = tokens(line).flatMap { tok ->
            val m = Regex("""^(\d{5}-\d{0,3})(\D.*)$""").matchEntire(tok.text)
            if (table == "building" && m != null) listOf(tok.copy(text = m.groupValues[1]), tok.copy(text = m.groupValues[2])) else listOf(tok)
        }
        val cells = lineTokens.map { tok ->
            tok to (if (table == "building" && Regex("""\d{5}-\d{0,3}""").matches(tok.text)) "bldgNo"
                else columns.minByOrNull { kotlin.math.abs(it.second - tok.center) }!!.first)
        }
        val startsRow = if (table == "land") cells.any { (tok, col) -> col == "landNo" && tok.text.any { it.isDigit() } } && (row == null || inRemark)
            else cells.any { (tok, col) -> col == "no" && tok.text.all { it.isDigit() } }
        if (startsRow) { finishRow(); row = mutableMapOf(); inRemark = false }
        val current = row ?: continue
        if (inRemark) continue
        for ((tok, col) in cells) {
            // 建號已完整 (「00692-000」) 後同欄位置的字是門牌折行 (「14樓之」接「4」)，不是建號 (金拍屋 542 丙標)
            val complete = current["bldgNo"]?.joinToString("")?.let { Regex("""\d+-\d{3}""").matches(it) } == true
            val column = if (col == "bldgNo" && complete) "base" else col
            current.getOrPut(column) { mutableListOf() }.add(tok.text)
        }
    }
    finishRow()
    return Pair(landCells, buildingCells)
}

/** 依副檔名解析一個檔案：`.txt` 是文字檔公告 (金拍屋等)，其餘當 PDF。 */
fun parseNoticeFile(file: File): Notice =
    if (file.name.lowercase().endsWith(".txt")) parseNotice(txtNoticeText(decodeNoticeText(file.readBytes())))
    else PDDocument.load(file).use { parseNotice(it) }

fun parseNotice(input: NoticeText): Notice {
    val fullText = input.fullText
    val sortedText = input.sortedText
    val biddingDateTime = extractBiddingDateTime(fullText)
    val openingPlace = extractOpeningPlace(sortedText)

    val caseSource = caseSourceOf(fullText)
    val tfasc = caseSource == CaseSource.TFASC
    val landCells = CellPool(if (tfasc) input.landCells.map { it.copy(price = withYuan(it.price)) } else input.landCells)
    val buildingCells = CellPool(
        if (tfasc) input.buildingCells.map { it.copy(buildingNumber = normalizeTfascNumber(it.buildingNumber), price = withYuan(it.price)) }
        else input.buildingCells
    )
    val sections = splitBatches(getAttachmentText(sortedText))
    // 金拍屋的建號在解析時去掉補零 (內文寫「8242建號」才比對得到)，輸出時換回表格原字串「08242-000」
    val originalBuildingNumbers = input.buildingCells.associate { normalizeTfascNumber(it.buildingNumber) to it.buildingNumber }
    val batches = sections.map { parseBatch(it, landCells, buildingCells, anyBatch = sections.size == 1) }
        .map { b ->
            if (!tfasc) b
            else b.copy(buildingResults = b.buildingResults.map { it.copy(buildingNumber = originalBuildingNumbers[it.buildingNumber] ?: it.buildingNumber) })
        }
    // 金拍屋公告的法院案號以主旨為準：附表標題可能少了「助」(133 號主旨「司執助申字」、附表「司執字」)；
    // 主旨字別裡的股別拿掉，和法院公告的案號寫法一致
    val (subjectCase, subjectSection) = if (tfasc) extractSubjectCourtCase(fullText) else Pair("", "")
    val caseNumber = subjectCase.ifBlank {
        batches.map { it.caseNumber }.firstOrNull { it.isNotBlank() } ?: ""
    }
    val owners = batches.map { it.owner }.filter { it.isNotBlank() }.distinct()
    val tfascCaseNumber = if (tfasc) extractTfascCaseNumber(fullText) else ""
    val tfascGroup = if (tfasc) extractTfascGroup(tfascCaseNumber, fullText) else ""
    val groupWarnings = if (tfasc) tfascGroupWarnings(tfascGroup, fullText) else emptyList()
    return Notice(
        caseNumber = caseNumber,
        owner = owners.singleOrNull() ?: "",
        biddingDateTime = biddingDateTime,
        openingPlace = openingPlace,
        // 金拍屋公告沒有「股別：」那一行，股別在法院案號的字別裡 (「司執凌字」→ 凌)
        section = extractSection(sortedText).ifBlank { subjectSection },
        batches = batches,
        warnings = computeNoticeWarnings(sortedText, biddingDateTime, openingPlace, batches, caseNumber) + groupWarnings,
        tfascCaseNumber = tfascCaseNumber,
        tfascGroup = tfascGroup,
        source = caseSource.json + "-" + input.format,
        caseSource = caseSource,
        court = extractCourt(fullText, tfasc)
    )
}

// ---------------------------------------------------------------------------------------------
// txt 公告 (金拍屋：台灣金融資產服務公司的拍賣公告)
// ---------------------------------------------------------------------------------------------

/**
 * txt 公告的位元組轉成文字：UTF-8 (不合法就不是) 或 Big5 (Windows CP950，金拍屋的 txt 是這個)。
 * 開頭的 UTF-8 BOM 去掉。
 */
fun decodeNoticeText(bytes: ByteArray): String {
    val utf8 = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (e: java.nio.charset.CharacterCodingException) {
        null
    }
    return (utf8 ?: String(bytes, charset("x-windows-950"))).removePrefix("﻿")
}

/** txt 排版系統的控制碼行 (「~T40X0L2」「~T64X4L25;」)，不是公告內容。 */
val TXT_LAYOUT_CODE = Regex("""^~T[0-9A-Z;]*$""")

fun isBoxChar(c: Char) = c in '─'..'╿'

/** 全形數字轉半形 (「１５９８建號」→「1598建號」)。 */
fun halfWidthDigits(s: String): String = s.map { if (it in '０'..'９') it - '０'.code + '0'.code else it }.joinToString("")

/** 去掉前後空白，含全形空白。 */
fun trimAll(s: String): String = s.trim { it.isWhitespace() || it == '　' }

/**
 * 框線表格的一行切成各欄 (以「│」分隔，左右框線外不算)；只有框線字元的欄 (「├───┼」) 是空的。
 * 「│１│新北市│土城區  │石門  │      │196 …│」→ ["1"…] 由呼叫端先轉半形；這裡回傳 ["１", "新北市", "土城區", "石門", "", "196", …]。
 */
fun gridCells(line: String): List<String> {
    val parts = line.split('│').drop(1)
    val cells = if (line.trimEnd().endsWith('│')) parts.dropLast(1) else parts
    return cells.map { cell -> trimAll(cell).takeUnless { it.all { c -> isBoxChar(c) || c.isWhitespace() || c == '　' } } ?: "" }
}

/**
 * txt 公告：框線表格每一行的各欄以空白接起來，變成和 PDF 依版面排序後一樣的文字；框線行與排版控制碼去掉，
 * 全形數字轉半形、全形空白轉一般空白。土地與建物表格依欄位直接取出格子 (欄內拆行接回)，不用猜欄位位置：
 * - 土地：編號 縣市 鄉鎮市區 段 小段 地號 地目 面積 權利範圍 最低拍賣價格；
 * - 建物：編號 建號 基地坐落/建物門牌 建築式樣 樓層面積 附屬建物 權利範圍 最低拍賣價格。
 * 每列從編號欄有數字的那一行起，到「備考」為止。
 */
fun txtNoticeText(raw: String): NoticeText {
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').lines()
        .map { halfWidthDigits(it) }
        .filterNot { TXT_LAYOUT_CODE.matches(trimAll(it)) }

    val sorted = mutableListOf<String>()
    val landCells = mutableListOf<LandCells>()
    val buildingCells = mutableListOf<BuildingCells>()
    var table = ""          // "land" / "building" / ""
    var batch: String? = null
    var row: MutableList<MutableList<String>>? = null   // 這一列每一欄逐行的片段
    var inRemark = false

    fun finishRow() {
        val r = row ?: return
        row = null
        fun joined(i: Int) = r.getOrNull(i)?.joinToString("") ?: ""
        if (table == "land") {
            landCells.add(LandCells(joined(5), joined(8), joined(9), batch))
        } else if (table == "building") {
            buildingCells.add(
                BuildingCells(
                    buildingNumber = joined(1),
                    floorArea = joinCellLines(r.getOrNull(4) ?: emptyList()),
                    annex = joinCellLines(r.getOrNull(5) ?: emptyList()),
                    location = joined(2),
                    structure = joined(3),
                    scope = joined(6),
                    price = joined(7)
                )
            )
        }
    }

    for (line in lines) {
        if (!line.contains('│')) {
            // 框線行 (「├─┼──┤」「┌───┐」) 不是內容
            if (line.any { isBoxChar(it) } && line.all { isBoxChar(it) || it.isWhitespace() || it == '　' }) continue
            sorted.add(line.replace('　', ' '))
            continue
        }
        val cells = gridCells(line)
        val text = cells.filter { it.isNotEmpty() }.joinToString(" ") { it.replace('　', ' ') }
        if (text.isNotEmpty()) sorted.add(text)

        val compact = cells.joinToString("").replace(Regex("""[\s　]"""), "")
        BATCH_HEADER_REGEX.find(compact)?.let { finishRow(); batch = batchLabel(it) }
        when {
            compact.contains("鄉鎮市區") && compact.contains("地號") -> { finishRow(); table = "land"; continue }
            compact.contains("附屬建物") -> { finishRow(); table = "building"; continue }
            Regex("""^(?:點交|使用情形|備註)""").containsMatchIn(compact) -> { finishRow(); table = ""; continue }
        }
        if (table.isEmpty()) continue
        val columns = if (table == "land") 10 else 8
        if (cells.size < columns) {
            // 只有兩三欄的是「備考」列，這一列到此為止
            if (cells.any { it.replace(Regex("""\s"""), "") == "備考" }) inRemark = true
            continue
        }
        if (cells[0].isNotEmpty() && cells[0].all { it.isDigit() }) {
            finishRow(); row = MutableList(columns) { mutableListOf() }; inRemark = false
        }
        val current = row ?: continue
        if (inRemark) continue
        for (i in 0 until columns) cells[i].takeIf { it.isNotEmpty() }?.let { current[i].add(it.replace('　', ' ').trim()) }
    }
    finishRow()

    val text = sorted.joinToString("\n")
    return NoticeText("txt", text, text, landCells, buildingCells)
}

// ---------------------------------------------------------------------------------------------
// 金拍屋公告 (txt 與 PDF 共用)
// ---------------------------------------------------------------------------------------------

/** 金拍屋表格的價格不寫「元」(「45,550,000」)，補上才和法院公告的「45,550,000元」一樣。 */
fun withYuan(price: String): String = if (price.matches(Regex("""\d{1,3}(?:,\d{3})+|\d+"""))) price + "元" else price

/**
 * 金拍屋的地號、建號補零到固定位數 (地號 4+4 位、建號 5+3 位)，去掉補的零：
 * 「0062-0002」→「62-2」、「0742-0000」→「742」、「08242-000」→「8242」、「16174-」→「16174」。其他寫法不變。
 * 只用在比對 (內文寫「8242建號」)；輸出的地號、建號保留原字串 (使用者確認，2026-12-12)。
 */
fun normalizeTfascNumber(number: String): String {
    val m = Regex("""^(\d{4,5})-(\d{0,4})$""").matchEntire(number) ?: return number
    val main = m.groupValues[1].trimStart('0').ifEmpty { "0" }
    val sub = m.groupValues[2].trimStart('0')
    return if (sub.isEmpty()) main else "$main-$sub"
}

/** 台灣金融資產服務公司 (金拍屋) 的公告：發文單位不是法院，主旨同時有該公司的案號與法院案號。 */
fun isTfascNotice(fullText: String): Boolean = caseSourceOf(fullText) == CaseSource.TFASC

/**
 * 案件來源：網頁前端把金拍屋和地方法院的法拍屋分開顯示，所以 JSON 一定要明確標出 (`caseSource`)。
 * 兩者都是地方法院的強制執行案，差在由誰拍賣 (公告的發文機關)。
 */
enum class CaseSource(val json: String, val label: String) {
    COURT("court", "地方法院拍賣 Court Auction"),
    TFASC("tfasc", "金拍屋 TFASC Auction (台灣金融資產服務股份有限公司)")
}

/**
 * 依公告標頭 (「主旨」之前) 的發文機關判斷來源：「台灣金融資產服務股份有限公司 (南部分公司) (拍賣不動產) 公告」是金拍屋，
 * 「臺灣臺北地方法院公告」是法院。只看標頭，法院公告內文提到這家公司 (例如曾囑託它拍賣) 不會被當成金拍屋。
 */
fun caseSourceOf(fullText: String): CaseSource {
    val compact = fullText.replace(Regex("""\s+"""), "")
    val subject = compact.indexOf("主旨")
    val heading = if (subject >= 0) compact.substring(0, subject) else compact.take(300)
    return if (Regex("""[台臺]灣金融資產服務股份有限公司""").containsMatchIn(heading)) CaseSource.TFASC else CaseSource.COURT
}

/**
 * 案號統一成法院附表的寫法：(「114」,「司執」,「176422」)、(「115」,「司執助」,「19489」)
 * → 「114年司執字176422號」「115年司執助字019489號」(不寫「度」「第」，號碼補到 6 位)。
 */
fun normalizeCaseNumber(year: String, word: String, number: String): String = "${year}年${word}字${number.padStart(6, '0')}號"

/**
 * 金拍屋案號的字別 = 法院字別 + 股別：「司執凌」→ (司執, 凌)、「司執助申」→ (司執助, 申) (助 = 囑託，法院公告也寫「司執助字」)。
 * 法院公告的案號不含股別 (股別另寫在「股別：凌股」)，去掉股別後同一案件兩邊的案號才一樣。
 * 不是「司執」開頭的字別原樣保留、股別為 ""。
 */
fun splitCaseWord(word: String): Pair<String, String> {
    if (!word.startsWith("司執")) return Pair(word, "")
    val base = if (word.startsWith("司執助")) "司執助" else "司執"
    return Pair(base, word.removePrefix(base))
}

/**
 * 金拍屋主旨中的法院案號與股別：「（新北地方法院案號：114年度司執凌字第176422號）」→ ("114年司執字176422號", "凌")；
 * 找不到為 ("", "")。
 */
fun extractSubjectCourtCase(fullText: String): Pair<String, String> {
    val compact = halfWidthDigits(fullText).replace(Regex("""[\s　]+"""), "")
    val m = Regex("""法院案號[:：](?<year>\d{2,3})年度?(?<word>[^\d字]{1,8})字第?(?<number>\d+)號""").find(compact) ?: return Pair("", "")
    val (word, section) = splitCaseWord(m.groups["word"]!!.value)
    return Pair(normalizeCaseNumber(m.groups["year"]!!.value, word, m.groups["number"]!!.value), section)
}

/** 福建省的地方法院；其餘都是「臺灣○○地方法院」。 */
val FUJIAN_COURTS = setOf("金門", "連江")

/**
 * 執行法院，統一寫成「臺灣臺北地方法院」(台 → 臺，補上「臺灣」/「福建」)。
 * 法院公告取標題 (「臺灣臺北地方法院公告」)；金拍屋取主旨的「臺北地方法院案號」(常省略「臺灣」)。找不到為 ""。
 */
fun extractCourt(fullText: String, tfasc: Boolean): String {
    val compact = fullText.replace(Regex("""[\s　]+"""), "")
    val regex = if (tfasc) Regex("""(?<name>[^\d（(：:，。、]{2})地方法院案號""")
        else Regex("""(?:[臺台]灣|福建)(?<name>[^\d（(：:，。、]{2})地方法院""")
    val name = regex.find(compact)?.groups?.get("name")?.value?.replace('台', '臺') ?: return ""
    return (if (name in FUJIAN_COURTS) "福建" else "臺灣") + name + "地方法院"
}

/** 金拍屋的發文字號 (「發文字號：115板金職二字第151號」「發 文 字 號 ： 115北金職九字第 136號」)；找不到為 ""。 */
fun extractTfascCaseNumber(fullText: String): String {
    val compact = halfWidthDigits(fullText).replace(Regex("""[ \t　]+"""), "")
    return Regex("""發文字號[:：](?<no>\d{2,3}\S{1,10}?字第?\d+號)""").find(compact)?.groups?.get("no")?.value ?: ""
}

/**
 * 金拍屋的組別 (投標書的「組別」欄)。同一份公告寫三次，而且一致：
 * 發文字號「115北金職**二**字第71號」(「金職」和「字」中間)、PDF 每頁頁尾「第 一 頁　二 組」、txt 結尾「組別：二」。
 * 組別不一定是數字 (一、二、九，也有申、巳)，存原字。以發文字號為準，取不到才用頁尾或「組別：」。
 * 組別不是股別：股別 (`section`) 是法院案號裡的承辦股 (「司執勇字」→ 勇)，組別是金拍屋自己的承辦組。
 */
fun extractTfascGroup(tfascCaseNumber: String, fullText: String): String =
    TFASC_GROUP_IN_CASE.find(tfascCaseNumber)?.groups?.get("g")?.value ?: tfascGroupMarks(fullText).firstOrNull() ?: ""

/** 發文字號裡的組別：「115北金職九字第133號」→ 九；清算案「115基清算仁字第1號」→ 仁。 */
val TFASC_GROUP_IN_CASE = Regex("""(?:金職|清算)(?<g>[^\s\d字第]{1,2})字第""")

/** 頁尾「第 一 頁 九 組」、txt 結尾「組別：二」(字之間的空格只是排版)。 */
val TFASC_GROUP_MARK = Regex("""第[ \t　]*[一二三四五六七八九十\d]{1,4}[ \t　]*頁[ \t　]*(?<g>[^\s\d頁組])[ \t　]*組|組別[ \t　]*[:：][ \t　]*(?<h>[^\s:：])""")

/** 公告內頁尾與「組別：」寫到的組別 (依出現順序，去重)。 */
fun tfascGroupMarks(fullText: String): List<String> =
    TFASC_GROUP_MARK.findAll(fullText).mapNotNull { it.groups["g"]?.value ?: it.groups["h"]?.value }.distinct().toList()

/** 組別取不到，或頁尾／「組別：」和發文字號不一致時的警示。 */
fun tfascGroupWarnings(group: String, fullText: String): List<String> {
    if (group.isBlank()) return listOf("未解析到金拍屋組別 (No TFASC group found)")
    val others = tfascGroupMarks(fullText).filter { it != group }
    return if (others.isEmpty()) emptyList()
    else listOf("金拍屋組別不一致：發文字號為「$group」，頁尾或組別欄寫「${others.joinToString("、")}」 (TFASC group mismatch)")
}

/** 使用情形、備註說是未登記建物的句子。 */
val UNREGISTERED_STATEMENT = Regex("""未登記建物|未辦(?:理)?(?:建築物|建物)所有權第一次登記|未辦(?:理)?保存登記""")

/**
 * 使用情形、備註說是未登記建物的建號：句子的主詞，也就是句中第一組建號。
 * 「264建號、265建號係未登記建物」→ {264, 265}；「拍賣之7364及7367建號建物為6554建號建物之增建，因未辦理建築物所有權
 * 第一次登記」→ {7364, 7367} (6554 是被增建的主建物，不算)；「暫編第2500建號之建物，係第556建號主建物之增建部分，未辦理…」→ {2500}；
 * 「第3200號建物係未辦保存登記建物」→ {3200}。
 */
fun unregisteredBuildingNumbers(text: String): Set<String> {
    val numbers = Regex("""第?\d+(?:建號|號)?(?:[、及和與]第?\d+(?:建號|號)?)*(?:建號|號建物)""")
    return text.replace(Regex("""\s"""), "").split(Regex("""[。；]""")).flatMap { sentence ->
        val at = UNREGISTERED_STATEMENT.find(sentence)?.range?.first ?: return@flatMap emptyList()
        val subject = numbers.find(sentence.substring(0, at)) ?: return@flatMap emptyList()
        Regex("""\d+""").findAll(subject.value).map { it.value }.toList()
    }.toSet()
}

/**
 * 使用情形、備註用表格「編號」指稱的未登記建物：句子的主詞「編號 2建物」(「編號 2建物為編號 1主建物之增建部分，
 * 係未辦保存登記之建物」→ {"2"}，編號 1 是被增建的主建物，不算)。編號是標別內建物表的列序，對應 [BuildingInfo.id]。
 */
fun unregisteredItemNumbers(text: String): Set<String> {
    val items = Regex("""編號(\d+(?:[、及和與]\d+)*)建物""")
    return text.replace(Regex("""\s"""), "").split(Regex("""[。；]""")).flatMap { sentence ->
        val at = UNREGISTERED_STATEMENT.find(sentence)?.range?.first ?: return@flatMap emptyList()
        val subject = items.find(sentence.substring(0, at)) ?: return@flatMap emptyList()
        Regex("""\d+""").findAll(subject.groupValues[1]).map { it.value }.toList()
    }.toSet()
}

/** 解析一個標別段落；土地與建物只在同一標別內對應。 */
fun parseBatch(
    section: BatchSection,
    landCells: CellPool<LandCells> = CellPool(emptyList()),
    buildingCells: CellPool<BuildingCells> = CellPool(emptyList()),
    anyBatch: Boolean = true
): Batch {
    val landResults = parseLandLocations(section.text, landCells, section.batchNumber, anyBatch)
    val usageAndRemarks = extractUsage(section.text) + "\n" + extractRemarks(section.text)
    val unregisteredInText = unregisteredBuildingNumbers(usageAndRemarks)
    val unregisteredItems = unregisteredItemNumbers(usageAndRemarks)
    // 表格的建號可能帶「暫編」(「暫編449」)，內文寫「暫編449建號建物，係未辦理…」只取得到 449，比對時去掉前綴
    val buildingResults = parseBuildings(section.text, buildingCells, wholeBuildingNumbers(usageAndRemarks))
        .map {
            if (it.buildingNumber.removePrefix("暫編") in unregisteredInText || it.id in unregisteredItems) it.copy(unregistered = true) else it
        }
        .let(::inheritMainTotalFloors)
    linkBuildingsToLand(landResults, buildingResults)
    val (caseNumber, owner) = extractCaseNumberAndOwner(section.text)
    // 備註是內文，換行可能斷在數字中間 (「新台幣：38,59」接「0,000元」)，接起各行再找
    val joinedText = section.text.lines().joinToString("") { it.trim() }
    val deposit = extractDeposit(joinedText)
    val minimalPriceTotal = extractMinimalPriceTotal(joinedText)
    val (unnaturalDeathEvidence, rebuttedUnnaturalDeath, uncertainUnnaturalDeath) = scanUnnaturalDeath(section.text)
    val usage = extractUsage(section.text)
    val remarks = extractRemarks(section.text)
    val handoverField = extractHandover(section.text)
    val handover = determineHandover(handoverField, usage + "\n" + remarks)
    // 分割變價拍賣只看本標別的使用情形與備註 (各欄分開找，句子才不會跨欄接在一起)；不看主旨
    val partitionSaleEvidence = findStatement(PARTITION_SALE, usage).ifBlank { findStatement(PARTITION_SALE, remarks) }
    // 持分拍賣依本標別的使用情形、備註與表格備考欄判斷
    val shareStatements = findShareSaleStatements(usage + "\n" + remarks + "\n" + extractTableNotes(section.text))
    val shareEvidence = shareStatements.firstOrNull()?.sentence ?: ""
    val shareTargets = shareSaleTargets(shareStatements)
    return Batch(
        batchNumber = section.batchNumber,
        caseNumber = caseNumber,
        owner = owner,
        deposit = deposit,
        minimalPriceTotal = minimalPriceTotal,
        handover = handover.handover,
        handoverField = handoverField,
        parkingHandover = handover.parking,
        commonAreaHandover = handover.commonArea,
        handoverEvidence = handover.evidence,
        usage = usage,
        unnaturalDeath = unnaturalDeathEvidence.isNotBlank(),
        unnaturalDeathEvidence = unnaturalDeathEvidence,
        isPartitionSale = partitionSaleEvidence.isNotBlank(),
        partitionSaleEvidence = partitionSaleEvidence,
        partitionSaleType = partitionSaleEvidence.ifBlank { null }?.let { partitionSaleType(usage + "\n" + remarks) },
        isShare = shareEvidence.isNotBlank(),
        shareEvidence = shareEvidence,
        remarks = remarks,
        landResults = landResults.map { it.copy(shareSale = shareTargets.coversLand(it)) },
        buildingResults = buildingResults.map { it.copy(shareSale = shareTargets.coversBuilding(it)) },
        warnings = computeBatchWarnings(landResults, buildingResults, deposit, minimalPriceTotal, owner) + handover.warnings +
            listOfNotNull(rebuttedUnnaturalDeath.ifBlank { null }?.let {
                "有人稱曾發生非自然死亡，但死亡地點不在本件標的，判定為非凶宅 " +
                    "(A death was mentioned, but it happened outside this property; not flagged): $it"
            }) +
            listOfNotNull(uncertainUnnaturalDeath.ifBlank { null }?.takeIf { unnaturalDeathEvidence.isBlank() }?.let {
                "有疑似或傳聞的非自然死亡說法，但無法明確確認，依原則判定為非凶宅 " +
                    "(An unnatural death was only suspected or rumoured, not confirmed; not flagged): $it"
            })
    )
}

/** 可以解析的公告檔：PDF 或 txt。 */
fun isNoticeFile(file: File): Boolean = file.name.lowercase().let { it.endsWith(".pdf") || it.endsWith(".txt") }

fun main(args: Array<String>) {
    // 徹底關閉 PDFBox / FontBox 冗長 Log 與 Warning
    System.setProperty("org.apache.commons.logging.Log", "org.apache.commons.logging.impl.NoOpLog")
    Logger.getLogger("org.apache.pdfbox").level = Level.OFF
    Logger.getLogger("org.apache.fontbox").level = Level.OFF
    Logger.getLogger("org.apache.fontbox.ttf").level = Level.OFF
    Logger.getLogger("org.apache.fontbox.ttf.CmapSubtable").level = Level.OFF

    val jsonMode = args.contains("--json")
    val fileArgs = args.filter { it != "--json" }

    if (jsonMode) {
        // Single-PDF, machine-readable mode: exactly one JSON document to stdout, no console
        // banner/decoration. A missing/unreadable file or parse error is a non-zero exit so
        // the caller (api-core's subprocess client) treats it as a hard failure.
        val pdfPath = fileArgs.firstOrNull()
        if (pdfPath == null) {
            System.err.println("Error: --json requires a PDF file path argument")
            kotlin.system.exitProcess(1)
        }
        val pdfFile = File(pdfPath)
        if (!pdfFile.exists()) {
            System.err.println("Error: file not found: $pdfPath")
            kotlin.system.exitProcess(1)
        }
        try {
            val notice = parseNoticeFile(pdfFile)
            printJson(notice, renderReport(notice))
        } catch (e: Exception) {
            System.err.println("Error parsing file $pdfPath: ${e.message}")
            kotlin.system.exitProcess(1)
        }
        return
    }

    println("==================================================")
    println("     法院拍賣公告 - 多檔案批次土地與建號解析器     ")
    println("  Court Auction Announcement - Land & Building Parser  ")
    println("==================================================")

    val noticeFiles = if (fileArgs.isNotEmpty()) {
        fileArgs.map { File(it) }.filter { it.exists() && isNoticeFile(it) }
    } else {
        val projectDir = File("tests/fixtures")
        projectDir.listFiles { f -> isNoticeFile(f) }?.sortedBy { it.name } ?: emptyList()
    }

    if (noticeFiles.isEmpty()) {
        println("⚠️ 提示 (Notice)：未找到任何公告檔案 (No notice files found)。請將拍賣公告 PDF 或 txt 檔放入 tests/fixtures 目錄中。")
        return
    }

    // 例：「40 PDF、3 txt」
    val fileCounts = noticeFiles.groupingBy { it.extension.lowercase() }.eachCount()
        .entries.sortedBy { it.key }.joinToString("、") { (ext, n) -> "$n ${if (ext == "pdf") "PDF" else ext}" }

    println("共找到 ${noticeFiles.size} 個公告檔案 ($fileCounts) (Found ${noticeFiles.size} notice files)，開始進行批次解析...\n")

    for ((fileIndex, noticeFile) in noticeFiles.withIndex()) {
        println("==================================================")
        println("📄 檔案 File [${fileIndex + 1}/${noticeFiles.size}]：${noticeFile.name}")

        try {
            print(renderReport(parseNoticeFile(noticeFile)))
        } catch (e: Exception) {
            println("==================================================")
            println("解析檔案 File ${noticeFile.name} 時發生錯誤 (Error parsing file)：" + e.message)
            e.printStackTrace()
        }
        println("\n")
    }

    println("==================================================")
    println("✅ 所有 ${noticeFiles.size} 個公告檔案 ($fileCounts) 批次解析完畢 (Batch Parsing Completed)！")
    println("==================================================")
}

/**
 * The human-readable bilingual result for one PDF, in two levels: the PDF-level fields
 * (case number, bidding date/time, opening place), then one block per 標別 with its
 * deposit, minimal price total, land and building rows, usage, remarks and warnings. Console mode
 * prints it right after the file name line; `--json` returns it as `report`.
 */
fun renderReport(notice: Notice): String {
    val out = StringBuilder()
    fun line(s: String) {
        out.append(s).append('\n')
    }
    val separator = "=================================================="

    // PDF 層 (一位債務人的一個拍賣案)
    line("   🏷️ 案件來源 Case Source: " + notice.caseSource.label)
    if (notice.court.isNotBlank()) line("   🏛️ 法院 Court: " + notice.court)
    if (notice.caseNumber.isNotBlank()) line("   📁 案號 Case Number: " + notice.caseNumber)
    if (notice.tfascCaseNumber.isNotBlank()) line("   🏦 金拍屋案號 TFASC Case Number: " + notice.tfascCaseNumber)
    if (notice.tfascGroup.isNotBlank()) line("   👥 組別 TFASC Group: " + notice.tfascGroup + " 組")
    if (notice.owner.isNotBlank()) line("   👤 財產所有人 Owner: " + notice.owner)
    if (notice.biddingDateTime.isNotBlank()) line("   ⏰ 投標日時間 Bidding Date & Time: " + notice.biddingDateTime)
    if (notice.openingPlace.isNotBlank()) line("   📍 開標地點 Opening Place: " + notice.openingPlace)
    if (notice.section.isNotBlank()) line("   🗂️ 股別: \"${notice.section}\" 股")
    line("   📦 共 ${notice.batches.size} 個標別 (${notice.batches.size} batch${if (notice.batches.size == 1) "" else "es"})")
    line(separator)

    // 標別層 (投標書一張填一個標別)
    val showBatchOwner = notice.owner.isBlank()
    for (batch in notice.batches) {
        val title = "標別 Batch Number: ${batch.batchNumber ?: "(未標示)"}"
        line("  ┌─ $title " + "─".repeat(maxOf(4, 44 - title.length)))
        fun row(s: String = "") {
            line(if (s.isEmpty()) "  │" else "  │ $s")
        }
        if (showBatchOwner && batch.owner.isNotBlank()) row("👤 財產所有人 Owner: " + batch.owner)
        row("💵 保證金 Deposit: " + batch.deposit.ifBlank { "(未解析到 Not found)" })
        val total = priceToYuan(batch.minimalPriceTotal)
        val sum = batch.landBuildingPriceSum
        val check = when {
            total == null -> ""
            total == sum -> " ✅ (土地+建物 Land+Building = ${formatYuan(sum)})"
            else -> " ❌ (土地+建物 Land+Building = ${formatYuan(sum)})"
        }
        row("💰 拍賣最低價額合計 Minimal Price Total: " + batch.minimalPriceTotal.ifBlank { "(未解析到 Not found)" } + check)
        if (batch.handover.isNotBlank() || batch.handoverField.isNotBlank()) {
            val source = if (batch.handoverField.isNotBlank() && !HANDOVER_DEFINITE.matches(batch.handoverField)) {
                " (依內文 From text；點交情形欄 Field: ${batch.handoverField})"
            } else ""
            row("📋 點交情形 Handover: " + batch.handover.ifBlank { "無法判定 Undetermined" } + source)
        }
        if (batch.parkingHandover.isNotBlank()) row("🚗 停車位點交 Parking Handover: " + batch.parkingHandover)
        if (batch.commonAreaHandover.isNotBlank()) row("🏛️ 共有部分點交 Common Area Handover: " + batch.commonAreaHandover)
        for (e in batch.handoverEvidence) row("   " + e)
        if (batch.unnaturalDeath) {
            row("☠️ 非自然死亡 (凶宅) Unnatural Death: 是 Yes")
            row("   " + batch.unnaturalDeathEvidence)
        } else {
            row("☠️ 非自然死亡 (凶宅) Unnatural Death: 否 No")
        }
        // 兩種分割變價拍賣各印一行，是的那一種下面印判定依據
        for (type in PartitionSaleType.values()) {
            val yes = batch.partitionSaleType == type
            row("⚖️ ${type.label}: " + if (yes) "是 Yes" else "否 No")
            if (yes) row("   " + batch.partitionSaleEvidence)
        }
        if (batch.isShare) {
            row("🧩 拍賣持分 Share(僅拍賣應有部分): 是 Yes" + (batch.shareScope?.let { ", $it" } ?: ""))
            row("   " + batch.shareEvidence)
        } else {
            row("🧩 拍賣持分 Share(僅拍賣應有部分): 否 No")
        }
        batch.buildingAreaSqm?.let {
            row("📐 建物面積 Building Area: " + formatArea(it))
            row("   樓層面積合計 Floor Area: " + formatArea(batch.floorAreaSqm!!))
            row("   陽台/平台 Balcony/Platform: " + formatArea(batch.balconySqm!!))
        }
        batch.pricePerPing?.let { row("🏷️ 每坪單價 Price per Ping: " + "%,.1f".format(it) + " 元/坪") }

        // 該標別的土地
        row()
        if (batch.landResults.isEmpty()) {
            row("ℹ️ 本標別無拍賣土地標的（僅法拍建物）。No land target in this batch (Building only).")
        } else {
            row("🎯 土地 Land (共 ${batch.landResults.size} 筆土地標的)：")
            for ((index, item) in batch.landResults.withIndex()) {
                row("【土地標的 Land Target ${index + 1}】")
                if (item.county.isNotBlank()) row("  📍 縣市 City/County:            " + item.county)
                if (item.district.isNotBlank()) row("  📍 鄉鎮市區 District:           " + item.district)
                row("  📍 段別 Section:                " + item.section)
                row("  🔹 小段 Subsection:             " + (if (item.subSection.isBlank()) "(無小段 / 空白 None/Blank)" else item.subSection))
                row("  📌 地號 Land Number:            " + (if (item.landNumber.isBlank()) "None" else item.landNumber + " 地號 (Land No. " + item.landNumber + ")"))
                if (item.rightScope.isNotBlank()) row("  ⚖️ 權利範圍 Ownership Scope:    " + item.rightScope)
                if (item.shareSale) row("  🧩 拍賣持分 Share:              " + (batch.shareScope ?: item.rightScope))
                if (item.landMinimalPrice.isNotBlank()) row("  💰 最低拍賣價格 Land Minimal Price: " + item.landMinimalPrice)
                val bldgText = if (item.buildingNumbers.isNotEmpty()) {
                    item.buildingNumbers.joinToString(", ") { it + " 建號 (Building No. " + it + ")" }
                } else {
                    "(無對應建號 No Corresponding Building Number)"
                }
                row("  🏢 對應建號 Building Number:   " + bldgText)
            }
        }

        // 該標別的建物
        if (batch.buildingResults.isNotEmpty()) {
            row()
            row("🏢 建物 Building (共 ${batch.buildingResults.size} 筆建物標的)：")
            for ((index, item) in batch.buildingResults.withIndex()) {
                row("【建物標的 Building Target ${index + 1}】")
                row("  🏢 建號 Building Number:       " + item.buildingNumber + " 建號 (Building No. " + item.buildingNumber + ")")
                if (item.buildingType.isNotBlank()) row("  🏠 建物型態 Building Type:     " + formatBuildingType(item.buildingType))
                if (item.baseLocation.isNotBlank()) row("  📍 基地坐落 Base Location:     " + item.baseLocation)
                if (item.totalFloors != null) row("  🏢 房屋層數 Total Floors:      " + item.totalFloors + " 層 (" + item.totalFloors + " Stories)")
                if (item.locatedFloor.isNotBlank()) row("  🚪 所在樓層 Located Floor:     " + formatLocatedFloor(item.locatedFloor))
                if (item.buildingType == "house") {
                    row("  📐 一層面積 First Floor Area:  " + (item.firstFloorSqm?.let { formatArea(it) } ?: "無 None"))
                }
                if (item.ownedAreaSqm != null) {
                    row("  📐 建物面積 Building Area:     " + formatArea(item.ownedAreaSqm))
                    if (item.scopeRatio != null && item.scopeRatio.compareTo(BigDecimal.ONE) != 0) {
                        row("     = 整筆 Whole " + formatArea(item.wholeAreaSqm!!) + " × 權利範圍 " + item.rightScope)
                    }
                    row("     樓層面積合計 (整筆) Floor Area:    " + formatArea(item.floorAreaSqm!!))
                    row("     陽台/平台 (整筆) Balcony/Platform: " + formatArea(item.balconySqm))
                    if (item.unregistered) row("     ⚠️ 未登記建物，不算進標別建物面積 Unregistered; not in the batch area")
                    if (item.rooftopAddition) row("     🏗️ 頂樓增建 Rooftop addition")
                }
                if (item.rightScope.isNotBlank()) row("  ⚖️ 權利範圍 Ownership Scope:    " + item.rightScope)
                if (item.shareSale) row("  🧩 拍賣持分 Share:              " + (batch.shareScope ?: item.rightScope))
                if (item.buildingMinimalPrice.isNotBlank()) row("  💰 最低拍賣價格 Building Minimal Price: " + item.buildingMinimalPrice)
            }
        }

        if (batch.usage.isNotBlank()) {
            row()
            row("🏠 使用情形 Usage:")
            for (u in batch.usage.lines()) row("  " + u)
        }
        if (batch.remarks.isNotBlank()) {
            row()
            row("📝 備註 Remarks:")
            for (r in batch.remarks.lines()) row("  " + r)
        }
        if (batch.warnings.isNotEmpty()) {
            row()
            row("⚠️ 警示 Warnings:")
            for (w in batch.warnings) row("  - " + w)
        }
        line("  └" + "─".repeat(48))
    }

    if (notice.warnings.isNotEmpty()) {
        line("⚠️ 整份公告警示 Notice Warnings:")
        for (w in notice.warnings) line("  - " + w)
    }
    return out.toString()
}

// 格式化投標日時間為標準格式 (例如: 115/09/10 14:30)
fun formatBiddingDateTime(raw: String): String {
    if (raw.isBlank()) return ""

    val regex = Regex("""(?<year>\d{2,3})\s*年\s*(?<month>\d{1,2})\s*月\s*(?<day>\d{1,2})\s*日\s*(?:(?<period>上午|早上|下午|中午|晚上))?\s*(?<hour>\d{1,2})\s*(?:時|點)\s*(?:(?<minute>\d{1,2})\s*分|整)?""")
    val match = regex.find(raw) ?: return raw

    val year = match.groups["year"]?.value?.toIntOrNull() ?: return raw
    val month = match.groups["month"]?.value?.toIntOrNull() ?: return raw
    val day = match.groups["day"]?.value?.toIntOrNull() ?: return raw
    val period = match.groups["period"]?.value ?: ""
    var hour = match.groups["hour"]?.value?.toIntOrNull() ?: return raw
    val minute = match.groups["minute"]?.value?.toIntOrNull() ?: 0

    if (period in listOf("下午", "晚上")) {
        if (hour < 12) {
            hour += 12
        }
    } else if (period in listOf("上午", "早上")) {
        if (hour == 12) {
            hour = 0
        }
    }

    return String.format("%d/%02d/%02d %02d:%02d", year, month, day, hour, minute)
}

// 提取投標日與時間並格式化為標準格式 (如：115/09/10 14:30)
fun extractBiddingDateTime(fullText: String): String {
    val normalized = fullText.lines().map { it.trim() }.joinToString(" ")

    // 優先策略 1: 公告主文「投標日、時及場所：115年9月15日上午9時30分起」或「115年9月17日下午2時30分起」
    val noticeRegex = Regex("""投標日[、，\s]*時(?:及場所)?[:：]\s*(?:中華民國)?\s*(?<datetime>\d{2,3}\s*年\s*\d{1,2}\s*月\s*\d{1,2}\s*日\s*(?:上午|早上|下午|中午|晚上)?\s*\d{1,2}\s*(?:時|點)\s*(?:\d{1,2}\s*分)?(?:\s*起)?)""")
    val match1 = noticeRegex.find(normalized)
    if (match1 != null) {
        val raw = match1.groups["datetime"]?.value?.replace(" ", "") ?: ""
        return formatBiddingDateTime(raw)
    }

    // 策略 2: 備註欄「投標日期：中華民國115年9月16日下午2點30分到3點30分」
    val remarksRegex = Regex("""投標日(?:期)?[:：]\s*(?:中華民國)?\s*(?<datetime>\d{2,3}\s*年\s*\d{1,2}\s*月\s*\d{1,2}\s*日\s*(?:上午|早上|下午|中午|晚上)?\s*\d{1,2}\s*(?:時|點)\s*(?:\d{1,2}\s*分)?(?:\s*(?:到|至|起)\s*(?:上午|早上|下午|中午|晚上)?\s*\d{1,2}\s*(?:時|點)\s*(?:\d{1,2}\s*分)?)?)""")
    val match2 = remarksRegex.find(normalized)
    if (match2 != null) {
        val raw = match2.groups["datetime"]?.value?.replace(" ", "") ?: ""
        return formatBiddingDateTime(raw)
    }

    return ""
}

// 安全取得 MatchResult 命名群組值
fun MatchResult.safeGroupValue(groupName: String): String {
    return try {
        this.groups[groupName]?.value ?: ""
    } catch (e: Exception) {
        ""
    }
}

// 中文數字轉換為整數 (例如 "五" -> 5, "十二" -> 12, "14" -> 14)
fun chineseNumberToInt(cn: String): Int? {
    val trimmed = cn.trim()
    trimmed.toIntOrNull()?.let { return it }
    
    val map = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '兩' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9
    )
    if (trimmed == "十") return 10
    if (trimmed.startsWith("十")) {
        val digit = map[trimmed.getOrNull(1)] ?: 0
        return 10 + digit
    }
    if (trimmed.endsWith("十")) {
        val digit = map[trimmed[0]] ?: 1
        return digit * 10
    }
    if (trimmed.length == 3 && trimmed[1] == '十') {
        val tens = map[trimmed[0]] ?: 1
        val ones = map[trimmed[2]] ?: 0
        return tens * 10 + ones
    }
    if (trimmed.length == 1 && map.containsKey(trimmed[0])) {
        return map[trimmed[0]]
    }
    return null
}

// 格式化所在樓層為雙語字串
fun formatLocatedFloor(floor: String): String {
    val num = floor.toIntOrNull()
    if (num != null) {
        val ordinal = when {
            num % 100 in 11..13 -> "${num}th"
            num % 10 == 1 -> "${num}st"
            num % 10 == 2 -> "${num}nd"
            num % 10 == 3 -> "${num}rd"
            else -> "${num}th"
        }
        return "$num 樓 ($ordinal Floor)"
    }
    if (floor.contains("~")) {
        return "$floor 樓 (Floors $floor)"
    }
    Regex("""B(\d+)""").matchEntire(floor)?.let { return "$floor (Basement ${it.groupValues[1]})" }
    if (floor.contains("地下")) {
        return "$floor (Basement)"
    }
    if (floor.contains("頂")) {
        return "$floor (Rooftop)"
    }
    return floor
}

// 格式化建物型態為雙語字串
fun formatBuildingType(type: String): String {
    return when (type.lowercase()) {
        "house" -> "透天 (House / house)"
        "elevator" -> "大樓 (Elevator Building / elevator)"
        "walk-up" -> "公寓 (Walk-up Apartment / walk-up)"
        else -> type
    }
}

// 提取權利範圍 (如：全部, 20000分之166, 100000分之264, 1/2, 公同共有10000分之19, 1分之1(公同共有))
fun extractRightScope(text: String): String {
    // 移除備考之後的文字，避免誤取備考欄位中的持分註記（例如：備考 各1/2、備考 各83/20000）
    val textBeforeRemarks = if (text.contains("備考")) {
        text.substringBefore("備考")
    } else {
        text
    }

    // 優先策略 1: 緊鄰最低拍賣價格前方的權利範圍 (例如 "全部 3,072,000元", "1分之1 2,816,000元", "10000分之61 948,000元")
    val priceAdjacentRegex = Regex("""(?<scope>(?:公同共有)?(?:全部|\d+\s*(?:萬)?\s*分\s*之\s*\d+|\d+/\d+)(?:[(（]公同共有[)）])?)\s+(?=\d{1,3}(?:,\d{3})+\s*元|\d+\s*元)""")
    val adjacentMatch = priceAdjacentRegex.find(textBeforeRemarks) ?: priceAdjacentRegex.find(text)
    if (adjacentMatch != null) {
        return adjacentMatch.groups["scope"]!!.value.replace(Regex("""\s+"""), "")
    }

    // 策略 2: 中文分數格式 (例如 20000分之166, 100000分之264, 5分之1)
    val fractionRegex = Regex("""(?:公同共有)?\d+\s*(?:萬)?\s*分\s*之\s*\d+(?:[(（]公同共有[)）])?""")
    val fractionMatch = fractionRegex.find(textBeforeRemarks) ?: fractionRegex.find(text)
    if (fractionMatch != null) {
        return fractionMatch.value.replace(Regex("""\s+"""), "")
    }

    // 策略 3: 「全部」
    if (textBeforeRemarks.contains("全部") || text.contains("全部")) {
        return "全部"
    }

    // 策略 4: 斜線分數 (例如 1/2)，需確保非日期格式
    val slashMatch = Regex("""(?<!\d/)\b\d+/\d+\b(?!/\d)""").find(textBeforeRemarks)
    if (slashMatch != null) {
        return slashMatch.value
    }

    return ""
}

/**
 * 依版面位置排序後，權利範圍欄常被最低拍賣價格欄截斷：欄位開頭留在該列價格之前
 * (「10000分之 5,950,000元」「100000 分 1,415,000元」「公同共有7 8,720,000元」「4分之1(公 37,000,000元」)，
 * 其餘落在下面幾行的行尾 (「166」「之249」「91000分之」「1528」「同共有)」「… 合計: 46.09 分之1」)。
 * 從該列價格前的片段接起後續各行的行尾片段，保留欄位全部文字 (例如「公同共有791000分之1528」「4分之1(公同共有)」)。
 * 拼不出完整的權利範圍 (見 [isCompleteRightScope]) 則回傳 ""。
 */
fun extractSplitRightScope(lines: List<String>, rowIndex: Int): String {
    val price = """(?:\d{1,3}(?:,\d{3})+|\d+)\s*元"""
    val row = lines[rowIndex].trim()
    val head = Regex("""(?:^|\s)(?<frag>$RIGHT_SCOPE_HEAD)\s+$price""").find(row) ?: return ""
    var lastFragment = head.groups["frag"]!!.value.replace(Regex("""\s+"""), "")
    val scope = StringBuilder(lastFragment)
    for (i in rowIndex + 1 until minOf(rowIndex + 4, lines.size)) {
        val lastToken = lines[i].trim().split(Regex("""\s+""")).last()
        if (!lastToken.matches(Regex("""[\d萬分之公同共有()（）]+"""))) break
        // 已完整時，數字開頭的片段只有在上一段寫滿欄寬 (「0000分之1」接「9」) 才是接續，否則是別欄的數字
        if (isCompleteRightScope(scope.toString()) && lastToken.first().isDigit() && lastFragment.length < 6) break
        scope.append(lastToken)
        lastFragment = lastToken
    }
    return scope.toString().takeIf { isCompleteRightScope(it) } ?: ""
}

/**
 * 權利範圍欄在價格前的開頭片段：「全部」「1分之1」「10000分之」「100000 分」「1/2」「4分之1(公」，
 * 或「公同共有」開頭的「公同共有7」「公同共有」，連「公同共有」本身也可能被截斷 (「公同共」「公」)。
 */
const val RIGHT_SCOPE_HEAD =
    """(?<![\d.,])(?:公同共有(?:全部|\d+/\d+|\d+(?:\s*萬)?(?:\s*分(?:\s*之(?:\s*\d+)?)?)?)?|公同共|公同|公|(?:全部|\d+/\d+|\d+(?:\s*萬)?(?:\s*分(?:\s*之(?:\s*\d+)?)?)?)(?:[(（][公同共有]*[)）]?)?)"""

/** 完整的權利範圍：「全部」「全部(1分之1)」「1/2」「X分之Y」(X 可寫成「96萬」)，可帶「公同共有」前綴或「(公同共有)」後綴。 */
fun isCompleteRightScope(scope: String): Boolean =
    scope.matches(Regex("""(?:公同共有)?(?:全部(?:[(（]1分之1[)）])?|\d+/\d+|\d+萬?分之\d+)(?:[(（]公同共有[)）])?"""))

// 提取最低拍賣價格 (如：717,000元, 3,072,000元, 8,300,000元)
fun extractMinimalPrice(text: String): String {
    val priceMatch = Regex("""(?<!合計|保證金)(?<price>\d{1,3}(?:,\d{3})+\s*元|\d+\s*元)""").find(text)
    return priceMatch?.value?.replace(" ", "") ?: ""
}

/**
 * 依版面位置 (由上而下、由左而右) 排序後的全文，並清掉不屬於內文的雜訊：
 * 左邊界的行號 (01、02…，皆位於頁面最左側)、頁碼 (「第三頁」) 與「(續上頁)」。
 * 多標別公告用預設順序抽字時，「標別: X」標題會與內容錯置 (例如 標別4、標別5 連在一起)；
 * 依位置排序後每個標題才會緊接著該標的內容，才能依標別切段 (見 [splitBatches])。
 */
fun extractPositionSortedText(document: PDDocument): String {
    val stripper = object : PDFTextStripper() {
        override fun writeString(text: String, textPositions: List<TextPosition>) {
            val isMarginLineNumber = text.trim().matches(Regex("""\d{1,2}""")) &&
                textPositions.all { it.xDirAdj < MARGIN_LINE_NUMBER_MAX_X }
            if (!isMarginLineNumber) super.writeString(text, textPositions)
        }
    }
    stripper.sortByPosition = true
    // 不換行空白 (U+00A0) 不算 \s：「吳興 \u00A0三 61-6」這種列會整列比對不到，先換成一般空白
    // 全形空白 (U+3000) 也一樣 (金拍屋表格「　　　4,526.00」)
    return stripper.getText(document).replace('\u00A0', ' ').replace('\u3000', ' ').lines()
        .map { it.trim() }
        .filterNot { PAGE_MARK_LINE.matches(it) }
        .joinToString("\n")
}

/** 左邊界行號的 x 座標上限 (行號約在 x=41，內文自 x≈67 起)。 */
const val MARGIN_LINE_NUMBER_MAX_X = 60f

/** 全形英數轉半形並轉大寫 (例如 "１２" -> "12", "ａ" -> "A")。 */
fun normalizeBatchNumber(raw: String): String =
    raw.map { c -> if (c in '０'..'９' || c in 'Ａ'..'Ｚ' || c in 'ａ'..'ｚ') (c.code - 0xFEE0).toChar() else c }
        .joinToString("").uppercase()

/**
 * 標別標題：法院公告的「標別: X」(X 可為數字 1、2、10，天干甲乙丙丁…，或英文字母 A、B、C…)，
 * 或金拍屋公告自成一行的「1標：」「2標：」。標別用 [batchLabel] 取出。
 */
val BATCH_HEADER_REGEX = Regex(
    """(?m)標[ \t]*別[ \t]*[:：][ \t]*(?<batch>[0-9０-９]+|[甲乙丙丁戊己庚辛壬癸]|[A-Za-zＡ-Ｚａ-ｚ])(?![0-9０-９A-Za-zＡ-Ｚａ-ｚ])""" +
        """|^[ \t]*(?<tfascBatch>[0-9０-９]+|[甲乙丙丁戊己庚辛壬癸])[ \t]*標[ \t]*[:：][ \t]*$"""
)

/** [BATCH_HEADER_REGEX] 比對到的標別 (已轉半形大寫)。 */
fun batchLabel(m: MatchResult): String = normalizeBatchNumber((m.groups["batch"] ?: m.groups["tfascBatch"])!!.value)

/**
 * 附表區塊：自「附表：」(附表表格的標題) 起；找不到時退回第一個「附表」，再找不到則為全文。
 * 公告正文的「均詳如附表。」不帶冒號，不會被當成附表起點。
 */
fun getAttachmentText(fullText: String): String {
    val start = Regex("""附\s*表\s*[:：]""").find(fullText)?.range?.first
        ?: fullText.indexOf("附表").takeIf { it != -1 }
        ?: 0
    return fullText.substring(start)
}

/** 附表中的一個標別段落：標別 (未標示為 null) 與該標別的附表文字。 */
data class BatchSection(val batchNumber: String?, val text: String)

/**
 * 依「標別: X」把附表切成一段一段，每段為一個可投標的標別。
 * 沒有任何標別標題時 (只有一個標)，整個附表為一段，batchNumber 為 null。
 * 需傳入 [extractPositionSortedText] 的附表，標題才會在正確位置。
 */
fun splitBatches(attachmentText: String): List<BatchSection> {
    val headers = BATCH_HEADER_REGEX.findAll(attachmentText).toList()
    if (headers.isEmpty()) return listOf(BatchSection(null, attachmentText))
    return headers.mapIndexed { i, m ->
        val end = if (i + 1 < headers.size) headers[i + 1].range.first else attachmentText.length
        BatchSection(batchLabel(m), attachmentText.substring(m.range.last + 1, end))
    }
}

/** 保證金金額 (如：「三、保證金新台幣：154,000元。」→ "154,000元")；找不到為 ""。 */
fun extractDeposit(text: String): String =
    Regex("""保\s*證\s*金\s*(?:金\s*額)?\s*[:：]?\s*(?:新\s*[台臺]\s*幣)?\s*[:：]?\s*(?<amount>\d{1,3}(?:,\d{3})+|\d+)\s*元""")
        .find(text)?.let { it.groups["amount"]!!.value + "元" }
        ?: chineseAmountAfter(Regex("""保\s*證\s*金\s*(?:金\s*額)?\s*[:：]?\s*(?:新\s*[台臺]\s*幣)?\s*[:：]?\s*"""), text)

/** 拍賣最低價額合計 (如：「二、拍賣最低價額合計新台幣：42,760,000元」→ "42,760,000元")；找不到為 ""。 */
fun extractMinimalPriceTotal(text: String): String =
    Regex("""(?:最\s*低\s*(?:拍\s*賣\s*)?|應\s*買\s*)價\s*額?\s*合\s*計\s*(?:新\s*[台臺]\s*幣)?\s*[:：]?\s*(?<amount>\d{1,3}(?:,\d{3})+|\d+)\s*元""")
        .find(text)?.let { it.groups["amount"]!!.value + "元" }
        ?: chineseAmountAfter(Regex("""(?:最\s*低\s*(?:拍\s*賣\s*)?|應\s*買\s*)價\s*額?\s*合\s*計\s*(?:新\s*[台臺]\s*幣)?\s*[:：]?\s*"""), text)

/** 中文大寫或小寫數字的金額字元。 */
const val CHINESE_AMOUNT_CHARS = "零〇壹貳參叁肆伍陸柒捌玖拾佰仟萬億一二兩三四五六七八九十百千"

/**
 * 中文數字的金額換成整數：「玖佰柒拾捌萬」→ 9780000、「壹佰玖拾伍萬陸仟」→ 1956000、「貳仟肆佰柒拾肆萬壹仟」→ 24741000；
 * 有不認得的字時為 null。
 */
fun chineseAmountToLong(s: String): Long? {
    val digits = mapOf(
        '零' to 0, '〇' to 0, '壹' to 1, '一' to 1, '貳' to 2, '二' to 2, '兩' to 2, '參' to 3, '叁' to 3, '三' to 3,
        '肆' to 4, '四' to 4, '伍' to 5, '五' to 5, '陸' to 6, '六' to 6, '柒' to 7, '七' to 7, '捌' to 8, '八' to 8, '玖' to 9, '九' to 9
    )
    val units = mapOf('拾' to 10L, '十' to 10L, '佰' to 100L, '百' to 100L, '仟' to 1000L, '千' to 1000L)
    if (s.isEmpty()) return null
    var yi = 0L         // 億的部分
    var wan = 0L        // 萬的部分
    var section = 0L    // 目前這一段 (萬以下)
    var digit = -1L     // 還沒乘上單位的數字
    for (c in s) {
        when {
            c in digits -> digit = digits[c]!!.toLong()
            c in units -> { section += (if (digit < 0) 1 else digit) * units[c]!!; digit = -1 }
            c == '萬' -> { wan = section + maxOf(digit, 0); section = 0; digit = -1 }
            c == '億' -> { yi = wan * 10_000 + section + maxOf(digit, 0); wan = 0; section = 0; digit = -1 }
            else -> return null
        }
    }
    return yi * 100_000_000 + wan * 10_000 + section + maxOf(digit, 0)
}

/** `label` 之後的中文數字金額 (「保證金新台幣：壹佰玖拾伍萬陸仟元」) 寫成「1,956,000元」；找不到為 ""。 */
fun chineseAmountAfter(label: Regex, text: String): String {
    val m = Regex(label.pattern + "(?<amount>[$CHINESE_AMOUNT_CHARS]+)\\s*元").find(text) ?: return ""
    return chineseAmountToLong(m.groups["amount"]!!.value)?.let { formatYuan(it) } ?: ""
}

/**
 * 附表表頭的案號與財產所有人 (如：「115年司執字125891號 財產所有人：蕭宇筌」)。
 * 所有人過長時會折到下一行 (例如「…高小恬、高」「鈺貴、高玉玲」)，接到表格標題 (「編」) 之前為止。
 */
fun extractCaseNumberAndOwner(text: String): Pair<String, String> {
    val lines = text.lines()
    val headerRegex = Regex("""(?<case>\d{2,3}\s*年\s*度?\s*\S{0,8}?字\s*第?\s*\d+\s*號)[\s\u3000]*(?:財\s*產\s*所\s*有\s*人|債\s*務\s*人)\s*[:：]\s*(?<owner>.*)$""")
    for ((i, line) in lines.withIndex()) {
        val m = headerRegex.find(line) ?: continue
        val owner = StringBuilder(m.groups["owner"]!!.value.trim())
        var j = i + 1
        while (j < lines.size && owner.isNotEmpty() && isOwnerContinuation(lines[j])) {
            owner.append(lines[j].trim())
            j++
        }
        return Pair(m.groups["case"]!!.value.replace(Regex("""\s+"""), ""), owner.toString())
    }
    return Pair("", "")
}

/** 財產所有人折行的延續：只有人名與頓號，且不是表格標題 (「編 土地坐落…」「編號 建號…」)。 */
fun isOwnerContinuation(line: String): Boolean {
    val t = line.trim()
    return t.isNotEmpty() && !t.startsWith("編") && t.matches(Regex("""[一-龥A-Za-z、，()（）]+"""))
}

/**
 * 點交情形欄的原文 (如：「點交情形 點交否: 不點交」→ "不點交")；找不到為 ""。
 * 欄位寫成整句說明 (「…拍定後不涉及點」「交」) 時會折行，接到下一欄或頁尾為止。
 */
fun extractHandover(text: String): String {
    // 金拍屋 PDF 可能沒有「點交否」：「點交情形 如備註或使用情形欄所示」
    val m = Regex("""點\s*交\s*否\s*[:：]?\s*(?<value>[^\n]+)""").find(text)
        ?: Regex("""(?m)^\s*點\s*交\s*情\s*形\s*[:：]?[ \t\u3000]*(?<value>[^\n]+)""").find(text)
        ?: return ""
    val first = m.groups["value"]!!.value.trim()
    if (!first.contains(Regex("[，,。；;]")) || HANDOVER_DEFINITE.matches(first)) return first
    val rest = text.substring(m.range.last + 1).lines().drop(1)
        .takeWhile { it.isNotBlank() && !HANDOVER_FIELD_END.containsMatchIn(it.trim()) }
    return first + rest.joinToString("") { it.trim() }
}

/** 點交情形欄之後的下一欄、下一標別或換頁。 */
val HANDOVER_FIELD_END =
    Regex("""^(?:\d{2}\s+)?(?:使\s*用\s*情\s*形|備\s*註|標\s*別|編\s*號|附\s*表|第\s*[一二三四五六七八九十]+\s*頁|[(（]續)""")

/** 點交情形欄本身就有答案 (「點交」「不點交」「部分點交」「部分點交、部分不點交」)，不是「如備註或使用情形欄所示」之類的指引。 */
val HANDOVER_DEFINITE = Regex("""^(?:不點交|點交|部分點交(?:、?部分不點交)?)$""")

/** 欄位的答案統一成 "點交" / "不點交" / "部分點交"。 */
fun normalizeHandover(field: String): String = if (field.startsWith("部分")) "部分點交" else field

/** 內文中的「點交」；是肯定、否定或都不是，由 [handoverVerdict] 看它前後的字決定。 */
val HANDOVER_STATEMENT = Regex("""點交""")

/** 「點交」之前緊接著的否定說法 (「不點交」「均不點交」「無法點交」「不涉及點交」「不在本公司及…法院點交範圍」)。 */
val HANDOVER_NEGATIVE = Regex(
    """(?:不予?|不再|不為|不得|不能|不負責?|不涉及?|不屬於?|不包[含括]|不在[^，,。；;]{0,20}?|無法|無從|無須|無需|無庸|無涉|毋庸|毋須|未能|未予?|未涉及?|難以|非屬?|免予?)""" +
        """(?:辦理|進行|執行|負責|依法|[依按]現況)*$"""
)

/** 「點交」之前緊接著的肯定說法 (「拍定後點交」「依現況點交」「按債務人占有現況點交」「仍予點交」「方為點交」「僅建物點交」)。 */
val HANDOVER_POSITIVE = Regex("""(?:拍定?後|現況|[仍應准]予?|予以?|方為|始為|均|皆|建物|房屋|土地|部分|標的|不動產|建號|地號)(?:依法)?$""")

/** 「點交」只是名詞的一部分 (「點交與否」「點交後」「點交費用」)，不是判定。 */
val HANDOVER_NOUN = Regex("""^(?:與否|否|情形|前|後|時|日|期|費|程序|手續|事宜|命令|筆錄|範圍|之[^，,。；;])""")

/** 點交說法之前若有這些字，是詢問或條件而非判定 (「是否點交」「有無點交」)。 */
val HANDOVER_QUESTION = Regex("""是否|能否|得否|可否|有無|如有|若有""")

/** 不認得的點交說法；要加警示，不可以猜成點交 (2026-12-29：「不涉及點交」曾被猜成點交)。 */
const val HANDOVER_UNRECOGNIZED = "?"

/**
 * 子句中一個「點交」的判定，`before` / `after` 是子句中它前後的字："點交" / "不點交" / "部分點交"；
 * 詢問、假設、裁量 (「本院得不點交」) 或名詞為 null；不認得的說法為 [HANDOVER_UNRECOGNIZED]。
 */
fun handoverVerdict(before: String, after: String): String? {
    if (HANDOVER_QUESTION.containsMatchIn(before)) return null
    val negative = HANDOVER_NEGATIVE.find(before)
    return when {
        negative != null -> if (before.substring(0, negative.range.first).endsWith("得")) null else "不點交"
        HANDOVER_NOUN.containsMatchIn(after) || before.endsWith("得") -> null
        before.endsWith("部分") && Regex("""^(?:[、，,。；;]|$)""").containsMatchIn(after) && before.matches(Regex(""".*(?:拍定?後|^)部分""")) -> "部分點交"
        before.isNotEmpty() && !HANDOVER_POSITIVE.containsMatchIn(before) -> HANDOVER_UNRECOGNIZED
        HANDOVER_ONLY.containsMatchIn(before) -> "部分點交"
        else -> "點交"
    }
}

/** 「拍定後僅建物點交」：只有一部分點交。 */
val HANDOVER_ONLY = Regex("""僅""")

val PARKING_SUBJECT = Regex("""停車位|車位""")
val COMMON_AREA_SUBJECT = Regex("""共有部分|共用部分|共同使用部分|公共設施|公設""")

/** 子句換了主題：講的是整個標的、建物或土地，不再是前面提到的共有部分。 */
val GENERAL_SUBJECT = Regex("""本件|建物|房屋|土地|標的""")

/** 本標別的點交判定：整體 (`handover`)、停車位、共有部分各自的結論，及所依據的內文句子。 */
data class HandoverResult(
    val handover: String,        // "點交" / "不點交" / "部分點交"；無從判定時為 ""
    val parking: String,         // 內文有提到停車位點交與否時為 "點交" / "不點交"，否則 ""
    val commonArea: String,      // 內文有提到共有部分點交與否時為 "點交" / "不點交"，否則 ""
    val evidence: List<String>,  // 內文中講到點交的句子
    val warnings: List<String>
)

/** 同一主題的多個判定 ("點交" / "不點交" / "部分點交") 合成一個結論：都一樣就是它，否則為部分點交。 */
fun combineHandover(verdicts: List<String>): String? = when {
    verdicts.isEmpty() -> null
    verdicts.distinct().size == 1 -> verdicts.first()
    else -> "部分點交"
}

/**
 * 依點交情形欄與使用情形、備註的內文判定點交。
 *
 * 內文以「。；」切成句子、再以「，」切成子句，每個點交說法歸給它所在子句的主題：
 * 子句提到停車位就是停車位的、提到共有部分 (共同使用部分、公設) 就是共有部分的，其他是整體的。
 * 例如「拍定後依現況點交，共有部分及停車位則均不點交」→ 整體點交、停車位與共有部分不點交。
 * 整句在講停車位 (「本件僅拍賣上開停車位之應有部分，…，本件拍定後不點交」) 時，整體的說法也算停車位的。
 * 停車位、共有部分的主題會延續到同句之後的子句，直到某個子句換講別的 (本件、建物、土地，或另一個主題)：
 * 「建物公設持分部分，如謄本上未能明確載明由債務人分管使用，均不點交」→ 共有部分不點交；
 * 「又停車位係建物之共有部分，故不點交」→ 停車位與共有部分都不點交。
 *
 * 點交情形欄本身有答案時以欄位為準 (內文的整體說法與它不同時加警示)；
 * 欄位只是「如備註或使用情形欄所示」之類時，以內文的整體說法為準。
 * 欄位自己就寫成整句說明 (「…拍定後不涉及點交」) 時，先看欄位的說法，再看內文。
 * 詢問或假設 (「是否點交」「如有其他依法不能點交之情事」) 與裁量 (「本院得不點交」) 不算判定；
 * 「僅建物點交」或同一主題有點交也有不點交時為部分點交，例如
 * 「拍定後僅建物點交，但如有其他依法不能點交之情事，本院得不點交，其餘部分不點交」→ 部分點交。
 */
fun determineHandover(field: String, bodyText: String): HandoverResult {
    val general = mutableListOf<String>()
    val parking = mutableListOf<String>()
    val common = mutableListOf<String>()
    val evidence = mutableListOf<String>()
    val unrecognized = mutableListOf<String>()

    val joined = bodyText.lines().joinToString("") { it.trim() }
    for (sentence in joined.split(Regex("""(?<=[。；;])"""))) {
        var found = false
        var sentenceParking = false
        // 前面的子句提到停車位 / 共有部分，且之後還沒換主題
        var parkingTopic = false
        var commonTopic = false
        val sentenceGeneral = mutableListOf<String>()
        for (clause in sentence.split(Regex("""(?<=[，,])"""))) {
            val namesParking = PARKING_SUBJECT.containsMatchIn(clause)
            val namesCommon = COMMON_AREA_SUBJECT.containsMatchIn(clause)
            if (namesParking || namesCommon) {
                parkingTopic = namesParking
                commonTopic = namesCommon
            } else if (GENERAL_SUBJECT.containsMatchIn(clause)) {
                parkingTopic = false
                commonTopic = false
            }
            for (m in HANDOVER_STATEMENT.findAll(clause)) {
                val handedOver = handoverVerdict(
                    clause.substring(0, m.range.first).filterNot { it.isWhitespace() },
                    clause.substring(m.range.last + 1).filterNot { it.isWhitespace() }
                ) ?: continue
                if (handedOver == HANDOVER_UNRECOGNIZED) {
                    unrecognized.add(sentence.trim())
                    continue
                }
                found = true
                val isParking = parkingTopic
                val isCommon = commonTopic
                if (isParking) {
                    parking.add(handedOver)
                    sentenceParking = true
                }
                if (isCommon) common.add(handedOver)
                if (!isParking && !isCommon) sentenceGeneral.add(handedOver)
            }
        }
        general.addAll(sentenceGeneral)
        // 整句在講停車位，但點交說法在另一個子句：例如整個標的就是停車位
        if (sentenceGeneral.isNotEmpty() && PARKING_SUBJECT.containsMatchIn(sentence) && !sentenceParking &&
            !Regex("""有無停車位|無停車位|無車位""").containsMatchIn(sentence)
        ) {
            parking.addAll(sentenceGeneral)
        }
        if (found) evidence.add(sentence.trim())
    }

    val fromText = combineHandover(general)
    // 欄位不是單純的答案，但本身寫了點交說法
    val fromFieldText = if (!HANDOVER_DEFINITE.matches(field) && field.contains("點交")) determineHandover("", field) else null
    val warnings = unrecognized.distinct().map { "不認得的點交說法，請人工確認 (Unrecognized handover wording): $it" }.toMutableList()
    val handover = when {
        HANDOVER_DEFINITE.matches(field) -> {
            val fromField = normalizeHandover(field)
            if (fromText != null && fromText != fromField) {
                warnings.add("點交情形欄為「$field」，但內文為「$fromText」 (Handover field says $field, but the text says $fromText)")
            }
            fromField
        }
        fromFieldText?.handover?.isNotEmpty() == true -> {
            evidence.addAll(0, fromFieldText.evidence)
            if (fromText != null && fromText != fromFieldText.handover) {
                warnings.add("點交情形欄為「$field」，但內文為「$fromText」 (Handover field says $field, but the text says $fromText)")
            }
            fromFieldText.handover
        }
        fromText != null -> fromText
        else -> {
            warnings.add("無法判定是否點交 (Could not determine the handover status)")
            ""
        }
    }
    return HandoverResult(handover, combineHandover(parking) ?: "", combineHandover(common) ?: "", evidence, warnings)
}

/** 明確寫出曾發生非自然死亡的說法 (如「曾於112年12月10日發生非自然死亡事件」「即俗稱之「凶宅」」「自殺於內」)。 */
val UNNATURAL_DEATH_POSITIVE = Regex(
    """曾[^，。；]{0,20}?發生[^，。；]{0,10}?(?:非自然死亡|死亡|自殺|他殺|命案)""" +
        """|(?:俗稱|即|屬|係|為)之?[「『"]?[凶兇]宅(?!網)""" +
        """|自殺|他殺|命案|燒炭|上吊|陳屍|身亡|輕生"""
)

/** 否定或詢問的說法 (如「並無發生非自然死亡情形」「未發現有非自然死亡情事」「查詢有無…」「是否為…」)。 */
val UNNATURAL_DEATH_NEGATION = Regex("""無|未|沒有|不曾|是否""")

/**
 * 查證死亡地點不在本件標的：
 * 「死亡登記申請書上記載死亡地點係臺北市臺灣療養院非本件拍賣標的」「死亡處所係新北市…5樓之3，並非本件拍賣標的」
 * 「並非於本件建物內死亡」「與本件拍賣標的無涉」。
 */
val UNNATURAL_DEATH_REBUTTAL = Regex(
    """(?:死亡|過世|身亡|往生)(?:地點|處所|場所)[^。；]{0,60}?(?:非(?!自然)|並非|不是|不在)""" +
        """|(?:非|並非|不是)(?:在|於)?(?:本件|本|該)?(?:拍賣)?(?:建物|房屋|標的物?)(?:內|中)?(?:死亡|身亡|過世|發生)""" +
        """|(?:與|和)(?:本件|本|該)(?:拍賣)?(?:建物|房屋|標的物?)無(?:涉|關)"""
)

/**
 * 說法所指的地點註明不是本件標的 (「10幾年前7樓(非本件拍賣標的)曾有自殺事件」「隔壁棟非屬本件標的，曾發生命案」)，
 * 即事件發生在別戶，不是本件。
 */
val NOT_THIS_PROPERTY = Regex("""(?:非|並非|不是|非屬|不屬)(?:於|在)?(?:本件|本案)(?:之)?(?:拍賣)?(?:標的物?|建物|房屋|範圍)""")

/** 查證的死亡地點是醫療或安養機構 (「死亡地點為臺北市立聯合醫院和平院區」)，即不在本件標的。 */
val UNNATURAL_DEATH_AT_FACILITY = Regex(
    """(?:死亡|過世|身亡|往生)(?:地點|處所|場所)[:：]?(?:係|為|在|於)?[^。；，,]{0,30}?(?:醫院|療養院|醫學中心|診所|護理之家|安養中心|養護中心|長照)"""
)

/** 在本件受傷後才送醫死亡 (「送醫後不治」)：死亡地點在醫院也不能推翻。 */
val TAKEN_TO_HOSPITAL = Regex("""送醫|送往|急救|搶救|就醫""")

/** 使用情形的項目開頭 (「⑵」「二、」「2、」「（二）」)，下一項就不再是同一件事的查證。 */
val USAGE_ITEM_START = Regex("""^(?:[⑴-⒇]|[一二三四五六七八九十]+、|\d+[、.]|[(（][一二三四五六七八九十\d]+[)）])""")

/** 說法之後 (`following`) 是否查證死亡地點不在本件標的；送醫後才死亡的，醫療機構不算推翻。 */
fun isDeathRebutted(claim: String, following: String): Boolean =
    UNNATURAL_DEATH_REBUTTAL.containsMatchIn(following) ||
        (UNNATURAL_DEATH_AT_FACILITY.containsMatchIn(following) && !TAKEN_TO_HOSPITAL.containsMatchIn(claim + following))

/**
 * 只是疑似或傳聞的說法 (「該屋疑似有發生過非自然死亡情事」「聽說是房屋內有人上吊」)，無法明確確認。
 * 「據現住人稱…曾有親屬在建物二樓房間服藥及燒炭自殺」是當事人明確的陳述，「稱」不算。
 */
val UNNATURAL_DEATH_UNCERTAIN = Regex("""疑似|聽說|據聞|傳聞|未經證實|無法證實|無從證實|無法查證|無從查證|尚待查證|不確定""")

/** [scanUnnaturalDeath] 的結果：判定依據、被查證推翻的句子、無法確認的句子，沒有時各為 ""。 */
data class UnnaturalDeathScan(val evidence: String, val rebutted: String, val uncertain: String)

/**
 * 本標別是否曾發生非自然死亡 (凶宅)。大原則：無法明確確認的，一律判定為非凶宅。
 * 公告多半只是例行說明 (「並無發生非自然死亡情形」「如…建物內有非自然死亡事件等…於使用情形欄載明」)，
 * 所以只認明確的說法，且該子句 (以「，。；」切開) 在說法之前不能有否定或詢問的字，也不能是「如…等」的舉例。
 * 說法之後同一句或下一句 (同一項內) 若查證死亡地點不在本件標的
 * (「另有其妹在屋內自殺身亡情事，惟經本院向戶政機關函查，死亡登記申請書上記載死亡地點係臺北市臺灣療養院非本件拍賣標的」
 * 「…上吊身亡，惟經函查戶政機關，死亡地點為臺北市立聯合醫院和平院區」)，
 * 或說法所指的地點註明不是本件標的 (「經訪查總幹事稱10幾年前7樓(非本件拍賣標的)曾有自殺事件」)，
 * 就不算凶宅，改記為被推翻的句子以便提醒。
 * 整句只是疑似或傳聞 (見 [UNNATURAL_DEATH_UNCERTAIN]) 的也不算，記為無法確認的句子；
 * 同一標別另有明確的說法 (「五、本件標的房屋曾發生過非自然死亡情事，請投標人留意。」) 才判定為凶宅。
 */
fun scanUnnaturalDeath(text: String): UnnaturalDeathScan {
    val joined = text.lines().joinToString("") { it.trim() }
    // 欄位標題 (「使用情形 一、…」「備註 一、…」) 也是句子的開頭，否則表格文字會黏在第一句前面
    val sentences = joined.split(Regex("""(?<=[。；;])|(?=使用情形\s)|(?=備\s*註\s)"""))
    var rebutted = ""
    var uncertain = ""
    for ((index, sentence) in sentences.withIndex()) {
        val next = sentences.getOrNull(index + 1)?.trim()?.takeUnless { it.isEmpty() || USAGE_ITEM_START.containsMatchIn(it) } ?: ""
        var offset = 0
        var previousClause = ""
        for (clause in sentence.split(Regex("""(?<=[，,])"""))) {
            val clauseStart = offset
            offset += clause.length
            val precedingClause = previousClause
            previousClause = clause
            val m = UNNATURAL_DEATH_POSITIVE.find(clause) ?: continue
            val before = clause.substring(0, m.range.first)
            val after = clause.substring(m.range.last + 1)
            if (UNNATURAL_DEATH_NEGATION.containsMatchIn(before)) continue
            // 舉例的清單 (「如海砂屋、…、自殺等」) 不是說本件發生過
            if (before.contains("如") && after.contains("等")) continue
            // 說法所指的地點註明不是本件標的 (「7樓(非本件拍賣標的)曾有自殺事件」)
            if (NOT_THIS_PROPERTY.containsMatchIn(precedingClause + clause)) {
                if (rebutted.isEmpty()) rebutted = sentence.trim()
                break
            }
            // 同一句或下一句接著查證死亡地點不在本件標的
            val restOfSentence = sentence.substring(clauseStart + m.range.last + 1)
            val claim = sentence.substring(0, clauseStart + m.range.last + 1)
            if (isDeathRebutted(claim, restOfSentence)) {
                if (rebutted.isEmpty()) rebutted = sentence.trim()
                break
            }
            if (next.isNotEmpty() && isDeathRebutted(claim, next)) {
                if (rebutted.isEmpty()) rebutted = sentence.trim() + next
                break
            }
            // 只是疑似或傳聞，無法明確確認
            if (UNNATURAL_DEATH_UNCERTAIN.containsMatchIn(sentence)) {
                if (uncertain.isEmpty()) uncertain = sentence.trim()
                break
            }
            return UnnaturalDeathScan(sentence.trim(), "", "")
        }
    }
    return UnnaturalDeathScan("", rebutted, uncertain)
}

/**
 * 使用情形或備註中分割變價拍賣的說法。分割變價拍賣是共有人 (或繼承人) 無法協議分割，法院裁判分割、判決變價後分配價金，
 * 拍賣的是整筆共有物：「本件係變價分割共有物」「本件係拍賣共有物全部持分」「裁判分割」「判決分割」「變價分配」、
 * 「依民法第824條第7項規定，除買受人為共有人外，共有人有優先承買權」、
 * 「依民法第830條第2項準用第824條第7項規定」(第823、824條是共有物分割，第830條是公同共有物如遺產的分割，第1164條是請求分割遺產)。
 * 只有「共有人有優先承買權」不算：拍賣一個共有人的應有部分時，其他共有人依土地法第34條之1也有優先承買權。
 * 不看主旨：繼承人被拍賣繼承來的應有部分 (主旨「分割遺產強制執行事件」但依據第81條) 是持分拍賣，不是整筆共有物的變價拍賣。
 * 比對前已去除空白並把全形數字改為半形 (見 [findStatement])。
 */
val PARTITION_SALE = Regex(
    """變價分割|分割共有物|共有物分割|分割遺產|遺產分割|[（(]變價[）)]|共有物全部(?:持分|應有部分)|裁判分割|判決分割|變價分配|民法第82[34]條|民法第830條|民法第1164條|準用第824條|強制執行法第131條"""
)

/**
 * 持分拍賣的說法：「本件係拍賣建物所有權之應有部分」「本件僅拍賣不動產應有部分」「609-12地號土地僅拍賣債務人應有部分」。
 * 「現場查封部分債務人應有部分時」沒有「拍賣」，不算。
 */
val SHARE_SALE = Regex("""拍賣[^。；;，,]{0,15}(?:應有部分|持分)""")

/**
 * 法條或程序的宣告，不是在描述本件拍賣的是應有部分：
 * 「依共有人之應有部分比例共同承買」「須就其有應有部分之標的一併行使」(優先承買)、
 * 「拍賣之應有部分，於核發權利移轉證書前，如有經分割共有物形成判決確定之情形者，執行法院得撤銷拍定」、「依民法第824條…」。
 */
val SHARE_LEGAL_DECLARATION = Regex("""法第|第\d+條|優先承買|優先承購|核發權利移轉證書|分割共有物形成判決|撤銷拍定""")

/** 分割變價拍賣的兩種：分割遺產 (公同共有的遺產) 與分割共有物 (分別共有物) 判決的變價。 */
enum class PartitionSaleType(val json: String, val label: String) {
    ESTATE("estate", "遺產分割變價拍賣 Estate Partition Sale"),
    CO_OWNERSHIP("co-ownership", "共有物分割變價拍賣 Co-ownership Partition Sale")
}

/**
 * 已判定為分割變價拍賣時，依使用情形與備註判斷是哪一種：
 * - 遺產分割：繼承人之間無法協議分割遺產，法院裁判分割。遺產由繼承人公同共有 (民法第1151條)，請求分割遺產是第1164條，
 *   公同共有物的分割是第830條 (「本件係變價分割共有物，依民法第830條第2項準用第824條」雖寫共有物，講的是公同共有的遺產)；
 *   內文寫到遺產 (不含「遺產稅」)、繼承人間、公同共有物也是。
 * - 共有物分割：其餘 (數人分別共有，民法第823、824條，「變價分割共有物」「拍賣共有物全部持分」)。
 * 權利範圍寫公同共有不算遺產的依據：分割共有物的案件 (114年司執字第196730號) 建物權利範圍也是「公同共有1分之1」。
 */
fun partitionSaleType(text: String): PartitionSaleType =
    if (ESTATE_PARTITION.containsMatchIn(normalizeForMatch(text))) PartitionSaleType.ESTATE else PartitionSaleType.CO_OWNERSHIP

val ESTATE_PARTITION = Regex("""民法第(?:830|1151|1164)條|遺產(?!稅)|繼承人(?:之)?間|公同共有物""")

/** 一句持分拍賣的說法：所在的句子與子句 (比對用，已去空白)。 */
data class ShareSaleStatement(val sentence: String, val clause: String)

/**
 * 使用情形與備註中明確的持分拍賣說法，依出現順序。說法之前的子句要有「本件、僅、係、為」
 * (「十、本件編號1建物即7899建號拍賣應有部分」「609-12地號土地僅拍賣債務人應有部分」)；
 * 一般性的提醒 (「拍賣之應有部分，於核發權利移轉證書前，如有經分割共有物形成判決確定之情形者…」) 不算，
 * 假設或詢問 (「如、若、是否」) 也不算；「拍賣共有物全部持分」是拍賣整筆，也不算。
 * 另外，子句描述了「應有部分」(「高廷揚應有部分4分之1」「現場查封部分債務人應有部分時」) 也算，
 * 但法條或程序的宣告 ([SHARE_LEGAL_DECLARATION]) 與假設不算。「持分」只算「拍賣…持分」的說法：
 * 備考的「含共同使用部分2313建號之持分」「3929建號基地之持分」是公設與基地的持分，不是持分拍賣。
 */
fun findShareSaleStatements(text: String): List<ShareSaleStatement> {
    val joined = text.lines().joinToString("") { it.trim() }
    val results = mutableListOf<ShareSaleStatement>()
    for (sentence in joined.split(Regex("""(?<=[。；;])"""))) {
        for (rawClause in sentence.split(Regex("""(?<=[，,])"""))) {
            val clause = normalizeForMatch(rawClause)
            val m = SHARE_SALE.find(clause)
            if (m == null) {
                if (isShareDescription(clause, normalizeForMatch(sentence))) results.add(ShareSaleStatement(sentence.trim(), clause))
                continue
            }
            val before = clause.substring(0, m.range.first)
            if (Regex("""如|若|是否""").containsMatchIn(before)) continue
            // 「本件係拍賣共有物全部持分」是全體共有人的持分都拍賣，等於拍賣整筆，不是持分拍賣
            if (m.value.contains("全部")) continue
            if (!Regex("""本件|僅|係|為""").containsMatchIn(before)) continue
            results.add(ShareSaleStatement(sentence.trim(), clause))
        }
    }
    return results
}

/**
 * 子句描述了應有部分 (不是全部應有部分，也不是假設)，且所在的句子不是法條宣告
 * (「如有多數共有人行使優先承買權，則依共有人之應有部分比例共同承買之」的優先承買在前一個子句)。
 */
val BUILDING_BASE_SHARE = Regex("""\d+建號(?:之)?基地(?:之)?應有部分""")

fun isShareDescription(clause: String, sentence: String): Boolean {
    val at = clause.indexOf("應有部分")
    if (at < 0) return false
    // 備考「16174建號基地之應有部分」說明這筆土地是該建號的基地持分，和「3929建號基地之持分」一樣，不是持分拍賣 (金拍屋 133)
    if (BUILDING_BASE_SHARE.containsMatchIn(clause)) return false
    if (Regex("""如|若|是否""").containsMatchIn(clause.substring(0, at))) return false
    return !clause.contains("全部應有部分") && !SHARE_LEGAL_DECLARATION.containsMatchIn(sentence)
}

/**
 * 表格中各列的備考欄 (「備考 高廷揚應有部分4分之1，高振洋…七人各」接「應有部分為28分之1。」)，
 * 到下一列 (「編號 建號」、編號開頭的資料列)、點交情形、使用情形或備註為止；左邊界行號與頁碼不算。
 */
fun extractTableNotes(text: String): String {
    val notes = mutableListOf<String>()
    var inNote = false
    val end = Regex("""^(?:編\s*號|點\s*交\s*情\s*形|使\s*用\s*情\s*形|備\s*註|標\s*別|\d+\s+\S)""")
    for (raw in text.lines()) {
        val l = raw.trim()
        if (l.matches(Regex("""備\s*考.*"""))) {
            inNote = true
            notes.add(l.replace(Regex("""^備\s*考\s*"""), ""))
            continue
        }
        if (!inNote) continue
        if (end.containsMatchIn(l)) { inNote = false; continue }
        if (l.isBlank() || l.matches(Regex("""\d{1,2}""")) || PAGE_MARK_LINE.matches(l)) continue
        notes[notes.size - 1] = notes.last() + l
    }
    return notes.filter { it.isNotBlank() }.joinToString("\n") { it.trimEnd('。') + "。" }
}

/** 持分拍賣說法所涵蓋的列：指名的地號、建號，或整類 (全部土地、全部建物)。 */
data class ShareSaleTargets(
    val landNumbers: Set<String> = emptySet(),
    val buildingNumbers: Set<String> = emptySet(),
    val allLand: Boolean = false,
    val allBuildings: Boolean = false
) {
    fun coversLand(land: LandLocation): Boolean =
        !isWholeScope(land.rightScope) && (allLand || land.landNumber in landNumbers)

    fun coversBuilding(building: BuildingInfo): Boolean =
        !isWholeScope(building.rightScope) && (allBuildings || building.buildingNumber in buildingNumbers ||
            buildingNumbers.any { isWrappedNumber(it, building.buildingNumber) })
}

/**
 * 每句持分拍賣說法涵蓋哪些列：
 * - 子句指名地號或建號的只涵蓋那幾筆 (「609-12地號土地僅拍賣債務人應有部分」「本件編號1建物即7899建號拍賣應有部分」)；
 * - 否則依說法講的種類：建物、房屋、停車位 → 建物；土地、基地 → 土地；兩者都有
 *   (「本件係拍賣建物及其基地之應有部分」「拍賣建物之應有部分及其基地應有部分」) → 兩者；
 *   都沒有 (「本件係拍賣不動產之應有部分」「本件係拍賣應有部分」) → 全部。
 * 權利範圍是全部 (「全部」「1分之1」) 的列本來就不是持分，不算 (見 [isWholeScope])。
 */
fun shareSaleTargets(statements: List<ShareSaleStatement>): ShareSaleTargets {
    var targets = ShareSaleTargets()
    for (st in statements) {
        val named = Regex("""(\d+(?:-\d+)?)(地號|建號)""").findAll(st.clause).toList()
        if (named.isNotEmpty()) {
            targets = targets.copy(
                landNumbers = targets.landNumbers + named.filter { it.groupValues[2] == "地號" }.map { it.groupValues[1] },
                buildingNumbers = targets.buildingNumbers + named.filter { it.groupValues[2] == "建號" }.map { it.groupValues[1] }
            )
            continue
        }
        val building = Regex("""建物|房屋|車位""").containsMatchIn(st.clause)
        val land = Regex("""土地|基地""").containsMatchIn(st.clause)
        targets = targets.copy(
            allLand = targets.allLand || land || !building,
            allBuildings = targets.allBuildings || building || !land
        )
    }
    return targets
}

/** 權利範圍是全部 (「全部」「1分之1」「公同共有1分之1」「1分之1(公同共有)」)，不是應有部分。 */
fun isWholeScope(scope: String): Boolean =
    scope.matches(Regex("""(?:公同共有)?(?:全部(?:[(（]1分之1[)）])?|1分之1)(?:[(（]公同共有[)）])?"""))

/**
 * 在文字中找符合 `pattern` 的說法 (如「本件係變價分割共有物，依民法第830條第2項準用第824條第7項規定，共有人有優先承買權…」)：
 * 回傳判定依據的句子，沒有時為 ""。子句中說法之前有「如、若、是否」的是假設或詢問，不算。
 * 比對時去除空白 (「民法第 824 條」「分 割 共 有 物」) 並把全形數字改為半形 (「第８２４條」)，回傳的句子仍是原文。
 */
fun findStatement(pattern: Regex, text: String): String {
    val joined = text.lines().joinToString("") { it.trim() }
    for (sentence in joined.split(Regex("""(?<=[。；;])"""))) {
        for (rawClause in sentence.split(Regex("""(?<=[，,])"""))) {
            val clause = normalizeForMatch(rawClause)
            val m = pattern.find(clause) ?: continue
            if (Regex("""如|若|是否""").containsMatchIn(clause.substring(0, m.range.first))) continue
            return sentence.trim()
        }
    }
    return ""
}

/** 去除空白並把全形數字改為半形，供 [findStatement] 比對用。 */
fun normalizeForMatch(text: String): String =
    text.filterNot { it.isWhitespace() }.map { if (it in '０'..'９') '0' + (it - '０') else it }.joinToString("")

/** 公告結尾的承辦資訊 (函稿、股別、書記官…)，備註與使用情形都在此之前結束。 */
val NOTICE_FOOTER = Regex("""^(?:函\s*稿|股\s*別|擬\s*判|民\s*事\s*執\s*行\s*處|司\s*法\s*事\s*務\s*官|書\s*記\s*官|法\s*官)""")

/**
 * 使用情形欄 (如：「使用情形 一、2309建號建物係停車位…」起，到「備註」或公告結尾的承辦資訊之前)；找不到為 ""。
 * 每一行保留原本的折行。
 */
fun extractUsage(text: String): String {
    val lines = text.lines()
    val start = lines.indexOfFirst { it.trim().matches(Regex("""使\s*用\s*情\s*形.*""")) }
    if (start == -1) return ""
    val end = Regex("""^備\s*註""")
    return lines.drop(start)
        .map { it.trim() }
        .takeWhile { !end.containsMatchIn(it) && !NOTICE_FOOTER.containsMatchIn(it) }
        .mapIndexed { i, l -> if (i == 0) l.replace(Regex("""^使\s*用\s*情\s*形\s*"""), "") else l }
        .filter { it.isNotBlank() }
        .joinToString("\n")
}

/**
 * 備註欄 (如：「備註 一、上開不動產3宗合併拍賣…」起，到公告結尾的承辦資訊之前)；找不到為 ""。
 * 每一行保留原本的折行。
 */
fun extractRemarks(text: String): String {
    val lines = text.lines()
    val start = lines.indexOfFirst { it.trim().matches(Regex("""備\s*註.*""")) }
    if (start == -1) return ""
    return lines.drop(start)
        .map { it.trim() }
        .takeWhile { !NOTICE_FOOTER.containsMatchIn(it) }
        .mapIndexed { i, l -> if (i == 0) l.replace(Regex("""^備\s*註\s*"""), "") else l }
        .filter { it.isNotBlank() }
        .joinToString("\n")
}

/**
 * 公告標題的法院名稱 (如：「臺灣新北地方法院公告(第二次拍賣)（稿）」→ "臺灣新北地方法院")；找不到為 ""。
 */
fun extractCourtName(text: String): String {
    val compact = text.replace(Regex("""\s+"""), "")
    val court = Regex("""(?:臺灣|台灣|福建)[^，。、：:「」（）()]{1,4}?地方法院""")
    return (Regex(court.pattern + "(?=公告)").find(compact) ?: court.find(compact))?.value ?: ""
}

/**
 * 開標地點 (如：「開標日、時及場所：115年9月22日上午10時整在本院民事執行處投標室當眾開標」
 * → "臺灣新北地方法院民事執行處投標室"，「本院」換成公告標題的法院名稱)。
 * 公告寫「前開處所」或「地址同投標場所」時，補上投標場所的地點或地址。找不到為 ""。
 */
fun extractOpeningPlace(text: String): String {
    val place = extractRawOpeningPlace(text)
    val court = extractCourtName(text)
    return if (court.isBlank()) place else place.replace("本院", court)
}

/** 公告結尾承辦資訊的股別 (如：「股　　別：仁股」→ "仁")；找不到為 ""。股與別之間常以不換行空白 (U+00A0) 隔開。 */
fun extractSection(text: String): String {
    val compact = text.replace(Regex("""[\s\u00A0\u3000]+"""), "")
    return Regex("""股別[:：](?<name>[^股:：]{1,3})股""").find(compact)?.groups?.get("name")?.value ?: ""
}

/** 金拍屋公告的「本公司」換成公司名稱 (「本公司投開標室」→「台灣金融資產服務股份有限公司投開標室」)。 */
fun withCompanyName(place: String, compact: String): String =
    if (isTfascNotice(compact)) place.replace("本公司", "台灣金融資產服務股份有限公司") else place

fun extractRawOpeningPlace(text: String): String {
    val compact = text.replace(Regex("""\s+"""), "")
    val opening = Regex("""開標日[、，]?時及場所[:：].*?在(?<place>.+?)當眾開標""").find(compact)
        ?.groups?.get("place")?.value ?: return ""
    val biddingPlace = Regex("""投標日[、，]?時及場所[:：].*?投入(?<place>[^。]+)""").find(compact)
        ?.groups?.get("place")?.value?.replace(Regex("""(?:標匭|標櫃)?內$"""), "") ?: ""
    if ((opening.contains("前開處所") || opening.contains("同上")) && biddingPlace.isNotBlank()) return withCompanyName(biddingPlace, compact)
    val address = Regex("""[（(]地址[:：][^）)]+[）)]""").find(biddingPlace)?.value
    if (address != null) return opening.replace(Regex("""[（(]地址同投標場所[）)]"""), address)
    return withCompanyName(opening, compact)
}

/** 地下樓層標成 B1、B2… (「地下一層」「地下2樓」「地下三層」→ B1、B2、B3)；層數不是數字時保留「地下X樓」。 */
fun basementFloor(num: Int?, raw: String): String = if (num != null) "B$num" else "地下${raw}樓"

// 提取總樓層與所在樓層資訊
fun extractFloorInfo(text: String): Pair<Int?, String> {
    // 樓層面積欄的冒號有半形也有全形 (「7層:」「1層 ：73.86」「二層：92.35」)，統一成半形再比對
    val blockText = text.replace('：', ':')
    if (blockText.contains("共同使用部分") || blockText.contains("公設")) {
        return Pair(null, "")
    }

    val compact = blockText.replace(Regex("""\s+"""), "")

    // 1. 總樓層 (Total Floors): 例如 "14層樓", "15層樓", "4層樓", "5層樓", "22層"
    //    「樓」為可選；排除「第X層」「地下X層」「之X層」「頂X層」(「第二層頂一層未登記部分」，114 新莊 1049)、樓層面積表「X層:」及「X層頂」
    var totalFloors: Int? = null
    val totalFloorMatch = Regex(
        """(?<![第下之頂\d一二三四五六七八九十])(?<total>\d+|[一二三四五六七八九十]+)\s*層(?:\s*樓)?(?!\s*[:：頂])"""
    ).find(blockText)
    if (totalFloorMatch != null) {
        val rawTotal = totalFloorMatch.groups["total"]?.value ?: ""
        totalFloors = chineseNumberToInt(rawTotal)
    }

    // 2. 所在樓層 (Located Floor)
    var locatedFloor: String = ""

    // 策略 A: 「之第X層」或「之第X樓」 (例如 "之第12層", "之第10層")
    val zhiMatch = Regex("""之第(?<loc>\d+|[一二三四五六七八九十]+)[層樓]""").find(compact)
    if (zhiMatch != null) {
        val rawLoc = zhiMatch.groups["loc"]?.value ?: ""
        val num = chineseNumberToInt(rawLoc)
        locatedFloor = num?.toString() ?: rawLoc
    }

    // 策略 B: 建物面積表中的「X層:」或「X樓層:」
    if (locatedFloor.isBlank()) {
        val basementMatch = Regex("""(?<bLevel>地下(?:\d+|[一二三四五六七八九十]+))\s*[層樓](?:\s*頂)?\s*:""").find(blockText)
        if (basementMatch != null) {
            val raw = basementMatch.groups["bLevel"]?.value ?: ""
            val digitPart = raw.removePrefix("地下")
            val num = chineseNumberToInt(digitPart)
            locatedFloor = basementFloor(num, digitPart)
        }
        
        if (locatedFloor.isBlank()) {
            val topMatch = Regex("""(?<top>(?:\d+|[一二三四五六七八九十]+))\s*層\s*頂(?:\s*未登記)?\s*:""").find(blockText)
            if (topMatch != null) {
                val raw = topMatch.groups["top"]?.value ?: ""
                val num = chineseNumberToInt(raw)
                // 頂樓增建記成它下面那一層的數字；是否頂樓增建另由 rooftopAddition 表示 (2026-12-23 使用者確認)
                locatedFloor = (num ?: raw).toString()
            }
        }

        if (locatedFloor.isBlank()) {
            // 「第一層未登記部分: 75.06」「第二層未登記部分: 75.06」也算樓層 (113 中正區 1492 建號：1~2)
            val floorAreaMatches = Regex("""(?<fNum>(?:\d+|[一二三四五六七八九十]+))\s*(?:樓\s*層|層)\s*$UNREGISTERED_FLOOR_SUFFIX\s*:""").findAll(blockText).toList()
            // 「一層：147.67」「夾層一層：37.87」是同一層：去掉重複的樓層號碼 (金拍屋 344，748 建號是 1 樓不是 1~1)
            // 「第一層使用鄰地86地號土地部分 171.33」也算第 1 層 (中壢 1763 建號)
            val neighborFloors = NEIGHBOR_LAND_FLOOR.findAll(blockText.replace(Regex("""[\s　]+"""), "")).mapNotNull { chineseNumberToInt(it.groups["n"]!!.value) }.toList()
            val distinctFloors = (floorAreaMatches.mapNotNull { chineseNumberToInt(it.groups["fNum"]?.value ?: "") } + neighborFloors).distinct()
            // 建築式樣寫「空白、1層」(沒填) 而面積欄列出更多樓層時，以面積欄為準 (中壢 1763：一到四層 → 4)。
            // 建築式樣有寫結構時照建築式樣 (清水 2500「2 層 加強磚造」，面積欄有三層，仍是 2；2026-12-23 使用者確認)
            if (BLANK_STRUCTURE_FLOORS.containsMatchIn(blockText)) {
                distinctFloors.maxOrNull()?.let { top -> if (totalFloors != null && top > totalFloors!!) totalFloors = top }
            }
            if (distinctFloors.size > 1) {
                val nums = distinctFloors.sorted()
                if (nums.isNotEmpty()) {
                    locatedFloor = "${nums.first()}~${nums.last()}"
                    if (totalFloors == null) {
                        totalFloors = nums.maxOrNull()
                    }
                }
            } else if (distinctFloors.size == 1) {
                locatedFloor = distinctFloors.first().toString()
            } else if (floorAreaMatches.size == 1) {
                locatedFloor = floorAreaMatches[0].groups["fNum"]?.value ?: ""
            }
        }
    }

    // 策略 C: 建物門牌中的「X號X樓」
    if (locatedFloor.isBlank()) {
        val doorBasementMatch = Regex("""號\s*(?<bLevel>地下(?:\d+|[一二三四五六七八九十]+))\s*[層樓]""").find(blockText)
        if (doorBasementMatch != null) {
            val raw = doorBasementMatch.groups["bLevel"]?.value?.replace(Regex("""\s+"""), "") ?: ""
            val digitPart = raw.removePrefix("地下")
            val num = chineseNumberToInt(digitPart)
            locatedFloor = basementFloor(num, digitPart)
        }
        if (locatedFloor.isBlank()) {
            // 門牌「117號五樓頂樓未登記部分」→ 5 (頂樓增建記成它所在的那一層，2026-12-23 使用者確認，87 號 2431 建號)
            val doorTopMatch = Regex("""號\s*(?<top>\d+|[一二三四五六七八九十]+)\s*[層樓]\s*頂""").find(blockText)
            if (doorTopMatch != null) {
                val raw = doorTopMatch.groups["top"]!!.value
                locatedFloor = chineseNumberToInt(raw)?.toString() ?: raw
            }
        }
        if (locatedFloor.isBlank()) {
            val doorMatch = Regex("""號\s*(?<loc>\d+|[一二三四五六七八九十]+)\s*[層樓]""").find(blockText)
            if (doorMatch != null) {
                val raw = doorMatch.groups["loc"]?.value ?: ""
                val num = chineseNumberToInt(raw)
                locatedFloor = num?.toString() ?: raw
            }
        }
    }

    // 樓層面積列出多個樓層 (跨層的「第2樓層」「第3樓層」「第4樓層」→ 2~4)，門牌卻寫單一樓層 (「234之1號2樓」)：
    // 門牌的樓層在範圍內就以門牌為所在樓層；透天的門牌通常沒有樓層，維持範圍
    Regex("""^(\d+)~(\d+)$""").find(locatedFloor)?.let { range ->
        val (low, high) = range.destructured
        val doorFloor = Regex("""號\s*(?<loc>\d+|[一二三四五六七八九十]+)\s*[層樓](?!\s*頂)""").find(blockText)
            ?.groups?.get("loc")?.value?.let { chineseNumberToInt(it) }
        if (doorFloor != null && doorFloor in low.toInt()..high.toInt()) locatedFloor = doorFloor.toString()
    }

    return Pair(totalFloors, locatedFloor)
}

/**
 * 判斷建物型態:
 * 1. house (透天): 總樓層 <= 5 且 樓層面積包含全棟/多樓層 (例如 1~4 樓)，或標示透天/別墅/整棟，或為透天厝之增建
 * 2. elevator (大樓 / 電梯大樓): 總樓層 >= 6 (依法規設有電梯)，或明確標示大樓/華廈/電梯，或屬大樓之共同使用部分
 * 3. walk-up (公寓): 總樓層 <= 5 且 僅持有單一特定樓層 (如 2樓、5樓、頂樓增建的 5、之第X層)
 */
fun determineBuildingType(totalFloors: Int?, locatedFloor: String, blockText: String, primaryType: String? = null): String =
    determineBuildingTypeWithRule(totalFloors, locatedFloor, blockText, primaryType).first

/** 樓層面積欄「第一層未登記部分:」的「未登記部分」：有它也算那一層 (2026-12-19)。 */
const val UNREGISTERED_FLOOR_SUFFIX = """(?:未登記部分?)?"""

/**
 * 使用情形或備註說是「整幢」「整棟」的建號 (「1491建號建物…列為整幢違建」「1492建號建物…在場人稱整棟房屋為木造」)：
 * 以句 (。) 為單位，句中指名的建號都算；句中沒有建號時回傳 "*" (標別內只有一筆建物時就是它)。「非整棟」不算。
 */
fun wholeBuildingNumbers(text: String): Set<String> =
    text.replace(Regex("""\s"""), "").split("。")
        .filter { Regex("""(?<![非未])整[幢棟]""").containsMatchIn(it) }
        .flatMap { sentence -> Regex("""(\d+)建號""").findAll(sentence).map { it.groupValues[1] }.toList().ifEmpty { listOf("*") } }
        .toSet()

/**
 * 「整幢」「整棟」的建物：透天；但總樓層超過 5 層且有電梯時是大樓 (2026-12-19，113 中正區 1491、1492 建號)。
 */
fun wholeBuildingType(totalFloors: Int?, text: String): Pair<String, String> =
    if (totalFloors != null && totalFloors > 5 && text.contains("電梯")) Pair("elevator", "whole-building:floors>5+電梯")
    else Pair("house", "whole-building:整幢")

/** 建物面積欄的一個項目：「一層: 48.90」「電梯樓梯間: 6.14」「合計: 136.82」(名稱、冒號、面積)。 */
val AREA_ITEM = Regex("""[^\s:：]+\s*[:：]\s*\d+(?:\.\d+)?""")

/**
 * 附屬建物欄的空間名稱 (「電梯樓梯間（15.10平方公尺）」)：和 [AREA_ITEM] 一樣是空間用途，不是建物型態。
 * 附屬建物欄常把名稱和面積折成不同行，所以直接比對名稱 (金拍屋 542 甲標 174 建號：4 層樓透天，附屬建物有電梯樓梯間)。
 */
val SPACE_USE_NAME = Regex("""電梯樓梯間|電梯間|電梯機房|電梯廳""")

/**
 * 建物列本身是公設 (共同使用部分) 的寫法：「共同使用部分」「公設」，或金拍屋樓層面積欄的「共有部分：6593.44」
 * (金拍屋 344，847 建號「同上建物共有部分」)。備考的「共有部分：新泰段 322建號」是本建物附帶的公設，冒號後不是面積，不算。
 */
val COMMON_AREA_ROW = Regex("""共同使用部分|公設|共有部分\s*[:：]\s*\d""")

/** Same decision as [determineBuildingType], plus the name of the rule that made it. */
fun determineBuildingTypeWithRule(totalFloors: Int?, locatedFloor: String, blockText: String, primaryType: String? = null): Pair<String, String> {
    // 備考常寫「含共同使用部分1772建號」，那是本建物附帶的公設，只有備考之前的建物列本身寫共同使用部分才是公設建號
    val rowText = blockText.lines().takeWhile { !it.trim().startsWith("備考") }.joinToString("\n")
    if (COMMON_AREA_ROW.containsMatchIn(rowText)) {
        return Pair(primaryType ?: "elevator", if (primaryType != null) "common-area:inherited" else "common-area:default")
    }

    // 計算面積欄位中出現的樓層數 (例如 一層: ..., 二層: ..., 三層: ...)
    val areaFloorMatches = Regex("""(?:\d+|[一二三四五六七八九十]+)\s*(?:樓\s*層|層)\s*$UNREGISTERED_FLOOR_SUFFIX\s*[:：]""").findAll(blockText).toList()
    val distinctAreaFloors = areaFloorMatches.size

    // 規則 1: 關鍵字明確標註。面積欄的項目 (「電梯樓梯間: 6.14」「騎樓: 15.12」) 是空間的用途，不是建物型態，
    // 不看它：兩層樓透天的「電梯樓梯間」不代表是電梯大樓 (115-38240 清水區 556 建號)
    val typeText = blockText.replace(AREA_ITEM, "").replace(SPACE_USE_NAME, "")
    listOf("透天", "別墅").firstOrNull { typeText.contains(it) }?.let { return Pair("house", "keyword:$it") }
    listOf("電梯", "華廈", "大廈").firstOrNull { typeText.contains(it) }?.let { return Pair("elevator", "keyword:$it") }
    if (typeText.contains("公寓")) {
        return Pair("walk-up", "keyword:公寓")
    }

    // 規則 2: 總樓層 >= 6 -> 大樓 (elevator)
    if (totalFloors != null && totalFloors >= 6) {
        return Pair("elevator", "floors>=6")
    }

    // 規則 3: 總樓層 <= 5
    if (totalFloors != null && totalFloors <= 5) {
        // 只有 1 層的建物 (平房、1 層鐵皮屋) 是透天，不是公寓 (2026-12-23 使用者確認：中壢 1682、淡水 265)
        if (totalFloors == 1) return Pair("house", "floors=1")
        // 若樓層面積列出多個樓層 (例如 1~4層)，或所在樓層為範圍 (1~4 樓) -> 透天 (house)
        if (distinctAreaFloors > 1 || locatedFloor.contains("~")) {
            return Pair("house", "floors<=5:multi-floor")
        }
        // 若僅為單一樓層 (例如 5樓, 2樓, B1, 頂樓增建的 5) -> 公寓 (walk-up)
        return Pair("walk-up", "floors<=5:single-floor")
    }

    // 規則 4: 若無總樓層資訊時（如增建物未登記）
    if (distinctAreaFloors > 1 || locatedFloor.contains("~")) {
        return Pair("house", "no-floors:multi-floor")
    }
    if (primaryType != null) {
        return Pair(primaryType, "inherited")
    }
    if (locatedFloor.isNotBlank()) {
        return Pair("walk-up", "no-floors:located-floor")
    }

    return Pair("elevator", "default")
}

/** 土地表格的表頭「土地坐落」(字間常有全形空白)。 */
val LAND_TABLE_HEADER = Regex("""土[\s\u3000]*地[\s\u3000]*坐[\s\u3000]*落""")

/**
 * 地號欄寬不夠時，補零的子號會被截到下一行開頭：「1835-00 1137 10000分之 1,920,000元」接「01 186」→「1835-0001」。
 * 只有子號以 0 開頭且不滿 4 位、下一行開頭的數字剛好補滿 4 位時才接起來；「1835-1」這類完整的地號不動。
 */
fun joinWrappedLandNumber(landNo: String, nextLine: String?): String {
    val suffix = Regex("""-(0\d{0,2})$""").find(landNo)?.groupValues?.get(1) ?: return landNo
    val head = nextLine?.trim()?.let { Regex("""^(\d{1,3})(?:\s|$)""").find(it) }?.groupValues?.get(1) ?: return landNo
    return if (suffix.length + head.length == 4) landNo + head else landNo
}

/**
 * 從土地表格中含有 `landNo` 的那一列，取地號前面的坐落文字 (「1 臺北市 信義區 吳興 三 61-6 …」)：
 * 縣市、鄉鎮市區、段、小段。取不到的欄位為 ""。
 */
fun landLocationFromRow(lines: List<String>, landNo: String): List<String> {
    // 地號後面接面積，才是表格列 (不是使用情形裡的「119 地號」)
    val head = Regex("""^(.*?[一-龥].*?)\s+${Regex.escape(landNo)}\s+[\d,]+(?:\.\d+)?(?:\s|$)""")
    val tokens = lines.firstNotNullOfOrNull { head.find(it.trim())?.groupValues?.get(1) }
        ?.split(Regex("""\s+"""))?.filter { it.matches(Regex("""[一-龥0-9]+""")) && !it.all(Char::isDigit) }
        ?.toMutableList() ?: return listOf("", "", "", "")
    val county = tokens.firstOrNull()?.takeIf { it.matches(Regex("""[一-龥]{2}[縣市]""")) }?.also { tokens.removeAt(0) } ?: ""
    val district = tokens.firstOrNull()?.takeIf { it.matches(Regex("""[一-龥]{1,3}[區市鎮鄉]""")) }?.also { tokens.removeAt(0) } ?: ""
    val section = tokens.getOrNull(0)?.removeSuffix("段")?.let { it + "段" } ?: ""
    val subSection = tokens.getOrNull(1)?.let { if (it.endsWith("小段")) it else it + "小段" } ?: ""
    return listOf(county, district, section, subSection)
}

/**
 * `landCells` 的列只有 `anyBatch` 或標別等於 `batchNumber` 時才會補成土地 (多標別時，不能拿別的標別的列)。
 */
fun parseLandLocations(
    attachmentText: String,
    landCells: CellPool<LandCells> = CellPool(emptyList()),
    batchNumber: String? = null,
    anyBatch: Boolean = true
): List<LandLocation> {
    val results = mutableListOf<LandLocation>()
    val lines = attachmentText.lines()

    var isInsideLandTable = false
    val seenLines = mutableSetOf<Int>()

    val regexes = listOf(
        Regex("""(?:\d+\s+)?(?:(?<county>[\u4e00-\u9fa5]{2,3}[縣市]))?\s*(?:(?<district>[\u4e00-\u9fa5]{2,4}[區市鎮鄉]))?\s*(?<section>[\u4e00-\u9fa5]{2,8})(?:段)?\s+(?:(?<subSection>[\u4e00-\u9fa50-9]+小段)?\s+)?(?<landNo>\d+(?:-\d+)?)\s+"""),
        Regex("""(?:(?<county>[\u4e00-\u9fa5]{2,3}[縣市]))?\s*(?:(?<district>[\u4e00-\u9fa5]{2,4}[區市鎮鄉]))?\s*(?<section>[\u4e00-\u9fa5]{2,8})(?:段)?\s*(?:(?<subSection>[\u4e00-\u9fa50-9]+小段))?\s*(?<landNo>\d+(?:-\d+)?)\s*(?:地號)""")
    )
    // 附表土地表格的一列：編號 縣市 鄉鎮市區 段 小段 地號 面積 …，段與小段常不帶「段」「小段」字樣
    // (例如 "1 臺北市 中山區 正義 四 290 1073.3 1000000分 3,520,000元")，故優先以整列欄位比對。
    // 面積可能帶千分位 (「119 1,243 192分之2」)。
    val tableRowRegex = Regex(
        """^(?:\d+\s+)?(?<county>[\u4e00-\u9fa5]{2}[縣市])\s+(?<district>[\u4e00-\u9fa5]{1,3}[區市鎮鄉])\s+(?<section>[\u4e00-\u9fa5]{2,8})\s+(?:(?<subSection>[\u4e00-\u9fa50-9]{1,6})\s+)?(?<landNo>\d+(?:-\d+)?)\s+(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?(?:\s|$)"""
    )

    for ((index, line) in lines.withIndex()) {
        val trimmed = line.trim()

        if (trimmed.contains("續上頁") || trimmed.contains("續頁")) {
            continue
        }

        // 表頭「土　　地　　坐　　落」；使用情形中的「1835-2地號土地上坐落武廟路」不是表頭
        if (LAND_TABLE_HEADER.containsMatchIn(trimmed)) {
            isInsideLandTable = true
        }

        if (trimmed.contains("建號                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                ") || trimmed.contains("建 號") || trimmed.contains("建物面積")) {
            isInsideLandTable = false
        }

        // 點交情形 / 使用情形 / 備註 已不屬於土地表格，其中的「○○地號」是說明文字，不是拍賣標的
        if (trimmed.contains("點交情形") || trimmed.contains("點交否") || trimmed.contains("使用情形") ||
            trimmed.matches(Regex("""備\s*註.*"""))) {
            isInsideLandTable = false
        }

        // 備考欄 (例如「備考 重測前:詔安段1小段17-6地號」) 是該列的附註，不是另一筆土地
        if (isInsideLandTable && !trimmed.startsWith("備考")) {
            val tableRow = tableRowRegex.find(trimmed)
            val matchGroups = if (tableRow != null) listOf(sequenceOf(tableRow)) else regexes.map { it.findAll(trimmed) }
            for (matches in matchGroups) {
                for (match in matches) {
                    val county = match.safeGroupValue("county")
                    val district = match.safeGroupValue("district")
                    var section = match.safeGroupValue("section").removeSuffix("段").trim()
                    val subSection = match.safeGroupValue("subSection").let {
                        if (it.isBlank() || it.endsWith("小段")) it else it + "小段"
                    }
                    val landNo = joinWrappedLandNumber(match.safeGroupValue("landNo"), lines.getOrNull(index + 1))

                    if (landNo.isNotBlank() && section.length >= 2 && 
                        !section.contains("縣") && !section.contains("市") && 
                        !section.contains("區") && !section.contains("附表") && 
                        !section.contains("標的") && !section.contains("編號") &&
                        !section.contains("備考") && !section.contains("坐落")) {
                        
                        val fullSection = section + "段"

                        // 同一地號已經有了就跳過 (同一行被兩個 regex 都比對到)；但表格格子還有這個地號，
                        // 代表表格真的有兩列同地號 (金拍屋 133：0062-0002 分成兩列，各是不同建號的基地持分)
                        if (results.any { it.section == fullSection && it.landNumber == landNo } &&
                            (seenLines.contains(index) || !landCells.has { it.landNumber == landNo })) continue
                        seenLines.add(index)

                        val windowText = (index..minOf(index + 15, lines.size - 1)).joinToString(" ") { lines[it] }
                        // 依欄位位置取出的地號、權利範圍與價格 (拆行已接回) 優先，不完整時才用版面排序的文字
                        val cells = landCells.take { it.landNumber == landNo || isWrappedNumber(landNo, it.landNumber) }
                        val cellLandNo = cells?.landNumber?.takeIf { it.matches(Regex("""\d+(?:-\d+)?""")) }
                        val scope = cells?.scope?.takeIf { isCompleteRightScope(it) }
                            ?: extractSplitRightScope(lines, index).ifBlank { extractRightScope(windowText) }
                        val price = cells?.price?.takeIf { isCompletePrice(it) } ?: extractMinimalPrice(windowText)

                        results.add(
                            LandLocation(
                                id = (results.size + 1).toString(),
                                county = county,
                                district = district,
                                section = fullSection,
                                subSection = subSection,
                                landNumber = cellLandNo ?: landNo,
                                rightScope = scope,
                                landMinimalPrice = price
                            )
                        )
                    }
                }
            }
        }
    }

    // 地號、權利範圍、最低拍賣價格三欄都依欄位位置取到，就是一筆拍賣土地；上面整列比對不到 (縣市、段、小段的寫法
    // 不同、面積格式不同、奇怪的空白字元…) 也不影響，坐落欄位盡量從該列文字補上，補不到就留空。
    while (true) {
        val cells = landCells.take { (anyBatch || it.batch == batchNumber) && isCompleteLandCells(it) } ?: break
        if (results.any { it.landNumber == cells.landNumber || isWrappedNumber(it.landNumber, cells.landNumber) }) continue
        val (county, district, section, subSection) = landLocationFromRow(lines, cells.landNumber)
        results.add(
            LandLocation(
                id = (results.size + 1).toString(),
                county = county,
                district = district,
                section = section,
                subSection = subSection,
                landNumber = cells.landNumber,
                rightScope = cells.scope,
                landMinimalPrice = cells.price
            )
        )
    }

    return results
}

/**
 * 建物列 (備考之前) 的樓層面積合計，以及要另加的附屬建物陽台、平台面積 (平方公尺)。
 * 例如「七層: 87.13 陽臺:15.03 … 合計: 87.13」→ (87.13, 15.03)。
 * 陽台若列在樓層面積欄且已含在合計內 (如「5層: 102.26 陽台: 25.37 合計: 127.63」)，就不再另加 → (127.63, 0)。
 * 找不到合計時樓層面積為 null。
 */
fun extractBuildingArea(rowText: String): Pair<BigDecimal?, BigDecimal> {
    val number = """\d+(?:\.\d+)?"""
    val total = Regex("""合\s*計\s*[:：]\s*(?<v>$number)""").find(rowText)
        ?.groups?.get("v")?.value?.toBigDecimal() ?: return Pair(null, BigDecimal.ZERO)
    // 「陽台7.14」「陽台: 25.37」「陽臺，面積15.43」「平台8.19」「平台:5.41」「平台(8.51)」
    // 金拍屋：「陽臺(面積：11.52平方公尺)」
    val balconies = Regex("""[陽平]\s*[台臺]\s*(?:[，,(（]\s*)?(?:面\s*積\s*)?[:：(（]?\s*(?<v>$number)""").findAll(rowText)
        .map { it.groups["v"]!!.value.toBigDecimal() }.toList()
    val balcony = balconies.fold(BigDecimal.ZERO, BigDecimal::add)
    // 樓層面積欄 (「標示: 數字」) 除合計以外的加總剛好等於合計，代表其中的陽台已算進合計
    val entries = Regex("""(?<label>[^\s:：]+)\s*[:：]\s*(?<v>$number)""").findAll(rowText)
        .filter { !Regex("""合\s*計""").containsMatchIn(it.groups["label"]!!.value) }
        .toList()
    val balconyListed = entries.any { Regex("""[陽平]\s*[台臺]""").containsMatchIn(it.groups["label"]!!.value) }
    val entrySum = entries.fold(BigDecimal.ZERO) { acc, m -> acc.add(m.groups["v"]!!.value.toBigDecimal()) }
    val included = balconyListed && entrySum.compareTo(total) == 0
    return Pair(total, if (included) BigDecimal.ZERO else balcony)
}

/**
 * 樓層面積欄「一層」或「第一層」那一行的面積 (平方公尺)：「一層: 102.99」→ 102.99。
 * 只認名稱剛好是一層/第一層/1層/第1層的項目：「第一層未登記部分」「夾層一層」「騎樓」「陽台」都不算 (2026-12-18)。
 * 有好幾行時加總；沒有時為 null。
 */
fun extractFirstFloorArea(text: String, label: Regex = FIRST_FLOOR_LABEL): BigDecimal? {
    val labelled = Regex("""(?<label>[^\s:：]+)\s*[:：]\s*(?<v>\d+(?:\.\d+)?)""").findAll(text)
        .filter { label.matches(it.groups["label"]!!.value) }
        .map { it.groups["v"]!!.value.toBigDecimal() }
    // 「第一層使用鄰地86地號土地部分 171.33」也是第一層 (名稱和面積常折行、沒有冒號；中壢 1763 建號，2026-12-23)
    val neighbor = NEIGHBOR_LAND_FLOOR.findAll(text.replace(Regex("""[\s　]+"""), ""))  // 全形空白「　」不在 \s 裡
        .filter { chineseNumberToInt(it.groups["n"]!!.value) == 1 }
        .map { it.groups["v"]!!.value.toBigDecimal() }
    return (labelled + neighbor).toList().takeIf { it.isNotEmpty() }?.fold(BigDecimal.ZERO, BigDecimal::add)
}

/**
 * 頂樓增建 (頂樓加蓋)：建物列 (建築式樣、樓層面積、門牌) 寫「第五層頂未登記」「5層頂」「第二層頂一層」「頂層:」「五樓頂樓」「頂層增建」。
 * 「屋頂突出物」不算。只看建物列，不看使用情形 (2026-12-23)。
 */
fun isRooftopAddition(rowText: String): Boolean = ROOFTOP_ADDITION.containsMatchIn(rowText.replace(Regex("""[\s　]+"""), ""))

val ROOFTOP_ADDITION = Regex("""(?:\d+|[一二三四五六七八九十]+)[層樓]頂|頂層[:：增]|頂樓(?:加蓋|增建|未登記)""")

/** 建築式樣沒填：「空白、1層」。 */
val BLANK_STRUCTURE_FLOORS = Regex("""空白[\s　]*[、，,]?[\s　]*(?:\d+|[一二三四五六七八九十]+)[\s　]*層""")

/** 面積欄「第一層使用鄰地86地號土地部分 171.33」(比對前先去掉空白)：第 n 層、面積 v。 */
val NEIGHBOR_LAND_FLOOR = Regex("""第(?<n>\d+|[一二三四五六七八九十]+)層使用鄰地[\d\-、]+地號土地部分[:：]?(?<v>\d+(?:\.\d+)?)""")

/** 「一層」「第一層」「1層」「第1層」(樓層面積欄的第一層)。 */
val FIRST_FLOOR_LABEL = Regex("""第?[一1]\s*[層樓]""")

/** 未登記建物的一層：[FIRST_FLOOR_LABEL] 加上「第一層未登記部分」(114 新莊 1049)。 */
val FIRST_FLOOR_UNREGISTERED_LABEL = Regex("""第?[一1]\s*[層樓](?:未登記部分?)?""")

/**
 * 依欄位位置取出的一列建物：建號、基地坐落/建物門牌、建築式樣 (主要建築材料及房屋層數)、樓層面積與附屬建物欄的文字，欄內拆行已接回。
 */
data class BuildingCells(
    val buildingNumber: String,
    val floorArea: String,
    val annex: String,
    val location: String = "",
    val structure: String = "",
    val scope: String = "",
    val price: String = ""
)

/** 依欄位位置取出的一列土地：地號、權利範圍與最低拍賣價格欄的文字，欄內拆行已接回；`batch` 是這列所在的標別 (未標示為 null)。 */
data class LandCells(val landNumber: String, val scope: String, val price: String, val batch: String? = null)

/** 地號、權利範圍、最低拍賣價格三欄都完整，這列就是一筆拍賣土地。 */
fun isCompleteLandCells(cells: LandCells): Boolean =
    cells.landNumber.matches(Regex("""\d+(?:-\d+)?""")) && isCompleteRightScope(cells.scope) && isCompletePrice(cells.price)

/**
 * 依文字的 x 座標取出土地表格各列的地號、權利範圍與最低拍賣價格 (同 [extractBuildingCells] 的做法)。
 * 欄寬不夠時數字會拆到下一行：地號「1835-00」接「01」、權利範圍「329616000」接「0分之6022」接「562」。
 * 表頭第二行「號 縣 市 鄉鎮市區 段 小段 地號 … 平方公尺 範 圍 (新臺幣元)」的 x 座標就是各欄的左緣；
 * 價格之後若還有一欄 (「保證金額 (新臺幣元)」)，價格欄到那一欄為止。
 */
fun extractLandCells(lines: List<List<Glyph>>): List<LandCells> {
    class Columns(val county: Float, val landNo: Float, val afterLandNo: Float, val scope: Float, val price: Float, val afterPrice: Float)
    class Row { val no = StringBuilder(); val scope = StringBuilder(); val price = StringBuilder() }
    var columns: Columns? = null
    val results = mutableListOf<LandCells>()
    var row: Row? = null
    var inRemark = false
    var batch: String? = null
    fun finishRow() {
        row?.let { if (it.no.isNotEmpty()) results.add(LandCells(it.no.toString(), it.scope.toString(), it.price.toString(), batch)) }
        row = null
    }
    for ((index, line) in lines.withIndex()) {
        val t = lineText(line)
        BATCH_HEADER_REGEX.find(t)?.let { finishRow(); batch = batchLabel(it) }
        if (t.contains("鄉鎮市區") && t.contains("地號")) {
            finishRow()
            val header = lines.subList(maxOf(0, index - 2), minOf(lines.size, index + 3)).filter { l -> lineText(l).none { it.isDigit() } }
            val county = xOfWord(line, "縣")
            val landNo = xOfWord(line, "地號")
            // 地號右邊的下一欄：使用地類別或面積
            val afterLandNo = header.mapNotNull { h -> listOf("地類別", "使", "平方公尺", "面").mapNotNull { xOfWord(h, it) }.filter { landNo != null && it > landNo + 5 }.minOrNull() }.minOrNull()
            val scope = header.firstNotNullOfOrNull { xOfWord(it, "範") }
            val prices = header.flatMap { h -> Regex("""[(（]新臺幣元[)）]""").findAll(lineText(h)).map { h[it.range.first].x }.toList() }.distinct().sorted()
            val price = prices.firstOrNull { scope != null && it > scope }
            val afterPrice = header.firstNotNullOfOrNull { xOfWord(it, "保證金") }
                ?: prices.firstOrNull { price != null && it > price + 5 } ?: Float.MAX_VALUE
            columns = if (county != null && landNo != null && afterLandNo != null && scope != null && price != null) {
                Columns(county, landNo, afterLandNo, scope, price, afterPrice)
            } else null
            continue
        }
        val c = columns ?: continue
        if (PAGE_MARK_LINE.matches(t)) continue
        if (Regex("""點交|使用情形|建號|附屬建物|標別|財產所有人""").containsMatchIn(t)) { finishRow(); columns = null; continue }
        val first = line.first()
        // 編號欄 (縣市欄左邊) 有數字：新的一列
        if (first.x < c.county - 5 && first.text.first().isDigit()) { finishRow(); row = Row(); inRemark = false }
        if (xOfWord(line, "備考")?.let { it < c.landNo } == true) inRemark = true
        val current = row ?: continue
        if (inRemark) continue
        current.no.append(cellText(line, c.landNo, c.afterLandNo))
        current.scope.append(cellText(line, c.scope, c.price))
        current.price.append(cellText(line, c.price, c.afterPrice))
    }
    finishRow()
    return results
}

/** 依文件順序取用的欄位結果：同一地號或建號可能出現在不同標別 (權利範圍不同)，每列只能用一次。 */
class CellPool<T>(items: List<T>) {
    private val remaining = items.toMutableList()
    fun take(predicate: (T) -> Boolean): T? = remaining.firstOrNull(predicate)?.also { remaining.remove(it) }
    fun has(predicate: (T) -> Boolean): Boolean = remaining.any(predicate)
}

/** 欄位裡的價格要是完整的「1,920,000元」才用。 */
fun isCompletePrice(price: String): Boolean = price.matches(Regex("""(?:\d{1,3}(?:,\d{3})+|\d+)元"""))

/**
 * 依文字的 x 座標取出建物表格各列的建號、樓層面積與附屬建物欄。
 * 依版面排序後的文字會把同一行各欄混在一起，欄寬不夠而拆行的內容就分不出屬於哪一欄：
 * 例如附屬建物欄「陽臺，面積1」接「5.43」，同一列下一行行尾的「55.02」卻是樓層面積欄的。
 * 表頭「建號」「樓 層 面 積」「附屬建物主」「權利範圍」的 x 座標就是各欄的左緣 (資料靠左對齊)，
 * 每列從編號欄有數字的那一行起，到「備考」為止，各欄逐行的片段依 [joinCellLines] 接起來。
 */
fun extractBuildingCells(document: PDDocument): List<BuildingCells> = extractBuildingCells(positionedLines(document))

/** PDF 上的一個字與它的位置。 */
data class Glyph(val page: Int, val x: Float, val y: Float, val text: String)

/** 全文依頁、行 (同一頁 y 相差 3 以內) 分組的字，行內依 x 排序；左邊界行號不算。 */
fun positionedLines(document: PDDocument): List<List<Glyph>> {
    val glyphs = mutableListOf<Glyph>()
    val stripper = object : PDFTextStripper() {
        override fun writeString(text: String, textPositions: List<TextPosition>) {
            for (t in textPositions) {
                if (t.unicode.isBlank() || t.xDirAdj < MARGIN_LINE_NUMBER_MAX_X) continue
                glyphs.add(Glyph(currentPageNo, t.xDirAdj, t.yDirAdj, t.unicode))
            }
        }
    }
    stripper.sortByPosition = true
    stripper.getText(document)

    // 同一頁 y 相差 3 以內的字算同一行，行內依 x 排序
    val lines = mutableListOf<List<Glyph>>()
    for ((_, pageGlyphs) in glyphs.groupBy { it.page }.toSortedMap()) {
        var current = mutableListOf<Glyph>()
        for (g in pageGlyphs.sortedBy { it.y }) {
            if (current.isNotEmpty() && g.y - current.first().y > 3f) {
                lines.add(current.sortedBy { it.x }); current = mutableListOf()
            }
            current.add(g)
        }
        if (current.isNotEmpty()) lines.add(current.sortedBy { it.x })
    }
    return lines
}

fun lineText(line: List<Glyph>) = line.joinToString("") { it.text }

/** `word` 在這一行 (從第 `from` 個字起) 第一次出現的 x 座標。 */
fun xOfWord(line: List<Glyph>, word: String, from: Int = 0): Float? {
    val i = lineText(line).indexOf(word, from)
    return if (i < 0) null else line[i].x
}

/** 欄的文字：x 在 [from, to) 之間的字 (左緣容許 3 的誤差)。 */
fun cellText(line: List<Glyph>, from: Float, to: Float) = line.filter { it.x >= from - 3 && it.x < to - 3 }.joinToString("") { it.text }

/** 頁碼與「(續上頁)」：不屬於表格的任何一欄。金拍屋的頁尾還帶組別 (「第 三 頁 九 組」)。 */
val PAGE_MARK_LINE = Regex("""^(?:第\s*[一二三四五六七八九十\d]{1,4}\s*頁(?:\s*[一二三四五六七八九十]{1,3}\s*組)?|[(（]續上頁[)）])$""")

fun extractBuildingCells(lines: List<List<Glyph>>): List<BuildingCells> {
    fun text(line: List<Glyph>) = lineText(line)
    fun xOf(line: List<Glyph>, word: String) = xOfWord(line, word)

    class Columns(
        val bldgNo: Float, val base: Float, val structure: Float, val floor: Float, val annex: Float, val scope: Float, val price: Float,
        val afterPrice: Float
    )
    class Row {
        val no = StringBuilder()
        val location = mutableListOf<String>()
        val structure = mutableListOf<String>()
        val floor = mutableListOf<String>()
        val annex = mutableListOf<String>()
        val scope = StringBuilder()
        val price = StringBuilder()
    }
    var columns: Columns? = null
    val results = mutableListOf<BuildingCells>()
    var row: Row? = null
    var inRemark = false
    fun finishRow() {
        row?.let {
            if (it.no.isNotEmpty()) results.add(
                BuildingCells(
                    it.no.toString(), joinCellLines(it.floor), joinCellLines(it.annex),
                    location = it.location.joinToString(""), structure = it.structure.joinToString(""),
                    scope = it.scope.toString(), price = it.price.toString()
                )
            )
        }
        row = null
    }
    fun cell(line: List<Glyph>, from: Float, to: Float) = cellText(line, from, to)
    for ((index, line) in lines.withIndex()) {
        val t = text(line)
        if (t.contains("附屬建物主")) {
            finishRow()
            // 表頭分佈在附近幾行 (「附屬建物主」「編號 建號 … 樓 層 面 積 … 權利範圍」)；
            // 表頭沒有數字，附近有數字的是資料列 (如備考「…3934建號」「(權利範圍:917088分之1228)」)
            val header = lines.subList(maxOf(0, index - 3), minOf(lines.size, index + 4)).filter { l -> text(l).none { it.isDigit() } }
            val annex = xOf(line, "附屬建物主")!!
            val bldgNo = header.firstNotNullOfOrNull { xOf(it, "建號") }
            val floor = header.firstNotNullOfOrNull { l -> xOf(l, "樓").takeIf { text(l).contains("積") } }
            val scope = header.firstNotNullOfOrNull { xOf(it, "權利範圍") }
            val base = header.firstNotNullOfOrNull { xOf(it, "--------------") ?: xOf(it, "基") }
            val structure = header.firstNotNullOfOrNull { xOf(it, "建築式") ?: xOf(it, "樣主要") }
            val price = header.firstNotNullOfOrNull { xOf(it, "最低拍賣價格") }
            // 價格之後若還有一欄 (清水的「保證金額」)，價格欄到那一欄為止
            val afterPrice = header.firstNotNullOfOrNull { xOf(it, "保證金") } ?: Float.MAX_VALUE
            columns = if (bldgNo != null && floor != null && scope != null && base != null && structure != null && price != null) {
                Columns(bldgNo, base, structure, floor, annex, scope, price, afterPrice)
            } else null
            continue
        }
        val c = columns ?: continue
        // 頁碼與「(續上頁)」不屬於任何一欄
        if (PAGE_MARK_LINE.matches(t)) continue
        if (Regex("""點交|使用情形|土[\s\u3000]*地[\s\u3000]*坐|標別""").containsMatchIn(t)) { finishRow(); columns = null; continue }
        val first = line.first()
        // 編號欄 (建號欄左邊) 有數字：新的一列
        if (first.x < c.bldgNo - 5 && first.text.first().isDigit()) { finishRow(); row = Row(); inRemark = false }
        if (xOf(line, "備考")?.let { it < c.base } == true) inRemark = true
        val current = row ?: continue
        if (inRemark) continue
        current.no.append(cell(line, c.bldgNo, c.base))
        cell(line, c.base, c.structure).takeIf { it.isNotEmpty() }?.let { current.location.add(it) }
        cell(line, c.structure, c.floor).takeIf { it.isNotEmpty() }?.let { current.structure.add(it) }
        cell(line, c.floor, c.annex).takeIf { it.isNotEmpty() }?.let { current.floor.add(it) }
        cell(line, c.annex, c.scope - 3).takeIf { it.isNotEmpty() }?.let { current.annex.add(it) }
        current.scope.append(cell(line, c.scope - 3, c.price))
        current.price.append(cell(line, c.price, c.afterPrice))
    }
    finishRow()
    return results
}

/**
 * 地號或建號欄寬不夠時，數字會拆成兩行 (建號「1527」接「2」→ 15272、地號「1835-00」接「01」→ 1835-0001)，
 * 依版面排序的文字只看得到第一行。依欄位位置取出的 `fromCells` 是 `fromText` 再接上數字時，就是同一個號碼被截斷了。
 */
fun isWrappedNumber(fromText: String, fromCells: String): Boolean =
    fromCells.length > fromText.length && fromCells.startsWith(fromText) && fromCells.drop(fromText.length).all { it.isDigit() || it == '-' }

/**
 * 把欄內逐行的片段接成一段：以數字或小數點開頭、又沒有「:」的片段是上一行被截斷的後半，直接接上
 * (「陽臺，面積1」+「5.43」→「陽臺，面積15.43」、「一層雨遮27.」+「56、二層陽」)；其餘以空白隔開
 * (「一層:61.67」「二層:64.66」)。
 */
fun joinCellLines(fragments: List<String>): String {
    val sb = StringBuilder()
    for (f in fragments) {
        val continues = sb.isNotEmpty() && (f.first().isDigit() || f.first() == '.') && !f.contains(':') && !f.contains('：')
        if (sb.isNotEmpty() && !continues) sb.append(' ')
        sb.append(f)
    }
    return sb.toString()
}

/**
 * 基地坐落欄：依版面位置排序後，該欄在建物列的第一個字串，並折行到後續各行的第一個字串，
 * 直到「--------------」分隔線 (例如「高雄市三民區金」+「獅段1地號」→「高雄市三民區金獅段1地號」)。
 */
fun extractBaseLocation(rowRest: String, followingLines: List<String>): String {
    val first = rowRest.trim().split(Regex("""\s+""")).first()
    val divider = followingLines.indexOfFirst { it.trim().startsWith("---") }
    if (divider == -1 || divider > 4) return first
    // 續行開頭若是純數字，是旁邊欄位的字 (例如「9 子翠段第三崁小」的 9)，不屬於基地坐落
    return first + followingLines.take(divider).joinToString("") { line ->
        line.trim().split(Regex("""\s+""")).firstOrNull { !it.matches(Regex("""\d+""")) } ?: ""
    }
}

/**
 * 暫編建號的建物列：建號欄寫「暫編」(尚未登記的建物)，號碼常因欄寬不夠接到下一行開頭，
 * 例如「2 暫 編 宜蘭縣冬山鄉八 合計: 0.0 一層雨遮27. 全部 426,000元」接「449 仙段876、885、8 56、二層陽」→ 建號「暫編449」。
 * 權利範圍與最低拍賣價格在「暫 編」這一行，所以這一列要從這行算起。
 */
val TEMP_BUILDING_ROW = Regex("""^(?:(?<itemNo>\d+)\s+)?暫\s*編\s*(?:(?<num>\d{1,5})(?:\s|$))?\s*(?<rest>.*)$""")

fun parseBuildings(
    attachmentText: String,
    buildingCells: CellPool<BuildingCells> = CellPool(emptyList()),
    wholeBuildings: Set<String> = emptySet() // 使用情形/備註說「整幢」「整棟」的建號，見 [wholeBuildingNumbers]
): List<BuildingInfo> {
    val results = mutableListOf<BuildingInfo>()
    val lines = attachmentText.lines()

    var inBldg = false
    val bldgIndices = mutableListOf<Pair<Int, String>>()
    var endIdx = lines.size
    val bldgRowRegex = Regex("""^(?:(?<itemNo>\d+)\s+)?(?<bldgNo>\d{2,5})\s+(?<rest>.*)$""")
    // 金拍屋的建號寫成 5 位建號加 3 位子號，子號常拆到下一行：「1 16174- 臺北市松山區民生 …」接「000 ----」
    val tfascRowRegex = Regex("""^(?:(?<itemNo>\d+)\s+)?(?<bldgNo>\d{5})-(?:\d{3})?\s+(?<rest>.*)$""")
    // 暫編建號接在下一行開頭時，那一行是同一列的延續，不是另一個建物
    val wrappedTempNumberLines = mutableSetOf<Int>()

    for ((i, line) in lines.withIndex()) {
        val trimmed = line.trim()
        if (i in wrappedTempNumberLines) continue
        if (trimmed.contains("建號") || trimmed.contains("建 號")) inBldg = true
        if (inBldg && (trimmed.contains("使用情形") || trimmed.contains("點交情形") || trimmed.contains("點交否"))) {
            inBldg = false
            endIdx = i
            break
        }
        if (inBldg) {
            if (trimmed.contains("編號") || trimmed.contains("門牌") || trimmed.contains("備考") || 
                trimmed.contains("公尺") || trimmed.contains("權利範圍") || (trimmed.contains("第") && trimmed.contains("頁"))) {
                continue
            }
            val temp = TEMP_BUILDING_ROW.find(trimmed)
            if (temp != null) {
                val inline = temp.groups["num"]?.value
                val wrapped = if (inline == null) lines.getOrNull(i + 1)?.trim()?.let { Regex("""^(\d{1,5})(?:\s|$)""").find(it) }?.groupValues?.get(1) else null
                val num = inline ?: wrapped
                if (num != null) {
                    bldgIndices.add(Pair(i, "暫編$num"))
                    if (wrapped != null) wrappedTempNumberLines.add(i + 1)
                    continue
                }
            }
            val tfasc = tfascRowRegex.find(trimmed)
            if (tfasc != null) {
                bldgIndices.add(Pair(i, tfasc.groups["bldgNo"]!!.value.trimStart('0')))
                continue
            }
            val m = bldgRowRegex.find(trimmed)
            if (m != null) {
                val bldgNo = m.groups["bldgNo"]?.value ?: ""
                // 建號不會以 0 開頭；「0002 、 0506-000」是基地坐落裡被拆行的地號 (0506-0002、0506-0003)，不是建物列
                if (bldgNo.length in 2..5 && !bldgNo.startsWith("0") && !m.groups["rest"]!!.value.startsWith("、")) {
                    bldgIndices.add(Pair(i, bldgNo))
                }
            }
        }
    }

    var firstMainType: String? = null
    // 「整幢」建物超過 5 層時，看建物列與使用情形、備註有沒有電梯
    val wholeBuildingText = if (wholeBuildings.isEmpty()) "" else extractUsage(attachmentText) + "\n" + extractRemarks(attachmentText)
    for (k in bldgIndices.indices) {
        val start = bldgIndices[k].first
        val nextStart = if (k + 1 < bldgIndices.size) bldgIndices[k + 1].first else endIdx
        val bldgNo = bldgIndices[k].second
        val blockLines = (start until nextStart).map { lines[it] }
        val blockText = blockLines.joinToString("\n")
        
        val firstLine = lines[start].trim()
        val firstMatch = TEMP_BUILDING_ROW.find(firstLine) ?: tfascRowRegex.find(firstLine) ?: bldgRowRegex.find(firstLine)
        // 暫編建號在下一行開頭 (「449 仙段876、885、8 56、二層陽」) 時，基地坐落從號碼之後接起
        val continuation = blockLines.drop(1).mapIndexed { j, l ->
            if (j == 0 && start + 1 in wrappedTempNumberLines) l.trim().replaceFirst(Regex("""^\d{1,5}\s*"""), "") else l
        }
        val rest = extractBaseLocation(firstMatch?.groups["rest"]?.value ?: "", continuation)

        // 備考常寫「含共同使用部分1772建號」，只看備考之前的建物列本身
        val rowText = blockLines.takeWhile { !it.trim().startsWith("備考") }.joinToString("\n")
        // 依欄位位置取出的各欄 (拆行已接回) 優先，否則用混在一起的列文字
        val cells = buildingCells.take { it.buildingNumber == bldgNo || isWrappedNumber(bldgNo, it.buildingNumber) }
        val scope = cells?.scope?.takeIf { isCompleteRightScope(it) }
            ?: extractSplitRightScope(lines, start).ifBlank { extractRightScope(blockText) }
        val price = cells?.price?.takeIf { isCompletePrice(it) } ?: extractMinimalPrice(blockText)
        // 房屋層數在建築式樣欄 (「住家用，鋼筋混凝土造三層」)，所在樓層在樓層面積欄 (「7層:」) 或門牌 (「43號7樓」)
        val (floors, located) = extractFloorInfo(cells?.let { listOf(it.structure, it.floorArea, it.location).joinToString("\n") } ?: rowText)
        val isWhole = bldgNo.removePrefix("暫編") in wholeBuildings || ("*" in wholeBuildings && bldgIndices.size == 1)
        val (bType, bTypeRule) = if (isWhole && !COMMON_AREA_ROW.containsMatchIn(blockText.lines().takeWhile { !it.trim().startsWith("備考") }.joinToString("\n"))) {
            wholeBuildingType(floors, blockText + "\n" + wholeBuildingText)
        } else determineBuildingTypeWithRule(floors, located, blockText, firstMainType)
        // 共同使用部分的合計是整棟公設面積，不算建物面積
        val isCommonAreaRow = COMMON_AREA_ROW.containsMatchIn(rowText)
        // 未登記建物：建物列寫「第一層未登記部分」「…號未登記」，或備考寫「未登記建物查封」「未辦保存登記建物」
        // (「…之未登」接「記部分」會斷行，比對前先去掉空白)
        val isUnregistered = rowText.replace(Regex("""\s"""), "").contains("未登記") ||
            UNREGISTERED_STATEMENT.containsMatchIn(blockText.substringAfter("備考", "").replace(Regex("""\s"""), ""))
        val (floorArea, balcony) = extractBuildingArea(cells?.let { it.floorArea + "\n" + it.annex } ?: rowText)
        if (firstMainType == null && !isCommonAreaRow) {
            firstMainType = bType
        }

        val item = BuildingInfo(
            id = (results.size + 1).toString(),
            buildingNumber = cells?.buildingNumber ?: bldgNo,
            baseLocation = rest,
            rightScope = scope,
            buildingMinimalPrice = price,
            totalFloors = floors,
            locatedFloor = located,
            buildingType = bType,
            buildingTypeRule = bTypeRule,
            commonArea = isCommonAreaRow,
            floorAreaSqm = floorArea,
            balconySqm = balcony,
            scopeRatio = scopeRatio(scope),
            ownedAreaSqm = if (isCommonAreaRow) null else floorArea?.add(balcony)?.multiply(scopeRatio(scope) ?: BigDecimal.ONE),
            firstFloorSqm = extractFirstFloorArea(cells?.floorArea ?: rowText),
            unregisteredFirstFloorSqm = extractFirstFloorArea(cells?.floorArea ?: rowText, FIRST_FLOOR_UNREGISTERED_LABEL),
            unregistered = isUnregistered,
            rooftopAddition = isRooftopAddition(cells?.let { listOf(it.structure, it.floorArea, it.location).joinToString("\n") } ?: rowText)
        )
        if (results.none { it.buildingNumber == item.buildingNumber }) {
            results.add(item)
        }
    }

    return results
}


