<div align="center">

# SPW AutoMix

**为 Salt Player for Windows 打造的双轨 DJ 转场编辑器与自动混音插件**

自动选点 · 对拍与低音交接 · 队列智能重排 · 原生 SaltUI 材质融合

[![Release](https://img.shields.io/github/v/release/Jethuit/SPW-AutoMix?style=flat-square&label=Release&color=2563EB)](https://github.com/Jethuit/SPW-AutoMix/releases)
![Platform](https://img.shields.io/badge/Platform-Windows%20x64-334155?style=flat-square)
![Host](https://img.shields.io/badge/Salt%20Player-1.20.0%20tested-0284C7?style=flat-square)
[![License](https://img.shields.io/badge/License-MIT-0F766E?style=flat-square)](LICENSE)

[**下载安装包（.spmod）**](https://github.com/Jethuit/SPW-AutoMix/releases) · [v1.1.0 更新说明](docs/releases/v1.1.0.md) · [反馈问题](https://github.com/Jethuit/SPW-AutoMix/issues)

</div>

<div align="center">

![SPW AutoMix 双轨编辑器（亚克力材质与歌单视图）](docs/images/preview-acrylic.jpg)

| 队列视图与智能重排 | 已保存过渡方案 |
| :---: | :---: |
| ![队列视图与智能重排](docs/images/preview-queue.jpg) | ![已保存过渡方案](docs/images/preview-saved.jpg) |

</div>

## 核心特性

- **双规划算法与可选的 AI 节拍引擎**。可选择原版 **J算法** 或 Spotify Mix 风格的 [**G算法**](docs/g-algorithm.md)。G算法按段落边界和逐拍特征选择切点，节拍稳定且速度接近时支持逐拍保调变速。两种规划算法都可以使用默认的传统节拍分析或离线的 Beat This! `small0` 模型。
- **全实播过渡预设与实时 BASS_FX**：内置 10 套可实播过渡预设（淡化、上升、混音、起伏、融入、瞬切、渐融、涌升、余韵、无过渡），实播链路支持高通/低通、三频段均衡、节拍同步回声与 Freeverb 混响；过渡长度覆盖 1 至 16 小节。
- **双轨波形编辑器**：上下同屏呈现退出曲（A 轨）与进入曲（B 轨）的三频波形、四角进出点时间、BPM、Camelot 调性（如 `C♯m · 12A`）及小节强拍；拖动波形即可改切点，点击下方三频圆点可按浅色 / 深色主题分别自定义波形配色。
- **试听与实播**：试听跟随 SPW 主音量和音量平衡设置。主音量调到 0 即静音，调高后从当前进度继续出声。实际切歌依次采用 **手动保存方案 → 后台自动推荐 → 原速匹配回退**。
- **队列智能重排、插队与歌单预分析**：保留已播与当前播放曲目，按 BPM、调性与衔接连贯性自动重排后续播放队列；支持一键「添加到下一首」与歌单预扫描缓存。
- **原生 SaltUI 体验**：自动跟随 SPW 的明暗主题及亚克力、云母、壁纸材质；支持跟随播放、拖拽调序与一键定位当前曲目。

## 安装与启用

> 运行环境为 **Windows x64** 上的 Salt Player for Windows，v1.1.0 的验证基线为 **SPW 1.20.0**。插件通过宿主 BASS 解码，安装包包含 `Beat This! small0` 模型和 Worker，由 SPW 的 ONNX Runtime 执行。

1. 前往 [Releases](https://github.com/Jethuit/SPW-AutoMix/releases) 下载 `SPW-AutoMix-v*.spmod`，在 SPW 的 **创意工坊** 中导入。
2. 授予两项权限并启用插件：
   - **曲库读取**：读取本地歌曲与歌单信息。
   - **类变换**：让 SPW 在切歌时采用 AutoMix 的转场方案。
3. 在 SPW 播放设置中开启 **Morvanium智能过渡**。
4. 从左侧导航栏打开 **AutoMix**（或在插件配置页点击「打开 AutoMix」）。

> [!IMPORTANT]
> 必须开启 SPW 的 **Morvanium智能过渡**，AutoMix 才会接管实际切歌；未开启时仅可在编辑器内试听。可在插件配置页的「播放接入状态」查看当前接管状态。

## 使用指南

### 选曲与试听
- 在右侧 **队列** 或 **歌单** 中点击两首歌之间的转场胶囊，或开启算法行右侧的 **跟随播放** 自动追踪正在播放的曲对（手动修改后会自动锁定当前曲对）。
- 预设选择 **自动**，点击两条波形中间的播放按钮即可试听过渡效果。

### 微调与保存
- **调整切点**：拖动上方 A 轨调整退出点，拖动下方 B 轨调整进入点；开启 **拍点磁吸** 会自动对齐小节首拍与拍点。
- **微调参数**：可切换 10 套过渡预设，或调节过渡长度（1 / 2 / 4 / 8 / 12 / 16 小节）、音量曲线、均衡器（低音交接 / 三频段）、滤波与效果（混响 / 回声）；鼠标悬停在菜单选项上时，波形会实时预览曲线。
- **保存与删除**：点击 **保存** 仅作用于当前定向曲对（A → B）；如需删除已保存方案，在右侧 **已保存** 页签中右键删除。

### 队列、歌单与更新
- **智能重排**：在 **队列** 页签点击 **智能重排**，按当前所选规划算法（J算法 / G算法）优化后续曲目顺序。
- **仅扫描**：在 **歌单** 页签选择歌单并点击 **仅扫描**，提前写入本地分析缓存以加快浏览与编辑。
- **快捷交互**：列表支持双击播放、悬停序号一键「添加到下一首」（已保存页签支持右键添加）、拖动右侧手柄调序、单击选择相邻转场，以及点击右下角定位按钮滚回当前播放曲目。
- **算法与版本**：右上角工具栏可切换规划算法、音频分析算法（传统 / AI）并打开「关于」管理更新检查（默认每日自动检查一次）。

## 常见问题

- **切歌时没有用上 AutoMix？**
  检查是否已授予「类变换」权限并开启 SPW 的「Morvanium智能过渡」，在插件配置页的「播放接入状态」可确认接管状态。若切歌前进度已超过设定切点，将进度条略微回拖即可触发。
- **歌曲显示「调性未知」？**
  调性识别置信度不足时不会强行标注，不影响自动规划与实际转场。
- **部分歌曲在扫描时被跳过？**
  单曲首次音频分析上限为 15 分钟，超长音频会自动跳过；已有的有效分析缓存仍会正常复用。
- **分析缓存保存在哪里？**
  v1.1.0 将分析结果保存在插件数据目录的 `cache/analysis.sqlite3`。从 v1.0.2 升级时会自动迁移 `analysis/tracks.sqlite3`，按需补算混音特征。

### 数据管理

在右上角打开「数据管理」，可查看已分析的歌曲数量，以及分析库、数据库日志与共享内存、历史缓存、宿主索引和 AI 运行环境的占用。点击「刷新」可重新统计，手动清理完成后会显示本次释放的空间。

- **分析数据**采用二进制存储。节拍和强拍按毫秒差值编码，无法精确表示的时间保留双精度原值。波形按字节存储，响度和混音特征保留原始浮点精度。大数据块按需无损压缩并校验。
- **首次升级**会转换旧分析库，无需重新扫描曲库。首次启用可能需要更长时间和临时磁盘空间。旧版无法直接读取新版分析库和历史归档，计划回退时请在升级前退出 SPW 并备份插件数据目录。
- **历史缓存**从 `analysis/` 归档至 `cache/legacy.sqlite3`。历史 JSON 仅在转换后能逐字节还原时采用二进制格式，其他记录保留原始内容。每批写入成功、读回内容与原文件一致后，插件才移除对应散文件。迁移中断后可再次启动或手动清理。无法归档的文件会留在原处。
- **数据库日志**由 SQLite 自动管理。迁移、清理、空闲和停用时会尝试回收，遇到占用会推迟。请勿手动删除 `-wal` 和 `-shm` 文件。

- **清理旧数据**与启动时的自动维护都只回收已有替代结果的旧缓存和闲置运行环境。歌曲失联不会触发删除。手动清理会重新检查旧文件。
- **清空分析缓存**需要再次确认，会同时清空失联歌曲的分析结果。已保存方案、设置和源音频会保留。清空会取消排队中的旧分析任务。编辑器中打开的曲对和即将播放的曲目可能立即重新生成缓存。
- **导出方案**会生成含歌曲路径的 JSON 文件。**导入方案**支持该文件和旧版 `pairs.json`，已有曲对会跳过。请将备份放在插件目录之外。
- **已保存**页签会列出待关联曲对。已有音频指纹不符、路径冲突或只有歌名与歌手匹配时，原方案保留，手动确认前不会用于实播。多条候选可逐个切换，核对 A、B 两条路径后再确认关联。
- 曲对库中的异常方案会原样隔离到同库的 `invalid_transitions` 表，正常方案仍可使用。导出只包含可读取的方案。
- 手动方案写入 `library.sqlite3`，偏好和更新设置写入 `settings.json`。迁移成功后，旧 `pairs.json` 和 `updates.json` 移入 `recovery/`，同名备份会自动编号。回退旧版前请先导出方案，旧版不会读取新版新增的方案。

## 从源码构建

### 环境要求
- **基础依赖**为 Python 3.12+、完整 JDK 25、Kotlin 编译器及本机安装的 Salt Player for Windows。构建会使用 ProGuard 裁剪随包的 UI 依赖。
- **编译推理 Worker** 需要 LLVM-MinGW 20261117（UCRT、x86_64）。可用 `AUTOMIX_BEAT_LLVM_BIN` 指向它的 `bin/` 目录。

### 构建命令

```powershell
py -3 tools/build_plugin.py
```

默认输出到 `build/libs/`，可用 `--output-dir` 指定目录。

构建使用经过验证的 `beat_this_small0_fp16_weights.onnx`。模型位于 `build/beat-eval/models/`，也可放在 `build/runtime-downloads/`。从权重重新生成时，先用 [`export_and_verify.py`](tools/beat_eval/export_and_verify.py) 导出 FP32 ONNX，再用 [`pack_small0_fp16.py`](tools/beat_eval/pack_small0_fp16.py) 压缩权重并核对拍点峰值。

## 项目结构

```text
plugin/src/
  Dsp*.kt, Spotify*.kt, MixLoudness.kt    音频解码、拍点/调性/响度分析、J/G 双算法规划与试听渲染
  Host*.kt, SidebarNav.kt                 SPW 宿主对接（播放接管、队列、歌单、导航与材质主题）
  Editor*.kt, Deck*.kt, PairWorkspace.kt  双轨编辑器、自动化控件与右侧播放列表
  QueueReordering.kt, Plan.kt             队列智能重排与曲对参数
  PlanLibrary.kt, SavedPairTracks.kt      手动方案持久化与曲目关联
  DataManagement.kt                       数据管理界面与手动清理入口
  TrackAnalysisDatabase.kt, PluginDatabase.kt  分析缓存、数据库访问与日志回收
  Analysis*.kt                            二进制编解码、压缩与数据库迁移
  LegacyAnalysis*.kt, LegacyRecord.kt      旧缓存归档和兼容读取
  SettingsMigration.kt                    偏好迁移和旧配置备份
plugin/resources/                         插件配置页与第三方许可文件
tools/                                    插件打包、依赖裁剪与 AI 节拍运行时构建脚本
tests/                                    自动选点与规划回归测试
docs/                                     展示截图与各版本发布说明
```

## 致谢

- 特别感谢 [@GaBoron](https://github.com/GaBoron) 通过 [PR #1](https://github.com/Jethuit/SPW-AutoMix/pull/1) 贡献 Spotify Mix 风格规划算法（G算法）、队列智能重排与跟随播放等核心能力。
- 宿主界面接入方式参考了 [SPW Listen Stats](plugin/resources/META-INF/LICENSE-SPW-Listen-Stats)，部分结构规则源自 [SPW-Lyrics](plugin/resources/META-INF/LICENSE-SPW-Lyrics)，两者均为 MIT 许可并随安装包提供。

## 许可证

- AutoMix 自有代码采用 [MIT 许可证](LICENSE)。
- 第三方组件保留各自许可声明：[Beat This!](plugin/resources/META-INF/LICENSE-Beat-This) · [SPW Listen Stats](plugin/resources/META-INF/LICENSE-SPW-Listen-Stats) · [SPW-Lyrics](plugin/resources/META-INF/LICENSE-SPW-Lyrics) · [SaltUI](plugin/resources/META-INF/LICENSE-SaltUI) · [Material Symbols](plugin/resources/META-INF/LICENSE-Material-Symbols) · [Compose 索引工具](tools/LICENSE-RestoreComposeIndex)。
- v0.4.0 发布包采用 LGPL v2.1 或更高版本许可的 FFmpeg。[已发布源码归档包（v0.4.0）](https://github.com/Jethuit/SPW-AutoMix/releases/download/v0.4.0/SPW-AutoMix-v0.4.0-FFmpeg-source.zip)。
