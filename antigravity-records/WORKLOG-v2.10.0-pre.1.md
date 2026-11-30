# WORKLOG v2.10.0-pre.1

## Scope
- EPUB 乱码/排版修复（`.vrtl` 与强制 horizontal-tb 冲突、RTL 翻页方向、TOC 标题、重开幂等注入）
- 多文字编码检测（GB18030/Shift_JIS/Big5）+ 非 UTF-8 EPUB 归一化；RAR 伪装 .epub 拒绝
- 空书架点击「扫描专属目录」崩溃修复
- Stage 3：AudioFocus 打磨、完整备份 v4（阅读设置+书库元数据）、对话双声线、整章 WAV 导出

## Verification (本轮实测)
- 单元测试 106 通过（core-model 6 / core-reader 22 / core-engine 48 / app cloud 15 / app full 15），0 失败 0 跳过
- detekt、verifyArchitecture 通过；Gradle `qualityGate :app:testFullDebugUnitTest assembleR8Release` 退出码 0
- 签名证书 SHA-256 `f6bca5e0e0b7f31c41dd1bd8a8e0bfd08cbc0fbfc8e400bf4eb3b8f58dca4697`（apksigner verify 通过）
- versionName 2.10.0-pre.1 / versionCode 203
- cloud APK 6,683,564 B；full APK 30,390,954 B（SHA-256 见发布页）
- pixel_34 模拟器实机（`screenshots/v2.10.0-pre.1/`，截图由主代理亲自查看）：
  - 空书架点「扫描专属目录」零崩溃并导入《ゴジラ S.P》
  - 封面不裁切；第 3 章提示页横排；目录页无左侧裁切；LTR 点击右侧向后翻页
  - 退出再打开同一本书：正常渲染并恢复位置，非空白
  - 听书面板可见「对话分声线」开关与「导出当前章为有声书(WAV)」
  - logcat：FATAL EXCEPTION 0；`tile memory limits exceeded` 66 次（SwiftShader 软渲染环境，本次渲染均正常，未再现空白页）

## 已知未覆盖
- 前言页（封面后）章节标题仍显示「第 N 章」，未取得真实标题
- 对话分声线、整章 WAV 导出仅验证 UI 可见，未做真实合成
- Qodo 两轮后仍提示、本次未处理：EPUB 解压总量上限 768MB（磁盘占用）、有声书导出大章节内存、导出取消后 MediaStore 写入竞态、ReadiumEngine 自动翻页方向边界、备份中分类/置顶、字体切换位置、分块模式切换重复朗读、WakeLock 2 小时超时等（多数为既有代码，非本次引入）
- 上一轮子代理提交的截图曾损坏/伪造，已全部丢弃重做；本次证据均为主代理亲测

## Qodo
- Round 1：修复 EPUB 解压总量上限、未知声明编码回退探测、备份先解码后写入、导出取消检查
- Round 2：补 mimetype 条目读取上限；按硬性止损不进入第 3 轮
