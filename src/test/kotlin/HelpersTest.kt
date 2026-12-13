import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** Pure helpers: no PDF needed (權利範圍、價格、日期、樓層…). */
class HelpersTest {
    private fun dec(s: String) = BigDecimal(s)

    @Test
    fun `scopeRatio converts 權利範圍 to a ratio`() {
        assertEquals(0, dec("1").compareTo(scopeRatio("全部")))
        assertEquals(0, dec("0.0467").compareTo(scopeRatio("10000分之467")))
        assertEquals(0, dec("0.5").compareTo(scopeRatio("1/2")))
        assertEquals(0, dec("1").compareTo(scopeRatio("公同共有1分之1")))
        assertEquals(0, dec("0.25").compareTo(scopeRatio("4分之1(公同共有)")))
        assertNull(scopeRatio("9600分之"), "an incomplete (wrapped) cell has no ratio")
        assertNull(scopeRatio("0分之1"))
    }

    @Test
    fun `scopeRatio reads 萬 as 10000 (96萬分之462 = 462 over 960000)`() {
        assertEquals(0, dec("462").divide(dec("960000"), 10, java.math.RoundingMode.HALF_UP).compareTo(scopeRatio("96萬分之462")))
        assertEquals(0, dec("462").divide(dec("370000"), 10, java.math.RoundingMode.HALF_UP).compareTo(scopeRatio("37萬分之462")))
        assertEquals(0, dec("0.0001").compareTo(scopeRatio("公同共有1萬分之1")))
        assertTrue(isCompleteRightScope("96萬分之462"))
        assertTrue(isCompleteRightScope("公同共有37萬分之462"))
        assertFalse(isCompleteRightScope("96萬分之"))
    }

    @Test
    fun `split 萬 scope keeps the original text`() {
        val lines = listOf("1 新店 555 96萬分之 6,360,000元", "臺北 462")
        assertEquals("96萬分之462", extractSplitRightScope(lines, 0))
    }

    @Test
    fun `isCompleteRightScope rejects cells cut off by a line wrap`() {
        assertTrue(isCompleteRightScope("全部"))
        assertTrue(isCompleteRightScope("公同共有91000分之1528"))
        assertTrue(isCompleteRightScope("4分之1(公同共有)"))
        assertTrue(isCompleteRightScope("1/2"))
        assertFalse(isCompleteRightScope("91000分之"))
        assertFalse(isCompleteRightScope("4分之1(公"))
    }

    @Test
    fun `isWholeScope is true only for the whole property`() {
        assertTrue(isWholeScope("全部"))
        assertTrue(isWholeScope("1分之1"))
        assertTrue(isWholeScope("公同共有1分之1"))
        assertTrue(isWholeScope("1分之1(公同共有)"))
        assertFalse(isWholeScope("100分之4"))
    }

    @Test
    fun `priceToYuan reads 最低拍賣價格`() {
        assertEquals(11_500_000L, priceToYuan("11,500,000元"))
        assertEquals(717_000L, priceToYuan("717,000 元"))
        assertNull(priceToYuan(""))
    }

    @Test
    fun `sqmToPing rounds to 2 decimals`() {
        assertEquals(dec("30.98"), sqmToPing(dec("102.4")))
    }

    @Test
    fun `chineseNumberToInt handles 一 to 九十九 and digits`() {
        assertEquals(5, chineseNumberToInt("五"))
        assertEquals(10, chineseNumberToInt("十"))
        assertEquals(12, chineseNumberToInt("十二"))
        assertEquals(20, chineseNumberToInt("二十"))
        assertEquals(23, chineseNumberToInt("二十三"))
        assertEquals(2, chineseNumberToInt("兩"))
        assertEquals(14, chineseNumberToInt("14"))
        assertNull(chineseNumberToInt("頂"))
    }

    @Test
    fun `formatBiddingDateTime converts to 24h ROC date`() {
        assertEquals("115/09/17 14:30", formatBiddingDateTime("115年9月17日下午2時30分起"))
        assertEquals("115/09/15 09:30", formatBiddingDateTime("115年9月15日上午9時30分"))
        assertEquals("115/09/16 14:30", formatBiddingDateTime("115年9月16日下午2點30分到3點30分"))
        assertEquals("115/10/01 10:00", formatBiddingDateTime("115年10月1日上午10時整"))
        assertEquals("", formatBiddingDateTime(""))
    }

    @Test
    fun `formatLocatedFloor labels floors`() {
        assertEquals("1 樓 (1st Floor)", formatLocatedFloor("1"))
        assertEquals("12 樓 (12th Floor)", formatLocatedFloor("12"))
        assertEquals("23 樓 (23rd Floor)", formatLocatedFloor("23"))
        assertEquals("B1 (Basement 1)", formatLocatedFloor("B1"))
    }

    @Test
    fun `normalizeBatchNumber turns full-width into half-width upper case`() {
        assertEquals("12", normalizeBatchNumber("１２"))
        assertEquals("A", normalizeBatchNumber("ａ"))
        assertEquals("甲", normalizeBatchNumber("甲"))
    }

    @Test
    fun `combineHandover merges verdicts`() {
        assertNull(combineHandover(emptyList()))
        assertEquals("點交", combineHandover(listOf("點交", "點交")))
        assertEquals("部分點交", combineHandover(listOf("點交", "不點交")))
    }

    @Test
    fun `jsonEscape escapes control characters`() {
        assertEquals("a\\\"b\\\\c\\nd", jsonEscape("a\"b\\c\nd"))
    }

    @Test
    fun `chineseAmountToLong reads 大寫 amounts`() {
        assertEquals(9_780_000L, chineseAmountToLong("玖佰柒拾捌萬"))
        assertEquals(1_956_000L, chineseAmountToLong("壹佰玖拾伍萬陸仟"))
        assertEquals(120_003_400_500L, chineseAmountToLong("壹仟貳佰億零參佰肆拾萬零伍佰"))
        assertNull(chineseAmountToLong(""))
    }
}
