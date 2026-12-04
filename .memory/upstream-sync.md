---
name: upstream-sync
description: SmartTube 上游同步与本 fork 字幕增强的保留方式
type: project
---

**Why**

本仓库 origin 为 dingba809/SmartTube，原始上游为 yuliskov/SmartTube。启用自动同步时的上游基准为 Stable 版本 **`32.80s`**，CI 与主要构建目标使用 **`ststable`** flavor。

**How to apply**

- `Sync upstream Stable with AI subtitles` 每 6 小时检查上游最新正式 GitHub Release。它把上游标签合并到 fork 的默认分支历史，保留 AI 字幕提交和 fork 的 `.github` 配置。
- 合并后递归同步 `MediaServiceCore` 与 `SharedModules`，通过字幕单元测试、lint 并上传 `ststableDebug` 的四种 APK 后，才推送对应提交。APK 使用 GitHub runner 的调试签名，覆盖安装需要与电视上已安装版本的签名匹配。
- 新版构建完成或流程失败时，GitHub Actions 会建 Issue 并指派给仓库所有者。合并冲突时，从运行日志查看文件，手动合并上游标签并保留字幕改动，推送后用 `rebuild` 重新验证。
- 在 Actions 中可以手动运行这个工作流。选中 `rebuild` 可重建已经合入的版本。公开仓库连续 60 天无活动时，GitHub 可能停用定时流程，可在 Actions 中重新启用。

**Related**

[[subtitle-selection]]
