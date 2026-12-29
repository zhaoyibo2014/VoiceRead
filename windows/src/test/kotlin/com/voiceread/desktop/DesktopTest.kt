package com.voiceread.desktop

import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.sound.sampled.AudioSystem
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun readChineseTxtAndRestorePosition() {
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16, Charset.forName("GB18030"))) {
            val file = temp.newFile(charset.name() + ".txt")
            file.writeText("序章\n春天到了。\n第二章 回家\n她轻声说：“我们回家吧！”", charset)
            val book = Book.open(file)
            assertEquals(listOf("序章", "第二章 回家"), book.chapters)
            assertEquals(listOf(false, true), book.script(1).map { it.isDialogue })
            val library = Library(temp.root)
            val id = library.remember(file)
            library.put("position." + id to "1,1")
            val restored = Library(temp.root)
            assertEquals("1,1", restored.get("position." + id))
            assertTrue(file.canonicalFile in restored.books())
        }
    }

    @Test fun preparedCastSurvivesReopeningButNotReplacingTheBook() {
        val source = temp.newFile("城南.txt")
        source.writeText("第一章 早晨\n陆川说：“早上好。”\n“你好。”沈若兰答道。")
        val progress = mutableListOf<Int>()
        Book.open(source, temp.root).analyze(null, null, {}) { progress.add(it) }
        assertEquals(listOf(0, 1), progress)
        val spoken = Book.open(source, temp.root).script(0).filter { it.isDialogue }
        assertEquals(listOf("陆川", "沈若兰"), spoken.map { it.characterName })
        source.writeText("夜幕降临。")
        assertEquals("夜幕降临。", Book.open(source, temp.root).script(0).single().text)
    }

    @Test fun readEpubInSpineOrder() {
        val file = temp.newFile("小说.epub")
        val entries = mapOf(
            "META-INF/container.xml" to "<container><rootfile full-path='OEBPS/book.opf'/></container>",
            "OEBPS/book.opf" to "<package><title>雨天</title><manifest><item id='a' href='a.xhtml'/><item id='b' href='b.xhtml'/></manifest><spine><itemref idref='b'/><itemref idref='a'/></spine></package>",
            "OEBPS/a.xhtml" to "<html><title>第二章</title><body><p>天晴了。</p></body></html>",
            "OEBPS/b.xhtml" to "<html><title>第一章</title><body><p>下雨了。</p></body></html>")
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        val book = Book.open(file)
        assertEquals("雨天", book.title)
        assertEquals(listOf("第一章", "第二章"), book.chapters)
        assertEquals("下雨了。", book.script(0).single().text)
    }

    @Test fun synthesizeBothCustomVoicesFromPrivatePackWhenAvailable() {
        val pack = System.getenv("VOICEREAD_TEST_MODEL_ZIP")
        assumeTrue(pack != null)
        Voices(temp.root).use { voices ->
            val root = voices.importPack(File(pack!!))
            val files = (0..1).map { sid ->
                voices.wav("今天我们一起读书。", sid, root.path).also { wav ->
                    AudioSystem.getAudioInputStream(wav).use { stream ->
                        assertEquals(44100f, stream.format.sampleRate, 0f)
                        assertTrue(stream.frameLength > 11025)
                        val data = stream.readAllBytes()
                        assertTrue(data.count { it.toInt() != 0 } > 1000)
                    }
                    assertEquals(wav, voices.wav("今天我们一起读书。", sid, root.path))
                }
            }
            assertNotEquals(files[0], files[1])
            assertFalse(files[0].readBytes().contentEquals(files[1].readBytes()))
        }
    }
}
