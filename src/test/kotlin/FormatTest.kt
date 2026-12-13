import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 輸入格式的前端：不同來源的檔案長得不一樣，但都要變成同一種 NoticeText，後面的規則才能共用。
 * - txt：Big5 編碼、框線字元畫的表格 (金拍屋)。
 * - PDF 置中表格：資料在欄內置中、價格不寫元、號碼補零 (金拍屋 PDF)。
 * 判斷規則 (案號、股別、法院、權利範圍…) 不分來源，在 RulesTest。
 */
class FormatTest {

    @Test
    fun `decodeNoticeText reads Big5 and UTF-8`() {
        val text = "法院案號：114年度司執凌字第176422號"
        assertEquals(text, decodeNoticeText(text.toByteArray(charset("x-windows-950"))))
        assertEquals(text, decodeNoticeText(text.toByteArray(Charsets.UTF_8)))
        assertEquals(text, decodeNoticeText(("﻿" + text).toByteArray(Charsets.UTF_8)), "BOM is dropped")
    }

    @Test
    fun `gridCells splits a box-drawing row`() {
        assertEquals(listOf("１", "新北市", "土城區", "石門", "", "196"), gridCells("│１│新北市│土城區　│石門  │      │196│"))
        assertEquals(listOf("", ""), gridCells("│────│────│"))
    }

    @Test
    fun `txtNoticeText reads land and building cells across wrapped lines`() {
        val raw = listOf(
            "~T40X0L2",
            "附表：",
            "│編│縣市│鄉鎮市區│段│小段│地號│地目│面積│權利範圍│最低拍賣價格│",
            "│１│新北市│土城區│石門│　│196│　│97.00│5分之1│8,704,000元│",
            "│備考│無│",
            "│編│建號│坐落│建築式樣│樓層面積│附屬建物│權利範圍│最低拍賣價格│",
            "│１│623│土城區│5層│一層：81.25│　│全部│717,000│",
            "│　│　│中央路│公寓│合計：81.25│　│　│元│",
            "│備考│無│",
            "點交情形：點交"
        ).joinToString("\r\n")
        val notice = txtNoticeText(raw)
        assertEquals("txt", notice.format)
        assertEquals(listOf(LandCells("196", "5分之1", "8,704,000元", null)), notice.landCells)
        val building = notice.buildingCells.single()
        assertEquals("623", building.buildingNumber)
        assertEquals("土城區中央路", building.location)
        assertEquals("717,000元", building.price)
        assertTrue(building.floorArea.contains("一層：81.25") && building.floorArea.contains("合計：81.25"))
        assertTrue(notice.sortedText.lines().none { it.startsWith("~T") }, "layout codes are dropped")
    }

    @Test
    fun `tokens split a line at gaps wider than a character`() {
        // 31 號「100000分之 476 64,000,000」：之→4 空 3 (同一段)，6→6 空 8 (新的一段)
        fun glyphs(vararg xs: Pair<Int, String>) = xs.map { Glyph(1, it.first.toFloat(), 0f, it.second) }
        val line = glyphs(437 to "分", 447 to "之", 460 to "4", 465 to "7", 470 to "6", 483 to "6", 488 to "4")
        assertEquals(listOf("分之476", "64"), tokens(line).map { it.text })
    }

    @Test
    fun `TFASC table values are completed for parsing`() {
        assertEquals("45,550,000元", withYuan("45,550,000"))
        assertEquals("45,550,000元", withYuan("45,550,000元"))
        assertEquals("62-2", normalizeTfascNumber("0062-0002"))
        assertEquals("742", normalizeTfascNumber("0742-0000"))
        assertEquals("8242", normalizeTfascNumber("08242-000"))
        assertEquals("16174", normalizeTfascNumber("16174-"))
        assertEquals("1835-1", normalizeTfascNumber("1835-1"), "court numbers are left as they are")
    }

    @Test
    fun `extractFloorInfo reads full-width colons`() {
        assertEquals(5, extractFloorInfo("5層樓 二層：92.35").first)
    }
}
