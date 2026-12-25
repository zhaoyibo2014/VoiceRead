package com.voiceread.book

import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

data class EpubChapterRef(
    val index: Int,
    val title: String,
    val zipEntryPath: String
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
    private val TITLE_TAG_REGEX = Regex("""<(?:h1|h2|h3|title)[^>]*>(.*?)</(?:h1|h2|h3|title)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun index(file: File, fallbackTitle: String = file.nameWithoutExtension): IndexedEpubBook {
        ZipFile(file).use { zip ->
            val containerEntry = zip.getEntry("META-INF/container.xml")
                ?: return IndexedEpubBook(fallbackTitle, tr("未知作者", "Unknown author"), "", null, emptyList())
            val opfPath = parseOpfPath(zip.getInputStream(containerEntry))
                ?: return IndexedEpubBook(fallbackTitle, tr("未知作者", "Unknown author"), "", null, emptyList())
            val opfEntry = zip.getEntry(opfPath)
                ?: return IndexedEpubBook(fallbackTitle, tr("未知作者", "Unknown author"), "", null, emptyList())

            val opfDir = opfPath.substringBeforeLast('/', "")
            val doc = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
            }.newDocumentBuilder().parse(zip.getInputStream(opfEntry))

            val title = firstTagText(doc.documentElement, "dc:title")
                ?: firstTagText(doc.documentElement, "title")
                ?: fallbackTitle
            val author = firstTagText(doc.documentElement, "dc:creator")
                ?: firstTagText(doc.documentElement, "creator")
                ?: tr("未知作者", "Unknown author")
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
                    ?: tr("第 ${chapters.size + 1} 章", "Chapter ${chapters.size + 1}")
                chapters.add(EpubChapterRef(chapters.size, chTitle, path))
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

    private fun decodeEntities(s: String): String = s
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&ldquo;", "“")
        .replace("&rdquo;", "”")
}
