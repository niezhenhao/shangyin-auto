---

# 上音（ShangYin）
# 新版本已上传，可以使用，增加了不少音源，当然有一些歌词不显示，也正常，预设可以调整进入页面的选择
# 开机密码放在了qq群里，目前已开通qq群：1138450954，需要测试版本去群里面，群文件下载，需要改一下文件夹后缀名.1删除
# 目前Github上面所有的Releases正式版本已经移除，保留2.0.0，首版原始文件，在Gitee镜像仓库 `hejncdjd/shangyin-auto`（两处代码、历史 tag 完全一致）。上面还有所有的历史版本，可以去这里下载
# Gitee镜像仓库：https://gitee.com/hejncdjd/shangyin-auto
## 同时在正式版本出来之后移除Gitee所有的历史版本
# 测试的4.3.3还在做,有问题的麻烦在lssues，New issue，
<img width="1249" height="720" alt="屏幕截图 2026-12-19 164550" src="https://github.com/user-attachments/assets/82cf0b46-1a03-4a60-92c1-8dc95900e6a4" />

# 麻烦有问题在lssues提出来，同时加上版本号，识别用的无障碍还是shizuku，加上截图

# 还有个是您把apk安装包卖在闲鱼等买卖平台，请标一下出处，谢谢配合。

## 目前是有ios的开发想法的，苦于没有ios的设备，如果有兄弟有想法的麻烦开一个Issues

把 PC 端 `qishui-auto` ：https://github.com/niezhenhao/qishuiNZH-auto
ADB + OCR 自动看广告脚本，改造成手机本地运行的 Android App。
不需要电脑、不需要数据线，全部在手机上完成：截图 → 离线中文 OCR → 匹配目标词 → 点击。

- 包名：`com.shangyin.auto`
- 版本：**4.3.2**（正式版，release 正式签名，内置防盗版校验，已接入崩溃监控）
- 最低系统：Android 8.0（API 26），推荐 Android 11+（无线调试启动 Shizuku 需要 11+）

> 本软件**完全免费**，代码托管在 GitHub 仓库 `niezhenhao/shangyin-auto` 与 Gitee 镜像仓库 `hejncdjd/shangyin-auto`（两处代码、历史 tag 完全一致）。
> **盗版必究。**


## 下载安装

| 方式 | 地址 |
| --- | --- |
| GitHub Release 附件（推荐） | https://github.com/niezhenhao/shangyin-auto/releases/download/v4.3.2/ShangYin-v4.3.2-release.apk |
| Gitee 发行版附件（国内推荐） | https://gitee.com/hejncdjd/shangyin-auto/releases/download/v4.3.2/ShangYin-v4.3.2-release.apk |
| GitHub Releases 页面 | https://github.com/niezhenhao/shangyin-auto/releases/tag/v4.3.2 |
| Gitee 发行版页面 | https://gitee.com/hejncdjd/shangyin-auto/releases/tag/v4.3.2 |

安装前注意：若手机已装 1.0.0（debug 签名），请先卸载再装；2.0.0 及之后均为同一 release 签名，可直接覆盖升级。

## 4.3.2 更新（正式版 · 直播广告可取消 + 倒计时识别与卡死修复 + 音源与闪退修复）

针对 issue 反馈的四类自动化问题与音乐模块问题修复（issue 反馈环境为 OPPO Reno8 Pro）：

- 直播 / 下载类广告：识别到广告页为直播、应用商店或下载安装类内容时，改为优先点击广告中部或右上角的「取消」类按钮终止广告，不再停留在广告页被反复弹窗、也不再自动跳转进直播；用户手动关掉提示后不会被立刻弹回（提示做去重与节流，仅状态真正变化时再提示）。
- 倒计时识别：优先读取右上角白色倒计时（与右侧另一个黑灰时间区分）；广告在剩余约 5 秒提前弹出窗口时，一旦检测到广告层消失或被弹窗覆盖，立即中断旧倒计时判定并转入下一步，不再等旧倒计时、不再卡住。
- 「倒计时未归零」卡死（尤其应用商店类广告）：不再无限等待，加入最大等待上限与降级路径（点取消 / 关闭 → 重试 → 记录原因退出本轮），并输出卡死日志便于定位。
- 音乐音源全部不可用：重做音源解析层为统一解析器（逐源尝试 + 单源预算 + 逐级回退 + 轻量音频探测校验），内置源真实可搜可播；导入的洛雪 .js 音源即使未声明 supportedSources 也能参与搜索；某源失败自动尝试下一个启用源。
- 点搜索结果闪退：音乐模块协程统一挂载异常处理器，点歌、切歌、进度拖动、音源管理、在线导入与可用性检测全部入口加异常捕获与主线程保护，异常改为可见提示，不再闪退。
- 音源可用性检测：内置源与导入源改为并发检测（最多 4 路并行），单个脚本源加载失败不再拖住整轮检测，「检测中」不会长期停住；洛雪脚本源加载超时由 35s 收紧到 20s。
- 版本号同步为 4.3.2（versionCode 60），正式签名与历史版本一致，可直接覆盖升级。



