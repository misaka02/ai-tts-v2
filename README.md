# AI-TTS Android v2

安卓系统级 AI 大模型与离线神经网络 TTS 语音引擎 & 内置有声书阅读器（Clean Architecture 架构）。

## 核心特性

- **系统级 TTS 与大模型矩阵**：标准 Android `TextToSpeechService`，支持 Edge TTS、Gemini TTS、小米 MiMo、MiniMax、豆包、Fish Audio、Azure、OpenAI 兼容及自定义 HTTP 节点，以及 `full` 版内置 `arm64-v8a` Sherpa-ONNX 离线推理。
- **内置 EPUB / TXT / Markdown / HTML 阅读器与媒体级听书**：
  - 集成 Readium 渲染引擎与轻小说竖排/注音（`<ruby>`）智能朗读。
  - 后台 `ReaderPlaybackService` 前台服务 + `MediaSession` 锁屏/通知栏/蓝牙耳机媒体控制，支持音频焦点暂让恢复、拔耳机防外放、局部唤醒锁、`上一句 / 暂停 / 继续 / 下一句 / 停止` 与上次听书位置一键续播。
- **云盘文件管理与双向安全同步**：
  - 支持 Google Drive 与 WebDAV 网盘文件管理、自定义同步目录、两阶段冲突/删除确认（无明确勾选绝不自动删文件）。
  - 支持仅读权限识别导入 Moon+ Reader（静读天下）云端备份与书库。

## 模块结构

- `:core-model`：纯 Kotlin/JVM 领域模型与预设目录（零 Android / OkHttp 依赖）。
- `:core-reader`：纯 Kotlin/JVM 文档解析、章节分块、阅读器模型与 Moon+ Reader 备份解析。
- `:core-engine`：纯 Kotlin/JVM 语音合成核心引擎（文本管线、PCM 帧对齐与 Sonic 变速、原子 LRU 磁盘缓存、云端 Provider、WebDAV / Google Drive 客户端、会话隔离编排器）。
- `:app`：Android 系统 `TextToSpeechService`、`ReaderPlaybackService` 媒体前台服务、Keystore 密钥隔离、Jetpack DataStore、Readium 阅读视图与 Material 3 UI。
  - `cloud` flavor：纯云端轻量版（不包含 C++ `.so`）。
  - `full` flavor：内置 `arm64-v8a` Sherpa-ONNX 离线推理库，支持 VITS / Matcha / Kokoro / ZipVoice。

## 质量门禁与构建

```bash
python scripts/check_architecture.py
./gradlew qualityGate :app:testFullDebugUnitTest
```

### 正式/预发布 R8 压缩构建

默认生成经 R8 代码混淆裁剪、资源压缩与固定 Keystore 签名（本地通过 `local.properties` 或 `AITTS_KEYSTORE_*` 环境变量注入，未配置时自动以 `debug` 签名兜底）的 `cloud` 与 `full` Release APK：

```powershell
.\gradlew.bat assembleR8Release
```
