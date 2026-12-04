---
name: upstream-sync
description: SmartTube 上游同步与本 fork 字幕增强的保留方式
type: project
---

**Why**

本仓库 origin 为 dingba809/SmartTube，原始上游为 yuliskov/SmartTube。启用自动同步时的上游基准为 Stable 版本 **`32.80s`**，CI 与主要构建目标使用 **`ststable`** flavor。

**How to apply**

- `Sync upstream Stable with AI subtitles` 每 6 小时检查上游最新正式 GitHub Release。它把上游标签合并到 fork 的默认分支历史，保留 AI 字幕提交和 fork 的 `.github` 配置。
- 合并后递归同步 `MediaServiceCore` 与 `SharedModules`，通过字幕单元测试和 lint 后构建四种 `ststableRelease` APK。独立的发布任务用 `FORK_APK_KEYSTORE` 和 `FORK_APK_KEY_PASSWORD` 签名，经校验后推送对应提交，并在此仓库发布 APK 和 `smarttube-ai-stable.json`。
- 稳定版 APK 内置更新地址为 `dingba809/SmartTube` 最新 Release 的 `smarttube-ai-stable.json`。发布清单使用 APK 的实际版本号，下载地址指向同一个 Release，并为常用架构提供对应 APK。发布版 `versionCode` 等于 1000000 加工作流运行编号，允许发布基于同一上游版本的字幕修复。
- 所有发布版使用同一把 fork 签名密钥。首次从旧的调试签名 APK 迁移需要重新安装。后续签名密钥应继续使用原件，本机备份在 `~/Library/Application Support/SmartTube Fork Signing`。
- 新版构建完成或流程失败时，GitHub Actions 会建 Issue 并指派给仓库所有者。合并冲突时，从运行日志查看文件，手动合并上游标签并保留字幕改动，推送后用 `rebuild` 重新验证。
- 在 Actions 中可以手动运行这个工作流。选中 `rebuild` 可重建已经合入的版本。公开仓库连续 60 天无活动时，GitHub 可能停用定时流程，可在 Actions 中重新启用。

**Related**

[[subtitle-selection]]
