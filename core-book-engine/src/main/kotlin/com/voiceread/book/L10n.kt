package com.voiceread.book

import java.util.Locale

object L10n {
    @Volatile
    var override: String? = null

    // Installed once per Android process. Resolve against the current configuration on each read.
    @Volatile
    var resources: ((CoreText) -> String)? = null

    val isChinese: Boolean
        get() = (override ?: Locale.getDefault(Locale.Category.DISPLAY).language).equals("zh", ignoreCase = true)
}

/** Shared with the desktop JVM. Keep the original two labels readable in existing book databases. */
enum class CoreText(private val zh: String, private val en: String) {
    CHAPTER("第 %1\$s 章", "Chapter %1\$s"),
    FEMALE("女声", "Female"),
    MALE("男声", "Male"),
    MEDIA_NO_AUDIO("媒体文件中未找到音轨: %1\$s", "No audio track found in %1\$s"),
    NEUTRAL("中性", "Neutral"),
    MISSING_PATHS("缺少输入/输出路径", "Missing input/output path"),
    WAV_SHORT("WAV 文件过短: %1\$s", "WAV file too short: %1\$s"),
    WAV_MISSING_DATA("未找到 WAV data 块: %1\$s", "No WAV data chunk in %1\$s"),
    UNKNOWN_AUTHOR("未知作者", "Unknown author"),
    SECTION("第 %1\$s 节", "Section %1\$s"),
    CAST_MODE_FAST("极速零模型", "Fast rule-based"),
    CAST_MODE_DIRECTOR("本地 AI 导演", "Local AI director"),
    NARRATOR("旁白", "Narrator"),
    NARRATOR_DESCRIPTION("全书叙述、场景与心理描写", "Narration, description and inner thoughts"),
    MOST_DIALOGUE("全书对话最多的角色", "Speaks most often in this book"),
    SPEAKING_CHAPTERS("在 %1\$s 章中有台词", "Speaks in %1\$s chapters"),
    SPEAKING_ROLE("有台词的角色", "Speaking character"),
    OTHER_MALE("其他男性角色", "Other male characters"),
    OTHER_MALE_DESCRIPTION("次要男性角色共用此声线", "Minor male characters share this voice"),
    OTHER_FEMALE("其他女性角色", "Other female characters"),
    OTHER_FEMALE_DESCRIPTION("次要女性角色共用此声线", "Minor female characters share this voice"),
    FEMALE_WITH_NAME("其他女声(%1\$s)", "Other female (%1\$s)"),
    MALE_WITH_NAME("其他男声(%1\$s)", "Other male (%1\$s)"),
    MAIN_LEAD("全书第一高频核心主角", "Most frequent main character"),
    MAIN_ROLE("主要登场人物", "Main character"),
    EXTRA_MALE_DESCRIPTION("超出 Top-X 的次要男配与路人兜底", "Minor male characters beyond Top-X share this voice"),
    EXTRA_FEMALE_DESCRIPTION("超出 Top-X 的次要女配与路人兜底", "Minor female characters beyond Top-X share this voice"),
    DSP_WARM("温润护耳", "Warm"),
    DSP_WARM_DETAILS("默认推荐 · 柔化齿音与高频颗粒，长听不累耳", "Default · softens sibilance for long listening"),
    DSP_BRIGHT("清晰明亮", "Bright"),
    DSP_BRIGHT_DETAILS("轻度去齿音 · 保留更多明亮度与咬字细节", "Light de-essing · keeps more detail"),
    DSP_RAW("原始直出", "Raw"),
    DSP_RAW_DETAILS("关闭 EQ 与去齿音 · 仅做 -18 LUFS 响度对齐与防削波", "No EQ or de-essing · loudness levelling only"),
    VITS_MISSING("定制 VITS 模型文件缺失：%1\$s", "Custom VITS model file missing: %1\$s"),
    VITS_INIT_FAILED("定制 VITS 引擎初始化失败", "Custom VITS engine failed to start"),
    VITS_SYNTHESIS_FAILED("定制 VITS 合成异常", "Custom VITS synthesis error"),
    BERT_MISSING("真 BERT 引擎缺少 bert_zh_int8.onnx 或 VITS ONNX 权重", "True-BERT engine is missing bert_zh_int8.onnx or the VITS ONNX weights"),
    BERT_INIT_FAILED("真 BERT VITS 引擎初始化失败", "True-BERT VITS engine failed to start"),
    BERT_SYNTHESIS_FAILED("真 BERT VITS 合成异常", "True-BERT VITS synthesis error"),
    FAST_MISSING("极速引擎模型文件缺失：%1\$s", "Fast engine model file missing: %1\$s"),
    BASE_VOICE_FAILED("无法提取底座音色特征", "Couldn't extract base voice features"),
    FAST_INIT_FAILED("极速引擎初始化异常", "Fast engine failed to start"),
    REFERENCE_SHORT("参考音频过短或无有效人声", "Reference audio is too short or has no speech"),
    VOICEPRINT_FAILED("提取极速声纹失败", "Voiceprint extraction failed"),
    FAST_SYNTHESIS_FAILED("极速引擎合成异常", "Fast engine synthesis error"),
    SAMPLE_NARRATOR("故事缓缓展开，夜色笼罩了远方的山谷。", "The story begins quietly, as night settles over the far side of the valley."),
    SAMPLE_CHARACTER("“这一战，绝不能退！”", "“I have something to say about that.”"),
    SAMPLE_MAN("“各位且慢，容老夫说一句公道话。”", "“One moment, if you please. Let me say a word.”"),
    SAMPLE_WOMAN("“公子留步，前面山路险峻，请多加小心。”", "“Mind the path ahead. It gets steep after the bridge.”");

    fun text(vararg args: Any): String {
        val pattern = L10n.resources?.invoke(this) ?: return fallback(*args)
        return if (args.isEmpty()) pattern else pattern.format(*args)
    }

    fun fallback(vararg args: Any): String {
        val pattern = if (L10n.isChinese) zh else en
        return if (args.isEmpty()) pattern else pattern.format(*args)
    }

    fun matches(value: String, vararg args: Any): Boolean =
        if (args.isEmpty()) value == zh || value == en
        else value == zh.format(*args) || value == en.format(*args)
}
