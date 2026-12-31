package com.voiceread.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.voiceread.app.R
import com.voiceread.app.VideoImport
import com.voiceread.app.service.*
import com.voiceread.app.ui.theme.LocalVoiceReadColors

@Composable
internal fun VideoImportDialog(
    batch: VideoImport, packs: List<ModelPackUiState>, recorder: RecorderUiState,
    previewPath: String?, onChoose: () -> Unit, onCapture: (VideoLink) -> Unit,
    onStop: () -> Unit, onCancelCapture: () -> Unit, onPreview: (String) -> Unit, stopPreview: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    var confirm by remember { mutableStateOf(false) }
    val remaining = batch.voices.count { !it.saved }
    fun dismiss() {
        if (batch.saving) return
        stopPreview()
        if (recorder.isRecording || batch.awaitingPlayback) onCancelCapture()
        batch.close()
    }
    fun requestClose() {
        if (batch.saving) return
        if (remaining > 0 || batch.running || recorder.isRecording) confirm = true else dismiss()
    }
    Dialog(onDismissRequest = ::requestClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = ::requestClose, enabled = !batch.saving) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back), tint = colors.textPrimary)
                    }
                    Text(stringResource(R.string.video_title), fontWeight = FontWeight.Bold,
                        fontSize = 20.sp, color = colors.textPrimary)
                }
                if (batch.error != 0) Text(stringResource(batch.error), color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 8.dp))
                when {
                    recorder.isRecording || batch.awaitingPlayback -> {
                        Spacer(Modifier.height(40.dp))
                        Text(stringResource(R.string.video_capturing, recorder.elapsedSec.toInt()), color = colors.textPrimary)
                        Text(stringResource(if (recorder.isSignalDetected) R.string.signal_detected else R.string.waiting_signal),
                            color = colors.textSecondary, modifier = Modifier.padding(vertical = 18.dp))
                        Button(onClick = onStop) { Text(stringResource(R.string.finish)) }
                        TextButton(onClick = onCancelCapture) { Text(stringResource(R.string.recording_cancel)) }
                    }
                    batch.running -> {
                        Spacer(Modifier.height(40.dp))
                        val label = when {
                            batch.preparing -> stringResource(R.string.video_preparing, batch.done, batch.total)
                            batch.total > 0L -> stringResource(R.string.video_scanning, batch.done, batch.total)
                            else -> stringResource(R.string.video_scanning_unknown, batch.done)
                        }
                        Text(label, color = colors.textPrimary)
                        Spacer(Modifier.height(18.dp))
                        if (batch.total > 0 && batch.done < batch.total) {
                            LinearProgressIndicator({ batch.done.toFloat() / batch.total }, Modifier.fillMaxWidth())
                        } else LinearProgressIndicator(Modifier.fillMaxWidth())
                        TextButton(onClick = ::requestClose) { Text(stringResource(R.string.cancel)) }
                    }
                    batch.voices.isEmpty() -> ImportSources(batch, packs, onChoose, onCapture)
                    else -> {
                        LazyColumn(Modifier.weight(1f).widthIn(max = 620.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 14.dp)) {
                            item {
                                Text(stringResource(R.string.video_results, batch.voices.size), color = colors.textSecondary,
                                    fontSize = 14.sp, lineHeight = 21.sp)
                            }
                            items(batch.voices, key = { it.profile.id }) { voice ->
                                val p = voice.profile
                                val playing = previewPath == p.cleanWavPath
                                Surface(shape = RoundedCornerShape(18.dp), color = colors.surface) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        OutlinedTextField(value = voice.name, onValueChange = { batch.rename(p.id, it) },
                                            label = { Text(stringResource(R.string.voice_name)) },
                                            singleLine = true, readOnly = voice.saved || batch.saving,
                                            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp))
                                        Text(stringResource(R.string.video_duration, voice.speechSeconds, p.durationSec),
                                            color = colors.textSecondary, fontSize = 13.sp)
                                        if (p.refText.isNotBlank()) Text(p.refText, fontSize = 13.sp,
                                            color = colors.textSecondary, maxLines = 3)
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically) {
                                            TextButton(onClick = { onPreview(p.cleanWavPath) }) {
                                                Icon(if (playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, null)
                                                Text(stringResource(if (playing) R.string.pause else R.string.preview))
                                            }
                                            if (voice.saved) Text(stringResource(R.string.video_saved), color = colors.accent)
                                            else FilledTonalButton(onClick = { batch.save(p.id) }, enabled = !batch.saving,
                                                colors = ButtonDefaults.filledTonalButtonColors(
                                                    containerColor = colors.accentSoft, contentColor = colors.accent)) {
                                                Text(stringResource(R.string.save))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Button(onClick = { if (remaining == 0) dismiss() else batch.save() },
                            enabled = !batch.saving, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                            Text(if (remaining == 0) stringResource(R.string.finish)
                                else stringResource(R.string.video_save_all, remaining))
                        }
                    }
                }
            }
        }
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.video_discard)) },
            text = { Text(stringResource(R.string.video_discard_hint)) },
            confirmButton = { TextButton(onClick = ::dismiss) { Text(stringResource(R.string.discard)) } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }
}

