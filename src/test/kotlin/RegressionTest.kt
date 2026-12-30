import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * Regression tests over every notice (PDF or txt) in tests/fixtures, at two levels:
 *
 * 1. **Expected** (`tests/expected/<name>.json`): the fields the user has checked by hand — 標別, 地號,
 *    建號, 權利範圍, 最低拍賣價格, 凶宅, 持分… Only the keys written there are compared; arrays must
 *    have the same length. This is the spec: never edit it to make a test pass without the user's OK.
 * 2. **Snapshot** (`tests/snapshots/<name>.json` + `<name>.report.txt`): the whole `--json` output,
 *    so any change at all shows up. When a change is intended, regenerate with
 *    `./gradlew test -PupdateSnapshots` and review the git diff.
 *
 * 3. **Contract**: what api-core relies on, the same for every source (法院 PDF、金拍屋 PDF、金拍屋 txt):
 *    the same keys at every level, `caseNumber` written one way (no 股別, so one case from two sources
 *    gets one number), `court` and `section` present, land + building prices adding up to the total.
 *
 * `./gradlew test -PdraftExpected` writes `tests/expected/<name>.json` for fixtures that have none,
 * from the current output — a draft the user must review before it is committed.
 */
class RegressionTest {
    private val fixtures = File("tests/fixtures")
    private val expectedDir = File("tests/expected")
    private val snapshotDir = File("tests/snapshots")
    private val updateSnapshots = System.getProperty("updateSnapshots") == "true"
    private val draftExpected = System.getProperty("draftExpected") == "true"
    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    private fun pdfs(): List<File> =
        fixtures.listFiles { f -> isNoticeFile(f) }!!.sortedBy { it.name }

    @TestFactory
    fun fixtures(): List<DynamicContainer> {
        val pdfs = pdfs()
        assertTrue(pdfs.isNotEmpty(), "no PDFs in ${fixtures.path}")
        return pdfs.map { pdf ->
            val name = pdf.name.substringBeforeLast('.')
            // parsed lazily once per fixture, shared by its two tests
            val parsed by lazy { parse(pdf) }
            DynamicContainer.dynamicContainer(
                name, listOf(
                    DynamicTest.dynamicTest("expected") { checkExpected(name, parsed.first) },
                    DynamicTest.dynamicTest("snapshot") { checkSnapshot(name, parsed.first, parsed.second) },
                    DynamicTest.dynamicTest("contract") { checkContract(name, parsed.first) },
                )
            )
        }
    }

    /** The `--json` output without `report`, and `report` on its own (so its diffs stay readable). */
    private fun parse(file: File): Pair<JsonObject, String> {
        val notice = parseNoticeFile(file)
        val report = renderReport(notice)
        val json = Json.parseToJsonElement(noticeJson(notice, report)).jsonObject
        return JsonObject(json - "report") to report
    }

    private fun checkSnapshot(name: String, json: JsonObject, report: String) {
        val jsonFile = File(snapshotDir, "$name.json")
        val reportFile = File(snapshotDir, "$name.report.txt")
        val actualJson = pretty.encodeToString(JsonElement.serializer(), json) + "\n"
        if (updateSnapshots) {
            snapshotDir.mkdirs()
            jsonFile.writeText(actualJson)
            reportFile.writeText(report)
            return
        }
        assertTrue(jsonFile.exists(), "no snapshot for $name: run ./gradlew test -PupdateSnapshots")
        assertEquals(jsonFile.readText(), actualJson, "$name JSON output changed (see git diff after -PupdateSnapshots)")
        assertEquals(reportFile.readText(), report, "$name report changed (see git diff after -PupdateSnapshots)")
    }

    private fun checkContract(name: String, json: JsonObject) {
        val problems = contractProblems(json)
        if (problems.isNotEmpty()) throw AssertionError("$name breaks the JSON contract:\n  " + problems.joinToString("\n  "))
    }

    private fun checkExpected(name: String, json: JsonObject) {
        val file = File(expectedDir, "$name.json")
        if (!file.exists()) {
            if (draftExpected) {
                expectedDir.mkdirs()
                file.writeText(pretty.encodeToString(JsonElement.serializer(), draftOf(json)) + "\n")
                return
            }
            throw AssertionError(
                "no expected values for $name: run ./gradlew test -PdraftExpected, then review tests/expected/$name.json"
            )
        }
        val mismatches = mutableListOf<String>()
        matchSubset(Json.parseToJsonElement(file.readText()), json, "", mismatches)
        if (mismatches.isNotEmpty()) throw AssertionError("$name differs from tests/expected/$name.json:\n  " + mismatches.joinToString("\n  "))
    }

