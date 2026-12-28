package com.voiceread.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voiceread.app.R
import com.voiceread.app.service.PlaybackUiState
import com.voiceread.app.ui.theme.LocalVoiceReadColors
import kotlin.math.PI
import kotlin.math.sin

private val COVER_GRADIENTS = listOf(
    listOf(Color(0xFF1E1B4B), Color(0xFF3730A3)),
    listOf(Color(0xFF0F172A), Color(0xFF1E3A5F)),
    listOf(Color(0xFF3B1D2E), Color(0xFF831843)),
    listOf(Color(0xFF14332A), Color(0xFF0F766E)),
    listOf(Color(0xFF3F2305), Color(0xFF9A3412)),
    listOf(Color(0xFF2E1065), Color(0xFF6D28D9))
)

/**
 * 精装纸感书籍封面（极简排印 + 左侧书脊装订光泽，零网络图片依赖、高级且极小包体）。
 */
@Composable
fun EditorialBookCover(
    title: String,
    author: String,
    seed: Int,
    modifier: Modifier = Modifier
) {
    val pair = COVER_GRADIENTS[kotlin.math.abs(seed) % COVER_GRADIENTS.size]
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Brush.linearGradient(pair))
    ) {
        // 左侧书脊微弱装订线
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(10.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(Color.Black.copy(alpha = 0.28f), Color.White.copy(alpha = 0.08f), Color.Transparent)
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 16.dp, end = 12.dp, top = 16.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = title,
                color = Color(0xFFFAF8F5),
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp,
                lineHeight = 23.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            Column {
                Box(
                    modifier = Modifier
                        .width(22.dp)
                        .height(1.5.dp)
                        .background(Color.White.copy(alpha = 0.45f))
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = author,
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * 60fps 流体声波条（用于录声工坊与沉浸剧场态呼吸动效）。
 */
@Composable
fun FluidWaveformBars(
    level: Float,
    isActive: Boolean,
    barColor: Color,
    modifier: Modifier = Modifier,
    barCount: Int = 24
) {
    val infinite = rememberInfiniteTransition(label = "wave")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart),
        label = "wavePhase"
    )

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val gap = w / (barCount * 2f)
        val barWidth = gap.coerceAtLeast(3f)
        val centerY = h / 2f

        for (i in 0 until barCount) {
            val normPos = i.toFloat() / (barCount - 1)
            val envelope = sin(normPos * PI).toFloat()
            val dynamic = if (isActive) {
                val osc = (sin(phase + i * 0.45f) * 0.5f + 0.5f)
                val amp = (0.18f + level.coerceIn(0f, 1f) * 0.82f)
                (0.14f + osc * amp * envelope).coerceIn(0.10f, 0.96f)
            } else {
                0.10f + 0.08f * envelope
            }
            val barH = h * dynamic
            val x = i * (barWidth * 2f) + barWidth * 0.5f
            drawRoundRect(
                color = barColor.copy(alpha = if (isActive) (0.55f + 0.45f * envelope) else 0.30f),
                topLeft = Offset(x, centerY - barH / 2f),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

/**
 * 顶部状态栏/摄像头同行极简播放胶囊（无系统悬浮窗权限时的 App 内同位兜底渲染，零遮挡底部操作）。
 */
@Composable
fun TopStatusBarPlaybackPill(
    playback: PlaybackUiState,
    onOpenReader: (String) -> Unit,
    onTogglePause: () -> Unit,
    modifier: Modifier = Modifier
) {
    val visible = playback.bookId != null && (playback.isPlaying || playback.currentLineText.isNotBlank())
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        Surface(
            shape = RoundedCornerShape(13.dp),
            color = Color(0xE81B2A26),
            border = BorderStroke(0.75.dp, Color(0x44FFFFFF)),
            shadowElevation = 2.dp,
            modifier = Modifier
                .width(114.dp)
                .height(25.dp)
                .clickable { playback.bookId?.let(onOpenReader) }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 7.dp, end = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (playback.isPlaying) Color(0xFF34D399) else Color(0xFFD6C7B2))
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = playback.bookTitle.ifBlank { stringResource(R.string.listen) },
                    color = Color(0xFFFFFDF9),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(2.dp))
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(Color(0x33FFFFFF))
                        .clickable(onClick = onTogglePause),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(R.string.play_pause),
                        tint = Color.White,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }
    }
}

/**
 * 全局底部悬浮磨砂迷你播控胶囊（参考小宇宙 / Apple Music）。
 */
@Composable
fun MiniPlayerCapsule(
    playback: PlaybackUiState,
    onOpenReader: (String) -> Unit,
    onTogglePause: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVoiceReadColors.current
    val visible = playback.bookId != null && (playback.isPlaying || playback.currentLineText.isNotBlank())

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically { it } + fadeIn(),
        exit = slideOutVertically { it } + fadeOut(),
        modifier = modifier
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = colors.surface.copy(alpha = 0.96f),
            border = BorderStroke(0.75.dp, colors.hairline),
            shadowElevation = 10.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clickable { playback.bookId?.let(onOpenReader) }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(Color(playback.currentCharacterColor).copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = Color(playback.currentCharacterColor),
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = playback.bookTitle.ifBlank { stringResource(R.string.now_playing) },
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val sub = if (playback.currentCharacterName.isNotBlank()) {
                        "${playback.characterLabel(LocalContext.current)} · ${playback.voiceLabel(LocalContext.current)}"
                    } else playback.statusLabel(LocalContext.current)
                    Text(
                        text = sub,
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onTogglePause,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(colors.accent)
                ) {
                    Icon(
                        imageVector = if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(R.string.play_pause),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
