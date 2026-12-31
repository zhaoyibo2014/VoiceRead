package com.voiceread.app.ui.screens

import android.os.Debug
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.heightIn
import com.voiceread.cast.DirectorModel
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voiceread.app.R
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.app.service.ModelPackCategory
import com.voiceread.app.service.ModelPackUiState
import com.voiceread.app.ui.theme.LocalVoiceReadColors

// Upstream size labels use ASCII decimals and may include an approximate prefix.
internal fun String.localizedSize(locale: java.util.Locale): String =
    replace('.', java.text.DecimalFormatSymbols.getInstance(locale).decimalSeparator)

@Composable
internal fun ModelPackUiState.displaySizeLabel(): String = sizeLabel.localizedSize(LocalConfiguration.current.locales[0])

internal enum class ModelGroup(val title: Int, val hint: Int) {
    SPEECH(R.string.speech_section, R.string.speech_hint),
    DIRECTOR(R.string.pack_director, R.string.pack_director_details),
    RECORDING(R.string.recording_section, R.string.recording_hint);

    companion object {
        fun of(category: ModelPackCategory) = when (category) {
            ModelPackCategory.TTS_CORE -> SPEECH
            ModelPackCategory.AI_DIRECTOR -> DIRECTOR
            ModelPackCategory.AUDIO_PURIFY, ModelPackCategory.ASR_ICL -> RECORDING
        }
    }
}

