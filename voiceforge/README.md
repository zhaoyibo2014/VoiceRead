# VoiceForge 本地媒体采集与离线音色训练工具集

本工具集用于在 **Mac 本机 + Colab GPU** 独立完成单人语音语料提取、12 项声学双锁质检、`MeloTTS-Chinese` 全量 GAN 微调与 FP32 `sherpa-onnx` 导出。

> **代码与数据物理隔离**：所有原始音频、蒸馏语料、模型权重、候选句池与浏览器登录态均默认存储在仓库外的 `../voiceforge_data/`（可通过环境变量 `VOICEFORGE_DATA_DIR`、`VOICEFORGE_MODELS_DIR`、`VOICEFORGE_VOICE_ID` 自定义），**严禁提交到 Git 仓库**。

## 原理简述

1. 使用 Playwright 启动独立配置目录（`$VOICEFORGE_DATA_DIR/.chrome_profile`）下的本机 Google Chrome；
2. 打开创作者主页并滚动加载，被动监听网页自身的 `/aweme/v1/web/aweme/post/` 响应；
3. 优先选取最低画质视频流（包含完整人声音轨），调用 FFmpeg 流式抽取为无损 `.m4a`（或 `.wav`），并按 `aweme_id` 写入 `manifest.json` 支持断点续传。

---

## 第一步：登录（只需执行一次）

```bash
python voiceforge/fetch_douyin_audio.py login
```

在弹出的 Chrome 窗口中完成登录后，回到终端按回车键即可保存登录态到 `$VOICEFORGE_DATA_DIR/.chrome_profile/`。

---

## 第二步：批量抓取音频素材

### 1. 按 `--voice-id` 抓取全量视频音轨

```bash
python voiceforge/fetch_douyin_audio.py fetch \
  --url "<CREATOR_PROFILE_URL>" \
  --voice-id target_anchor
```

### 2. 常见参数示例

- **只采够 60 分钟素材就自动停**（音色微调通常 30–60 分钟有效语音已足够）：
  ```bash
  python voiceforge/fetch_douyin_audio.py fetch \
    --url "<CREATOR_PROFILE_URL>" \
    --voice-id target_anchor \
    --target-minutes 60
  ```
- **先采 10 条试跑验证**：
  ```bash
  python voiceforge/fetch_douyin_audio.py fetch \
    --url "<CREATOR_PROFILE_URL>" \
    --voice-id target_anchor \
    --max-videos 10
  ```
- **手动滚动模式**：
  ```bash
  python voiceforge/fetch_douyin_audio.py fetch \
    --url "<CREATOR_PROFILE_URL>" \
    --voice-id target_anchor \
    --no-auto-scroll
  ```
- **断点续传**：中途暂停后再次执行相同 `--voice-id` 命令即可自动跳过已完成条目。

---

## 仓库外数据目录结构（`$VOICEFORGE_DATA_DIR`）

```text
../voiceforge_data/
├── .chrome_profile/          # 浏览器登录态（永不入库）
├── raw_media/<voice_id>/     # 原始无损音轨 (.m4a)
├── manifests/                # 语料候选句池与测试集 JSON
└── output/<voice_id>/        # 蒸馏语料、Checkpoints、FP32 ONNX 与 QA 试听
```
