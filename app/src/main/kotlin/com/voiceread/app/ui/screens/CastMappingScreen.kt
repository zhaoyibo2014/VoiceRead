package com.voiceread.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voiceread.app.R
import com.voiceread.tts.MiliVoice
import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.BookEntity
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.ui.theme.LocalVoiceReadColors
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.BookScriptStore
import com.voiceread.cast.DirectorModel
import com.voiceread.app.data.AnalysisState
import com.voiceread.app.service.ModelPackUiState
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastMappingScreen(
    book: BookEntity,
    characters: List<BookCharacterEntity>,
    voices: List<VoiceProfileEntity>,
    usesRecordings: Boolean,
    scanning: Boolean,
    directorPacks: List<ModelPackUiState>,
    analysis: AnalysisState,
    onAnalyze: (DirectorModel?) -> Unit,
    onPauseAnalysis: () -> Unit,
    onDirectorModels: () -> Unit,
    playingPreviewPath: String?,
    onBack: () -> Unit,
    onTopXChanged: (Int) -> Unit,
    onRescan: () -> Unit,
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
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back), tint = colors.textPrimary)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.cast),
                            color = colors.textPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = pluralStringResource(R.plurals.cast_summary, allNamed.size, book.title, allNamed.size),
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
                            Text(stringResource(R.string.auto_assign), color = colors.accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.cast_roster),
                                color = colors.textPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onRescan, enabled = !scanning && !analysis.running) {
                                Text(stringResource(if (scanning) R.string.rescanning else R.string.rescan_cast), color = colors.accent)
                            }
                        }
                        val hint = when {
                            voices.isEmpty() -> if (usesRecordings) R.string.record_first else R.string.setup_engine
                            voices.size == 1 -> R.string.one_voice_only
                            usesRecordings -> R.string.cast_recordings
                            voices.any { MiliVoice.fromId(it.id) != null } -> R.string.mili_hint
                            else -> R.string.cast_dual
                        }
                        Text(stringResource(hint), color = colors.textSecondary, fontSize = 12.sp)
                    }
                }
            }

            item(key = "director") {
                DirectorPanel(book, directorPacks, analysis, scanning, allNamed.isNotEmpty(), onAnalyze, onPauseAnalysis, onDirectorModels)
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
                                text = stringResource(R.string.cast_count),
                                modifier = Modifier.weight(1f, fill = false),
                                color = colors.textPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = colors.accentSoft
                            ) {
                                Text(
                                    text = sliderTopX.toString(),
                                    color = colors.accent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                )
                            }
                        }
                        val explain = when (sliderTopX) {
                            1 -> stringResource(R.string.narrator_only)
                            else -> pluralStringResource(R.plurals.cast_layout, sliderTopX - 1, sliderTopX - 1)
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
                        text = stringResource(R.string.minor_characters, restCount),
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
                    text = stringResource(R.string.apply_cast),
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
                usesRecordings = usesRecordings,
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
        "FEMALE" -> stringResource(R.string.female_badge)
        "MALE" -> stringResource(R.string.male_badge)
        else -> stringResource(R.string.narrator_badge)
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
                            modifier = Modifier.weight(1f, fill = false),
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
                        pluralStringResource(R.plurals.character_stats, character.dialogueCount, character.rankOrder, character.dialogueCount, character.roleSummary)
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
                            text = assignedVoice?.customName ?: stringResource(R.string.choose_voice),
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

                if (assignedVoice != null && assignedVoice.cleanWavPath.isNotBlank()) {
                    val isPlaying = playingPreviewPath == assignedVoice.cleanWavPath
                    IconButton(onClick = onPlayAssignedVoice, modifier = Modifier.size(32.dp)) {
                        Icon(
                            if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(R.string.preview_voice),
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
                                text = stringResource(R.string.role_summary, character.roleSummary),
                                color = colors.textSecondary,
                                fontSize = 11.5.sp
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.sample_line, character.sampleLine),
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
    usesRecordings: Boolean,
    voices: List<VoiceProfileEntity>,
    playingPreviewPath: String?,
    onSelectVoice: (String) -> Unit,
    onTogglePreview: (String) -> Unit,
    onGoRecordNewVoice: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    var filter by remember { mutableStateOf("RECOMMEND") } // RECOMMEND | ALL | FEMALE | MALE

    val displayedVoices = remember(voices, filter, targetCharacter.gender) {
        when (filter) {
            "FEMALE", "MALE" -> voices.filter { it.gender == filter }
            "RECOMMEND" -> voices.sortedByDescending { it.gender == targetCharacter.gender }
            else -> voices
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp)
    ) {
        Text(
            text = stringResource(R.string.choose_voice_for, targetCharacter.canonicalName),
            color = colors.textPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = stringResource(R.string.voice_match_hint),
            color = colors.textSecondary,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(12.dp))

        if (usesRecordings) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "RECOMMEND" to stringResource(R.string.suggested),
                "ALL" to stringResource(R.string.all_voices),
                "FEMALE" to stringResource(R.string.female_voice),
                "MALE" to stringResource(R.string.male_voice)
            ).forEach { (k, label) ->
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
                text = stringResource(if (usesRecordings) R.string.no_matching_voices else R.string.setup_engine),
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
                                    Text(stringResource(R.string.builtin_initial), color = colors.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            } else {
                                IconButton(
                                    onClick = { onTogglePreview(v.cleanWavPath) },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        if (playingPreviewPath == v.cleanWavPath) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                        stringResource(R.string.preview),
                                        tint = colors.accent
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = v.customName,
                                        modifier = Modifier.weight(1f, fill = false),
                                        color = colors.textPrimary,
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    val srcTag = when {
                                        isBuiltInVoice -> stringResource(R.string.built_in)
                                        v.sourceType == "IMPORT" -> stringResource(R.string.imported)
                                        else -> stringResource(R.string.recorded)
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
                                        Text(stringResource(R.string.matched), color = colors.accent, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                val g = when (v.gender) {
                                    "FEMALE" -> stringResource(R.string.female_voice)
                                    "MALE" -> stringResource(R.string.male_voice)
                                    else -> stringResource(R.string.narrator_neutral)
                                }
                                val sub = if (MiliVoice.fromId(v.id) != null) stringResource(R.string.mili_details, g)
                                else if (isBuiltInVoice) stringResource(R.string.builtin_details, g) else stringResource(R.string.voice_duration, v.durationSec, g)
                                Text(sub, color = colors.textSecondary, fontSize = 11.5.sp)
                            }
                            if (selected) {
                                Icon(Icons.Rounded.Check, stringResource(R.string.voice_selected), tint = colors.accent, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }

        if (usesRecordings) {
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
                    Text(stringResource(R.string.record_and_assign), color = colors.accent, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun DirectorPanel(
    book: BookEntity,
    packs: List<ModelPackUiState>,
    status: AnalysisState,
    scanning: Boolean,
    hasCast: Boolean,
    onAnalyze: (DirectorModel?) -> Unit,
    onPause: () -> Unit,
    onDirectorModels: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    val available = packs.filter { it.isDownloaded }
    val forBook = status.bookId == book.id
    val name = packs.firstOrNull { it.id == book.castAnalysisMode }
    var choice by remember(book.id, available.map { it.id }, hasCast, if (forBook) status.mode else null) {
        val previous = if (forBook) status.mode else book.castAnalysisMode
        val installed = available.firstOrNull { it.id == previous } ?: available.firstOrNull()
        mutableStateOf(if (hasCast && previous != BookScriptStore.RULES) installed?.id else null)
    }
    Surface(
        shape = RoundedCornerShape(18.dp), color = colors.surface,
        border = BorderStroke(0.75.dp, colors.hairline), modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.pack_director), modifier = Modifier.weight(1f),
                    color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = onDirectorModels) {
                    Text(stringResource(R.string.director_models), color = colors.accent)
                }
            }
            if (name != null || book.castAnalysisMode == BookScriptStore.RULES) {
                Text(stringResource(R.string.director_ready_script, stringResource(name?.titleRes ?: R.string.cast_fast)),
                    color = colors.accent, fontSize = 13.sp)
            }
            Text(stringResource(when {
                !hasCast -> R.string.director_no_cast
                available.isEmpty() -> R.string.director_install
                else -> R.string.director_use
            }), color = colors.textSecondary, fontSize = 12.sp)
            if (status.running && !forBook) {
                Text(stringResource(R.string.director_busy), color = colors.textSecondary)
            } else {
                if (!status.running && hasCast && available.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (pack in available) {
                            FilterChip(choice == pack.id, onClick = { choice = pack.id },
                                label = { Text(stringResource(pack.titleRes)) })
                        }
                        FilterChip(choice == null, onClick = { choice = null }, label = { Text(stringResource(R.string.cast_fast)) })
                    }
                }
                if (forBook && status.running) {
                    val current = packs.firstOrNull { it.id == status.mode }
                    Text(stringResource(current?.titleRes ?: R.string.cast_fast), color = colors.textPrimary, fontSize = 13.sp)
                    LinearProgressIndicator(progress = { status.done.toFloat() / book.totalChapters.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth(), color = colors.accent)
                    Text(stringResource(R.string.director_progress, status.done, book.totalChapters), color = colors.textSecondary)
                    TextButton(onClick = onPause) { Text(stringResource(R.string.pause)) }
                } else {
                    val paused = forBook && status.mode == (choice ?: BookScriptStore.RULES) && status.done < book.totalChapters
                    if (paused && status.done > 0) {
                        Text(stringResource(R.string.director_progress, status.done, book.totalChapters), color = colors.textSecondary)
                    }
                    if (forBook && status.failed && status.mode == (choice ?: BookScriptStore.RULES)) Text(stringResource(R.string.director_failed), color = colors.textSecondary)
                    Button(
                        enabled = !scanning && (choice ?: BookScriptStore.RULES) != book.castAnalysisMode,
                        onClick = { onAnalyze(DirectorModel.entries.firstOrNull { it.id == choice }) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(when {
                            paused -> R.string.resume
                            choice == null -> R.string.director_start_rules
                            else -> R.string.director_start
                        }))
                    }
                }
            }
        }
    }
}
