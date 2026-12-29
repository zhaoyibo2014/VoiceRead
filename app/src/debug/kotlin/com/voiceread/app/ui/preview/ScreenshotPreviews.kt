package com.voiceread.app.ui.preview

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.voiceread.app.R
import com.voiceread.app.data.BookChapterEntity
import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.BookEntity
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.app.service.ModelPackCategory
import com.voiceread.app.service.ModelPackUiState
import com.voiceread.app.service.PlaybackHint
import com.voiceread.app.service.PlaybackUiState
import com.voiceread.app.service.RecorderUiState
import com.voiceread.app.ui.screens.BookshelfScreen
import com.voiceread.app.ui.screens.ModelHubScreen
import com.voiceread.app.ui.screens.ModelGroup
import com.voiceread.app.ui.screens.ReaderScreen
import com.voiceread.app.ui.screens.VoiceStudioScreen
import com.voiceread.app.ui.theme.ReaderThemeMode
import com.voiceread.app.ui.theme.VoiceReadTheme
import com.voiceread.cast.ScriptLine

private val sampleBooks = listOf(
    BookEntity(
        id = "demo_xyj",
        title = "西游记",
        author = "吴承恩",
        synopsis = "东胜神洲傲来国海中有花果山，山顶一块仙石感日精月华，内育仙胞，一日迸裂产一石卵，化作石猴……",
        filePath = "",
        encodingName = "UTF-8",
        format = "EPUB",
        coverSeed = 3,
        totalChapters = 100,
        castTopX = 5,
        lastChapterIndex = 0
    ),
    BookEntity(
        id = "demo_sgyy",
        title = "三国演义",
        author = "罗贯中",
        synopsis = "滚滚长江东逝水，浪花淘尽英雄。是非成败转头空，青山依旧在，几度夕阳红……",
        filePath = "",
        encodingName = "UTF-8",
        format = "EPUB",
        coverSeed = 0,
        totalChapters = 120,
        castTopX = 8,
        lastChapterIndex = 4
    ),
    BookEntity(
        id = "demo_hlm",
        title = "红楼梦",
        author = "曹雪芹",
        synopsis = "满纸荒唐言，一把辛酸泪。都云作者痴，谁解其中味？姑苏城阊门十里街仁清巷有葫芦庙……",
        filePath = "",
        encodingName = "UTF-8",
        format = "TXT",
        coverSeed = 2,
        totalChapters = 120,
        castTopX = 6,
        lastChapterIndex = 2
    )
)

private val sampleChapters = listOf(
    BookChapterEntity("demo_xyj", 0, "第一回 灵根育孕源流出 心性修持大道生", 0L, 4000L),
    BookChapterEntity("demo_xyj", 1, "第二回 悟彻菩提真妙理 断魔归本合元神", 4000L, 8000L)
)

private val sampleCharacters = listOf(
    BookCharacterEntity("demo_xyj", "narrator", 0, "旁白", "全书叙述", "NEUTRAL", 820, 100, "", "v1", 0xFF0A6655),
    BookCharacterEntity("demo_xyj", "c_wukong", 1, "石猴", "花果山美猴王", "MALE", 540, 99, "", "v2", 0xFFD97706),
    BookCharacterEntity("demo_xyj", "c_monkeys", 2, "众猴", "水帘洞群猴", "MALE", 96, 12, "", "v3", 0xFF0369A1),
    BookCharacterEntity("demo_xyj", "c_tongbei", 3, "通背猿猴", "老猴长者", "MALE", 28, 4, "", "v1", 0xFF7C3AED)
)

private val sampleScriptLines = listOf(
    ScriptLine(0, 0, "海外有一国土，名曰傲来国。国近大海，海中有一座名山，唤为花果山。", false, "narrator", "旁白", "chinese"),
    ScriptLine(1, 1, "那座山正当顶上，有一块仙石。内育仙胞，一日迸裂，产一石卵，似圆球样大，因见风，化作一个石猴。", false, "narrator", "旁白", "chinese"),
    ScriptLine(2, 2, "众猴拍手称扬道：", false, "narrator", "旁白", "chinese"),
    ScriptLine(3, 2, "好水！好水！原来此处远通山脚之下，直接大海之波。哪一个有本事的，钻进去寻个源头出来，不伤身体者，我等即拜他为王！", true, "c_monkeys", "众猴", "chinese"),
    ScriptLine(4, 3, "连呼了三声，忽见丛杂中跳出一个石猴，应声高叫道：", false, "narrator", "旁白", "chinese"),
    ScriptLine(5, 3, "我进去！我进去！", true, "c_wukong", "石猴", "chinese"),
    ScriptLine(6, 4, "你看他瞑目蹲身，将身一纵，径跳入瀑布泉中，忽睁睛抬头观看，那里边却无水无波，明明朗朗的一架桥梁。", false, "narrator", "旁白", "chinese"),
    ScriptLine(7, 5, "大造化！大造化！真个是我们安身之处，里面且是宽阔，容得千百口老小，我们都进去住也！", true, "c_wukong", "石猴", "chinese")
)