@Composable
private fun ImportSources(
    batch: VideoImport, packs: List<ModelPackUiState>, onChoose: () -> Unit, onCapture: (VideoLink) -> Unit
) {
    val colors = LocalVoiceReadColors.current
    val speakers = packs.first { it.id == ModelDownloadManager.PACK_SPEAKERS }
    val vocals = packs.first { it.id == ModelDownloadManager.PACK_VOCALS }
    val link = remember(batch.text) { VideoLink.parse(batch.text) }
    val ready = speakers.isDownloaded && (!batch.separate || vocals.isDownloaded)
    LazyColumn(Modifier.widthIn(max = 620.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Text(stringResource(R.string.video_notice), color = colors.textSecondary, fontSize = 13.sp, lineHeight = 20.sp)
        }
        if (!speakers.isDownloaded) item { VideoModelRow(speakers, batch) }
        item {
            Surface(color = colors.surface, shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.video_file), fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                    if (batch.source != null) {
                        Text(stringResource(R.string.video_selected), fontSize = 13.sp, color = colors.textSecondary)
                        Button(onClick = { batch.run() }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.video_analyze))
                        }
                    }
                    OutlinedButton(onClick = onChoose, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.FolderOpen, null)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.import_file))
                    }
                }
            }
        }
        item {
            Surface(color = colors.surface, shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.video_link), fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                    val platforms = VideoPlatform.entries.map { stringResource(it.labelRes) }
                    Text(platforms.joinToString(" · "), color = colors.textSecondary, fontSize = 13.sp)
                    OutlinedTextField(batch.text, {
                        batch.text = it.take(8192)
                        batch.error = 0
                    }, modifier = Modifier.fillMaxWidth(), maxLines = 3, shape = RoundedCornerShape(12.dp),
                        isError = batch.text.isNotBlank() && link == null,
                        label = { Text(stringResource(R.string.video_paste)) })
                    if (batch.text.isNotBlank() && link == null) Text(stringResource(R.string.video_invalid_link),
                        color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    Text(stringResource(R.string.video_capture_hint), fontSize = 13.sp,
                        lineHeight = 20.sp, color = colors.textSecondary)
                    if (link != null) Button(enabled = ready, onClick = { onCapture(link) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.video_open, stringResource(link.platform.labelRes)))
                    }
                }
            }
        }
        item { VideoModelRow(vocals, batch) }
    }
}

@Composable
private fun VideoModelRow(pack: ModelPackUiState, batch: VideoImport) {
    val colors = LocalVoiceReadColors.current
    Surface(color = colors.accentSoft, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(pack.titleRes), Modifier.weight(1f), color = colors.accent, fontWeight = FontWeight.SemiBold)
                if (pack.isDownloaded) Switch(batch.separate, onCheckedChange = { batch.separate = it })
            }
            Text(pack.error ?: stringResource(pack.subtitleRes), color = colors.textSecondary, fontSize = 13.sp, lineHeight = 19.sp)
            if (pack.isDownloading) LinearProgressIndicator({ pack.progress }, Modifier.fillMaxWidth())
            else if (!pack.isDownloaded) {
                Button(onClick = { batch.download(pack.id) }) {
                    Text(stringResource(R.string.download) + " · " + pack.displaySizeLabel())
                }
            }
        }
    }
}
