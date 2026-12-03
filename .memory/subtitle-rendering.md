---
name: subtitle-rendering
description: 防止字幕重复回调、ASR 相邻重复与慢模型响应滞后问题
type: project
---

**Why**

ExoPlayer 可重复提交当前同一条 Cue，且 YouTube ASR VTT 每句常伴随一条双行滚动 Cue 和一条 10ms 单行定格 Cue，若预取时不合并相邻重复会把同一句话发给模型两遍。大包非流式请求、从 00:00 死板顺序预取、以及实时单句队列积压，都会导致慢模型在显示时间窗口过后才返回译文。

**How to apply**

1. 重复 Cue 去重保持幂等并保留 `<br>` 行边界；`SubtitleVttParser.parseEntries` 解析并保留每条 `CueEntry` 的 `startMs`/`endMs`，对相邻完全相同的去重结果合并时间区间，并在 `SubtitlePrefetcher` 组批时用 `LinkedHashSet` 去重、过滤不可译文本。
2. `SubtitleTranslator.translateBatchStream` 使用 SSE 流式接收（`stream: true`，自动回退普通 JSON），每解析完一行立即写入 `SubtitleTranslationCache`（上限 5000）并通知主线程重绘；首批 10 句、后续 20 句、批量超时 60s，支持 `cancelBatch()` 中止旧位置请求。
3. 选轨即通过 `SubtitleManager.notifyTrackSelected()` 抢跑预取，起播与 `onSeekEnd`（`notifySeek`）按当前进度定位预取并在收到前 3 句后立即放行播放；播放中检测到预取落后时自动前跳重定位。
4. 实时端采用单槽最新优先（Latest-Only）补翻避免过期队列雪崩，已在预取批次中的文本不重复单发；默认采用方案 C（起播/Seek 短暂缓冲首批，正常播放译文未就绪时临时显示正体原文占位、收到流式译文立即切换为斜体中文，设置中提供「译文未就绪时自动暂停缓冲」开关）。

**Related**

[[subtitle-selection]]
