package com.voiceread.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voiceread.app.data.BookChapterEntity
import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.BookEntity
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.app.service.PlaybackUiState
import com.voiceread.app.service.TtsPlaybackController
import com.voiceread.app.ui.components.FluidWaveformBars
import com.voiceread.app.ui.theme.LocalVoiceReadColors
import com.voiceread.app.ui.theme.ReaderThemeMode
import com.voiceread.book.tr
import com.voiceread.cast.ScriptLine
import com.voiceread.tts.DspPreset

/**
 * 纯原生 Jetpack Compose 双态阅读器（零 WebView · 60/120fps 丝滑）：
 *  - 纸质伴读态：大留白纸感排印 + 柔和当前句胶囊高亮 + 左侧角色色条 + 点击任意句弹「从此句听 | 换说话人」
 *  - 沉浸剧场态：深邃氛围视图 + 顶部出场角色头像呼吸光环 + 居中聚焦大字台词流
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    book: BookEntity,
    chapters: List<BookChapterEntity>,
    currentChapterIndex: Int,
    scriptLines: List<ScriptLine>,
    characters: List<BookCharacterEntity>,
    playback: PlaybackUiState,
    themeMode: ReaderThemeMode,
    chapterCachedCount: Int,
    activeTtsEngineId: String,
    downloadedEngines: List<Pair<String, String>>,
    onBack: () -> Unit,
    onSelectChapter: (Int) -> Unit,
    onOpenCastMapping: () -> Unit,
    onPlayFromLine: (Int) -> Unit,
    onTogglePlayPause: () -> Unit,
    onTogglePrecacheChapter: () -> Unit,
    onSelectTtsEngine: (String) -> Unit,
    onOverrideLineSpeaker: (lineOrder: Int, characterId: String) -> Unit,
    onChangeTheme: (ReaderThemeMode) -> Unit,
    onChangeLangOverride: (String) -> Unit,
    onChangeSpeed: (Float) -> Unit = {},
    onChangeDspPreset: (String) -> Unit = {},
    onChangeCustomVoiceMode: (Int) -> Unit = {},
    initialTheaterMode: Boolean = false
) {
    val colors = LocalVoiceReadColors.current
    val haptics = LocalHapticFeedback.current
    val charColorMap = remember(characters) { characters.associate { it.characterId to Color(it.colorHex) } }

    var theaterMode by remember { mutableStateOf(initialTheaterMode) }
    var showTocSheet by remember { mutableStateOf(false) }
    var showTuneSheet by remember { mutableStateOf(false) }
    var selectedLineForAction by remember { mutableStateOf<ScriptLine?>(null) }
    var pickingSpeakerForLine by remember { mutableStateOf<ScriptLine?>(null) }
    var fontSizeSp by remember { mutableFloatStateOf(18f) }

    val listState = rememberLazyListState()
    val isCurrentBookPlaying = playback.bookId == book.id && playback.chapterIndex == currentChapterIndex

    // 朗读时平滑跟随当前句滚动
    LaunchedEffect(playback.currentLineOrder, isCurrentBookPlaying, theaterMode) {
        if (isCurrentBookPlaying && playback.currentLineOrder >= 0) {
            val targetIdx = scriptLines.indexOfFirst { it.lineOrder == playback.currentLineOrder }
            if (targetIdx >= 0) {
                listState.animateScrollToItem((targetIdx - 1).coerceAtLeast(0))
            }
        }
    }

    val currentChapterTitle = chapters.getOrNull(currentChapterIndex)?.title ?: tr("第 ${currentChapterIndex + 1} 章", "Chapter ${currentChapterIndex + 1}")

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (theaterMode) Color(0xFF0A0B10) else colors.background)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 顶部极简浮栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        tr("返回书架", "Back to library"),
                        tint = if (theaterMode) Color.White else colors.textPrimary
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = currentChapterTitle,
                        color = if (theaterMode) Color.White else colors.textPrimary,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = tr("${book.title} · Top-${book.castTopX} 多人演播", "${book.title} · Top-${book.castTopX} multi-voice"),
                        color = if (theaterMode) Color(0xFF94A3B8) else colors.textSecondary,
                        fontSize = 11.5.sp
                    )
                }
                // 伴读 ↔ 剧场 一键切换胶囊
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (theaterMode) Color(0xFF1E1B4B) else colors.accentSoft,
                    modifier = Modifier.clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        theaterMode = !theaterMode
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (theaterMode) Icons.AutoMirrored.Rounded.MenuBook else Icons.Rounded.Headphones,
                            null,
                            tint = if (theaterMode) Color(0xFFA5B4FC) else colors.accent,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (theaterMode) tr("伴读", "Read") else tr("剧场", "Theater"),
                            color = if (theaterMode) Color(0xFFA5B4FC) else colors.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                IconButton(onClick = onOpenCastMapping) {
                    Icon(
                        Icons.Rounded.Groups,
                        tr("角色配音台", "Cast"),
                        tint = if (theaterMode) Color.White else colors.textPrimary
                    )
                }
            }

            // 中间内容区：伴读态 vs 沉浸剧场态平滑过渡
            AnimatedContent(
                targetState = theaterMode,
                label = "readerMode",
                modifier = Modifier.weight(1f)
            ) { isTheater ->
                if (isTheater) {
                    TheaterViewBody(
                        scriptLines = scriptLines,
                        characters = characters,
                        playback = playback,
                        isCurrentBookPlaying = isCurrentBookPlaying,
                        listState = listState,
                        onLineClick = { onPlayFromLine(it.lineOrder) }
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        item {
                            Text(
                                text = currentChapterTitle,
                                color = colors.textPrimary,
                                fontFamily = FontFamily.Serif,
                                fontSize = (fontSizeSp + 4f).sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(bottom = 12.dp)
                            )
                        }

                        items(scriptLines, key = { it.lineOrder }) { line ->
                            val isActive = isCurrentBookPlaying && playback.currentLineOrder == line.lineOrder
                            val roleColor = charColorMap[line.characterId] ?: colors.accent
                            val isSelectedForMenu = selectedLineForAction?.lineOrder == line.lineOrder

                            Column {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isActive) colors.activeHighlightBg else Color.Transparent,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            selectedLineForAction = if (isSelectedForMenu) null else line
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        // 角色台词左侧纤细色标（视觉极克制，一眼分清谁在说话）
                                        if (line.isDialogue) {
                                            Box(
                                                modifier = Modifier
                                                    .padding(top = 6.dp, end = 8.dp)
                                                    .width(3.dp)
                                                    .height(18.dp)
                                                    .clip(RoundedCornerShape(2.dp))
                                                    .background(roleColor)
                                            )
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            if (line.isDialogue) {
                                                Text(
                                                    text = line.characterName,
                                                    color = roleColor,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                            Text(
                                                text = if (line.isDialogue) "“${line.text}”" else line.text,
                                                color = colors.textPrimary,
                                                fontFamily = FontFamily.Serif,
                                                fontSize = fontSizeSp.sp,
                                                lineHeight = (fontSizeSp * 1.65f).sp
                                            )
                                        }
                                    }
                                }

                                // 轻点任意句弹出的极简双键浮窗：从此句听 | 换说话人
                                AnimatedVisibility(
                                    visible = isSelectedForMenu,
                                    enter = fadeIn(),
                                    exit = fadeOut()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(start = 10.dp, top = 4.dp, bottom = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = colors.accent,
                                            modifier = Modifier.clickable {
                                                selectedLineForAction = null
                                                onPlayFromLine(line.lineOrder)
                                            }
                                        ) {
                                            Text(
                                                text = tr("▶ 从此句听", "▶ Play from here"),
                                                color = Color.White,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                            )
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = colors.surfaceElevated,
                                            modifier = Modifier.clickable {
                                                selectedLineForAction = null
                                                pickingSpeakerForLine = line
                                            }
                                        ) {
                                            Text(
                                                text = tr("🎭 换说话人 (${line.characterName})", "🎭 Change speaker (${line.characterName})"),
                                                color = colors.textPrimary,
                                                fontSize = 12.sp,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 章节末尾下一章引导
                        item {
                            Spacer(Modifier.height(24.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                if (currentChapterIndex > 0) {
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        color = colors.surfaceElevated,
                                        modifier = Modifier.clickable { onSelectChapter(currentChapterIndex - 1) }
                                    ) {
                                        Text(tr("← 上一章", "← Previous"), color = colors.textPrimary, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                                    }
                                } else Spacer(Modifier.width(1.dp))
                                if (currentChapterIndex + 1 < chapters.size) {
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        color = colors.accentSoft,
                                        modifier = Modifier.clickable { onSelectChapter(currentChapterIndex + 1) }
                                    ) {
                                        Text(tr("下一章 →", "Next →"), color = colors.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                                    }
                                }
                            }
                            Spacer(Modifier.height(28.dp))
                        }
                    }
                }
            }

            // 底部极简精致播控条
            val isPrecachingThisChapter = playback.isPrecaching &&
                playback.precacheBookId == book.id &&
                playback.precacheChapterIndex == currentChapterIndex
            val isChapterFullyCached = scriptLines.isNotEmpty() && chapterCachedCount >= scriptLines.size
            Surface(
                color = if (theaterMode) Color(0xFF131622) else colors.chromeSurface,
                border = BorderStroke(0.5.dp, if (theaterMode) Color(0xFF232838) else colors.hairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = playback.statusHint.ifBlank {
                                tr("离线引擎 · ${ModelDownloadManager.shortLabelForEngine(activeTtsEngineId)}", "Engine · ${ModelDownloadManager.shortLabelForEngine(activeTtsEngineId)}")
                            },
                            color = if (theaterMode) Color(0xFFA5B4FC) else colors.accent,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        val pillBg = when {
                            isPrecachingThisChapter -> colors.accent
                            isChapterFullyCached -> if (theaterMode) Color(0xFF064E3B) else Color(0xFFD1FAE5)
                            else -> if (theaterMode) Color(0xFF1E293B) else colors.accentSoft
                        }
                        val pillFg = when {
                            isPrecachingThisChapter -> Color.White
                            isChapterFullyCached -> if (theaterMode) Color(0xFF6EE7B7) else Color(0xFF047857)
                            else -> if (theaterMode) Color(0xFFA5B4FC) else colors.accent
                        }
                        val pillText = when {
                            isPrecachingThisChapter -> tr("缓存中 ${playback.precacheDone}/${playback.precacheTotal}", "Caching ${playback.precacheDone}/${playback.precacheTotal}")
                            isChapterFullyCached -> tr("已缓存", "Cached")
                            chapterCachedCount > 0 -> tr("缓存 $chapterCachedCount/${scriptLines.size}", "Cached $chapterCachedCount/${scriptLines.size}")
                            else -> tr("缓存本章", "Cache chapter")
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = pillBg,
                            modifier = Modifier.clickable(enabled = !isChapterFullyCached || isPrecachingThisChapter) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onTogglePrecacheChapter()
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = when {
                                        isPrecachingThisChapter -> Icons.Rounded.StopCircle
                                        isChapterFullyCached -> Icons.Rounded.CheckCircle
                                        else -> Icons.Rounded.DownloadForOffline
                                    },
                                    contentDescription = null,
                                    tint = pillFg,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = pillText,
                                    color = pillFg,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { showTocSheet = true }) {
                            Icon(Icons.AutoMirrored.Rounded.List, tr("目录", "Contents"), tint = if (theaterMode) Color.White else colors.textPrimary)
                        }
                        IconButton(
                            enabled = currentChapterIndex > 0,
                            onClick = { onSelectChapter(currentChapterIndex - 1) }
                        ) {
                            Icon(Icons.Rounded.SkipPrevious, tr("上一章", "Previous chapter"), tint = if (theaterMode) Color.White else colors.textPrimary)
                        }
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(colors.accent)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    if (isCurrentBookPlaying && playback.isPlaying) {
                                        onTogglePlayPause()
                                    } else {
                                        val startOrder = if (isCurrentBookPlaying && playback.currentLineOrder >= 0) {
                                            playback.currentLineOrder
                                        } else 0
                                        onPlayFromLine(startOrder)
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (isCurrentBookPlaying && playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = tr("播放/暂停", "Play/Pause"),
                                tint = Color.White,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                        IconButton(
                            enabled = currentChapterIndex + 1 < chapters.size,
                            onClick = { onSelectChapter(currentChapterIndex + 1) }
                        ) {
                            Icon(Icons.Rounded.SkipNext, tr("下一章", "Next chapter"), tint = if (theaterMode) Color.White else colors.textPrimary)
                        }
                        IconButton(onClick = { showTuneSheet = true }) {
                            Icon(Icons.Rounded.Tune, tr("排版与语种", "Display & language"), tint = if (theaterMode) Color.White else colors.textPrimary)
                        }
                    }
                }
            }
        }
    }

    // 章节目录抽屉（支持 2020 章流畅秒滑）
    if (showTocSheet) {
        ModalBottomSheet(onDismissRequest = { showTocSheet = false }, containerColor = colors.surface) {
            Column(modifier = Modifier.fillMaxHeight(0.75f).padding(horizontal = 20.dp)) {
                Text(tr("目录（共 ${chapters.size} 章）", "Contents (${chapters.size} chapters)"), color = colors.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                val tocState = rememberLazyListState(initialFirstVisibleItemIndex = currentChapterIndex.coerceAtLeast(0))
                LazyColumn(state = tocState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(chapters, key = { it.chapterIndex }) { ch ->
                        val active = ch.chapterIndex == currentChapterIndex
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) colors.accentSoft else Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showTocSheet = false
                                    onSelectChapter(ch.chapterIndex)
                                }
                        ) {
                            Text(
                                text = ch.title,
                                color = if (active) colors.accent else colors.textPrimary,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    // 排版、纸感主题、语速与 DSP 听感抽屉
    if (showTuneSheet) {
        ModalBottomSheet(onDismissRequest = { showTuneSheet = false }, containerColor = colors.surface) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(tr("阅读质感与朗读语种", "Display & reading language"), color = colors.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ReaderThemeMode.entries.forEach { m ->
                        val sel = m == themeMode
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (sel) colors.accent else colors.surfaceElevated,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { onChangeTheme(m) }
                        ) {
                            Text(
                                text = m.displayName,
                                color = if (sel) Color.White else colors.textPrimary,
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 10.dp)
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(tr("正文字号 (${fontSizeSp.toInt()}sp)", "Text size (${fontSizeSp.toInt()}sp)"), color = colors.textPrimary, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.surfaceElevated,
                            modifier = Modifier.clickable { fontSizeSp = (fontSizeSp - 1.5f).coerceAtLeast(14f) }
                        ) { Text(" A- ", modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp), color = colors.textPrimary) }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.surfaceElevated,
                            modifier = Modifier.clickable { fontSizeSp = (fontSizeSp + 1.5f).coerceAtMost(26f) }
                        ) { Text(" A+ ", modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp), color = colors.textPrimary) }
                    }
                }
                if (downloadedEngines.isNotEmpty()) {
                    Text(tr("离线朗读引擎", "Speech engine"), color = colors.textSecondary, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        downloadedEngines.forEach { (engineId, label) ->
                            val sel = engineId == activeTtsEngineId
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (sel) colors.accent else colors.surfaceElevated,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { onSelectTtsEngine(engineId) }
                            ) {
                                Text(
                                    text = label,
                                    color = if (sel) Color.White else colors.textPrimary,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 9.dp)
                                )
                            }
                        }
                    }
                }
                if (activeTtsEngineId == ModelDownloadManager.PACK_TTS_CUSTOM_VITS) {
                    Text(tr("离线精调原声切换（真 BERT 双女声 · 0ms 瞬切）", "Built-in voices (True-BERT, two female voices · instant switch)"), color = colors.textSecondary, fontSize = 12.sp)
                    val voiceModes = listOf(
                        -1 to tr("按角色分声", "Per character"),
                        0 to tr("清润女声", "Clear female"),
                        1 to tr("温婉女声", "Gentle female")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        voiceModes.forEach { (mode, label) ->
                            val sel = playback.customVoiceMode == mode
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (sel) colors.accent else colors.surfaceElevated,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { onChangeCustomVoiceMode(mode) }
                            ) {
                                Text(
                                    text = label,
                                    color = if (sel) Color.White else colors.textPrimary,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 9.dp)
                                )
                            }
                        }
                    }
                }
                Text(tr("朗读语速（声学时长无损调节）", "Reading speed (lossless duration control)"), color = colors.textSecondary, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    TtsPlaybackController.SUPPORTED_SPEEDS.forEach { spd ->
                        val sel = kotlin.math.abs(playback.playbackSpeed - spd) < 0.03f
                        val spdLabel = if (spd == 1.0f) "1.0x" else if (spd == 1.25f) "1.25x" else "${spd}x"
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (sel) colors.accent else colors.surfaceElevated,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { onChangeSpeed(spd) }
                        ) {
                            Text(
                                text = spdLabel,
                                color = if (sel) Color.White else colors.textPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 9.dp)
                            )
                        }
                    }
                }
                Text(tr("听感风格（端侧实时广播级 DSP · 切换即时生效）", "Sound profile (real-time on-device DSP · applies immediately)"), color = colors.textSecondary, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    DspPreset.entries.forEach { preset ->
                        val sel = playback.dspPresetId == preset.id
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (sel) colors.accent else colors.surfaceElevated,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { onChangeDspPreset(preset.id) }
                        ) {
                            Text(
                                text = preset.displayName,
                                color = if (sel) Color.White else colors.textPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 9.dp)
                            )
                        }
                    }
                }
                Text(tr("跨语种朗读语言锁定（Qwen3-TTS 原生支持多语种）", "Reading language lock (Qwen3-TTS is multilingual)"), color = colors.textSecondary, fontSize = 12.sp)
                val langs = listOf(
                    "auto" to tr("自动识别", "Auto"), "chinese" to tr("中文", "Chinese"), "english" to "English",
                    "italian" to "Italiano", "japanese" to "日本語", "korean" to "한국어",
                    "french" to "Français", "german" to "Deutsch", "spanish" to "Español"
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(langs) { (code, label) ->
                        val sel = playback.languageOverride == code
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (sel) colors.accent else colors.surfaceElevated,
                            modifier = Modifier.clickable { onChangeLangOverride(code) }
                        ) {
                            Text(
                                text = label,
                                color = if (sel) Color.White else colors.textPrimary,
                                fontSize = 12.5.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    // 随手纠错某句说话人抽屉
    pickingSpeakerForLine?.let { line ->
        ModalBottomSheet(onDismissRequest = { pickingSpeakerForLine = null }, containerColor = colors.surface) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp)
            ) {
                Text(tr("修改这句台词的说话人", "Change who speaks this line"), color = colors.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text("“${line.text}”", color = colors.textSecondary, fontSize = 13.sp, maxLines = 2)
                Spacer(Modifier.height(12.dp))
                val choices = characters.filter { it.rankOrder == 0 || it.rankOrder in 1 until book.castTopX || it.rankOrder >= 998 }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.height(260.dp)) {
                    items(choices, key = { it.characterId }) { ch ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (ch.characterId == line.characterId) colors.accentSoft else colors.surfaceElevated,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onOverrideLineSpeaker(line.lineOrder, ch.characterId)
                                    pickingSpeakerForLine = null
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(Color(ch.colorHex).copy(alpha = 0.2f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(ch.canonicalName.take(1), color = Color(ch.colorHex), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                }
                                Spacer(Modifier.width(10.dp))
                                Text(ch.canonicalName, color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TheaterViewBody(
    scriptLines: List<ScriptLine>,
    characters: List<BookCharacterEntity>,
    playback: PlaybackUiState,
    isCurrentBookPlaying: Boolean,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onLineClick: (ScriptLine) -> Unit
) {
    val activeChars = remember(scriptLines, characters) {
        val ids = scriptLines.map { it.characterId }.toSet()
        characters.filter { it.characterId in ids }.take(10)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 顶部角色演播圈（当前说话人亮起光环与声波）
        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            items(activeChars, key = { it.characterId }) { ch ->
                val speaking = isCurrentBookPlaying && playback.isPlaying && playback.currentCharacterId == ch.characterId
                val c = Color(ch.colorHex)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(CircleShape)
                            .background(if (speaking) c.copy(alpha = 0.30f) else Color(0xFF1A1D2B))
                            .padding(3.dp)
                            .clip(CircleShape)
                            .background(if (speaking) c else Color(0xFF23273A)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = ch.canonicalName.take(1),
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        text = ch.canonicalName.take(4),
                        color = if (speaking) Color.White else Color(0xFF94A3B8),
                        fontSize = 11.5.sp,
                        fontWeight = if (speaking) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }

        FluidWaveformBars(
            level = if (isCurrentBookPlaying && playback.isPlaying) 0.72f else 0f,
            isActive = isCurrentBookPlaying && playback.isPlaying,
            barColor = Color(playback.currentCharacterColor),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 42.dp, vertical = 6.dp)
                .height(34.dp)
        )

        // 居中聚焦歌词风台词流
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(horizontal = 28.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(scriptLines, key = { it.lineOrder }) { line ->
                val active = isCurrentBookPlaying && playback.currentLineOrder == line.lineOrder
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onLineClick(line) }
                ) {
                    if (line.isDialogue) {
                        Text(
                            text = line.characterName,
                            color = if (active) Color(playback.currentCharacterColor) else Color(0xFF64748B),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = if (line.isDialogue) "“${line.text}”" else line.text,
                        color = if (active) Color.White else Color.White.copy(alpha = 0.36f),
                        fontSize = if (active) 22.sp else 17.sp,
                        lineHeight = if (active) 34.sp else 27.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }
    }
}
