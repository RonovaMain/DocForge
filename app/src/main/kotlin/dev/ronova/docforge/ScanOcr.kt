package dev.ronova.docforge

import android.content.Context
import android.graphics.*
import android.text.StaticLayout
import android.text.TextPaint
import android.graphics.pdf.PdfDocument
import com.googlecode.tesseract.android.TessBaseAPI
import com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel as Level
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** OCR с восстановлением структуры и экспорт в DOCX / PDF. Всё работает офлайн. */
object ScanOcr {
    sealed class Block
    class Para(var text: String, val heading: Boolean, val center: Boolean, val list: Boolean) : Block()
    class Table(val rows: List<List<String>>) : Block()
    /** Формула или нечитаемый фрагмент: вставляется картинкой. part — доля ширины страницы. */
    class Pic(val image: Bitmap, val part: Float) : Block()

    private class Word(val text: String, val box: Rect, val conf: Float)
    private class Line(val words: MutableList<Word>, val newPara: Boolean) {
        val box get() = Rect(words[0].box).also { r -> words.forEach { r.union(it.box) } }
        val text get() = words.joinToString(" ") { it.text }
        fun cells(): List<String> {
            val gap = box.height() * 1.8f
            val out = mutableListOf(words[0].text)
            for (i in 1 until words.size) {
                if (words[i].box.left - words[i - 1].box.right > gap) out.add(words[i].text)
                else out[out.lastIndex] = out.last() + " " + words[i].text
            }
            return out
        }
        fun isFormula(): Boolean {
            val conf = words.map { it.conf }.average()
            val math = text.any { it in "=+∑∫√≤≥≠±×÷^∞π∂∆" }
            val plain = Regex("\\p{L}{4,}").containsMatchIn(text)
            return conf < 45 || (math && (conf < 75 || !plain))
        }
    }

    fun recognize(ctx: Context, pages: List<File>): List<List<Block>> {
        val dir = File(ctx.filesDir, "tessdata").apply { mkdirs() }
        for (name in listOf("rus.traineddata", "eng.traineddata")) {
            val f = File(dir, name)
            if (f.length() > 0) continue
            val tmp = File(dir, "$name.tmp")
            ctx.assets.open("tessdata/$name").use { i -> tmp.outputStream().use { i.copyTo(it) } }
            tmp.renameTo(f)
        }
        val tess = TessBaseAPI()
        check(tess.init(ctx.filesDir.absolutePath, "rus+eng")) { "Не удалось запустить OCR" }
        try {
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            return pages.map { file ->
                val bmp = BitmapFactory.decodeFile(file.path)
                tess.setImage(bmp)
                tess.getUTF8Text() // запускает распознавание
                val lines = mutableListOf<Line>()
                tess.resultIterator?.let { ri ->
                    ri.begin()
                    do {
                        val t = ri.getUTF8Text(Level.RIL_WORD)?.trim().orEmpty()
                        if (t.isEmpty()) continue
                        val w = Word(t, ri.getBoundingRect(Level.RIL_WORD), ri.confidence(Level.RIL_WORD))
                        val last = lines.lastOrNull()
                        // Новая строка: слово не на одной высоте с предыдущим или левее него
                        val prev = last?.words?.last()?.box
                        if (prev == null || w.box.centerY() > prev.bottom || w.box.left < prev.left)
                            lines.add(Line(mutableListOf(w), ri.isAtBeginningOf(Level.RIL_PARA)))
                        else last.words.add(w)
                    } while (ri.next(Level.RIL_WORD))
                    ri.delete()
                }
                structure(bmp, lines)
            }
        } finally {
            tess.recycle()
        }
    }