## 2.0.0 更新

| 项 | 2.0.0 的变化 |
| --- | --- |
| 误判直播间 | 连续未命中不再触发返回键退出页面（原逻辑会误退），改为只在日志提示，循环继续 |
| 使用说明 | 新增内置说明弹窗：做什么、用到哪些权限及用途、分步操作、注意事项；首次启动自动弹一次，之后可从主界面右上角「使用说明」再次打开 |
| 运行流畅度 | 屏幕采集按需等比缩小后直接建虚拟屏，去掉每帧全屏 Bitmap + 缩放；解码缓冲与点击通道复用；日志增量渲染，不再整屏重建；OCR 与点击在独立线程，主线程不阻塞 |
| 签名与分发 | 配置 release 签名（keystore + v1/v2/v3），输出可长期覆盖安装的正式包 |

## 界面与功能

主界面只保留必要动作，去掉一切多余元素：

| 入口 | 作用 |
| --- | --- |
| 看广告启动 | 授权屏幕录制后开始自动识别并点击 |
| 模拟跑一遍 | 只识别、不点击，最多 6 轮 / 45 秒，用于确认识别是否正确 |
| 悬浮窗 | 启动待命模式并显示可拖动的悬浮控制条（暂停 / 模拟 / 停止 / 最新日志） |
| 停止 | 立即结束运行并释放屏幕采集 |
| 使用说明 | 打开内置说明弹窗（做什么 / 权限用途 / 操作步骤 / 注意事项） |
| 进入无线调试启动 | 进入 Shizuku 无线调试启动向导 |

权限中心一屏列全，逐项可跳转：屏幕截图、悬浮窗、无障碍点击、电池优化白名单。

## 自动化规则（与 PC 版一一对应）

| 项 | 取值 |
| --- | --- |
| 目标词优先级 | 领取奖励 → 继续观看 → 领取成功 |
| OCR 置信度阈值 | 0.5 |
| OCR 缩放宽度 | 720px |
| 轮询间隔 | 1200ms |
| 点击冷却 | 2000ms（「领取成功」不冷却） |
| ROI 校验 | 领取奖励/继续观看：中央 (0.25–0.75)x(0.35–0.70)；领取成功：近全屏 |
| 排除词 | 秒 / 解锁 / 后可领取 / 第 |
| 连续未命中 | 仅写日志（`maxMisses=8`），不返回、不退出页面 |
| 直播间判定 | 顶部（y < 屏高×0.25）出现「关注 / 更多直播」时判定为误入，但 2.0.0 已不再自动退出 |
| 加时长 ROI | 3.1.0：`加时长` 专用 (0.70–0.90)x(0.105–0.185)，与右上角关闭位不重叠 |
| 关闭热区 | 3.1.0：普通目标落点落入 (0.88–1.00)x(0.030–0.200) 一律不点 |
| QQ音乐阶段 | 3.1.0：IDLE → JUMP_WAIT → IN_THIRD → RETURNING → SUCCESS_WAIT → DONE_PAGE |
| QQ音乐停留 | 3.1.0：按页面「浏览 N 秒」动态计算，含上下限保护 |
| 额度弹窗 ROI | 3.2.0：弹窗区 (0.10–0.90)x(0.380–0.640)，取消热区 (0.30–0.70)x(0.545–0.615) |
| 付费词拦截 | 3.2.0：含开通/会员/元/畅听/VIP/¥/续费/支付/购买/特惠/首月/充值 一律不点 |

## 点击通道

- Shizuku（推荐）：通过 shell 执行 `input tap`，速度快、不受无障碍限制。
- 无障碍服务：完全离线可用，无需 Shizuku，作为兜底方案。

