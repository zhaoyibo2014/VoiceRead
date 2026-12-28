package com.voiceread.book

import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

data class EpubChapterRef(
    val index: Int,
    val title: String,
    val zipEntryPath: String,
    val sourceTitle: String? = title
)

data class IndexedEpubBook(
    val title: String,
    val author: String,
    val synopsis: String,
    val coverZipPath: String?,
    val chapters: List<EpubChapterRef>
)

/**
 * 超轻量纯原生 EPUB 解析器（零 WebView、零重依赖，直接基于 ZipFile 按章懒加载）。
 */
object EpubChapterLoader {
    private val TAG_BLOCK_REGEX = Regex("""<(?:p|div|h[1-6]|li|blockquote)[^>]*>(.*?)</(?:p|div|h[1-6]|li|blockquote)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val STRIP_TAG_REGEX = Regex("""<[^>]+>""")
    private val INNER_LINE_BREAK_REGEX = Regex("""[ \t]*[\r\n]+[ \t]*""")

    /**
     * 段落内部的源码换行并非分段：中日韩文字之间直接拼接，其余情况替换为一个空格。
     * A source line break inside a paragraph is not a paragraph break: it is removed between CJK
     * characters and becomes a single space everywhere else.
     */
    private fun collapseInnerLineBreaks(text: String): String {
        if ('\n' !in text && '\r' !in text) return text
        return INNER_LINE_BREAK_REGEX.replace(text) { m ->
            val before = text.getOrNull(m.range.first - 1)
            val after = text.getOrNull(m.range.last + 1)
            if (before != null && after != null && isCjk(before) && isCjk(after)) "" else " "
        }
    }

    private fun isCjk(ch: Char): Boolean {
        val c = ch.code
        return c in 0x3000..0x30FF || c in 0x3400..0x9FFF || c in 0xFF00..0xFFEF
    }
    private val TITLE_TAG_REGEX = Regex("""<(?:h1|h2|h3|title)[^>]*>(.*?)</(?:h1|h2|h3|title)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun index(file: File, fallbackTitle: String = file.nameWithoutExtension): IndexedEpubBook {
        ZipFile(file).use { zip ->
            val containerEntry = zip.getEntry("META-INF/container.xml")
                ?: return IndexedEpubBook(fallbackTitle, CoreText.UNKNOWN_AUTHOR.fallback(), "", null, emptyList())
            val opfPath = parseOpfPath(zip.getInputStream(containerEntry))
                ?: return IndexedEpubBook(fallbackTitle, CoreText.UNKNOWN_AUTHOR.fallback(), "", null, emptyList())
            val opfEntry = zip.getEntry(opfPath)
                ?: return IndexedEpubBook(fallbackTitle, CoreText.UNKNOWN_AUTHOR.fallback(), "", null, emptyList())

            val opfDir = opfPath.substringBeforeLast('/', "")
            val doc = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
            }.newDocumentBuilder().parse(zip.getInputStream(opfEntry))

            val title = firstTagText(doc.documentElement, "dc:title")
                ?: firstTagText(doc.documentElement, "title")
                ?: fallbackTitle
            val author = firstTagText(doc.documentElement, "dc:creator")
                ?: firstTagText(doc.documentElement, "creator")
                ?: CoreText.UNKNOWN_AUTHOR.fallback()
            val synopsis = (firstTagText(doc.documentElement, "dc:description") ?: "").take(180)

            val manifest = HashMap<String, String>()
            var coverPath: String? = null
            val items = doc.getElementsByTagName("item")
            for (i in 0 until items.length) {
                val el = items.item(i) as? Element ?: continue
                val id = el.getAttribute("id")
                val href = el.getAttribute("href")
                val props = el.getAttribute("properties")
                val fullPath = if (opfDir.isEmpty()) href else "$opfDir/$href"
                manifest[id] = fullPath
                if (props.contains("cover-image") || id.contains("cover", ignoreCase = true) && href.endsWith(".jpg", true)) {
                    coverPath = fullPath
                }
            }

            val chapters = ArrayList<EpubChapterRef>()
            val spineRefs = doc.getElementsByTagName("itemref")
            for (i in 0 until spineRefs.length) {
                val el = spineRefs.item(i) as? Element ?: continue
                val idref = el.getAttribute("idref")
                val path = manifest[idref] ?: continue
                val entry = zip.getEntry(path) ?: continue
                val htmlHead = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { r ->
                    val buf = CharArray(2048)
                    val n = r.read(buf)
                    if (n > 0) String(buf, 0, n) else ""
                }
                val chTitle = TITLE_TAG_REGEX.find(htmlHead)?.groupValues?.getOrNull(1)
                    ?.let { decodeEntities(STRIP_TAG_REGEX.replace(it, "")).trim() }
                    ?.takeIf { it.isNotEmpty() && it.length <= 45 }
                val titleLabel = chTitle ?: CoreText.CHAPTER.fallback(chapters.size + 1)
                chapters.add(EpubChapterRef(chapters.size, titleLabel, path, chTitle))
            }

            return IndexedEpubBook(title, author, synopsis, coverPath, chapters)
        }
    }

