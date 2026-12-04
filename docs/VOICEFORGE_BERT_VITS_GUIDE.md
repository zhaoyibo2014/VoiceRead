# 端侧离线真 BERT + 多角色 44.1 kHz 音色全流程落地指南（VoiceForge → Android）

> 本文档综合参考音提取与净化、单人高质量语料双锁蒸馏、真 BERT 多角色 MeloTTS-FP32 联合微调、纯 Kotlin C0 前端逐字对齐、Android 双 ONNX 串联推理与真机验收全过程，沉淀为一套**零弯路、可直接复现、已通过小米 14 Pro 真机验收**的标准工程手册。

---

## 一、架构总览与核心结论

传统离线 VITS 方案为迁就单文件推理常将 BERT 语义特征置零（Zero-BERT），导致模型只能“看字念音”，缺乏重音、情绪起伏与合理停连。本方案通过 **“10 层剪枝 INT8 mBERT + FP32 多角色 MeloTTS-VITS”** 双 ONNX 串联架构，在移动端纯 CPU 上实现了**原生 44.1 kHz 零重采样直出、真 BERT 语义韵律、0 ms 多角色切换与极速低内存驻留**：

```mermaid
flowchart LR
    TXT["中文小说正文"] --> G2P["纯 Kotlin C0 前端<br/>文本规整 → jieba.posseg → ToneSandhi<br/>→ pypinyin + 多音字补丁 → opencpop<br/>→ add_blank + word2ph"]
    G2P -->|"input_ids [1, S]"| BERT["bert_zh_int8.onnx<br/>10 层剪枝 per-channel QInt8 mBERT<br/>146.4 MB · 7~14 ms/句"]
    BERT -->|"[1, S, 768]"| ALIGN["word2ph 广播转置<br/>→ ja_bert [1, 768, L]"]
    G2P -->|"phone_ids / tone_ids [1, L]"| VITS["melo_2female_bert_fp32.onnx<br/>FP32 · 162.6 MB · 无首尾补零<br/>透传 sid (0/1) 0 ms 瞬切"]
    ALIGN --> VITS
    VITS -->|"原生 44.1 kHz Float32 PCM"| DSP["20ms 静音保留 + 10ms 余弦淡入淡出<br/>+ 实时广播级因果 DSP"]
    DSP --> OUT["AudioTrack 44.1 kHz 直通 + WAV 原子缓存"]
```

### 已验证的真机核心指标（骁龙 8 Gen 3 · 纯 CPU 4 线程大核绑定）
| 维度 | 实测结果 | 工程要点 |
| --- | --- | --- |
| **音频采样率** | **原生 44.1 kHz 零重采样直出** | 全链路跳过 OpenVoice 二次编码与重采样，彻底根除金属音 |
| **C0 前端对齐精度** | **520 / 520（100.00%）四项全一致** | `phone_ids / tone_ids / word2ph / bert_input_ids` 与 Python 训练脚本逐字一致 |
| **万字网文前端压测** | **12,022 字 / 484 行，0 崩溃，耗时 129 ms** | mBERT `[UNK]` 比例 **`0.325%`**（39 / 11,995），均耗 `0.27 ms/行` |
| **mBERT INT8 单句延迟** | **`7 ~ 14 ms`** | 10 层剪枝（等价 12 层 `hidden_states[-3]`）+ per-channel QInt8（余弦相似度 `0.985`） |
| **端到端合成 RTF** | **常规句 `0.48 ~ 0.56`**（约 `1.8×~2.1×` 实时速） | 仅 3~4 字极短标题句受固定开销略高（`0.63~0.75`） |
| **多角色切换延迟** | **`0 ms` 瞬切** | 单一 VITS 权重内共享多说话人 Embedding，传 `sid` 即可切换 |
| **`:tts` 进程内存 (PSS)** | **`623 MB`**（关闭 ORT 冗余 Arena 降 138 MB） | 空闲暂停 60 秒自动销毁进程，内存 100% 归零 |

---

## 二、阶段 1：高质量参考音提取与净化