private val sampleVoices = listOf(
    VoiceProfileEntity(
        id = "v1",
        customName = "沉稳故事旁白",
        gender = "MALE",
        f0MedianHz = 128f,
        sourceType = "INTERNAL",
        dirPath = "",
        cleanWavPath = "",
        rawWavPath = "",
        refText = "今天天气真不错，我们一起听一段精彩的故事。",
        durationSec = 10.2f
    ),
    VoiceProfileEntity(
        id = "v2",
        customName = "灵动少年主角",
        gender = "MALE",
        f0MedianHz = 165f,
        sourceType = "MIC",
        dirPath = "",
        cleanWavPath = "",
        rawWavPath = "",
        refText = "大造化，真个是我们安身之处！",
        durationSec = 8.6f
    ),
    VoiceProfileEntity(
        id = "v3",
        customName = "清亮温婉女声",
        gender = "FEMALE",
        f0MedianHz = 226f,
        sourceType = "IMPORT",
        dirPath = "",
        cleanWavPath = "",
        rawWavPath = "",
        refText = "",
        durationSec = 12.0f
    )
)

private val samplePacks = listOf(
    ModelPackUiState(
        id = ModelDownloadManager.PACK_TTS_CUSTOM_VITS,
        titleRes = R.string.pack_custom,
        subtitleRes = R.string.pack_custom_details,
        category = ModelPackCategory.TTS_CORE,
        sizeLabel = "~183 MB",
        isRequired = false,
        isDownloaded = true,
        isLocalImportOnly = true,
        files = emptyList()
    ),
    ModelPackUiState(
        id = ModelDownloadManager.PACK_TTS_17B_HQ,
        titleRes = R.string.pack_flagship,
        subtitleRes = R.string.pack_flagship_details,
        category = ModelPackCategory.TTS_CORE,
        sizeLabel = "~1.51 GB",
        isRequired = false,
        isDownloaded = true,
        files = emptyList()
    )
)

@Preview(name = "Bookshelf", widthDp = 393, heightDp = 852, showBackground = true)
@Composable
fun BookshelfPreview() {
    VoiceReadTheme(ReaderThemeMode.MORNING_PAPER) {
        BookshelfScreen(
            books = sampleBooks,
            isImporting = false,
            importStatus = "",
            onImportBookClick = {},
            onOpenBook = {},
            onOpenCast = {},
            onDeleteBook = {}
        )
    }
}

@Preview(name = "ReaderPaper", widthDp = 393, heightDp = 852, showBackground = true)
@Composable
fun ReaderPaperPreview() {
    VoiceReadTheme(ReaderThemeMode.MORNING_PAPER) {
        ReaderScreen(
            book = sampleBooks.first(),
            chapters = sampleChapters,
            currentChapterIndex = 0,
            scriptLines = sampleScriptLines,
            characters = sampleCharacters,
            playback = PlaybackUiState(
                isPlaying = true,
                bookId = "demo_xyj",
                bookTitle = "西游记",
                chapterIndex = 0,
                currentLineOrder = 5,
                currentCharacterId = "c_wukong",
                currentCharacterName = "石猴",
                currentVoiceName = "灵动少年主角",
                currentCharacterColor = 0xFFD97706,
                currentLineFromCache = true,
                statusHint = PlaybackHint(R.string.reading_voice)
            ),
            themeMode = ReaderThemeMode.MORNING_PAPER,
            chapterCachedCount = 18,
            activeTtsEngineId = ModelDownloadManager.PACK_TTS_CUSTOM_VITS,
            hasDualVoices = true,
            downloadedEngines = listOf(
                ModelDownloadManager.PACK_TTS_CUSTOM_VITS to "专属定制",
                ModelDownloadManager.PACK_TTS_17B_HQ to "1.7B 旗舰"
            ),
            onBack = {},
            onSelectChapter = {},
            onOpenCastMapping = {},
            onPlayFromLine = {},
            onTogglePlayPause = {},
            onTogglePrecacheChapter = {},
            onSelectTtsEngine = {},
            onOverrideLineSpeaker = { _, _ -> },
            onChangeTheme = {},
            onChangeLangOverride = {},
            onChangeSpeed = {},
            onChangeDspPreset = {},
            initialTheaterMode = false
        )
    }
}

