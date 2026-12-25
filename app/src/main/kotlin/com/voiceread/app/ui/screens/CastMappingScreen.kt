package com.voiceread.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.BookEntity
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.ui.theme.LocalVoiceReadColors
import com.voiceread.book.tr
import com.voiceread.cast.FastCastScanner
import kotlin.math.roundToInt

/**
 * 参考行业顶流（剪映多角色配音 / 喜马拉雅演播台 / ElevenLabs）的极简「角色 ↔ 音色」配对工作台：
 *  - 顶部双拆解引擎切换（⚡极速零模型 / 🎬本地 AI 导演按需下载）
 *  - Top-X (1..30) 丝滑滑杆：3 = 旁白 + 台词最多主角 + 第二多主角 + 其他男/女兜底
 *  - 左角色（实名 + 剧情简介 + 点击改性别 + 展开看台词）↔ 右自定义声线胶囊（▶ 试听）
 *  - 点击右侧胶囊弹起「同性别置顶」底部声线抽屉 + 现场新录闭环
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastMappingScreen(
    book: BookEntity,
    characters: List<BookCharacterEntity>,
    voices: List<VoiceProfileEntity>,
    isDirectorModelReady: Boolean,
    playingPreviewPath: String?,
    onBack: () -> Unit,
    onTopXChanged: (Int) -> Unit,
    onModeChanged: (String) -> Unit,
    onOpenModelHubForDirector: () -> Unit,
    onAutoAssignClick: () -> Unit,
    onAssignVoice: (characterId: String, voiceId: String) -> Unit,
    onToggleCharacterGender: (characterId: String, currentGender: String) -> Unit,
    onTogglePreviewVoice: (String) -> Unit,
    onGoRecordNewVoice: (characterId: String) -> Unit,
    onStartMultiVoiceReading: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    val haptics = LocalHapticFeedback.current
    val voiceById = remember(voices) { voices.associateBy { it.id } }

    var sliderTopX by remember(book.castTopX) { mutableIntStateOf(book.castTopX.coerceIn(1, 30)) }
    var pickingForChar by remember { mutableStateOf<BookCharacterEntity?>(null) }
    var expandedCharId by remember { mutableStateOf<String?>(null) }

    val narrator = characters.firstOrNull { it.characterId == FastCastScanner.ID_NARRATOR }
    val allNamed = characters.filter { it.rankOrder in 1..30 }.sortedBy { it.rankOrder }
    val activeNamed = allNamed.take((sliderTopX - 1).coerceAtLeast(0))
    val others = characters.filter { it.rankOrder >= 998 }.sortedBy { it.rankOrder }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 18.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 顶部导航栏
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr("返回", "Back"), tint = colors.textPrimary)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = tr("角色配音台", "Cast"),
                            color = colors.textPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = tr("《${book.title}》 · 已识别 ${allNamed.size} 位实名主要人物", "“${book.title}” · ${allNamed.size} named characters found"),
                            color = colors.textSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = colors.accentSoft,
                        modifier = Modifier.clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onAutoAssignClick()
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.AutoAwesome, null, tint = colors.accent, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(tr("智能配声", "Auto-assign"), color = colors.accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // 角色拆解双模式切换胶囊（0 模型保底 vs 本地 AI 导演按需拉取）
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = tr("本地角色拆解引擎", "Character detection"),
                            color = colors.textSecondary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val fastSelected = book.castAnalysisMode == "FAST_ZERO_MODEL"
                            ModeTogglePill(
                                title = tr("⚡ 极速零模型 (保底)", "⚡ Fast rule-based (default)"),
                                subtitle = tr("0 MB · 秒扫全书", "0 MB · instant"),
                                selected = fastSelected,
                                modifier = Modifier.weight(1f),
                                onClick = { onModeChanged("FAST_ZERO_MODEL") }
                            )
                            ModeTogglePill(
                                title = tr("🎬 本地 AI 导演", "🎬 Local AI director"),
                                subtitle = if (isDirectorModelReady) tr("已就绪 · 群戏精修", "Ready · group scenes") else tr("按需拉取 ~400MB", "~400 MB download"),
                                selected = !fastSelected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (isDirectorModelReady) {
                                        onModeChanged("LOCAL_AI_DIRECTOR")
                                    } else {
                                        onOpenModelHubForDirector()
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // Top-X (1..30) 丝滑滑杆卡片
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = tr("独立配音角色数 (Top-X)", "Separately voiced characters (Top-X)"),
                                color = colors.textPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = colors.accentSoft
                            ) {
                                Text(
                                    text = "Top-$sliderTopX",
                                    color = colors.accent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                )
                            }
                        }
                        val explain = when (sliderTopX) {
                            1 -> tr("单人听书：全书统一由「旁白」朗读", "Single voice: the narrator reads everything")
                            else -> tr("旁白 + 台词前 ${sliderTopX - 1} 位实名主角 + 其他男/女自动兜底", "Narrator + top ${sliderTopX - 1} named characters + shared male/female voices for the rest")
                        }
                        Text(explain, color = colors.textSecondary, fontSize = 12.sp)
                        Slider(
                            value = sliderTopX.toFloat(),
                            onValueChange = { sliderTopX = it.roundToInt().coerceIn(1, 30) },
                            onValueChangeFinished = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onTopXChanged(sliderTopX)
                            },
                            valueRange = 1f..30f,
                            steps = 28,
                            colors = SliderDefaults.colors(
                                thumbColor = colors.accent,
                                activeTrackColor = colors.accent
                            )
                        )
                    }
                }
            }

            // 旁白卡片
            narrator?.let { narr ->
                item(key = narr.characterId) {
                    CharacterVoiceRowCard(
                        character = narr,
                        assignedVoice = voiceById[narr.assignedVoiceId],
                        expanded = expandedCharId == narr.characterId,
                        playingPreviewPath = playingPreviewPath,
                        onExpandToggle = {
                            expandedCharId = if (expandedCharId == narr.characterId) null else narr.characterId
                        },
                        onToggleGender = {},
                        onPickVoiceClick = { pickingForChar = narr },
                        onPlayAssignedVoice = { voiceById[narr.assignedVoiceId]?.cleanWavPath?.let(onTogglePreviewVoice) }
                    )
                }
            }

            // Top-(X-1) 实名主角卡片
            items(activeNamed, key = { it.characterId }) { cp ->
                CharacterVoiceRowCard(
                    character = cp,
                    assignedVoice = voiceById[cp.assignedVoiceId],
                    expanded = expandedCharId == cp.characterId,
                    playingPreviewPath = playingPreviewPath,
                    onExpandToggle = {
                        expandedCharId = if (expandedCharId == cp.characterId) null else cp.characterId
                    },
                    onToggleGender = { onToggleCharacterGender(cp.characterId, cp.gender) },
                    onPickVoiceClick = { pickingForChar = cp },
                    onPlayAssignedVoice = { voiceById[cp.assignedVoiceId]?.cleanWavPath?.let(onTogglePreviewVoice) }
                )
            }

            // 其他次要角色兜底区（当 Top-X > 1 时显示）
            if (sliderTopX > 1 && others.isNotEmpty()) {
                item {
                    val restCount = (allNamed.size - activeNamed.size).coerceAtLeast(0)
                    Text(
                        text = tr("其他次要角色自动兜底（余下约 $restCount 位配角按性别分派）", "Minor characters (about $restCount) share a voice by gender"),
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 6.dp, start = 4.dp)
                    )
                }
                items(others, key = { it.characterId }) { oth ->
                    CharacterVoiceRowCard(
                        character = oth,
                        assignedVoice = voiceById[oth.assignedVoiceId],
                        expanded = false,
                        playingPreviewPath = playingPreviewPath,
                        onExpandToggle = {},
                        onToggleGender = {},
                        onPickVoiceClick = { pickingForChar = oth },
                        onPlayAssignedVoice = { voiceById[oth.assignedVoiceId]?.cleanWavPath?.let(onTogglePreviewVoice) }
                    )
                }
            }
        }

        // 底部悬浮「开始多人听书」主行动胶囊
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = colors.accent,
            shadowElevation = 10.dp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 24.dp, vertical = 18.dp)
                .fillMaxWidth()
                .clickable(onClick = onStartMultiVoiceReading)
        ) {
            Row(
                modifier = Modifier.padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = tr("应用配音并开始多人听书", "Apply and start listening"),
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }

    // 底部「同性别置顶」声线选择抽屉
    pickingForChar?.let { targetChar ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { pickingForChar = null },
            sheetState = sheetState,
            containerColor = colors.surface
        ) {
            VoicePickerBottomSheetContent(
                targetCharacter = targetChar,
                voices = voices,
                playingPreviewPath = playingPreviewPath,
                onSelectVoice = { voiceId ->
                    onAssignVoice(targetChar.characterId, voiceId)
                    pickingForChar = null
                },
                onTogglePreview = onTogglePreviewVoice,
                onGoRecordNewVoice = {
                    val cid = targetChar.characterId
                    pickingForChar = null
                    onGoRecordNewVoice(cid)
                }
            )
        }
    }
}

@Composable
private fun ModeTogglePill(
    title: String,
    subtitle: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (selected) colors.accentSoft else colors.surfaceElevated,
        border = if (selected) BorderStroke(1.2.dp, colors.accent) else null,
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = title,
                color = if (selected) colors.accent else colors.textPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = 11.sp
            )
        }
    }
}

@Composable
private fun CharacterVoiceRowCard(
    character: BookCharacterEntity,
    assignedVoice: VoiceProfileEntity?,
    expanded: Boolean,
    playingPreviewPath: String?,
    onExpandToggle: () -> Unit,
    onToggleGender: () -> Unit,
    onPickVoiceClick: () -> Unit,
    onPlayAssignedVoice: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    val avatarColor = Color(character.colorHex)
    val isNamed = character.rankOrder in 1..30
    val genderBadgeColor = when (character.gender) {
        "FEMALE" -> colors.femaleBadge
        "MALE" -> colors.maleBadge
        else -> colors.textSecondary
    }
    val genderSymbol = when (character.gender) {
        "FEMALE" -> tr("♀ 女", "♀ F")
        "MALE" -> tr("♂ 男", "♂ M")
        else -> tr("◎ 旁白", "◎ Narr.")
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, colors.hairline),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onExpandToggle)
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 左侧角色首字圆标
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(avatarColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = character.canonicalName.take(1),
                        color = avatarColor,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = character.canonicalName,
                            color = colors.textPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.width(6.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = genderBadgeColor.copy(alpha = 0.12f),
                            modifier = Modifier.clickable(enabled = isNamed, onClick = onToggleGender)
                        ) {
                            Text(
                                text = genderSymbol,
                                color = genderBadgeColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    val sub = if (isNamed) {
                        tr("#${character.rankOrder} · ${character.dialogueCount}句 · ${character.roleSummary}", "#${character.rankOrder} · ${character.dialogueCount} lines · ${character.roleSummary}")
                    } else {
                        character.roleSummary
                    }
                    Text(
                        text = sub,
                        color = colors.textSecondary,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.width(8.dp))
                // 右侧自定义声线胶囊（一键点选换声线）
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (assignedVoice != null) colors.accentSoft else colors.surfaceElevated,
                    modifier = Modifier.clickable(onClick = onPickVoiceClick)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = assignedVoice?.customName ?: tr("选择声线", "Choose voice"),
                            color = if (assignedVoice != null) colors.accent else colors.textSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.width(74.dp)
                        )
                        Icon(
                            Icons.Rounded.KeyboardArrowDown,
                            null,
                            tint = if (assignedVoice != null) colors.accent else colors.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                if (assignedVoice != null) {
                    val isPlaying = playingPreviewPath == assignedVoice.cleanWavPath
                    IconButton(onClick = onPlayAssignedVoice, modifier = Modifier.size(32.dp)) {
                        Icon(
                            if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            contentDescription = tr("试听该声线", "Preview this voice"),
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            AnimatedVisibility(visible = expanded && character.sampleLine.isNotBlank()) {
                Column(modifier = Modifier.padding(top = 10.dp)) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.surfaceElevated,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = tr("剧情线索：${character.roleSummary}", "About: ${character.roleSummary}"),
                                color = colors.textSecondary,
                                fontSize = 11.5.sp
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = tr("代表台词：${character.sampleLine}", "Sample line: ${character.sampleLine}"),
                                color = colors.textPrimary,
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VoicePickerBottomSheetContent(
    targetCharacter: BookCharacterEntity,
    voices: List<VoiceProfileEntity>,
    playingPreviewPath: String?,
    onSelectVoice: (String) -> Unit,
    onTogglePreview: (String) -> Unit,
    onGoRecordNewVoice: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    var filter by remember { mutableStateOf("RECOMMEND") } // RECOMMEND | ALL | FEMALE | MALE

    val displayedVoices = remember(voices, filter, targetCharacter.gender) {
        val base = when (filter) {
            "FEMALE" -> voices.filter { it.gender == "FEMALE" }
            "MALE" -> voices.filter { it.gender == "MALE" }
            "BUILTIN" -> voices.filter { it.isBuiltIn || it.sourceType == "BUILTIN" }
            else -> voices
        }
        if (filter == "RECOMMEND") {
            base.sortedWith(
                compareByDescending<VoiceProfileEntity> { it.gender == targetCharacter.gender }
                    .thenByDescending { it.isBuiltIn || it.sourceType == "BUILTIN" }
            )
        } else {
            base.sortedByDescending { it.isBuiltIn || it.sourceType == "BUILTIN" }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp)
    ) {
        Text(
            text = tr("为「${targetCharacter.canonicalName}」选择声线", "Choose a voice for “${targetCharacter.canonicalName}”"),
            color = colors.textPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = tr("已自动把同性别声线置顶推荐 · 点击即可绑定", "Matching voices are listed first · tap to assign"),
            color = colors.textSecondary,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("RECOMMEND" to tr("✨ 推荐", "✨ Suggested"), "BUILTIN" to tr("预置精调", "Built-in"), "ALL" to tr("全部", "All"), "FEMALE" to tr("♀ 女声", "♀ Female"), "MALE" to tr("♂ 男声", "♂ Male")).forEach { (k, label) ->
                val sel = filter == k
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (sel) colors.accent else colors.surfaceElevated,
                    modifier = Modifier.clickable { filter = k }
                ) {
                    Text(
                        text = label,
                        color = if (sel) Color.White else colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        if (displayedVoices.isEmpty()) {
            Text(
                text = tr("该分类下暂无声线，点击下方现场录一条即可直接绑定", "No voices here yet. Record one below to assign it right away."),
                color = colors.textSecondary,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 18.dp)
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.height(260.dp)
            ) {
                items(displayedVoices, key = { it.id }) { v ->
                    val selected = v.id == targetCharacter.assignedVoiceId
                    val recommended = v.gender == targetCharacter.gender && targetCharacter.gender != "NEUTRAL"
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected) colors.accentSoft else colors.surfaceElevated,
                        border = if (selected) BorderStroke(1.dp, colors.accent) else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectVoice(v.id) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val isBuiltInVoice = v.isBuiltIn || v.sourceType == "BUILTIN"
                            if (isBuiltInVoice) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(colors.accent.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(tr("精", "B"), color = colors.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            } else {
                                IconButton(
                                    onClick = { onTogglePreview(v.cleanWavPath) },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        if (playingPreviewPath == v.cleanWavPath) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                        tr("试听", "Preview"),
                                        tint = colors.accent
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = v.customName,
                                        color = colors.textPrimary,
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    val srcTag = when {
                                        isBuiltInVoice -> tr("预置精调", "Built-in")
                                        v.sourceType == "IMPORT" -> tr("本地导入", "Imported")
                                        else -> tr("本地录制", "Recorded")
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = if (isBuiltInVoice) colors.accent.copy(alpha = 0.15f) else colors.surface
                                    ) {
                                        Text(
                                            text = srcTag,
                                            color = if (isBuiltInVoice) colors.accent else colors.textSecondary,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                    if (recommended) {
                                        Spacer(Modifier.width(5.dp))
                                        Text(tr("匹配", "Match"), color = colors.accent, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                val g = when (v.gender) {
                                    "FEMALE" -> tr("♀ 女声", "♀ Female")
                                    "MALE" -> tr("♂ 男声", "♂ Male")
                                    else -> tr("◎ 旁白/中性", "◎ Narrator / neutral")
                                }
                                val sub = if (isBuiltInVoice) tr("$g · 0ms 瞬切 · 真 BERT 韵律", "$g · instant switch · True-BERT prosody") else "$g · ${String.format("%.1fs", v.durationSec)}"
                                Text(sub, color = colors.textSecondary, fontSize = 11.5.sp)
                            }
                            if (selected) {
                                Icon(Icons.Rounded.Check, tr("已选", "Selected"), tint = colors.accent, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = colors.accentSoft,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onGoRecordNewVoice)
        ) {
            Row(
                modifier = Modifier.padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Add, null, tint = colors.accent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("现场新录一条声线并绑定", "Record a new voice and assign it"), color = colors.accent, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
