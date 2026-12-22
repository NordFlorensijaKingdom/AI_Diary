package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AuditFixesAndFormatsTest {

    private val cp1251 = Charset.forName("windows-1251")

    @Test
    fun `txt supports UTF-8 BOM and windows-1251 Cyrillic`() {
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "Привет, мир! Тест UTF-8 BOM.".toByteArray(Charsets.UTF_8)
        val docUtf8 = DocumentTextExtractor.extractFromBytes("note.txt", utf8Bom).getOrThrow()
        assertTrue(docUtf8.text.contains("Привет, мир!"))

        val win1251 = "Отчёт за декабрь 2026 года.".toByteArray(cp1251)
        val docCp = DocumentTextExtractor.extractFromBytes("legacy.txt", win1251).getOrThrow()
        assertTrue("Expected Cyrillic text, got: ${docCp.text}", docCp.text.contains("Отчёт за декабрь"))
    }

    @Test
    fun `csv supports semicolon cp1251, quoted multiline comma csv, and sep directive`() {
        val semiWin = "Название;Цена;Остаток\r\nКофе;450;12\r\nЧай зелёный;290;8"
            .toByteArray(cp1251)
        val docSemi = DocumentTextExtractor.extractFromBytes("price.csv", semiWin).getOrThrow()
        assertEquals("csv", docSemi.extension)
        assertTrue(docSemi.text.contains("Название | Цена | Остаток"))
        assertTrue(docSemi.text.contains("Кофе | 450 | 12"))

        val quotedComma = "Item,Description,Qty\n\"Widget, Pro\",\"Line 1\nLine 2 with \"\"quotes\"\"\",5"
            .toByteArray(Charsets.UTF_8)
        val docComma = DocumentTextExtractor.extractFromBytes("items.csv", quotedComma).getOrThrow()
        assertTrue(docComma.text.contains("Widget, Pro"))
        assertTrue(docComma.text.contains("Line 1 Line 2 with \"quotes\""))
        assertTrue(docComma.text.contains("| 5"))

        val withSep = "sep=\t\nColA\tColB\n10\t20".toByteArray(Charsets.UTF_8)
        val docSep = DocumentTextExtractor.extractFromBytes("tsv_like.csv", withSep).getOrThrow()
        assertTrue(docSep.text.contains("ColA | ColB"))
        assertTrue(docSep.text.contains("10 | 20"))
    }

    @Test
    fun `xlsx handles namespaced tags, workbook rels, uppercase paths, phonetic hints and all cell types`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("xl/Workbook.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <x:workbook xmlns:x="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <x:sheets>
                    <x:sheet name="Финансы" sheetId="1" r:id="rIdCustom"/>
                  </x:sheets>
                </x:workbook>""".toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("xl/_rels/workbook.xml.rels"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rIdCustom" Target="worksheets/Sales_2026.xml"/>
                </Relationships>""".toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("xl/SharedStrings.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <x:sst xmlns:x="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <x:si><x:t>Показатель</x:t><x:rPh><x:t>PHONETIC_NOISE</x:t></x:rPh></x:si>
                  <x:si><x:t>Выручка</x:t></x:si>
                </x:sst>""".toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("xl/worksheets/Sales_2026.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <x:worksheet xmlns:x="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <x:sheetData>
                    <x:row r="1">
                      <x:c r="A1" t="s"><x:v>0</x:v></x:c>
                      <x:c r="B1" t="inlineStr"><x:is><x:t>Статус</x:t></x:is></x:c>
                      <x:c r="C1" t="str"><x:f>CONCAT("Итог")</x:f><x:v>Итог</x:v></x:c>
                    </x:row>
                    <x:row r="2">
                      <x:c r="A2" t="s"><x:v>1</x:v></x:c>
                      <x:c r="B2" t="b"><x:v>1</x:v></x:c>
                      <x:c r="C2"><x:v>540000</x:v></x:c>
                    </x:row>
                  </x:sheetData>
                </x:worksheet>""".toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }

        val doc = DocumentTextExtractor.extractFromBytes("finance.xlsx", baos.toByteArray()).getOrThrow()
        assertTrue(doc.text.contains("[Финансы]"))
        assertTrue(doc.text.contains("Показатель | Статус | Итог"))
        assertTrue(doc.text.contains("Выручка | TRUE | 540000"))
        assertFalse("Phonetic ruby text must be ignored", doc.text.contains("PHONETIC_NOISE"))
    }

    @Test
    fun `odt handles nested text and tables with repeated cells`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("content.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                                         xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
                                         xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0">
                  <office:body><office:text>
                    <text:h>План проекта</text:h>
                    <text:p>Описание <text:span>этапа</text:span> 1</text:p>
                    <table:table>
                      <table:table-row>
                        <table:table-cell><text:p>Задача</text:p></table:table-cell>
                        <table:table-cell table:number-columns-repeated="2"><text:p>OK</text:p></table:table-cell>
                      </table:table-row>
                    </table:table>
                  </office:text></office:body>
                </office:document-content>""".toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }

        val doc = DocumentTextExtractor.extractFromBytes("plan.odt", baos.toByteArray()).getOrThrow()
        assertTrue(doc.text.contains("## План проекта"))
        assertTrue(doc.text.contains("Описание этапа 1"))
        assertTrue(doc.text.contains("Задача | OK | OK"))
    }

    @Test
    fun `xls parses SpreadsheetML 2003, HTML table xls, and renamed xlsx via magic bytes`() {
        val xml2003 = """<?xml version="1.0" encoding="UTF-8"?>
            <Workbook xmlns="urn:schemas-microsoft-com:office:spreadsheet"
                      xmlns:ss="urn:schemas-microsoft-com:office:spreadsheet">
              <Worksheet ss:Name="Склад">
                <Table>
                  <Row><Cell><Data ss:Type="String">Позиция</Data></Cell><Cell><Data ss:Type="Number">42</Data></Cell></Row>
                  <Row><Cell><Data ss:Type="String">Болт М8</Data></Cell><Cell ss:Index="3"><Data ss:Type="String">Есть</Data></Cell></Row>
                </Table>
              </Worksheet>
            </Workbook>""".toByteArray(Charsets.UTF_8)
        val xmlDoc = DocumentTextExtractor.extractFromBytes("warehouse.xls", xml2003).getOrThrow()
        assertTrue(xmlDoc.text.contains("[Склад]"))
        assertTrue(xmlDoc.text.contains("Позиция | 42"))
        assertTrue(xmlDoc.text.contains("Болт М8 | - | Есть"))

        val htmlXls = """<html><body><table>
            <tr><th>Отдел</th><th>Бюджет</th></tr>
            <tr><td>Разработка</td><td>1200000</td></tr>
            </table></body></html>""".toByteArray(Charsets.UTF_8)
        val htmlDoc = DocumentTextExtractor.extractFromBytes("export.xls", htmlXls).getOrThrow()
        assertTrue(htmlDoc.text.contains("Отдел | Бюджет"))
        assertTrue(htmlDoc.text.contains("Разработка | 1200000"))

        // Переименованный .xlsx с расширением .xls
        val xlsxBaos = ByteArrayOutputStream()
        ZipOutputStream(xlsxBaos).use { zos ->
            zos.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zos.write(
                """<worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>Скрытый XLSX</t></is></c></row></sheetData></worksheet>"""
                    .toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }
        val renamedDoc = DocumentTextExtractor.extractFromBytes("actually_xlsx.xls", xlsxBaos.toByteArray()).getOrThrow()
        assertEquals("xlsx", renamedDoc.extension)
        assertTrue(renamedDoc.text.contains("Скрытый XLSX"))
    }

    @Test
    fun `xls parses binary OLE2 BIFF8 with SST CONTINUE split, cyrillic sheet name, FORMULA STRING and BOOLERR`() {
        val biff = ByteArrayOutputStream()
        fun rec(id: Int, payload: ByteArray) {
            biff.write(id and 0xFF); biff.write((id ushr 8) and 0xFF)
            biff.write(payload.size and 0xFF); biff.write((payload.size ushr 8) and 0xFF)
            biff.write(payload)
        }
        fun leBytes(size: Int, build: ByteBuffer.() -> Unit): ByteArray =
            ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(build).array()

        // Workbook globals BOF (subType=0x0005)
        rec(0x0809, leBytes(16) { putShort(0x0600); putShort(0x0005) })

        // BOUNDSHEET with compressed cp1251 Cyrillic name "Итоги"
        val sheetNameBytes = "Итоги".toByteArray(cp1251)
        rec(0x0085, leBytes(8 + sheetNameBytes.size) {
            putInt(0); put(0); put(0)
            put(sheetNameBytes.size.toByte()); put(0) // cp1251 flag=0
            put(sheetNameBytes)
        })

        // SST (1 string "АльфаБета") split across CONTINUE right between "Альфа" and "Бета"
        val part1 = "Альфа".toByteArray(Charsets.UTF_16LE)
        val part2 = "Бета".toByteArray(Charsets.UTF_16LE)
        rec(0x00FC, leBytes(8 + 3 + part1.size) {
            putInt(1) // cstTotal
            putInt(1) // cstUnique
            putShort(9) // cch = 9 chars ("АльфаБета")
            put(1) // UTF-16LE
            put(part1)
        })
        rec(0x003C, leBytes(1 + part2.size) {
            put(1) // continue flag: UTF-16LE
            put(part2)
        })
        // EOF globals
        rec(0x000A, ByteArray(0))

        // Worksheet BOF (subType=0x0010)
        rec(0x0809, leBytes(16) { putShort(0x0600); putShort(0x0010) })
        // Row 0, Col 0: LABELSST -> idx 0 ("АльфаБета")
        rec(0x00FD, leBytes(10) { putShort(0); putShort(0); putShort(0); putInt(0) })
        // Row 0, Col 1: NUMBER -> 321.0
        rec(0x0203, leBytes(14) { putShort(0); putShort(1); putShort(0); putDouble(321.0) })
        // Row 1, Col 0: FORMULA returning string (marker=0xFFFF, byte6=0x00)
        rec(0x0006, leBytes(22) {
            putShort(1); putShort(0); putShort(0)
            put(0); put(0); put(0); put(0); put(0); put(0)
            putShort(0xFFFF.toShort())
        })
        // Adjacent STRING (0x0207) record: "Формула"
        val formulaStr = "Формула".toByteArray(Charsets.UTF_16LE)
        rec(0x0207, leBytes(3 + formulaStr.size) {
            putShort(7); put(1); put(formulaStr)
        })
        // Row 1, Col 1: BOOLERR -> TRUE
        rec(0x0205, leBytes(8) { putShort(1); putShort(1); putShort(0); put(1); put(0) })
        // EOF worksheet
        rec(0x000A, ByteArray(0))

        val ole2 = buildSingleStreamOle2("Workbook", biff.toByteArray())
        val doc = DocumentTextExtractor.extractFromBytes("report.xls", ole2).getOrThrow()
        assertEquals("xls", doc.extension)
        assertTrue("Expected SST CONTINUE string, got: ${doc.text}", doc.text.contains("АльфаБета | 321"))
        assertTrue("Expected FORMULA+STRING & BOOLERR, got: ${doc.text}", doc.text.contains("Формула | TRUE"))
    }

    @Test
    fun `doc decodes Russian RTF hex escapes and renamed docx`() {
        // "Привет" in windows-1251: CF F0 E8 E2 E5 F2
        val rtf = """{\rtf1\ansi{\fonttbl{\f0 Arial;}}{\'cf\'f0\'e8\'e2\'e5\'f2} \u1052?ир\par Вторая строка}"""
            .toByteArray(cp1251)
        val rtfDoc = DocumentTextExtractor.extractFromBytes("letter.doc", rtf).getOrThrow()
        assertTrue("Expected decoded Russian RTF, got: ${rtfDoc.text}", rtfDoc.text.contains("Привет Мир"))
        assertTrue(rtfDoc.text.contains("Вторая строка"))
        assertFalse("Font table must be skipped", rtfDoc.text.contains("Arial"))

        // Переименованный .docx с расширением .doc
        val docxBaos = ByteArrayOutputStream()
        ZipOutputStream(docxBaos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(
                """<w:document><w:body><w:p><w:r><w:t>Документ DOCX внутри DOC</w:t></w:r></w:p></w:body></w:document>"""
                    .toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }
        val renamed = DocumentTextExtractor.extractFromBytes("renamed.doc", docxBaos.toByteArray()).getOrThrow()
        assertEquals("docx", renamed.extension)
        assertTrue(renamed.text.contains("Документ DOCX внутри DOC"))
    }

    @Test
    fun `extractor rejects unsupported, empty, and corrupt files cleanly`() {
        val empty = DocumentTextExtractor.extractFromBytes("empty.csv", ByteArray(0))
        assertTrue(empty.isFailure)

        val unsupported = DocumentTextExtractor.extractFromBytes("image.png", byteArrayOf(1, 2, 3))
        assertTrue(unsupported.isFailure)
        assertTrue(unsupported.exceptionOrNull()!!.message!!.contains("csv"))

        val corruptZip = DocumentTextExtractor.extractFromBytes(
            "broken.xlsx",
            byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x01, 0x02, 0x03)
        )
        assertTrue(corruptZip.isFailure)
    }

    @Test
    fun `chatStore serializes concurrent writes and renames atomically`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)
        val store = ChatStore(context, diaryStorage)
        val index = store.loadOrInitIndex("Стартовый")
        val chatId = index.pinnedChatId

        val jobs = (1..10).map { i ->
            async {
                store.writeMessages(
                    chatId,
                    listOf(ChatMessage(sender = Sender.USER, text = "msg-$i"))
                )
                store.renameChat(chatId, "Чат $i")
            }
        }
        jobs.awaitAll()

        val loaded = store.readMessages(chatId)
        assertEquals(1, loaded.size)
        val reloadedIndex = store.loadOrInitIndex("Fallback")
        assertTrue(reloadedIndex.chats.any { it.id == chatId && it.title.startsWith("Чат ") })
    }

    private fun buildSingleStreamOle2(streamName: String, streamData: ByteArray): ByteArray {
        val sectorSize = 512
        val dataSectors = (streamData.size + sectorSize - 1) / sectorSize
        val fatSectorIdx = 0
        val dirSectorIdx = 1
        val dataStartIdx = 2
        val totalSectors = 2 + dataSectors

        val out = ByteArray((totalSectors + 1) * sectorSize)
        val hdr = ByteBuffer.wrap(out, 0, 512).slice().order(ByteOrder.LITTLE_ENDIAN)
        // Magic signature
        val sig = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte())
        hdr.put(sig)
        hdr.putShort(0x1E, 9) // sectorShift = 9 (512)
        hdr.putShort(0x20, 6) // miniSectorShift = 6 (64)
        hdr.putInt(0x2C, 1) // numFatSectors
        hdr.putInt(0x30, dirSectorIdx) // firstDirSector
        hdr.putInt(0x38, 0) // miniCutoff = 0 (always use regular FAT)
        hdr.putInt(0x3C, -2) // firstMiniFatSector = ENDOFCHAIN
        hdr.putInt(0x44, -2) // firstDifatSector = ENDOFCHAIN
        hdr.putInt(0x48, 0) // numDifat
        hdr.putInt(0x4C, fatSectorIdx) // DIFAT[0]
        for (i in 1 until 109) hdr.putInt(0x4C + i * 4, -1)

        // FAT sector (sector 0)
        val fat = ByteBuffer.wrap(out, (fatSectorIdx + 1) * sectorSize, sectorSize).slice().order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sectorSize / 4) fat.putInt(i * 4, -1)
        fat.putInt(fatSectorIdx * 4, -3) // FATSECT
        fat.putInt(dirSectorIdx * 4, -2) // ENDOFCHAIN
        for (i in 0 until dataSectors) {
            val cur = dataStartIdx + i
            val next = if (i == dataSectors - 1) -2 else cur + 1
            fat.putInt(cur * 4, next)
        }

        // Directory sector (sector 1): Root Entry (0) + stream entry (1)
        val dirOff = (dirSectorIdx + 1) * sectorSize
        val rootName = "Root Entry".toByteArray(Charsets.UTF_16LE)
        rootName.copyInto(out, dirOff)
        val rootBuf = ByteBuffer.wrap(out, dirOff, 128).slice().order(ByteOrder.LITTLE_ENDIAN)
        rootBuf.putShort(0x40, (rootName.size + 2).toShort())
        out[dirOff + 0x42] = 5 // Root storage
        rootBuf.putInt(0x74, -2)
        rootBuf.putInt(0x78, 0)

        val streamOff = dirOff + 128
        val nameBytes = streamName.toByteArray(Charsets.UTF_16LE)
        nameBytes.copyInto(out, streamOff)
        val entryBuf = ByteBuffer.wrap(out, streamOff, 128).slice().order(ByteOrder.LITTLE_ENDIAN)
        entryBuf.putShort(0x40, (nameBytes.size + 2).toShort())
        out[streamOff + 0x42] = 2 // Stream
        entryBuf.putInt(0x74, dataStartIdx)
        entryBuf.putInt(0x78, streamData.size)

        // Stream data
        streamData.copyInto(out, (dataStartIdx + 1) * sectorSize)
        return out
    }
}