@Preview(name = "ReaderTheater", widthDp = 393, heightDp = 852, showBackground = true)
@Composable
fun ReaderTheaterPreview() {
    VoiceReadTheme(ReaderThemeMode.MORNING_PAPER) {
        ReaderScreen(
            book = sampleBooks.first(),
            chapters = sampleChapters,
            currentChapterIndex = 0,
            scriptLines = sampleScriptLines,
            characters = sampleCharacters,
            playback = PlaybackUiState(
                isPlaying = true,
                bookId = "demo_xyj",
                bookTitle = "西游记",
                chapterIndex = 0,
                currentLineOrder = 3,
                currentCharacterId = "c_monkeys",
                currentCharacterName = "众猴",
                currentVoiceName = "清亮温婉女声",
                currentCharacterColor = 0xFF0369A1,
                currentLineFromCache = true,
                statusHint = PlaybackHint(R.string.reading_voice)
            ),
            themeMode = ReaderThemeMode.MORNING_PAPER,
            chapterCachedCount = 8,
            activeTtsEngineId = ModelDownloadManager.PACK_TTS_CUSTOM_VITS,
            hasDualVoices = true,
            downloadedEngines = listOf(
                ModelDownloadManager.PACK_TTS_CUSTOM_VITS to "专属定制",
                ModelDownloadManager.PACK_TTS_17B_HQ to "1.7B 旗舰"
            ),
            onBack = {},
            onSelectChapter = {},
            onOpenCastMapping = {},
            onPlayFromLine = {},
            onTogglePlayPause = {},
            onTogglePrecacheChapter = {},
            onSelectTtsEngine = {},
            onOverrideLineSpeaker = { _, _ -> },
            onChangeTheme = {},
            onChangeLangOverride = {},
            onChangeSpeed = {},
            onChangeDspPreset = {},
            initialTheaterMode = true
        )
    }
}

@Preview(name = "VoiceStudio", widthDp = 393, heightDp = 852, showBackground = true)
@Composable
fun VoiceStudioPreview() {
    VoiceReadTheme(ReaderThemeMode.MORNING_PAPER) {
        VoiceStudioScreen(
            voices = sampleVoices,
            recorderState = RecorderUiState(),
            isFloatingBallActive = false,
            defaultFullbandRaw = true,
            isPurifying = false,
            pendingDraft = null,
            playingPreviewPath = null,
            onStartInternalRecord = {},
            onStartMicRecord = {},
            onToggleFloatingBall = {},
            onStopRecord = {},
            onImportAudioFile = {},
            onTogglePreviewAudio = {},
            onSaveDraftVoice = { _, _, _, _, _ -> },
            onDiscardDraft = {},
            onEditVoiceMeta = { _, _, _, _ -> },
            onDeleteVoice = {}
        )
    }
}

@Preview(name = "ModelHub", widthDp = 393, heightDp = 852, showBackground = true)
@Composable
fun ModelHubPreview() = PreviewModels(ModelGroup.SPEECH)

@Preview(name = "AI director", widthDp = 360, heightDp = 800, locale = "zh-rCN", showBackground = true)
@Composable
fun DirectorModelsPreview() = PreviewModels(ModelGroup.DIRECTOR)

@Composable
private fun PreviewModels(group: ModelGroup) {
    VoiceReadTheme(ReaderThemeMode.MORNING_PAPER) {
        ModelHubScreen(
            group = group,
            onGroup = {},
            mirrorEnabled = false,
            packs = samplePacks + ModelDownloadManager.directorPacks(),
            activeTtsEngineId = ModelDownloadManager.PACK_TTS_CUSTOM_VITS,
            ttsProcessAlive = false,
            audioCacheBytes = 128L * 1024L * 1024L,
            onToggleMirror = {},
            onSelectTtsEngine = {},
            onDownloadPack = {},
            onDeletePack = {},
            onReleaseTtsMemory = {},
            onClearAudioCache = {}
        )
    }
}
