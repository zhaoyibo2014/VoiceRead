package com.voiceread.desktop

import com.voiceread.desktop.Ui.*
import com.voiceread.cast.DirectorModel
import com.voiceread.cast.ScriptLine
import java.net.URI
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

internal fun speakerLabel(line: ScriptLine): String = when {
    !line.isDialogue -> NARRATOR()
    line.characterId.startsWith("char_") -> line.characterName
    else -> DIALOGUE()
}

internal fun filePicker(title: Ui, description: String, vararg extensions: String) = JFileChooser().apply {
    dialogTitle = title().removeSuffix("…")
    approveButtonText = OPEN_FILE()
    fileFilter = FileNameExtensionFilter(description, *extensions)
}

internal class Reader(private val library: Library) : JFrame(APP_NAME()) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "reader-audio").apply { isDaemon = true } }
    private val revision = AtomicLong()
    private val voices = Voices(library.home)
    private var book: Book? = null
    private var bookKey = ""
    private var updating = false
    private var busy = false
    private var analyzing = false
    private var chapter = 0
    private var script = emptyList<ScriptLine>()
    private val shelf = DefaultListModel<File>()
    private val books = JList(shelf)
    private val chapters = JComboBox<String>()
    private val lines = JList<String>()
    private val titleLabel = JLabel(SELECT_BOOK())
    private val status = JTextArea(DROP_BOOK(), 2, 1).apply {
        font = UIManager.getFont("Label.font")
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
    }
    private val voiceLabel = JLabel()
    private val options = mutableMapOf<VoiceMode, JRadioButtonMenuItem>()
    private var playing = false
    private val play = JButton(PLAY())
    private val cache = JButton(CACHE_CHAPTER())
    private val pause = JButton(PAUSE())

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        val icon = javaClass.getResource("/ic_launcher.png")
        if (icon != null) iconImage = ImageIcon(icon).image
        val sidebar = JPanel(BorderLayout(0, 12)).apply { border = pad(18, 12) }
        val heading = JLabel(TAB_LIBRARY()).apply { font = font.deriveFont(Font.BOLD, 17f) }
        sidebar.add(heading, BorderLayout.NORTH)
        books.selectionMode = ListSelectionModel.SINGLE_SELECTION
        books.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int,
                selected: Boolean, focus: Boolean): Component =
                super.getListCellRendererComponent(list, (value as? File)?.nameWithoutExtension, index, selected, focus)
                    .apply { (this as JLabel).border = pad(9, 8) }
        }
        sidebar.add(JScrollPane(books), BorderLayout.CENTER)
        val openButton = JButton(OPEN_BOOK()).apply { addActionListener { chooseBook() } }
        sidebar.add(openButton, BorderLayout.SOUTH)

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
            add(controls, BorderLayout.CENTER)
            add(voiceLabel, BorderLayout.LINE_END)
            add(status, BorderLayout.SOUTH)
            border = pad(8, 0)
        }
        val content = JPanel(BorderLayout()).apply {
            border = pad(0, 16)
            add(header, BorderLayout.NORTH)
            add(JScrollPane(lines), BorderLayout.CENTER)
            add(bottom, BorderLayout.SOUTH)
        }
        val sidebarWidth = maxOf(205, openButton.preferredSize.width + 24)
        val voiceWidth = VoiceMode.entries.maxOf { JLabel(modeLabel(it)).preferredSize.width }
        val controlsWidth = controls.preferredSize.width + voiceWidth + 44
        minimumSize = Dimension(maxOf(740, sidebarWidth + controlsWidth + 36), 480)
        size = Dimension(maxOf(1000, minimumSize.width), 680)
        setLocationRelativeTo(null)
        content.minimumSize = Dimension(controlsWidth, 0)
        sidebar.minimumSize = Dimension(sidebarWidth, 0)
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sidebar, content).apply { dividerLocation = sidebarWidth })
        jMenuBar = JMenuBar().apply {
            add(JMenu(FILE_MENU()).apply {
                add(JMenuItem(OPEN_BOOK()).apply {
                    accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK)
                    addActionListener { chooseBook() }
                })
            })
            add(JMenu(TAB_VOICES()).apply {
                val group = ButtonGroup()
                for (mode in VoiceMode.entries) {
                    if (mode == VoiceMode.WINDOWS) addSeparator()
                    val item = JRadioButtonMenuItem(modeLabel(mode))
                    item.addActionListener { switchVoice(mode) }
                    group.add(item)
                    options[mode] = item
                    add(item)
                }
                addSeparator()
                add(JMenuItem(IMPORT_PACK()).apply { addActionListener { choosePack() } })
            })
            add(JMenu(PACK_DIRECTOR()).apply {
                add(JMenuItem(DIRECTOR_START_RULES()).apply { addActionListener { analyze(null) } })
                addSeparator()
                for (model in listOf(DirectorModel.DETAILED, DirectorModel.STANDARD, DirectorModel.LIGHT)) {
                    val label = when (model) {
                        DirectorModel.DETAILED -> DIRECTOR_DETAILED()
                        DirectorModel.STANDARD -> DIRECTOR_STANDARD()
                        DirectorModel.LIGHT -> DIRECTOR_LIGHT()
                    }
                    add(JMenuItem("$label · ${model.displaySize}…").apply {
                        addActionListener { analyze(model) }
                    })
                }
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
                task(READING_CHAPTER()) { ticket ->
                    val selected = checkNotNull(book)
                    val next = selected.script(index)
                    ui(ticket) { display(index, next, 0); status.text = CHAPTER_SELECTED() }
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
        pause.addActionListener {
            status.text = if (analyzing) ANALYSIS_PAUSED() else READING_PAUSED()
            stop()
        }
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

    private fun chooseDirector(model: DirectorModel): File? {
        val saved = File(library.get(model.id)).takeIf { it.isFile }
        val options = listOfNotNull(saved?.let { USE_PREVIOUS }, SELECT_FILE, DOWNLOAD_LINK, CANCEL)
        val labels = options.map { it() }.toTypedArray()
        val selected = JOptionPane.showOptionDialog(this,
            DIRECTOR_HINT() + "\n" + model.fileName + " · " + model.displaySize,
            PACK_DIRECTOR(), JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null,
            labels, labels.first())
        return when (options.getOrNull(selected)) {
            USE_PREVIOUS -> saved
            SELECT_FILE -> {
                val chooser = filePicker(SELECT_FILE, model.fileName, "gguf")
                if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
            }
            DOWNLOAD_LINK -> {
                runCatching { Desktop.getDesktop().browse(URI(model.url)) }
                    .onFailure { JOptionPane.showInputDialog(this, OPEN_BROWSER(), PACK_DIRECTOR(),
                        JOptionPane.PLAIN_MESSAGE, null, null, model.url) }
                null
            }
            else -> null
        }
    }

    private fun analyze(model: DirectorModel?) {
        val current = book ?: return JOptionPane.showMessageDialog(this, OPEN_FIRST(), APP_NAME(), JOptionPane.INFORMATION_MESSAGE)
        val file = if (model != null) chooseDirector(model) ?: return else null
        val index = chapter
        val position = lines.selectedIndex
        task(ANALYZING(), analysis = true) { ticket ->
            voices.close()
            current.analyze(model, file, { check(revision.get() == ticket) }) { done ->
                ui(ticket) { status.text = DIRECTOR_PROGRESS(done, current.chapters.size) }
            }
            val next = current.script(index)
            ui(ticket) {
                if (model != null && file != null) library.put(model.id to file.absolutePath)
                display(index, next, position)
                status.text = SCRIPT_SAVED(current.chapters.size)
            }
        }
    }

    private fun chooseBook() {
        val chooser = filePicker(OPEN_BOOK, BOOK_FILTER(), "txt", "epub")
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) open(chooser.selectedFile)
    }

    private fun choosePack() {
        val chooser = filePicker(IMPORT_PACK, MODEL_FILTER(), "zip")
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val zip = chooser.selectedFile
        task(CHECKING_PACK()) { ticket ->
            val model = voices.importPack(zip)
            ui(ticket) {
                library.put("model" to model.absolutePath, "voiceMode" to VoiceMode.DUAL.name)
                updateVoice()
                status.text = MODEL_READY()
            }
        }
    }

    private fun modeLabel(mode: VoiceMode): String = when (mode) {
        VoiceMode.CAST -> MILI_DEFAULT()
        VoiceMode.DUAL, VoiceMode.WINDOWS -> mode.label()
        else -> ENGINE_MILI() + " · " + mode.label()
    }

    private fun switchVoice(mode: VoiceMode) {
        if (mode == library.voiceMode()) return
        val resume = playing
        stop()
        library.put("voiceMode" to mode.name)
        worker.execute { voices.close() }
        updateVoice()
        status.text = if (mode == VoiceMode.CAST) MILI_HINT() else modeLabel(mode)
        if (resume) listen(false)
    }

    private fun updateVoice() {
        val mode = library.voiceMode()
        options.getValue(mode).isSelected = true
        options.getValue(VoiceMode.DUAL).isEnabled = library.get("model").isNotBlank()
        voiceLabel.text = modeLabel(mode)
        voiceLabel.toolTipText = if (mode == VoiceMode.CAST) MILI_HINT() else null
    }

    internal fun open(input: File) {
        task(OPENING(input.name)) { ticket ->
            val file = input.canonicalFile
            val next = try {
                Book.open(file, library.home)
            } catch (e: ReaderError) {
                throw e
            } catch (e: Exception) {
                throw ReaderError(BOOK_UNREADABLE, e)
            }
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
                status.text = if (nextLines.isEmpty()) EMPTY_CHAPTER() else BOOK_OPENED(next.chapters.size)
            }
        }
    }

    private fun display(index: Int, next: List<ScriptLine>, position: Int) {
        updating = true
        chapter = index
        script = next
        chapters.selectedIndex = index
        lines.setListData(next.map { speakerLabel(it) + "　" + it.text }.toTypedArray())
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
        val mode = library.voiceMode()
        val model = library.get("model")
        task(if (cacheOnly) CACHE_START() else SPEECH_START(), reading = !cacheOnly) { ticket ->
            val lastChapter = if (cacheOnly) firstChapter else current.chapters.lastIndex
            for (c in firstChapter..lastChapter) {
                if (ticket != revision.get()) return@task
                val chapterLines = if (c == firstChapter) firstScript else current.script(c)
                if (c != firstChapter) ui(ticket) { display(c, chapterLines, 0) }
                val start = if (c == firstChapter) firstLine else 0
                for (i in start until chapterLines.size) {
                    if (ticket != revision.get()) return@task
                    val line = chapterLines[i]
                    val voice = current.voice(line, mode)
                    ui(ticket) {
                        if (!cacheOnly) selectLine(i)
                        status.text = if (cacheOnly) CACHE_PROGRESS(i + 1, chapterLines.size)
                            else READ_PROGRESS(i + 1, chapterLines.size) + if (voice.usesMili(line.text)) " · " + voice.label() else ""
                    }
                    val rank = line.characterId.substringAfter("char_", "").substringBefore('_').toIntOrNull()
                    val slot = if (!line.isDialogue) 0 else rank ?: 1
                    val wav = voices.wav(line.text, if (voice == VoiceMode.DUAL) slot % 2 else slot, model, voice)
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
            ui(ticket) { status.text = if (cacheOnly) CACHED() else READ_FINISHED() }
        }
    }

    private fun stop() {
        revision.incrementAndGet()
        busy = false
        playing = false
        analyzing = false
        updateButtons()
    }

    private fun updateButtons() {
        play.isEnabled = script.isNotEmpty() && !busy
        cache.isEnabled = script.isNotEmpty() && !busy
        pause.isEnabled = busy
    }

    private fun task(message: String, analysis: Boolean = false, reading: Boolean = false, action: (Long) -> Unit) {
        val ticket = revision.incrementAndGet()
        busy = true
        analyzing = analysis
        playing = reading
        status.text = message
        updateButtons()
        worker.execute {
            try {
                if (revision.get() == ticket) action(ticket)
            } catch (error: Exception) {
                val description = when (error) {
                    is ReaderError -> error.message
                    is javax.sound.sampled.LineUnavailableException, is javax.sound.sampled.UnsupportedAudioFileException -> AUDIO_UNAVAILABLE()
                    is java.io.IOException -> FILE_ERROR()
                    else -> if (analysis) DIRECTOR_FAILED() else FAILED()
                }
                ui(ticket) { status.text = description }
            } finally {
                ui(ticket) { busy = false; playing = false; analyzing = false; updateButtons() }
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
    val language = Language.match(WindowsLanguage.preferences())
    SwingUtilities.invokeAndWait {
        DesktopLocale.install(language)
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
    }
    WindowsLanguage.syncApplicationName()
    if (args.firstOrNull() == "--verify-install") {
        verifyInstallation(File(args[1]))
        return
    }
    val home = File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "VoiceRead")
    SwingUtilities.invokeLater {
        Reader(Library(home)).apply {
            isVisible = true
            args.firstOrNull()?.let { open(File(it)) }
        }
    }
}