@Composable
internal fun ModelHubScreen(
    group: ModelGroup,
    onGroup: (ModelGroup) -> Unit,
    mirrorEnabled: Boolean,
    packs: List<ModelPackUiState>,
    activeTtsEngineId: String,
    ttsProcessAlive: Boolean,
    audioCacheBytes: Long,
    onToggleMirror: (Boolean) -> Unit,
    onSelectTtsEngine: (String) -> Unit,
    onDownloadPack: (String) -> Unit,
    onDeletePack: (String) -> Unit,
    onReleaseTtsMemory: () -> Unit,
    onClearAudioCache: () -> Unit,
    modifier: Modifier = Modifier,
    onImportLocalPack: (String) -> Unit = {}
) {
    val colors = LocalVoiceReadColors.current
    var useMirror by remember { mutableStateOf(mirrorEnabled) }
    val mainPssMb = remember(group, ttsProcessAlive) {
        runCatching {
            val mi = Debug.MemoryInfo()
            Debug.getMemoryInfo(mi)
            (mi.totalPss / 1024).takeIf { it > 0 }
        }.getOrNull()
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(horizontal = 20.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 110.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text(
                    text = stringResource(R.string.models_title),
                    modifier = Modifier.semantics { heading() },
                    color = colors.textPrimary,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp
                )
                Text(
                    text = stringResource(R.string.models_tagline),
                    color = colors.textSecondary,
                    fontSize = 12.sp
                )
            }
        }

        item(key = "model-sections") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth().selectableGroup().clip(RoundedCornerShape(16.dp))
                        .background(colors.surface).padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ModelGroup.entries.forEach { section ->
                        val selected = group == section
                        Box(
                            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                                .background(if (selected) colors.accent else Color.Transparent)
                                .selectable(selected, role = Role.Tab) { onGroup(section) }
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(stringResource(section.title),
                                color = if (selected) Color.White else colors.textSecondary,
                                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                        }
                    }
                }
                Text(stringResource(group.hint), color = colors.textSecondary, fontSize = 13.sp, lineHeight = 19.sp)
            }
        }
        items(packs.filter { ModelGroup.of(it.category) == group }, key = { it.id }) { pack ->
            val isActiveEngine = pack.category == ModelPackCategory.TTS_CORE && pack.id == activeTtsEngineId && pack.isDownloaded
            ModelPackCard(
                pack = pack,
                isActiveEngine = isActiveEngine,
                onSelectEngine = { onSelectTtsEngine(pack.id) },
                onDownload = {
                    if (pack.isLocalImportOnly) onImportLocalPack(pack.id) else onDownloadPack(pack.id)
                },
                onDelete = { onDeletePack(pack.id) }
            )
        }

        // 国内加速镜像切换
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.hairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.use_mirror), color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text(stringResource(R.string.mirror_hint), color = colors.textSecondary, fontSize = 11.5.sp)
                    }
                    Switch(
                        checked = useMirror,
                        onCheckedChange = {
                            useMirror = it
                            onToggleMirror(it)
                        }
                    )
                }
            }
        }

        if (group == ModelGroup.SPEECH) item {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.hairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Memory, null, tint = colors.accent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.memory_status), color = colors.textPrimary, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.height(10.dp))
                    val activePack = packs.find { it.id == activeTtsEngineId && it.isDownloaded &&
                        it.category == ModelPackCategory.TTS_CORE }
                    val cacheLabel = if (audioCacheBytes < 1024L * 1024L) {
                        if (audioCacheBytes == 0L) "0 MB" else "${(audioCacheBytes / 1024L).coerceAtLeast(1L)} KB"
                    } else {
                        String.format(LocalConfiguration.current.locales[0], "%.1f MB", audioCacheBytes / (1024.0 * 1024.0))
                    }
                    if (mainPssMb != null) MemoryRow(stringResource(R.string.process_main), "$mainPssMb MB", colors.accent)
                    if (activePack != null) MemoryRow(stringResource(R.string.active_engine),
                        stringResource(activePack.titleRes), colors.accent)
                    MemoryRow(
                        stringResource(R.string.process_tts),
                        if (ttsProcessAlive) stringResource(R.string.engine_running) else stringResource(R.string.engine_unloaded),
                        if (ttsProcessAlive) Color(0xFFF59E0B) else Color(0xFF10B981)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.chapter_cache), color = colors.textSecondary, fontSize = 12.5.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(cacheLabel, color = colors.textPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            if (audioCacheBytes > 0L) {
                                Spacer(Modifier.width(8.dp))
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = colors.surfaceElevated,
                                    modifier = Modifier.clickable(onClick = onClearAudioCache)
                                ) {
                                    Text(
                                        text = stringResource(R.string.clear),
                                        color = colors.accent,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                    if (ttsProcessAlive) {
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = colors.accentSoft,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onReleaseTtsMemory)
                        ) {
                            Row(
                                modifier = Modifier.padding(vertical = 10.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.CleaningServices, null, tint = colors.accent, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.stop_engine), color = colors.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryRow(name: String, value: String, valueColor: Color) {
    val colors = LocalVoiceReadColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(name, color = colors.textSecondary, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Text(
            value, color = valueColor, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f), textAlign = TextAlign.End
        )
    }
}

@Composable
private fun ModelPackCard(
    pack: ModelPackUiState,
    isActiveEngine: Boolean,
    onSelectEngine: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    val recommended = pack.id == DirectorModel.STANDARD.id
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = BorderStroke(if (isActiveEngine) 1.2.dp else 0.75.dp, if (isActiveEngine) colors.accent else colors.hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(pack.titleRes), modifier = Modifier.weight(1f, fill = false), color = colors.textPrimary, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(6.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (pack.isRequired || recommended) colors.accentSoft else colors.surfaceElevated
                        ) {
                            Text(
                                text = stringResource(when {
                                    pack.id == ModelDownloadManager.PACK_TTS_MILI -> R.string.built_in
                                    recommended -> R.string.director_recommended
                                    pack.isRequired -> R.string.core
                                    else -> R.string.optional
                                }),
                                color = if (pack.isRequired || recommended) colors.accent else colors.textSecondary,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(stringResource(pack.subtitleRes), color = colors.textSecondary, fontSize = 12.sp, lineHeight = 17.sp)
                }
            }

            Spacer(Modifier.height(10.dp))

            if (pack.isDownloading) {
                LinearProgressIndicator(
                    progress = { pack.progress },
                    color = colors.accent,
                    trackColor = colors.surfaceElevated,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.downloading, (pack.progress * 100).toInt(), pack.displaySizeLabel()),
                    color = colors.accent,
                    fontSize = 11.5.sp
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = pack.error ?: if (pack.isLocalImportOnly) "ZIP" else stringResource(R.string.pack_size, pack.displaySizeLabel()),
                        color = if (pack.error != null) Color(0xFFDC2626) else colors.textSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                    if (pack.isDownloaded) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (pack.category == ModelPackCategory.TTS_CORE) {
                                if (isActiveEngine) {
                                    Icon(Icons.Rounded.CheckCircle, null, tint = Color(0xFF10B981), modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.active), color = Color(0xFF10B981), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                } else {
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = colors.accentSoft,
                                        modifier = Modifier.clickable(onClick = onSelectEngine)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.use_model),
                                            color = colors.accent,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                        )
                                    }
                                }
                            } else {
                                Icon(Icons.Rounded.CheckCircle, null, tint = Color(0xFF10B981), modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.ready_offline), color = Color(0xFF10B981), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                            if (pack.id != ModelDownloadManager.PACK_TTS_MILI) IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.delete_model), tint = colors.textSecondary, modifier = Modifier.size(18.dp))
                            }
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = colors.accent,
                            modifier = Modifier.clickable(onClick = onDownload)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    if (pack.isLocalImportOnly) Icons.Rounded.FolderOpen else Icons.Rounded.Download,
                                    null,
                                    tint = Color.White,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (pack.isLocalImportOnly) stringResource(R.string.import_zip) else stringResource(R.string.download),
                                    color = Color.White,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
