# WORKLOG v2.11.0-pre.1 (全格式通用阅读器重构)

## Scope
- **清除样书 CSS/DOM 硬编码**：重构 `ReadiumCssOverrideInjector` 与 `ReadiumViewportSupport`，移除 `.vrtl`/`.hltr`/`.hanging-punc`/`.img`/`.align-*`/`.label-logo`/`p-cover`/`p-image` 专属类名及会压扁 SVG 的全局规则；改用通用 `getComputedStyle` 竖排检测与未配对负缩进/负左外边距保护（不误伤正常悬挂标点）、纯图段落 `data-aitts-media` 标记及暗色模式背景透明与对比度保底。
- **野生 EPUB 与多文字编码容错**：`EpubZipSupport` 支持 UTF-8 / GB18030 / Shift_JIS / ISO-8859-1 压缩包文件名及 Windows `\` 路径恢复；`EpubEncodingNormalizer` 自动补全缺失 `STORED mimetype` 与 `META-INF/container.xml`；`BookImportSupport.ensureEpubNormalizedOnOpen` 对老旧已导入 EPUB 懒修复；`CharsetScoringSupport` 新增 Windows-1252 / Latin-1 / EUC-JP 识别且避免稀疏汉字被误判；`TxtBookParser`/`MarkdownBookParser`/`PagedReaderViewport` 修复 UTF-16 代理对切分、日文章节正则、UTF-16 行定界与翻页锚点覆盖问题。
- **全格式支持矩阵扩展**：新增 DRM-free `MOBI/PRC/AZW/AZW3`（`MobiBinarySupport`/`MobiBookParser`）、`FB2`（`Fb2BookParser`）、`DOCX`（`DocxBookParser`）、`CBZ` 漫画自然序分页（`CbzBookParser`）、原生 `PdfRenderer` 缩放/滚动/翻页视口与封面缩略图（`PdfReaderViewport` / `BookImportSupport`）、以及 `.zip` 容器嗅探与内嵌电子书自动解包。

## Verification (本轮实测)
- 离线架构检查 `python scripts\check_architecture.py`：PASSED（`0 violations`，所有 `src/main/*.kt` `<= 350` 行）
- `.\gradlew.bat qualityGate :app:testFullDebugUnitTest assembleR8Release --no-daemon`：EXIT CODE `0`，`detekt` 0 issues
- 单元测试 XML 实测总数：**113** passed（`core-model` 6 / `core-reader` 29 / `core-engine` 48 / `app cloud` 15 / `app full` 15），0 failed / 0 errors / 0 skipped
- R8 签名发布产物校验：
  - `ai-tts-v2-v2.11.0-pre.1-cloud-r8-signed.apk`：`6,716,572` B，SHA-256 `157c13f2bcafedda658b28a331dec5cffd0501803ca7e490d1f57a32856a7476`
  - `ai-tts-v2-v2.11.0-pre.1-full-r8-signed.apk`：`30,407,574` B，SHA-256 `e18c459d13754f6174b21d9eb54d5f7375685619dff17bd84827e9d575a31c84`
  - `apksigner verify --print-certs` 通过，固定证书 SHA-256 `f6bca5e0e0b7f31c41dd1bd8a8e0bfd08cbc0fbfc8e400bf4eb3b8f58dca4697`
  - `aapt2 dump badging`：`package: name='com.aitts.engine' versionCode='204' versionName='2.11.0-pre.1'`
- `pixel_34` 模拟器多格式实机验证（截图保存于 `screenshots/v2.11.0-pre.1/`，均由主代理亲自查看）：
  - 8 本跨格式测试书（`ゴジラ S.P` EPUB、无 `.vrtl` 通用 `vertical-rl` + SVG 封面 EPUB、raw GBK 文件名+无 `container.xml` 野生 EPUB、MOBI、FB2、DOCX、多页 PDF、GBK TXT）一次性扫描入库成功，零崩溃，PDF 首页缩略图正常生成
  - 所有 8 本书逐一打开与翻页验证正常；视觉审阅中发现通用竖排 EPUB 章节负缩进在 CSS 先于 JS 生效时仍触发左侧轻微裁切，修复并重新打包复测确认 `03b_calibre_generic_vert_ch1.png` 完全对齐无裁切；logcat `FATAL EXCEPTION == 0`

## Qodo Review (2 轮封顶)
- **Round 1**：共 53 条（diff 内 19 条）。核实并修复 ZIP 条目上限、主书优先级解包、`ensureEpubNormalizedOnOpen` 失败不落盘标记、稀疏汉字防 Windows-1252 误判、UTF-16 Markdown 行定界、SVG 内联插图点击恢复、暗色模式文本对比度、纯图段落免首行缩进、FB2 封面导出纳入及 MOBI `extraDataFlags` `0xF2` 偏移。
- **Round 2**：diff 内 0 条新引入 `action_required` 阻塞缺陷，按两轮硬性上限停止。

## 已知边界与 Qodo Round 2 非阻塞提示
- **DRM / HUFF-CDIC 保护文件**：受 DRM 加密的 MOBI/AZW3 与 HUFF/CDIC 高压缩格式明确报错拒绝；受密码保护 PDF 无法解析页面。
- **PDF / CBZ 朗读与全文检索**：PDF/CBZ 按图像版面渲染，点击朗读会提示暂不支持；文本型 PDF 全文检索当前返回空列表。
- **未处理的 Round 2 建议项**：PDF 初始 1× 缩放需双击放大后才能双指捏合缩放（避免与横向翻页手势冲突）；同时包含图片与 README 的普通 `.zip` 压缩包仍优先按内嵌文档或 README 解包而非强制识别为 `.cbz` 漫画；超多章节 DOCX/FB2/MOBI 打开时若含插图会遍历章节建图库；以及若干原有基础文件历史提示。
