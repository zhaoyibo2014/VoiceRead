package com.voiceread.book

import java.util.Locale

/**
 * 轻量双语界面文案工具 / Minimal two-language UI text helper.
 *
 * 中文仍是默认语言：系统语言为中文时显示中文，否则显示英文。
 * Chinese stays the default: Chinese is shown when the system language is Chinese, English otherwise.
 *
 * 用法 / Usage: `tr("书架", "Library")`
 */
object L10n {
    /** null = 跟随系统语言 / follow the system language. "zh" 或 "en" 可强制指定（供测试使用）。 */
    @Volatile
    var override: String? = null

    val isChinese: Boolean
        get() = (override ?: Locale.getDefault().language).equals("zh", ignoreCase = true)
}

/** 按当前界面语言二选一 / Picks the text for the current UI language. */
fun tr(zh: String, en: String): String = if (L10n.isChinese) zh else en