1. **原始素材采集**：从清晰单人独白视频/录音提取无损 PCM（`ffmpeg -ar 48000 -ac 1`），避开强混响、大声 BGM 或多人混杂片段。
2. **人声分离与轻度净化**：
   - 使用 `UVR-MDX-Net` 分离纯净人声，必要时叠加轻量降噪；
   - **严禁过度强降噪**（会削掉 6–10 kHz 自然气音与唇齿泛音，导致下游蒸馏语料发闷）。
3. **黄金片段优选（10–15 秒）**：
   - 切出语速稳定、咬字清晰、无明显气口截断、底噪 `floor5 < -45 dB`、无爆音削波（峰值 `< -1 dBFS`）的 10–15 秒片段；
   - 统一响度至 `-20 LUFS`，并人工核对逐字参考文本（`ref_text`）100% 准确。

---

## 三、阶段 2：单人高质量语料双锁蒸馏（Colab L4）

使用 `voiceforge/colab_pipeline/distill_voice_double_lock.py`，以旗舰教师模型（`Qwen3-TTS-1.7B-Base`）为单个目标音色批量蒸馏约 **55–65 分钟（580–750 条）** 24 kHz 干净单人语料：

1. **语料文本设计**：覆盖小说旁白、人物对话、疑问句、感叹句、长难句与高频第三声（`TONE3 >= 1,000` 个音节），避免语调单一。
2. **双锁质量门槛（硬性过滤）**：
   - **声纹锁**：`3D-Speaker ERes2Net` 计算与真实参考音的余弦相似度 `sim_real` 及与教师基准的 `sim_target`，剔除音色漂移样本；
   - **内容锁**：`SenseVoice` / `FunASR` 反向识别拼音字符错误率 `py_cer`（整体 `< 0.5%`），彻底拦截吞字、重复、幻觉样本；
   - **底噪锁**：校验 5th 百分位底噪 `floor5 < -45 dB` 与有效语速区间，剔除长静音尾拖或异常急促片段。
3. **数据划分与备份**：
   - 按 `train / valid`（如 `583 / 40`）划分，保存 `metadata.jsonl`、24 kHz WAV 与 `clean_report.json`；
   - 立即做**本地 + Google Drive 双备份**，防止云端实例回收丢失数据。

> **关键避坑（同性别联合训练原则）**：
> 多角色联合微调 MeloTTS-Chinese 时，**强烈建议同性别、声学基频接近的音色联合训练**（例如双女声 `sid=0` + `sid=1`）。若在女性预训练底座与女性判别器上直接混入低频男声，易出现 `emb_g` 塌缩向女声锚点或判别器压制导致男声崩坏；如需新增男声，应独立构建男声底座/独立微调，不与女声混用同一判别器批次。

---

## 四、阶段 3：真 BERT 特征预提取与多角色 MeloTTS 微调（Colab L4）

使用 `voiceforge/colab_pipeline/train_melo_3spk_bert.py` 执行：

### 4.1 10 层剪枝 INT8 mBERT 导出与对齐
- 上游 `MeloTTS-Chinese`（`ZH_MIX_EN`）实际使用 **`bert-base-multilingual-uncased`** 的 `hidden_states[-3]`（第 10 层输出，768 维），路由至模型 `ja_bert` 通道（`[1, 768, L]`），而 `bert`（1024 维）置零。
- **剪枝收益**：直接截断第 11、12 层导出 10 层 `bert_zh_fp32.onnx`（与 12 层 `hidden_states[-3]` 数学 1.00000 等价），再做 **`per_channel=True` QInt8 动态量化**得到 `bert_zh_int8.onnx`（`146.44 MB`，余弦相似度 `0.985`；注意 `per_channel=False` 会掉到 `0.963`，务必开 per-channel）。
- **100% 训练/推理零失配**：训练阶段所有语料的 BERT 特征**直接由导出的 `bert_zh_int8.onnx` 推理提取并缓存**，确保端侧推理输入与训练分布比特级一致。

