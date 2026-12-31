package com.voiceread.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voiceread.app.R
import com.voiceread.tts.MiliVoice
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.service.RecorderUiState
import com.voiceread.app.ui.components.FluidWaveformBars
import com.voiceread.app.ui.theme.LocalVoiceReadColors
import kotlinx.coroutines.launch
import kotlin.math.abs

data class PendingPurifiedDraft(
    val voiceId: String,
    val dirPath: String,
    val cleanWavPath: String,
    val rawWavPath: String,
    val refText: String,
    val detectedGender: String,
    val f0MedianHz: Float,
    val durationSec: Float,
    val sourceType: String
)

@Composable
fun VoiceStudioScreen(
    voices: List<VoiceProfileEntity>,
    builtInVoices: List<VoiceProfileEntity> = emptyList(),
    recorderState: RecorderUiState,
    isFloatingBallActive: Boolean,
    defaultFullbandRaw: Boolean,
    isPurifying: Boolean,
    pendingDraft: PendingPurifiedDraft?,
    playingPreviewPath: String?,
    onStartInternalRecord: () -> Unit,
    onStartMicRecord: () -> Unit,
    onToggleFloatingBall: (preferInternal: Boolean) -> Unit,
    onStopRecord: () -> Unit,
    onImportAudioFile: () -> Unit,
    onTogglePreviewAudio: (String) -> Unit,
    onSaveDraftVoice: (PendingPurifiedDraft, String, String, String, Boolean) -> Unit,
    onDiscardDraft: () -> Unit,
    onEditVoiceMeta: (String, String, String, String) -> Unit,
    onDeleteVoice: (VoiceProfileEntity) -> Unit,
    modifier: Modifier = Modifier,
    onVideoImport: () -> Unit = {}
) {
    val colors = LocalVoiceReadColors.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    // 0 = 手机内录, 1 = 麦克风, 2 = 导入文件（顶部三按钮 + 下方采集卡片全区域支持探探式左右划动翻页）
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
    var editingVoice by remember { mutableStateOf<VoiceProfileEntity?>(null) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(horizontal = 20.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 114.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column {
                Text(
                    text = stringResource(R.string.studio_title),
                    color = colors.textPrimary,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.6).sp
                )
                Text(
                    text = stringResource(R.string.studio_tagline),
                    color = colors.textSecondary,
                    fontSize = 12.5.sp
                )
            }
        }

        item(key = "video-import") {
            Surface(
                onClick = onVideoImport, enabled = !recorderState.isRecording && !isPurifying,
                shape = RoundedCornerShape(18.dp), color = colors.accentSoft,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.video_title), color = colors.accent,
                            fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text(stringResource(R.string.video_summary), color = colors.textSecondary,
                            fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    Text("›", modifier = Modifier.padding(start = 8.dp), color = colors.accent, fontSize = 24.sp)
                }
            }
        }

        // 顶部三态切换胶囊（同时支持点击 + 区域内左右划动翻页）
        item {
            var barDragAccum by remember { mutableStateOf(0f) }
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = colors.surfaceElevated,
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(pagerState) {
                        detectHorizontalDragGestures(
                            onDragStart = { barDragAccum = 0f },
                            onHorizontalDrag = { _, dragAmount -> barDragAccum += dragAmount },
                            onDragEnd = {
                                val threshold = 48f
                                val target = when {
                                    barDragAccum < -threshold -> (pagerState.currentPage + 1).coerceAtMost(2)
                                    barDragAccum > threshold -> (pagerState.currentPage - 1).coerceAtLeast(0)
                                    else -> pagerState.currentPage
                                }
                                if (target != pagerState.currentPage) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    scope.launch { pagerState.animateScrollToPage(target) }
                                }
                                barDragAccum = 0f
                            }
                        )
                    }
            ) {
                Row(
                    modifier = Modifier.padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val modes = listOf(stringResource(R.string.internal_audio), stringResource(R.string.microphone), stringResource(R.string.import_file))
                    modes.forEachIndexed { idx, label ->
                        val active = pagerState.currentPage == idx
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) colors.surface else Color.Transparent,
                            shadowElevation = if (active) 2.dp else 0.dp,
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    scope.launch { pagerState.animateScrollToPage(idx) }
                                }
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(vertical = 9.dp)
                            ) {
                                Text(
                                    text = label,
                                    color = if (active) colors.textPrimary else colors.textSecondary,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }
        }

        // 探探式跟手左右划动翻页采集卡片（带轻盈倾角、景深缩放与渐变过渡）
        item {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                HorizontalPager(
                    state = pagerState,
                    pageSpacing = 12.dp,
                    modifier = Modifier.fillMaxWidth()
                ) { page ->
                    val pageOffset = (pagerState.currentPage - page) + pagerState.currentPageOffsetFraction
                    val absOffset = abs(pageOffset).coerceIn(0f, 1f)

                    CaptureModeCard(
                        page = page,
                        recorderState = recorderState,
                        isFloatingBallActive = isFloatingBallActive,
                        isPurifying = isPurifying,
                        onStartInternal = onStartInternalRecord,
                        onStartMic = onStartMicRecord,
                        onStopRecord = onStopRecord,
                        onImportAudio = onImportAudioFile,
                        onToggleFloatingBall = { onToggleFloatingBall(page == 0) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer {
                                val scale = 1f - 0.055f * absOffset
                                scaleX = scale
                                scaleY = scale
                                rotationZ = -pageOffset * 3.8f
                                alpha = 1f - 0.32f * absOffset
                            }
                    )
                }

                Spacer(Modifier.height(10.dp))
                // 底部三点翻页指示器
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    repeat(3) { idx ->
                        val active = pagerState.currentPage == idx
                        Box(
                            modifier = Modifier
                                .height(5.dp)
                                .width(if (active) 18.dp else 6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (active) colors.accent else colors.hairline)
                        )
                    }
                }
            }
        }

        // 刻录完成后弹出：AB 试听 + 24kHz 原声/降噪选择 + 自定义命名与性别确认
        item {
            AnimatedVisibility(visible = pendingDraft != null) {
                pendingDraft?.let { draft ->
                    DraftSaveCard(
                        draft = draft,
                        defaultFullbandRaw = defaultFullbandRaw,
                        playingPreviewPath = playingPreviewPath,
                        onTogglePreview = onTogglePreviewAudio,
                        onSave = { name, gender, refText, useFullband ->
                            onSaveDraftVoice(draft, name, gender, refText, useFullband)
                        },
                        onDiscard = onDiscardDraft
                    )
                }
            }
        }

        // 1. 预置离线精调原声（真 BERT 双女声，独立分区展示）
        if (builtInVoices.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.builtin_count, builtInVoices.size),
                        color = colors.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.ready_offline),
                        modifier = Modifier.weight(1f, fill = false),
                        color = colors.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            items(builtInVoices, key = { "builtin_${it.id}" }) { voice ->
                BuiltInVoiceItemCard(voice = voice)
            }
        }

        // 2. 本地录制声线 vs 3. 本地上传/导入声线（分区清晰隔离）
        val recordedVoices = voices.filter { !it.isBuiltIn && it.sourceType != "IMPORT" && it.sourceType != "BUILTIN" }
        val importedVoices = voices.filter { !it.isBuiltIn && it.sourceType == "IMPORT" }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.recorded_count, recordedVoices.size),
                    color = colors.textPrimary,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.recording_sources),
                    modifier = Modifier.weight(1f, fill = false),
                    color = colors.textSecondary,
                    fontSize = 12.sp
                )
            }
        }

        if (recordedVoices.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.recorded_empty),
                        color = colors.textSecondary,
                        fontSize = 12.5.sp,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(recordedVoices, key = { it.id }) { voice ->
                VoiceLibraryItemCard(
                    voice = voice,
                    isPlaying = playingPreviewPath == voice.cleanWavPath,
                    onPlayToggle = { onTogglePreviewAudio(voice.cleanWavPath) },
                    onEdit = { editingVoice = voice },
                    onDelete = { onDeleteVoice(voice) }
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.imported_count, importedVoices.size),
                    color = colors.textPrimary,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.import_sources),
                    modifier = Modifier.weight(1f, fill = false),
                    color = colors.textSecondary,
                    fontSize = 12.sp
                )
            }
        }

        if (importedVoices.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.imported_empty),
                        color = colors.textSecondary,
                        fontSize = 12.5.sp,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(importedVoices, key = { it.id }) { voice ->
                VoiceLibraryItemCard(
                    voice = voice,
                    isPlaying = playingPreviewPath == voice.cleanWavPath,
                    onPlayToggle = { onTogglePreviewAudio(voice.cleanWavPath) },
                    onEdit = { editingVoice = voice },
                    onDelete = { onDeleteVoice(voice) }
                )
            }
        }
    }

    editingVoice?.let { target ->
        EditVoiceDialog(
            voice = target,
            onDismiss = { editingVoice = null },
            onConfirm = { newName, newGender, newRefText ->
                onEditVoiceMeta(target.id, newName, newGender, newRefText)
                editingVoice = null
            }
        )
    }
}