## Shizuku 无线调试启动

App 内「进入无线调试启动」页做了三件事：

1. 分步骤图文指引（开发者选项 → 无线调试 → 配对码配对 → Shizuku 无线调试启动）
2. 用 NSD 实时发现系统广播的 `_adb-tls-pairing._tcp` / `_adb-tls-connect._tcp`，显示配对端口与连接端口，可一键复制
3. 提供直达按钮：打开开发者选项 / 打开 Shizuku / 请求授权 / 刷新状态 / 改用无障碍

## 源码结构

```
app/src/main/java/com/shangyin/auto/
├── MainActivity.kt
├── WirelessDebugActivity.kt
├── core/
│   ├── AutoConfig.kt      # 规则常量（目标词、ROI、冷却、阈值）
│   ├── TextMatch.kt       # 目标词匹配与排除词
│   ├── OcrEngine.kt       # ML Kit 离线中文 OCR
│   ├── ScreenCapture.kt   # MediaProjection + VirtualDisplay + ImageReader
│   ├── Clicker.kt         # Shizuku / 无障碍双通道点击
│   ├── AutoRunner.kt      # 汽水音乐主循环：截图 → OCR → 匹配 → 点击
│   ├── QqRunner.kt        # 3.1.0 QQ音乐五阶段状态机
│   ├── QqConfig.kt        # 3.1.0 QQ音乐规则表与 ROI 预设（含关闭热区）
│   ├── QqText.kt          # 3.1.0 文案归一化 / 停留秒数 / 任务页判定
│   ├── KugouRunner.kt     # 3.5.0 酷狗音乐五阶段状态机
│   ├── KugouConfig.kt     # 3.5.0 酷狗规则表与 ROI 预设
│   ├── KugouText.kt       # 3.5.0 酷狗文案归一化与页面判定
│   ├── Platform.kt        # 3.1.0 三平台标识与互斥
│   ├── ForegroundApp.kt   # 3.1.0 前台 App 判定
│   ├── AppFinder.kt       # 4.2.0 目标应用放开式识别（主包名精确 / 前缀变体 / Shizuku 兜底）
│   ├── CloudFlowRunner.kt # 4.1.6 网易云业务流程状态机（V1/V2 分支 / 「确定退出吗？」确认框识别为中继态 / V1 双广告链路继续观看 / 第三方停留达标再逐级返回 / 立即解锁收尾 / 阶段耗时日志 / 到账判定）
│   ├── CloudProfile.kt    # 4.1.3 网易云界面版本画像（V1 旧版 / V2 新版特征词与自动判定）
│   ├── UiDriver.kt        # 4.1.2 双通道执行层（无障碍 / Shizuku）
│   └── SampleCollector.kt # 4.1.2 内置样本采集（默认关闭 / 脱敏 / 仅本机）
├── ui/GuideDialog.kt      # 2.0.0 使用说明弹窗
├── util/
│   ├── IntegrityGuard.kt  # 2.1.0 防盗版：签名 / 包名 / 注入痕迹校验
│   ├── LogBus.kt
│   ├── UpdateChecker.kt  # 版本更新检测（GitHub Release，启动自动 + 手动兜底）
│   ├── ShizukuUtil.kt
│   └── WirelessDebugScanner.kt
├── a11y/TapService.kt
├── overlay/FloatingPanel.kt
└── service/AutoService.kt
app/src/main/res/layout/dialog_guide.xml   # 2.0.0 说明弹窗布局
```

## 已知限制

- 编译通过、静态逻辑对齐 PC 版，**已在在真机上跑通完整广告链路**，如果首次使用建议先点「模拟跑一遍」确认识别与 ROI 命中；
- 从 1.0.0（debug 签名）升级到 2.0.0（release 签名）因签名不同，需先卸载旧版再安装；
- Shizuku 无线调试启动依赖 Shizuku 应用本身，未安装时只能用无障碍通道；
- APK 约 44MB，主要是 ML Kit 中文 OCR 离线模型。
- **防盗版能力边界**：签名校验无法阻止别人把同一份官方 APK 挂在闲鱼上转卖（那也是官方包），只能保证——被改动/重打包/重签名的包一律不可用，官方包本身带免费声明与官方地址水印，买家拿到手一眼能看到「官方免费、禁止售卖」。若发现有人售卖，请向平台举报并附上本仓库地址。