### 4.2 多角色 GAN 微调关键超参
- **权重初始化**：基于官方 `myshell-ai/MeloTTS-Chinese` `checkpoint.pth` + `strict=True` 校验的 `D_final.pth` / `DUR_final.pth` 热启动；
- **抗高频金属音三件套**：
  1. 训练波形重采样至 44.1 kHz 并叠加 **`10.8 kHz Kaiser 低通滤波`**，切掉教师模型可能残留的超高频金属毛刺；
  2. `loss_mel` 的 `fmax = 10500`，让生成器专注 10.5 kHz 以内温润人声频段；
  3. 推理侧固定 **`sdp_ratio = 0.0`**（关闭随机时长预测器发飘），搭配 GPU EMA 权重（4,000 steps，`bf16` 混合精度）。
- **热续训资产留存**：训练结束后务必完整保留并双备份 **`G_ema_final.pth`、`D_final.pth`、`DUR_final.pth`**，后续新增同类型女声音色时可直接热续训，无需从零重训已有音色。

### 4.3 VITS ONNX 导出注意事项
- 导出 `melo_2female_bert_fp32.onnx`（**严禁对 VITS 做 INT8 量化**，必须保持 FP32 保音质）；
- 输入张量：`(x, x_lengths, tones, sid, ja_bert, noise_scale, length_scale, noise_scale_w)`，输出 `y`（`[1, 1, T]`，44.1 kHz）；
- **无 `PadAlignedMeloWrapper` 首尾补零**：端侧 G2P 必须自己生成含首尾 `"_"` 及 `add_blank` 插空的精确序列。

---

## 五、阶段 4：C0 纯 Kotlin 中文前端与 520 句 100% 对齐门禁

**严禁复用旧引擎的 `sherpa-onnx` `lexicon.txt` 前端**——只要分词、变调或音素 ID 与训练脚本有一丁点偏差，就会导致吞字、错调或 BERT 特征错位。

### 5.1 端侧纯 Kotlin 零依赖前端实现（`core-tts-native/.../g2p/`）
1. **`MeloChineseG2P.kt`**：文本规整（含阿拉伯数字/小数转中文读法）→ 分句 → `JiebaPosseg` → `MeloToneSandhi` → `PypinyinEngine` → `opencpop-strict` 音素映射 → 首尾 `"_"` + `add_blank` → `word2ph` 对齐。
2. **`JiebaPosseg.kt`**：1:1 复刻 `jieba 0.42.1`（DAG + posseg/finalseg HMM Viterbi；注意 `viterbi` 终点需在 `V[-1]` 全部状态中取最大值而非仅限 `E/S`，否则 HMM 切词会产生细微偏差）。
3. **`PypinyinEngine.kt`**：1:1 复刻 `pypinyin` 最大正向词组切分（MMSEG）与 `neutral_tone_with_five=True`。
4. **`MeloToneSandhi.kt`**：1:1 复刻上游 `tone_sandhi.py` 全部预合并与变调规则（不/一/轻声/连续三声/儿化）。
5. **`ChineseBertTokenizer.kt`**：严格按 `\n` 读取 `vocab.txt`（避免 `\u0085`/`\r` 造成行号错位），逐字生成 `[CLS] + 每字 1 token + [SEP]`。
6. **零 JSON 纯文本词典加载**：将 HMM 与词典导出为 `.txt/.tsv` 放入 `g2p_assets/`，消除 Android/JVM `org.json` 差异，全量加载耗时 `< 0.6s`（JVM）/ `~3s`（手机冷启）。

### 5.2 C0 硬性验收门禁（上真机前必过）
- 从各角色语料 + 12 句标准集 + 8 句韵律集抽取 **520 句**生成 Python 基准 TSV，运行 JUnit `C0GoldenAlignmentTest`；
- **硬指标**：`phone_ids`、`tone_ids`、`word2ph`、`bert_input_ids` 四项全部达到 **520 / 520（100.00%）逐条一致** 方可上真机。