@Composable
private fun CaptureModeCard(
    page: Int,
    recorderState: RecorderUiState,
    isFloatingBallActive: Boolean,
    isPurifying: Boolean,
    onStartInternal: () -> Unit,
    onStartMic: () -> Unit,
    onStopRecord: () -> Unit,
    onImportAudio: () -> Unit,
    onToggleFloatingBall: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVoiceReadColors.current
    val haptics = LocalHapticFeedback.current

    val title = when (page) {
        0 -> stringResource(R.string.internal_title)
        1 -> stringResource(R.string.mic_title)
        else -> stringResource(R.string.import_title)
    }
    val hint = when (page) {
        0 -> stringResource(R.string.internal_description)
        1 -> stringResource(R.string.mic_description)
        else -> stringResource(R.string.import_description)
    }
    val btnColor by animateColorAsState(
        targetValue = when {
            recorderState.isRecording -> Color(0xFFEF4444)
            page == 0 -> colors.accent
            page == 1 -> Color(0xFFE11D48)
            else -> colors.accent
        },
        label = "captureBtn"
    )

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = colors.surface,
        border = BorderStroke(0.8.dp, colors.hairline),
        shadowElevation = 3.dp,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = hint,
                color = colors.textSecondary,
                fontSize = 12.5.sp,
                lineHeight = 18.sp
            )
            Spacer(Modifier.height(16.dp))

            FluidWaveformBars(
                level = recorderState.liveLevel,
                isActive = recorderState.isRecording,
                barColor = if (recorderState.isRecording) Color(0xFFEF4444) else colors.accent,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            )

            Spacer(Modifier.height(14.dp))

            if (isPurifying) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 12.dp)
                ) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.purifying_voice),
                        color = colors.accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(74.dp)
                        .clip(CircleShape)
                        .background(btnColor.copy(alpha = 0.14f))
                        .padding(7.dp)
                        .clip(CircleShape)
                        .background(btnColor)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            when {
                                recorderState.isRecording -> onStopRecord()
                                page == 0 -> onStartInternal()
                                page == 1 -> onStartMic()
                                else -> onImportAudio()
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            recorderState.isRecording -> Icons.Rounded.Stop
                            page == 0 -> Icons.Rounded.Hearing
                            page == 1 -> Icons.Rounded.Mic
                            else -> Icons.Rounded.AudioFile
                        },
                        contentDescription = title,
                        tint = Color.White,
                        modifier = Modifier.size(30.dp)
                    )
                }

                Spacer(Modifier.height(10.dp))
                val statusLine = when {
                    recorderState.isRecording -> {
                        val secStr = stringResource(R.string.recorder_time, recorderState.elapsedSec, recorderState.maxSec)
                        val sig = if (recorderState.isSignalDetected) stringResource(R.string.signal_detected) else stringResource(R.string.waiting_signal)
                        "$secStr  ·  $sig"
                    }
                    page == 2 -> stringResource(R.string.choose_media_hint)
                    recorderState.errorDetail != null -> stringResource(recorderState.statusRes, recorderState.errorDetail)
                    else -> stringResource(recorderState.statusRes)
                }
                Text(
                    text = statusLine,
                    color = if (recorderState.lastCaptureSilentWarning) Color(0xFFD97706) else colors.textSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = if (recorderState.isRecording) FontWeight.SemiBold else FontWeight.Normal
                )

                if (page == 0 || page == 1) {
                    Spacer(Modifier.height(16.dp))
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (isFloatingBallActive) colors.accentSoft else colors.surfaceElevated,
                        border = BorderStroke(
                            1.dp,
                            if (isFloatingBallActive) colors.accent else colors.hairline
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleFloatingBall()
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.PictureInPictureAlt,
                                contentDescription = null,
                                tint = if (isFloatingBallActive) colors.accent else colors.textPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (isFloatingBallActive) stringResource(R.string.overlay_active) else stringResource(R.string.show_overlay),
                                color = if (isFloatingBallActive) colors.accent else colors.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftSaveCard(
    draft: PendingPurifiedDraft,
    defaultFullbandRaw: Boolean,
    playingPreviewPath: String?,
    onTogglePreview: (String) -> Unit,
    onSave: (String, String, String, Boolean) -> Unit,
    onDiscard: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    val gLabel = stringResource(when (draft.detectedGender) {
        "FEMALE" -> R.string.female
        "MALE" -> R.string.male
        else -> R.string.custom_voice_label
    })
    val defaultName = stringResource(R.string.default_voice_name, gLabel, (draft.voiceId.hashCode() and 0xFF) % 99 + 1)
    val fallbackName = stringResource(R.string.custom_voice)
    val pitch = if (draft.f0MedianHz > 0) "${draft.f0MedianHz.toInt()} Hz · " else ""
    var customName by remember(draft.voiceId) { mutableStateOf(defaultName) }
    var selectedGender by remember(draft.voiceId) { mutableStateOf(draft.detectedGender) }
    var refText by remember(draft.voiceId) { mutableStateOf(draft.refText) }
    var useFullbandRaw by remember(draft.voiceId) { mutableStateOf(defaultFullbandRaw) }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = colors.surface,
        border = BorderStroke(1.2.dp, colors.accent.copy(alpha = 0.55f)),
        shadowElevation = 4.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.GraphicEq, null, tint = colors.accent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.voice_ready),
                    color = colors.accent,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(12.dp))

            // AB 试听对比按钮
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                val playingClean = playingPreviewPath == draft.cleanWavPath
                val playingRaw = playingPreviewPath == draft.rawWavPath
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (playingClean) colors.accent else colors.accentSoft,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onTogglePreview(draft.cleanWavPath) }
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (playingClean) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            null,
                            tint = if (playingClean) Color.White else colors.accent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.preview_denoised, draft.durationSec),
                            color = if (playingClean) Color.White else colors.accent,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (playingRaw) colors.textPrimary else colors.surfaceElevated,
                    modifier = Modifier
                        .weight(0.85f)
                        .clickable { onTogglePreview(draft.rawWavPath) }
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (playingRaw) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            null,
                            tint = if (playingRaw) Color.White else colors.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = stringResource(R.string.preview_original),
                            color = if (playingRaw) Color.White else colors.textSecondary,
                            fontSize = 12.5.sp
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.choose_track),
                color = colors.textSecondary,
                fontSize = 11.5.sp
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (useFullbandRaw) colors.accent else colors.surfaceElevated,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { useFullbandRaw = true }
                ) {
                    Text(
                        text = stringResource(R.string.original_option),
                        color = if (useFullbandRaw) Color.White else colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (!useFullbandRaw) colors.accent else colors.surfaceElevated,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { useFullbandRaw = false }
                ) {
                    Text(
                        text = stringResource(R.string.denoised_option),
                        color = if (!useFullbandRaw) Color.White else colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = customName,
                onValueChange = { customName = it },
                label = { Text(stringResource(R.string.voice_name_hint)) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.pitch_confirmation, pitch),
                color = colors.textSecondary,
                fontSize = 11.5.sp
            )
            Spacer(Modifier.height(6.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "FEMALE" to stringResource(R.string.female_voice),
                    "MALE" to stringResource(R.string.male_voice),
                    "NEUTRAL" to stringResource(R.string.neutral_narrator)
                ).forEach { (code, label) ->
                    val chosen = selectedGender == code
                    val badgeColor = when (code) {
                        "FEMALE" -> colors.femaleBadge
                        "MALE" -> colors.maleBadge
                        else -> colors.accent
                    }
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (chosen) badgeColor else colors.surfaceElevated,
                        modifier = Modifier.clickable { selectedGender = code }
                    ) {
                        Text(
                            text = label,
                            color = if (chosen) Color.White else colors.textSecondary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = refText,
                onValueChange = { refText = it },
                label = { Text(stringResource(R.string.transcript_hint)) },
                maxLines = 2,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDiscard) {
                    Text(stringResource(R.string.discard), color = colors.textSecondary)
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = colors.accent,
                    modifier = Modifier.clickable {
                        onSave(customName.trim().ifEmpty { fallbackName }, selectedGender, refText.trim(), useFullbandRaw)
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Check, null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(stringResource(R.string.save_voice), color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun BuiltInVoiceItemCard(voice: VoiceProfileEntity) {
    val colors = LocalVoiceReadColors.current
    val mili = MiliVoice.fromId(voice.id)
    val sidLabel = if (mili != null) "Mili" else if (voice.id.endsWith("sid1")) "SID 1" else "SID 0"
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.accentSoft.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(colors.accent.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = voice.customName.take(1),
                    color = colors.accent,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = voice.customName,
                        modifier = Modifier.weight(1f, fill = false),
                        color = colors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.accent.copy(alpha = 0.16f)
                    ) {
                        Text(
                            text = stringResource(R.string.builtin_id, sidLabel),
                            color = colors.accent,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = if (mili == null) stringResource(R.string.builtin_audio_details) else
                        stringResource(R.string.mili_details, stringResource(when (mili) {
                            MiliVoice.LINXI -> R.string.narrator
                            MiliVoice.SUQING -> R.string.female
                            MiliVoice.LUCHUAN -> R.string.male
                        })),
                    color = colors.textSecondary,
                    fontSize = 11.5.sp
                )
            }
        }
    }
}

@Composable
private fun VoiceLibraryItemCard(
    voice: VoiceProfileEntity,
    isPlaying: Boolean,
    onPlayToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    val badgeColor = when (voice.gender) {
        "FEMALE" -> colors.femaleBadge
        "MALE" -> colors.maleBadge
        else -> colors.accent
    }
    val genderText = when (voice.gender) {
        "FEMALE" -> stringResource(R.string.female_voice)
        "MALE" -> stringResource(R.string.male_voice)
        else -> stringResource(R.string.narrator_neutral)
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, colors.hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(badgeColor.copy(alpha = 0.14f))
                    .clickable(onClick = onPlayToggle),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(R.string.preview),
                    tint = badgeColor,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = voice.customName,
                        modifier = Modifier.weight(1f, fill = false),
                        color = colors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = badgeColor.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = genderText,
                            color = badgeColor,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(Modifier.height(3.dp))
                val latentsReady = voice.spkEmbPath.isNotBlank()
                Text(
                    text = stringResource(R.string.voice_duration, voice.durationSec, stringResource(if (latentsReady) R.string.voiceprint_ready else R.string.voiceprint_pending)),
                    color = colors.textSecondary,
                    fontSize = 11.5.sp
                )
            }
            IconButton(onClick = onEdit, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Edit, stringResource(R.string.rename), tint = colors.textSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.delete), tint = colors.textSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun EditVoiceDialog(
    voice: VoiceProfileEntity,
    onDismiss: () -> Unit,
    onConfirm: (String, String, String) -> Unit
) {
    val colors = LocalVoiceReadColors.current
    var name by remember { mutableStateOf(voice.customName) }
    var gender by remember { mutableStateOf(voice.gender) }
    var refText by remember { mutableStateOf(voice.refText) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.edit_voice)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.voice_name)) },
                    singleLine = true
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        "FEMALE" to stringResource(R.string.female_voice),
                        "MALE" to stringResource(R.string.male_voice),
                        "NEUTRAL" to stringResource(R.string.neutral_voice)
                    ).forEach { (code, label) ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (gender == code) colors.accent else colors.surfaceElevated,
                            modifier = Modifier.clickable { gender = code }
                        ) {
                            Text(
                                text = label,
                                color = if (gender == code) Color.White else colors.textPrimary,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = refText,
                    onValueChange = { refText = it },
                    label = { Text(stringResource(R.string.transcript)) },
                    maxLines = 2
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name.trim().ifEmpty { voice.customName }, gender, refText.trim()) }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}