    private fun structure(page: Bitmap, lines: List<Line>): List<Block> {
        if (lines.isEmpty()) return listOf(Pic(page, 1f))
        val median = lines.map { it.box.height() }.sorted()[lines.size / 2]
        val out = mutableListOf<Block>()
        var open: Para? = null
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val cols = line.cells().size
            var end = i + 1
            if (cols > 1) while (end < lines.size && lines[end].cells().size == cols) end++
            if (end - i > 1) {
                out.add(Table(lines.subList(i, end).map { it.cells() }))
                open = null; i = end; continue
            }
            if (line.isFormula()) {
                val r = line.box
                while (end < lines.size && lines[end].isFormula() && lines[end].box.top - r.bottom < median) r.union(lines[end++].box)
                r.inset(-median / 2, -median / 3)
                if (r.intersect(0, 0, page.width, page.height))
                    out.add(Pic(Bitmap.createBitmap(page, r.left, r.top, r.width(), r.height()), r.width() / (page.width * 0.85f)))
                open = null; i = end; continue
            }
            val box = line.box
            val text = line.text
            val heading = box.height() > median * 1.35f && text.length < 90
            val list = Regex("^([•●▪*\\-–—]|\\d{1,3}[.)]|[a-zа-я]\\))\\s.*").matches(text)
            val center = kotlin.math.abs(box.centerX() - page.width / 2) < page.width * 0.05f && box.width() < page.width * 0.7f
            val prev = open
            if (prev != null && !line.newPara && !heading && !list && !center) {
                prev.text = if (prev.text.endsWith("-")) prev.text.dropLast(1) + text else prev.text + " " + text
            } else {
                val p = Para(text, heading, center, list)
                out.add(p)
                open = if (heading || center) null else p
            }
            i++
        }
        return out
    }

    private fun esc(s: String) = s.filter { it >= ' ' }.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun wp(text: String, props: String = "", run: String = "") =
        "<w:p><w:pPr>$props</w:pPr><w:r><w:rPr>$run</w:rPr><w:t xml:space=\"preserve\">${esc(text)}</w:t></w:r></w:p>"

    fun writeDocx(pages: List<List<Block>>, out: OutputStream) {
        val images = mutableListOf<ByteArray>()
        val body = StringBuilder()
        pages.forEachIndexed { index, blocks ->
            if (index > 0) body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            for (b in blocks) when (b) {
                is Para -> body.append(wp(b.text,
                    (if (b.heading) "<w:keepNext/>" else "") +
                        (if (b.list) "<w:ind w:left=\"567\" w:hanging=\"283\"/>" else "") +
                        (if (b.center) "<w:jc w:val=\"center\"/>" else "") +
                        (if (b.heading) "<w:outlineLvl w:val=\"0\"/>" else ""),
                    if (b.heading) "<w:b/><w:sz w:val=\"32\"/>" else ""))
                is Table -> {
                    val n = b.rows[0].size
                    body.append("<w:tbl><w:tblPr><w:tblW w:w=\"5000\" w:type=\"pct\"/><w:tblBorders>")
                    listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { body.append("<w:$it w:val=\"single\" w:sz=\"4\"/>") }
                    body.append("</w:tblBorders></w:tblPr><w:tblGrid>")
                    repeat(n) { body.append("<w:gridCol w:w=\"${9600 / n}\"/>") }
                    body.append("</w:tblGrid>")
                    b.rows.forEach { row -> body.append("<w:tr>"); row.forEach { body.append("<w:tc>${wp(it)}</w:tc>") }; body.append("</w:tr>") }
                    body.append("</w:tbl><w:p/>")
                }
                is Pic -> {
                    images.add(ByteArrayOutputStream().also { b.image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray())
                    val id = images.size
                    val cx = (6_100_000 * b.part.coerceAtMost(1f)).toLong()
                    val cy = cx * b.image.height / b.image.width
                    body.append("<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr><w:r><w:drawing><wp:inline><wp:extent cx=\"$cx\" cy=\"$cy\"/><wp:docPr id=\"$id\" name=\"p$id\"/>" +
                        "<a:graphic><a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"><pic:pic><pic:nvPicPr><pic:cNvPr id=\"$id\" name=\"p$id\"/><pic:cNvPicPr/></pic:nvPicPr>" +
                        "<pic:blipFill><a:blip r:embed=\"rId$id\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm><a:prstGeom prst=\"rect\"/></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>")
                }
            }
        }
        val ooxml = "http://schemas.openxmlformats.org"
        ZipOutputStream(out).use { zip ->
            fun put(name: String, data: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() }
            fun xml(name: String, s: String) = put(name, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>$s".toByteArray())
            xml("[Content_Types].xml", "<Types xmlns=\"$ooxml/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Default Extension=\"png\" ContentType=\"image/png\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>")
            xml("_rels/.rels", "<Relationships xmlns=\"$ooxml/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"$ooxml/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>")
            xml("word/_rels/document.xml.rels", "<Relationships xmlns=\"$ooxml/package/2006/relationships\">" +
                images.indices.joinToString("") { "<Relationship Id=\"rId${it + 1}\" Type=\"$ooxml/officeDocument/2006/relationships/image\" Target=\"media/i${it + 1}.png\"/>" } + "</Relationships>")
            images.forEachIndexed { i, bytes -> put("word/media/i${i + 1}.png", bytes) }
            xml("word/document.xml", "<w:document xmlns:w=\"$ooxml/wordprocessingml/2006/main\" xmlns:r=\"$ooxml/officeDocument/2006/relationships\" xmlns:wp=\"$ooxml/drawingml/2006/wordprocessingDrawing\" xmlns:a=\"$ooxml/drawingml/2006/main\" xmlns:pic=\"$ooxml/drawingml/2006/picture\"><w:body>$body" +
                "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"1134\" w:right=\"1134\" w:bottom=\"1134\" w:left=\"1134\"/></w:sectPr></w:body></w:document>")
        }
    }

    fun writePdf(pages: List<List<Block>>, out: OutputStream) {
        val doc = PdfDocument()
        var page: PdfDocument.Page? = null
        var y = 0f
        var number = 0
        fun newPage() {
            page?.let { doc.finishPage(it) }
            page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, ++number).create())
            y = 56f
        }
        fun room(h: Float) { if (y + h > 786f && y > 56f) newPage() }
        fun layout(s: String, width: Int, size: Float, bold: Boolean): StaticLayout {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; isFakeBoldText = bold }
            return StaticLayout.Builder.obtain(s, 0, s.length, paint, width).build()
        }
        for (blocks in pages) {
            newPage()
            for (b in blocks) when (b) {
                is Para -> {
                    val x = if (b.list) 74f else 56f
                    val l = layout(b.text, (539 - x).toInt(), if (b.heading) 16f else 11f, b.heading)
                    for (i in 0 until l.lineCount) {
                        val h = (l.getLineBottom(i) - l.getLineTop(i)).toFloat()
                        room(h)
                        val c = page!!.canvas
                        c.save()
                        c.translate(if (b.center) x + (l.width - l.getLineWidth(i)) / 2 else x, y - l.getLineTop(i))
                        c.clipRect(0, l.getLineTop(i), l.width, l.getLineBottom(i))
                        l.draw(c)
                        c.restore()
                        y += h
                    }
                    y += 6f
                }
                is Table -> {
                    val w = 483f / b.rows[0].size
                    val border = Paint().apply { style = Paint.Style.STROKE }
                    for (row in b.rows) {
                        val cells = row.map { layout(it, (w - 6).toInt(), 10f, false) }
                        val h = cells.maxOf { it.height } + 6f
                        room(h)
                        val c = page!!.canvas
                        cells.forEachIndexed { i, l ->
                            c.drawRect(56 + i * w, y, 56 + (i + 1) * w, y + h, border)
                            c.save(); c.translate(59 + i * w, y + 3); l.draw(c); c.restore()
                        }
                        y += h
                    }
                    y += 8f
                }
                is Pic -> {
                    var w = 483f * b.part.coerceAtMost(1f)
                    var h = w * b.image.height / b.image.width
                    if (h > 730f) { w *= 730f / h; h = 730f }
                    room(h)
                    val x = 56 + (483 - w) / 2
                    page!!.canvas.drawBitmap(b.image, null, RectF(x, y, x + w, y + h), Paint(Paint.FILTER_BITMAP_FLAG))
                    y += h + 6f
                }
            }
        }
        page?.let { doc.finishPage(it) }
        doc.writeTo(out)
        doc.close()
    }
}