### 5.3 网文多音字与专词热修补（C3）
BERT 负责韵律停连与重音，**不能解决多音字读音**。通过两个外部可热更文本文件解决：
- `custom_lexicon_patch.txt`（165 条玄幻网文高频多音字：重瞳/九重天/长老/藏经阁/道行/血脉/降服/霓裳/朝廷/着落/强横/屏息/煞气等，格式 `词条\tinit1:fin1,...`）；
- `user_dict.txt`（195 条小说人名/宗门/境界专词，防止 `jieba` 拆碎专有名词）。

---

## 六、阶段 5：Android 端侧双 ONNX 集成与内存/交互优化

### 6.1 双 ONNX 串联与内存压降（`CustomVitsWithBertEngine.kt`）
- 4 线程 CPU + `QwenTtsBridge.nativePinPerfCores()` 绑定大核；
- 对 `bertSession` 关闭 `CPUArenaAllocator` 与 `MemoryPatternOptimization`，对 `vitsSession` 关闭 `CPUArenaAllocator`，实测将 `:tts` 进程 `TOTAL PSS` 从 **`758 MB` 压降至 `623 MB`（直降 138 MB）**；
- `TtsDaemonService` 自动检测 `bert_zh_int8.onnx` + `g2p_assets/` 启用真 BERT 引擎，否则平滑回退旧版 Zero-BERT 引擎；空闲 60 秒自动销毁进程归零内存。

### 6.2 多角色 0 ms 瞬切、声线分区与剧本自动配声
- **AIDL 透传 `speakerId`**：`ITtsDaemon.synthesizeStreamWithSpeedAndSpeaker(..., speed, speakerId, callback)`；
- **缓存键防串音**：`LineAudioKey` 绑定 `modelVersion (cv_bert2f_*) + speakerId + speedBucket + text`，升级模型或切换声线绝不命中旧缓存；
- **阅读器实时切声**：调音抽屉内置 **「按角色分声 / 预置女声 0 / 预置女声 1」** 三档一键切换，播放中热重启当前句即时生效；
- **声线工坊三区分流**：清晰隔离 **预置离线精调原声（SID 0/1）**、**本地录制声线（内录/麦克风）**、**本地上传/导入声线**；
- **剧本拆声自动纳入与防撞音**：导书拆剧本与「智能配声」自动将预置双女声纳入候选池，并使主角自动错开旁白已占用的声线。

---

## 七、标准部署包目录结构（`files/models/custom_vits/`）

```text
custom_vits/                        # 总计 ~321 MB（支持 ZIP 一键导入或 adb 推送）
├── melo_2female_bert_fp32.onnx     # 162.6 MB  FP32 双女声 VITS 声学模型
├── bert_zh_int8.onnx               # 146.4 MB  10 层剪枝 per-channel INT8 mBERT
├── bert_tokenizer/
│   └── vocab.txt                   # 851 KB    mBERT 词表
├── g2p_assets/
│   ├── jieba_dict.txt              # 4.8 MB    jieba 词典
│   ├── jieba_hmm.txt               # 4.3 MB    jieba posseg/finalseg HMM
│   ├── pypinyin_phrases.txt        # 1.2 MB    pypinyin 词组拼音表
│   ├── pypinyin_single.txt         # 427 KB    pypinyin 单字拼音表
│   └── tone_sandhi_words.txt       # 5.0 KB    轻声变调词表
├── opencpop-strict.txt             # 4.0 KB    拼音到音素映射表
├── symbols.txt                     # 317 B     音素符号表
├── custom_lexicon_patch.txt        # 3.5 KB    网文高频多音字补丁（可热更新）
└── user_dict.txt                   # 3.0 KB    小说专有名词词表（可热更新）
```

---

## 八、成本与算力纪律（Colab CLI 规范）
- 远程执行全程使用本机 `colab` CLI 无头操作（仅用 L4 / A100，不用 T4）；
- 大文件回传采用分卷 + SHA-256 多线程并发拉取，避免单连接限速；
- 每次阶段完成或暂停，确认全部产物与热续训权重已双备份后，再执行 `colab stop` 并通过 `colab usage` 核验计费归零（`0.00/hr`）。
