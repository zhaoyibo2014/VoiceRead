package com.voiceread.desktop

import com.voiceread.cast.ScriptLine
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.event.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.sound.sampled.AudioSystem
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.filechooser.FileNameExtensionFilter

private val ink = Color(38, 48, 45)
private val teal = Color(11, 97, 81)
private val paper = Color(255, 253, 248)
private fun pad(v: Int, h: Int) = EmptyBorder(v, h, v, h)

internal class Reader(private val library: Library) : JFrame("声阅 · VoiceRead") {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "reader-audio").apply { isDaemon = true } }
    private val revision = AtomicLong()
    private val voices = Voices(library.home)
    private var book: Book? = null
    private var bookKey = ""
    private var updating = false
    private var busy = false
    private var chapter = 0
    private var script = emptyList<ScriptLine>()
    private val shelf = DefaultListModel<File>()
    private val books = JList(shelf)
    private val chapters = JComboBox<String>()
    private val lines = JList<String>()
    private val titleLabel = JLabel("选择一本书")
    private val status = JLabel("打开或拖入 TXT、EPUB 文件")
    private val voiceLabel = JLabel()
    private val play = JButton("朗读")
    private val cache = JButton("缓存本章")
    private val pause = JButton("暂停")

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        minimumSize = Dimension(740, 480)
        size = Dimension(1000, 680)
        setLocationRelativeTo(null)
        val icon = javaClass.getResource("/ic_launcher.png")
        if (icon != null) iconImage = ImageIcon(icon).image
        val sidebar = JPanel(BorderLayout(0, 12)).apply { border = pad(18, 12) }
        val heading = JLabel("我的书架").apply { font = font.deriveFont(Font.BOLD, 17f) }
        sidebar.add(heading, BorderLayout.NORTH)
        books.selectionMode = ListSelectionModel.SINGLE_SELECTION
        books.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int,
                selected: Boolean, focus: Boolean): Component =
                super.getListCellRendererComponent(list, (value as? File)?.nameWithoutExtension, index, selected, focus)
                    .apply { (this as JLabel).border = pad(9, 8) }
        }
        sidebar.add(JScrollPane(books), BorderLayout.CENTER)
        sidebar.add(JButton("打开电子书…").apply { addActionListener { chooseBook() } }, BorderLayout.SOUTH)

        val header = JPanel(BorderLayout(0, 9)).apply { border = pad(15, 0) }
        titleLabel.font = titleLabel.font.deriveFont(Font.BOLD, 23f)
        titleLabel.foreground = ink
        header.add(titleLabel, BorderLayout.NORTH)
        header.add(chapters, BorderLayout.SOUTH)
        lines.background = paper
        lines.foreground = ink
        lines.selectionMode = ListSelectionModel.SINGLE_SELECTION
        lines.cellRenderer = object : ListCellRenderer<String> {
            private val cell = JTextArea().apply {
                lineWrap = true
                wrapStyleWord = true
                isEditable = false
                border = pad(8, 13)
                font = UIManager.getFont("Label.font").deriveFont(17f)
            }
            override fun getListCellRendererComponent(list: JList<out String>, value: String, index: Int,
                selected: Boolean, focus: Boolean): Component = cell.apply {
                text = value
                setSize((list.width - 12).coerceAtLeast(360), Short.MAX_VALUE.toInt())
                background = if (selected) Color(219, 239, 230) else paper
                foreground = if (selected) teal else ink
            }
        }
        lines.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                lines.fixedCellWidth = lines.width.coerceAtLeast(1)
            }
        })
        val controls = JPanel(FlowLayout(FlowLayout.LEADING, 6, 4))
        listOf(play, pause, cache).forEach { controls.add(it) }
        val bottom = JPanel(BorderLayout()).apply {
            add(controls, BorderLayout.WEST)
            add(voiceLabel, BorderLayout.EAST)
            add(status, BorderLayout.SOUTH)
            border = pad(8, 0)
        }
        val content = JPanel(BorderLayout()).apply {
            border = pad(0, 16)
            add(header, BorderLayout.NORTH)
            add(JScrollPane(lines), BorderLayout.CENTER)
            add(bottom, BorderLayout.SOUTH)
        }
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sidebar, content).apply { dividerLocation = 205 })
        jMenuBar = JMenuBar().apply {
            add(JMenu("文件").apply {
                add(JMenuItem("打开电子书…").apply {
                    accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK)
                    addActionListener { chooseBook() }
                })
            })
            add(JMenu("朗读音色").apply {
                add(JMenuItem("导入本地双声线模型包…").apply { addActionListener { choosePack() } })
                add(JMenuItem("使用 Windows 系统语音").apply { addActionListener {
                    stop()
                    library.put("model" to "")
                    updateVoice()
                } })
            })
        }
        rootPane.transferHandler = object : TransferHandler() {
            override fun canImport(support: TransferSupport) = support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
            override fun importData(support: TransferSupport): Boolean {
                if (!canImport(support)) return false
                val files = support.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>
                val file = files.filterIsInstance<File>().firstOrNull() ?: return false
                open(file)
                return true
            }
        }
        books.transferHandler = rootPane.transferHandler
        lines.transferHandler = rootPane.transferHandler
        books.addListSelectionListener {
            if (!it.valueIsAdjusting && !updating) books.selectedValue?.let { f -> open(f) }
        }
        chapters.addActionListener {
            if (!updating && chapters.selectedIndex >= 0) {
                stop()
                val index = chapters.selectedIndex
                task("正在读取章节…") { ticket ->
                    val selected = checkNotNull(book)
                    val next = selected.script(index)
                    ui(ticket) { display(index, next, 0); status.text = "已定位到所选章节" }
                }
            }
        }
        lines.addListSelectionListener {
            if (!updating && !it.valueIsAdjusting && lines.selectedIndex >= 0) {
                stop()
                savePosition()
            }
        }
        play.addActionListener { listen(false) }
        pause.addActionListener { stop(); status.text = "已暂停，可从当前句继续" }
        cache.addActionListener { listen(true) }
        addWindowListener(object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent?) {
                stop()
                worker.execute { voices.close() }
                worker.shutdown()
            }
        })
        library.books().forEach { shelf.addElement(it) }
        updateVoice()
        updateButtons()
        val recent = File(library.get("recent"))
        if (recent.isFile) open(recent)
    }

    private fun chooseBook() {
        val chooser = JFileChooser().apply { fileFilter = FileNameExtensionFilter("电子书 (*.txt, *.epub)", "txt", "epub") }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) open(chooser.selectedFile)
    }

    private fun choosePack() {
        val chooser = JFileChooser().apply { fileFilter = FileNameExtensionFilter("双声线模型 (*.zip)", "zip") }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val zip = chooser.selectedFile
        task("正在校验并载入模型…") { ticket ->
            val model = voices.importPack(zip)
            ui(ticket) {
                library.put("model" to model.absolutePath)
                updateVoice()
                status.text = "模型已就绪，旁白与对白将分别使用两种音色"
            }
        }
    }

    private fun updateVoice() {
        voiceLabel.text = if (library.get("model").isBlank()) "Windows 系统语音" else "本地双声线"
    }

    internal fun open(input: File) {
        val file = input.canonicalFile
        task("正在打开 " + file.name + "…") { ticket ->
            val next = Book.open(file)
            val key = digest(file.path.toByteArray())
            val pos = library.get("position." + key).split(",")
            val index = (pos.firstOrNull()?.toIntOrNull() ?: 0).coerceIn(next.chapters.indices)
            val nextLines = next.script(index)
            ui(ticket) {
                bookKey = library.remember(file)
                book = next
                titleLabel.text = next.title
                updating = true
                if (!shelf.contains(file)) shelf.addElement(file)
                books.setSelectedValue(file, true)
                chapters.model = DefaultComboBoxModel(next.chapters.toTypedArray())
                updating = false
                display(index, nextLines, pos.getOrNull(1)?.toIntOrNull() ?: 0)
                status.text = if (nextLines.isEmpty()) "本章没有可朗读的正文" else "已打开 · 共 " + next.chapters.size + " 章"
            }
        }
    }

    private fun display(index: Int, next: List<ScriptLine>, position: Int) {
        updating = true
        chapter = index
        script = next
        chapters.selectedIndex = index
        lines.setListData(next.map { (if (it.isDialogue) "对白　" else "旁白　") + it.text }.toTypedArray())
        if (next.isNotEmpty()) selectLine(position.coerceIn(next.indices))
        updating = false
        savePosition()
        updateButtons()
    }

    private fun selectLine(index: Int) {
        val wasUpdating = updating
        updating = true
        lines.selectedIndex = index
        lines.ensureIndexIsVisible(index)
        updating = wasUpdating
        savePosition()
    }

    internal fun hasPosition(c: Int, sentence: Int) = book != null && chapter == c && lines.selectedIndex == sentence

    private fun savePosition() {
        if (bookKey.isNotEmpty() && lines.selectedIndex >= 0) {
            library.put("position." + bookKey to (chapter.toString() + "," + lines.selectedIndex))
        }
    }

    private fun listen(cacheOnly: Boolean) {
        val current = book ?: return
        val firstChapter = chapter
        val firstLine = if (cacheOnly) 0 else lines.selectedIndex.coerceAtLeast(0)
        val firstScript = script
        val model = library.get("model")
        task(if (cacheOnly) "正在缓存本章…" else "正在准备语音…") { ticket ->
            val lastChapter = if (cacheOnly) firstChapter else current.chapters.lastIndex
            for (c in firstChapter..lastChapter) {
                if (ticket != revision.get()) return@task
                val chapterLines = if (c == firstChapter) firstScript else current.script(c)
                if (c != firstChapter) ui(ticket) { display(c, chapterLines, 0) }
                val start = if (c == firstChapter) firstLine else 0
                for (i in start until chapterLines.size) {
                    if (ticket != revision.get()) return@task
                    val line = chapterLines[i]
                    ui(ticket) {
                        if (!cacheOnly) selectLine(i)
                        status.text = (if (cacheOnly) "正在缓存 " else "正在朗读 ") + (i + 1) + " / " + chapterLines.size
                    }
                    val wav = voices.wav(line.text, if (line.isDialogue) 1 else 0, model)
                    if (!cacheOnly && ticket == revision.get()) {
                        AudioSystem.getAudioInputStream(wav).use { audio ->
                            AudioSystem.getClip().use { clip ->
                                clip.open(audio)
                                clip.start()
                                while (ticket == revision.get() && clip.framePosition < clip.frameLength) Thread.sleep(25)
                                clip.stop()
                            }
                        }
                    }
                }
            }
            ui(ticket) { status.text = if (cacheOnly) "本章已缓存" else "全书朗读完毕" }
        }
    }

    private fun stop() {
        revision.incrementAndGet()
        busy = false
        updateButtons()
    }

    private fun updateButtons() {
        play.isEnabled = script.isNotEmpty() && !busy
        cache.isEnabled = script.isNotEmpty() && !busy
        pause.isEnabled = busy
    }

    private fun task(message: String, action: (Long) -> Unit) {
        val ticket = revision.incrementAndGet()
        busy = true
        status.text = message
        updateButtons()
        worker.execute {
            try {
                if (revision.get() == ticket) action(ticket)
            } catch (error: Exception) {
                ui(ticket) { status.text = "操作失败：" + (error.message ?: error.javaClass.simpleName) }
            } finally {
                ui(ticket) { busy = false; updateButtons() }
            }
        }
    }
    private fun ui(ticket: Long, action: () -> Unit) = SwingUtilities.invokeLater {
        if (ticket == revision.get()) action()
    }
}

fun main(args: Array<String>) {
    System.setProperty("javax.xml.accessExternalDTD", "")
    System.setProperty("javax.xml.accessExternalSchema", "")
    if (args.firstOrNull() == "--verify-install") {
        verifyInstallation(File(args[1]))
        return
    }
    val home = File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "VoiceRead")
    SwingUtilities.invokeLater {
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
        Reader(Library(home)).apply {
            isVisible = true
            args.firstOrNull()?.let { open(File(it)) }
        }
    }
}