    fun readChapterParagraphs(file: File, zipEntryPath: String): List<String> {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(zipEntryPath) ?: return emptyList()
            val html = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val bodyStart = html.indexOf("<body", ignoreCase = true).takeIf { it >= 0 } ?: 0
            val body = html.substring(bodyStart)

            val paragraphs = ArrayList<String>()
            for (m in TAG_BLOCK_REGEX.findAll(body)) {
                val clean = decodeEntities(STRIP_TAG_REGEX.replace(m.groupValues[1], ""))
                    .replace('\u00A0', ' ')
                    .let(::collapseInnerLineBreaks)
                    .trim()
                    .trimStart('\u3000')
                    .trim()
                if (clean.isNotEmpty()) paragraphs.add(clean)
            }
            if (paragraphs.isEmpty()) {
                val fallback = decodeEntities(STRIP_TAG_REGEX.replace(body, ""))
                fallback.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { paragraphs.add(it) }
            }
            return paragraphs
        }
    }

    private fun parseOpfPath(stream: java.io.InputStream): String? {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stream)
        val nodes = doc.getElementsByTagName("rootfile")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val path = el.getAttribute("full-path")
            if (path.isNotBlank()) return path
        }
        return null
    }

    private fun firstTagText(root: Element, tagName: String): String? {
        val list = root.getElementsByTagName(tagName)
        if (list.length == 0) return null
        return list.item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
    }

    // 英文 EPUB 大量使用数字实体与排版实体（&#8217; &mdash; &hellip;），此前会原样留在正文中。
    // English EPUBs lean heavily on numeric and typographic entities, which used to be left in the text.
    private val NAMED_ENTITIES = mapOf(
        "nbsp" to " ", "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "ldquo" to "“", "rdquo" to "”", "lsquo" to "‘", "rsquo" to "’", "sbquo" to "‚", "bdquo" to "„",
        "mdash" to "—", "ndash" to "–", "hellip" to "…", "shy" to "", "ensp" to " ", "emsp" to " ",
        "thinsp" to " ", "zwnj" to "", "zwj" to "", "copy" to "©", "reg" to "®", "trade" to "™",
        "deg" to "°", "frac12" to "½", "frac14" to "¼", "frac34" to "¾", "times" to "×", "pound" to "£",
        "euro" to "€", "cent" to "¢", "sect" to "§", "para" to "¶", "middot" to "·", "bull" to "•",
        "laquo" to "«", "raquo" to "»", "prime" to "′", "Prime" to "″", "dagger" to "†",
        "eacute" to "é", "egrave" to "è", "ecirc" to "ê", "euml" to "ë", "aacute" to "á",
        "agrave" to "à", "acirc" to "â", "auml" to "ä", "aring" to "å", "aelig" to "æ",
        "ccedil" to "ç", "iacute" to "í", "igrave" to "ì", "icirc" to "î", "iuml" to "ï",
        "ntilde" to "ñ", "oacute" to "ó", "ograve" to "ò", "ocirc" to "ô", "ouml" to "ö",
        "oslash" to "ø", "oelig" to "œ", "szlig" to "ß", "uacute" to "ú", "ugrave" to "ù",
        "ucirc" to "û", "uuml" to "ü", "Eacute" to "É", "Egrave" to "È", "Aacute" to "Á",
        "Agrave" to "À", "Ccedil" to "Ç", "Ntilde" to "Ñ", "Ouml" to "Ö", "Uuml" to "Ü", "Auml" to "Ä",
        "AElig" to "Æ", "OElig" to "Œ"
    )
    private val ENTITY_REGEX = Regex("""&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[A-Za-z][A-Za-z0-9]{1,10});""")

    private fun decodeEntities(s: String): String {
        if ('&' !in s) return s
        return ENTITY_REGEX.replace(s) { m ->
            val body = m.groupValues[1]
            if (body[0] == '#') {
                val code = if (body[1] == 'x' || body[1] == 'X') body.substring(2).toIntOrNull(16) else body.substring(1).toIntOrNull()
                if (code != null && code in 1..0x10FFFF && code !in 0xD800..0xDFFF) String(Character.toChars(code)) else m.value
            } else {
                NAMED_ENTITIES[body] ?: m.value
            }
        }
    }
}
