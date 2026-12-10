# 声阅 Windows 桌面版

适用于 Windows 10 1809 及以上版本的 x64 电脑。运行 Release 中的 VoiceRead 安装程序，从开始菜单打开声阅。安装包自带 Java 运行环境。

- 将 TXT 或 EPUB 拖入窗口，或按 Ctrl+O 打开电子书。左侧书架记录文件位置，请保留原文件。
- 选择章节和起始句，点「朗读」即可连续跨章播放。点「暂停」后可从当前句继续。下次启动自动恢复上一本书和句子。
- 默认使用 Windows 已安装的桌面语音，优先匹配中文。同一语言有多种语音时，旁白和对白分别选用不同音色。使用系统语音读中文时，需要安装可供桌面应用使用的中文语音。
- 使用现有专属双声线时，在「朗读音色 → 导入本地双声线模型包」选择 Android 版使用的真 BERT ZIP。模型留在电脑上。两种中文音色分别用于旁白和对白。
- 「缓存本章」将语音存入本机，回听时复用。书架、进度、模型和音频缓存位于 %LOCALAPPDATA%\VoiceRead。

## 构建安装包

在 Windows x64 上安装 JDK 17 和 Inno Setup 6，设置 JAVA_HOME，从仓库根目录运行以下命令。

```powershell
.\windows\package.ps1
```

安装程序位于 windows/build/release。GitHub Actions 会在 Windows 上安装成品并启动应用，验证系统语音合成、缓存和阅读进度恢复。

如需在自己的机器上测试定制模型，可把 VOICEREAD_TEST_MODEL_ZIP 指向本地模型 ZIP，再运行 Gradle 测试。测试仅使用本地文件。
