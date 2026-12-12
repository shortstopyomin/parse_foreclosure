import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.apache.pdfbox.pdmodel.PDDocument
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * Regression tests over every PDF in tests/fixtures, at two levels:
 *
 * 1. **Expected** (`tests/expected/<name>.json`): the fields the user has checked by hand — 標別, 地號,
 *    建號, 權利範圍, 最低拍賣價格, 凶宅, 持分… Only the keys written there are compared; arrays must
 *    have the same length. This is the spec: never edit it to make a test pass without the user's OK.
 * 2. **Snapshot** (`tests/snapshots/<name>.json` + `<name>.report.txt`): the whole `--json` output,
 *    so any change at all shows up. When a change is intended, regenerate with
 *    `./gradlew test -PupdateSnapshots` and review the git diff.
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
        fixtures.listFiles { f -> f.name.lowercase().endsWith(".pdf") }!!.sortedBy { it.name }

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
                )
            )
        }
    }

    /** The `--json` output without `report`, and `report` on its own (so its diffs stay readable). */
    private fun parse(pdf: File): Pair<JsonObject, String> = PDDocument.load(pdf).use { document ->
        val notice = parseNotice(document)
        val report = renderReport(notice)
        val json = Json.parseToJsonElement(noticeJson(notice, report)).jsonObject
        JsonObject(json - "report") to report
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
        val NOTICE_FIELDS = listOf("caseNumber", "biddingDateTime", "section")
        val BATCH_FIELDS = listOf(
            "batchNumber", "deposit", "minimalPriceTotal", "buildingAreaSqm",
            "handover", "parkingHandover", "commonAreaHandover",
            "unnaturalDeath", "partitionSale", "partitionSaleType", "shareSale",
        )
        val LAND_FIELDS = listOf("diNumber", "scope", "minimalPrice", "shareSale")
        val BUILDING_FIELDS = listOf(
            "buNumber", "scope", "minimalPrice", "shareSale", "totalFloors", "locatedFloor",
            "buildingType", "commonArea", "areaSqm", "unregistered",
        )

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
