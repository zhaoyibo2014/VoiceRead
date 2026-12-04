package com.voiceread.tts.g2p

import java.io.File

/**
 * 1:1 复刻训练脚本 `extract_ja_bert_for_sentence` 的逐字 mBERT 分词器：
 *  - 读取 `vocab.txt`（行号即 token ID）
 *  - 输出 `[CLS] + 每字 1 token + [SEP]`，确保 `bertInputIds.size == word2ph.size`
 *  - 内置 `[UNK]` 统计支持（供 D4 万字压测监控风险 R2）
 */
class ChineseBertTokenizer private constructor(
    private val vocab: HashMap<String, Int>,
    val clsTokenId: Int,
    val sepTokenId: Int,
    val unkTokenId: Int
) {
    data class TokenizeResult(
        val inputIds: LongArray,
        val unkCount: Int,
        val charCount: Int
    )

    companion object {
        fun load(vocabFile: File): ChineseBertTokenizer {
            val map = HashMap<String, Int>(140_000)
            var idx = 0
            vocabFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) {
                    val tok = raw.trimEnd('\r', '\n')
                    map[tok] = idx
                    idx++
                }
            }
            val clsId = map["[CLS]"] ?: 101
            val sepId = map["[SEP]"] ?: 102
            val unkId = map["[UNK]"] ?: 100
            return ChineseBertTokenizer(map, clsId, sepId, unkId)
        }
    }

    fun tokenizePerChar(cleanNorm: String): TokenizeResult {
        val ids = LongArray(cleanNorm.length + 2)
        ids[0] = clsTokenId.toLong()
        var unkCount = 0
        for (i in cleanNorm.indices) {
            val ch = cleanNorm[i].toString()
            val tid = vocab[ch] ?: unkTokenId
            if (tid == unkTokenId) unkCount++
            ids[i + 1] = tid.toLong()
        }
        ids[cleanNorm.length + 1] = sepTokenId.toLong()
        return TokenizeResult(ids, unkCount, cleanNorm.length)
    }
}
