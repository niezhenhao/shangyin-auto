# 上音（ShangYin）

一款运行在 Android 手机上的自动看广告应用，无需电脑，全部在手机上完成：截图 → OCR 文字识别 → 匹配目标词 → 自动点击。

- **包名**：`com.shangyin.auto`
- **版本**：4.3.2（正式版）
- **最低系统**：Android 8.0（API 26），推荐 Android 11+

> 本软件完全免费，代码托管于 GitHub 与 Gitee 镜像仓库。

## 支持的平台

| 平台 | 包名 | 广告类型 |
|------|------|----------|
| 汽水音乐 | com.luna.music | 领取奖励、继续观看、领取成功 |
| QQ音乐 | com.tencent.qqmusic | 看广告、浏览N秒、跳过广告 |
| 酷狗音乐 | com.kugou.android | 自动看广告续时长 |
| 网易云音乐 | com.netease.cloudmusic | 观看领奖励、去观看、停留N秒 |

## 主要功能

### 广告自动化
- **离线 OCR**：使用 ML Kit 离线中文识别，无需网络
- **智能点击**：支持 Shizuku（推荐）和无障碍服务两种点击通道
- **多重防护**：自动识别直播广告/下载类广告并优先点击取消按钮
- **倒计时识别**：优先识别右上角白色倒计时，支持提前终止
- **卡死保护**：加入最大等待上限与降级路径，防止无限等待

### 音乐播放器
- 内置洛雪音源，支持在线搜索与播放
- 歌曲搜索、收藏、播放列表管理
- 歌词显示、桌面歌词、均衡器
- 支持导入自定义音源脚本

### 其他特性
- 悬浮窗控制：暂停/模拟/停止/日志显示
- 权限引导：一键跳转各权限设置页面
- 使用说明：内置详细操作指引
- 版本更新检测：支持 GitHub/Gitee 双源检测

## 下载安装

| 下载方式 | 地址 |
|----------|------|
| GitHub Release（推荐） | https://github.com/niezhenhao/shangyin-auto/releases/download/v4.3.2/ShangYin-v4.3.2-release.apk |
| Gitee 发行版（国内推荐） | https://gitee.com/hejncdjd/shangyin-auto/releases/download/v4.3.2/ShangYin-v4.3.2-release.apk |

> **注意**：若手机已安装 1.0.0（debug 签名），请先卸载再安装；2.0.0 及之后版本为同一 release 签名，可直接覆盖升级。

## 权限说明

| 权限 | 用途 |
|------|------|
| 屏幕截图（MediaProjection） | 采集屏幕画面用于 OCR 识别 |
| 悬浮窗 | 显示悬浮控制条 |
| 无障碍服务 | 作为点击通道的兜底方案 |
| 电池优化白名单 | 防止后台被系统杀进程 |
| 存储权限 | 音乐下载、样本采集 |

## 使用说明

1. **授予权限**：首次启动按提示授权屏幕录制、悬浮窗、无障碍等服务
2. **启动 Shizuku（推荐）**：在「无线调试启动」页面按步骤配对 Shizuku
3. **开始运行**：点击「看广告启动」即可自动识别并点击
4. **模拟测试**：点击「模拟跑一遍」可只识别不点击，用于验证识别效果

## 项目结构

```
app/src/main/java/com/shangyin/auto/
├── MainActivity.kt              # 主界面入口
├── ShangYinApp.kt              # Application 类
├── WirelessDebugActivity.kt    # Shizuku 无线调试启动
├── core/                       # 核心自动化模块
│   ├── AutoRunner.kt          # 汽水音乐主循环
│   ├── QqRunner.kt            # QQ音乐状态机
│   ├── KugouRunner.kt         # 酷狗音乐状态机
│   ├── CloudFlowRunner.kt     # 网易云状态机
│   ├── OcrEngine.kt           # ML Kit OCR 引擎
│   ├── ScreenCapture.kt       # 屏幕采集
│   ├── Clicker.kt             # 双通道点击
│   └── TextMatch.kt           # 文字匹配
├── music/                      # 音乐播放器模块
│   ├── MusicPlayer.kt         # 播放核心
│   ├── MusicHub.kt            # 音乐功能入口
│   ├── SourceRepository.kt    # 音源管理
│   ├── LxSourceEngine.kt      # 洛雪脚本引擎
│   └── JsMusicSource.kt       # 自定义音源
├── a11y/                       # 无障碍服务
├── overlay/                    # 悬浮窗
├── service/                    # 后台服务
└── util/                       # 工具类
```

## 常见问题

**Q: 为什么需要 Shizuku？**
A: Shizuku 通过 shell 执行 `input tap`，速度快且不受无障碍限制，是推荐的点击通道。

**Q: 没有 Shizuku 怎么办？**
A: 可使用无障碍服务作为兜底方案，完全离线可用。

**Q: 识别不准确怎么办？**
A: 可先点击「模拟跑一遍」查看识别效果，调整手机屏幕亮度或 OCR 缩放参数。

**Q: APK 太大怎么办？**
A: 约 44MB，主要占用是 ML Kit 中文 OCR 离线模型，暂时无法精简。

## 反馈与支持

- 问题反馈：https://gitee.com/hejncdjd/shangyin-auto/issues
- QQ 群：1138450954

---

**本软件完全免费，禁止任何形式的售卖行为。**