---
name: subtitle-selection
description: 自动原语言识别、AI 翻译默认开启、斜体区分及共享字幕 ID 的处理
type: project
---

**Why**

用户希望直观、自动地将外语视频的原始语言字幕翻译为中文（默认仅译文，开启 AI 翻译时使用斜体字体以区分原生字幕），同时保持中文原声视频不自动开启字幕、已有上传中文字幕的视频直接显示原生中文字幕且不启用 AI 翻译。YouTube 自动生成轨 ID 可以是 `a.en`/`a.ja` 等；多个机翻字幕共用原始轨 vssId，且不应被当作原生中文字幕或翻译源。

**How to apply**

1. `SubtitleTranslateData` 分离“自动 AI 翻译”全局总开关（默认开启）与当前轨道翻译状态；切换轨道或视频绝不覆盖总开关。默认显示模式为仅译文（`isBilingual = false`）。
2. 视频加载时通过 `SubtitleTrackPreference.decide(..., autoTrigger = true)` 自动识别视频原语言（ASR 轨语言 → 原始音轨语言 → `-orig` 上传字幕 → 单一上传字幕）：
   - 原声即目标语言（如中文视频）：自动播放不开字幕；手动短按 CC 显示原生中文字幕。
   - 外语视频有上传中文字幕：自动显示原生中文字幕（普通字体，不开启 AI 翻译）。
   - 其他外语视频：优先选择上传的原始语言字幕，其次选择 ASR 自动生成的原始语言字幕作为 AI 翻译源（兜底再选其他上传/ASR 非目标语言字幕）；YouTube 机翻轨（`tlang=` 或 `*`）不参与自动选轨。
3. `SubtitleManager` 仅在总开关开启、API 已配置且当前选中轨为非目标语言时激活翻译，并通过 `SubtitleView.setItalic(true)`（`TextPaint.setTextSkewX(-0.25f)`）保留用户颜色同时以斜体区分 AI 翻译字幕。
4. 编译完成不自动安装电视，等待用户明确同意。

**Related**

[[upstream-sync]]