    companion object {
        /** The fields a drafted expected file keeps: the core of what the parser is for. */
        val NOTICE_FIELDS = listOf("caseSource", "caseNumber", "court", "tfascCaseNumber", "tfascGroup", "source", "biddingDateTime", "section")
        val BATCH_FIELDS = listOf(
            "batchNumber", "deposit", "minimalPriceTotal", "buildingAreaSqm", "unregisteredAreaSqm",
            "handover", "parkingHandover", "commonAreaHandover",
            "unnaturalDeath", "partitionSale", "partitionSaleType", "shareSale",
        )
        val LAND_FIELDS = listOf("diNumber", "scope", "minimalPrice", "shareSale")
        val BUILDING_FIELDS = listOf(
            "buNumber", "scope", "minimalPrice", "shareSale", "totalFloors", "locatedFloor",
            "role", "buildingType", "commonArea", "areaSqm", "unregisteredAreaSqm", "unregistered", "rooftopAddition",
        )

        // ---- JSON contract (api-core) ----
        val NOTICE_KEYS = setOf(
            "caseSource", "caseNumber", "court", "tfascCaseNumber", "tfascGroup", "source", "owner", "biddingDateTime", "openingPlace",
            "section", "warnings", "batches",
        )
        val BATCH_KEYS = setOf(
            "batchNumber", "owner", "deposit", "minimalPriceTotal", "landBuildingPriceSum",
            "buildingAreaSqm", "buildingAreaPing", "unregisteredAreaSqm", "unregisteredAreaPing", "floorAreaSqm", "floorAreaPing", "balconySqm", "balconyPing", "pricePerPing",
            "handover", "handoverField", "parkingHandover", "commonAreaHandover", "handoverEvidence",
            "usage", "unnaturalDeath", "unnaturalDeathEvidence", "partitionSale", "partitionSaleEvidence", "partitionSaleType",
            "shareSale", "shareSaleEvidence", "remarks", "landParcels", "buildingUnits", "property", "warnings",
        )
        /** 標別的主要建物 (第一筆有登記的建物)。 */
        val PROPERTY_KEYS = setOf("buNumber", "scope", "areaSqm", "areaPing", "totalFloors", "locatedFloor", "buildingType", "buildingTypeRule")
        /** 點交判定只有這三種；原文整句只能出現在 handoverField。 */
        val HANDOVERS = setOf("點交", "不點交", "部分點交")
        val ROLES = setOf("main", "registered", "unregistered", "common-area")
        val LAND_KEYS = setOf("diNumber", "scope", "minimalPrice", "sortOrder", "shareSale")
        val BUILDING_KEYS = setOf(
            "buNumber", "scope", "minimalPrice", "sortOrder", "shareSale", "role", "totalFloors", "locatedFloor",
            "buildingType", "buildingTypeRule", "commonArea", "floorAreaSqm", "floorAreaPing", "balconySqm", "balconyPing",
            "wholeAreaSqm", "wholeAreaPing", "areaSqm", "areaPing", "unregisteredAreaSqm", "unregisteredAreaPing", "unregistered", "rooftopAddition",
        )
        val SOURCES = setOf("court-pdf", "tfasc-pdf", "tfasc-txt")
        /** 案件來源：網頁前端把金拍屋 (tfasc) 和地方法院 (court) 的案件分開顯示。 */
        val CASE_SOURCES = setOf("court", "tfasc")

        /** 法院案號的唯一寫法：「114年司執字184796號」「113年司執助字002577號」(不含股別；股別在 section)。 */
        val CASE_NUMBER = Regex("""^\d{2,3}年司執助?字\d{6}號$""")
        val COURT = Regex("""^(?:臺灣|福建)[^\s]{2}地方法院$""")

        private fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** Everything in [json] that breaks the contract; empty when it holds. */
        fun contractProblems(json: JsonObject): List<String> {
            val out = mutableListOf<String>()
            fun keys(path: String, obj: JsonObject, wanted: Set<String>) {
                val missing = wanted - obj.keys
                val extra = obj.keys - wanted
                if (missing.isNotEmpty()) out += "$path: missing $missing"
                if (extra.isNotEmpty()) out += "$path: unexpected $extra (new field? add it to the contract)"
            }
            keys("notice", json, NOTICE_KEYS)
            val source = str(json, "source")
            if (source !in SOURCES) out += "source: $source"
            val caseSource = str(json, "caseSource")
            if (caseSource !in CASE_SOURCES) out += "caseSource: $caseSource (want court or tfasc)"
            if (caseSource != null && source?.startsWith("$caseSource-") != true) out += "caseSource $caseSource does not match source $source"
            val caseNumber = str(json, "caseNumber")
            if (caseNumber == null || !CASE_NUMBER.matches(caseNumber)) out += "caseNumber: $caseNumber (want e.g. 114年司執字184796號)"
            val court = str(json, "court")
            if (court == null || !COURT.matches(court)) out += "court: $court (want e.g. 臺灣臺北地方法院)"
            if (str(json, "section").isNullOrBlank()) out += "section (股別) is missing"
            val tfascCase = str(json, "tfascCaseNumber")
            if (caseSource == "tfasc" && tfascCase == null) out += "tfascCaseNumber is missing for a tfasc case"
            if (caseSource == "court" && tfascCase != null) out += "tfascCaseNumber should be null for a court case, was $tfascCase"
            val group = str(json, "tfascGroup")
            if (caseSource == "tfasc" && group == null) out += "tfascGroup (組別) is missing for a tfasc case"
            if (caseSource == "court" && group != null) out += "tfascGroup should be null for a court case, was $group"
            if (group != null && tfascCase != null && !Regex("(?:金職|清算)${Regex.escape(group)}字").containsMatchIn(tfascCase)) out += "tfascGroup $group is not the 組別 in $tfascCase"
            val batches = json["batches"] as? JsonArray
            if (batches.isNullOrEmpty()) out += "no batches"
            batches?.forEachIndexed { i, b ->
                val batch = b.jsonObject
                val p = "batches[$i]"
                keys(p, batch, BATCH_KEYS)
                (batch["landParcels"] as? JsonArray)?.forEachIndexed { j, x -> keys("$p.landParcels[$j]", x.jsonObject, LAND_KEYS) }
                (batch["buildingUnits"] as? JsonArray)?.forEachIndexed { j, x ->
                    keys("$p.buildingUnits[$j]", x.jsonObject, BUILDING_KEYS)
                    val role = str(x.jsonObject, "role")
                    if (role !in ROLES) out += "$p.buildingUnits[$j].role: $role"
                }
                (batch["property"] as? JsonObject)?.let { keys("$p.property", it, PROPERTY_KEYS) }
                val roles = (batch["buildingUnits"] as? JsonArray)?.map { str(it.jsonObject, "role") }.orEmpty()
                if (roles.count { it == "main" } > 1) out += "$p: more than one main building"
                if ("registered" in roles && "main" !in roles) out += "$p: registered buildings but no main building"
                val handover = str(batch, "handover")
                if (handover !in HANDOVERS) out += "$p.handover: $handover (want one of $HANDOVERS)"
                if (str(batch, "handoverField").isNullOrBlank()) out += "$p.handoverField is missing"
                (batch["warnings"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }
                    ?.filter { "不認得的點交說法" in it }?.forEach { out += "$p: $it" }
                val total = (batch["minimalPriceTotal"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
                val sum = (batch["landBuildingPriceSum"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
                if (total != null && (sum == null || total.compareTo(sum) != 0)) out += "$p: land + building prices $sum != minimalPriceTotal $total"
            }
            return out
        }

        fun pick(obj: JsonObject, keys: List<String>) = JsonObject(keys.filter { it in obj }.associateWith { obj[it]!! })

        fun draftOf(json: JsonObject): JsonObject {
            val batches = (json["batches"] as JsonArray).map { b ->
                val batch = b.jsonObject
                JsonObject(
                    pick(batch, BATCH_FIELDS) + mapOf(
                        "landParcels" to JsonArray((batch["landParcels"] as JsonArray).map { pick(it.jsonObject, LAND_FIELDS) }),
                        "buildingUnits" to JsonArray((batch["buildingUnits"] as JsonArray).map { pick(it.jsonObject, BUILDING_FIELDS) }),
                    )
                )
            }
            return JsonObject(pick(json, NOTICE_FIELDS) + mapOf("batches" to JsonArray(batches)))
        }

        /**
         * Every key in [expected] must equal the same key in [actual]; keys absent from [expected] are
         * not checked. Arrays must be the same length and match element by element.
         */
        fun matchSubset(expected: JsonElement, actual: JsonElement?, path: String, out: MutableList<String>) {
            when (expected) {
                is JsonObject -> {
                    if (actual !is JsonObject) { out += "$path: expected an object, was $actual"; return }
                    for ((k, v) in expected) {
                        val p = if (path.isEmpty()) k else "$path.$k"
                        if (k !in actual) out += "$p: missing" else matchSubset(v, actual[k], p, out)
                    }
                }
                is JsonArray -> {
                    if (actual !is JsonArray) { out += "$path: expected an array, was $actual"; return }
                    if (expected.size != actual.size) { out += "$path: expected ${expected.size} items, was ${actual.size}"; return }
                    expected.forEachIndexed { i, e -> matchSubset(e, actual[i], "$path[$i]", out) }
                }
                is JsonPrimitive, JsonNull -> if (!sameValue(expected, actual)) out += "$path: expected $expected, was $actual"
            }
        }

        /** Numbers compare by value, so 102.4 in the expected file matches 102.40. */
        private fun sameValue(e: JsonElement, a: JsonElement?): Boolean {
            if (e is JsonPrimitive && a is JsonPrimitive && !e.isString && !a.isString) {
                val en = e.content.toBigDecimalOrNull()
                val an = a.content.toBigDecimalOrNull()
                if (en != null && an != null) return en.compareTo(an) == 0
            }
            return e == a
        }
    }
}
