# 上音（ShangYin）

讲一下为什么需要口令密码，防止版本被人发到闲鱼等买卖平台上进行二次贩卖，因为这个软件本来就是公益免费的。

Android 端本地自动看广告工具：通过 ADB + 离线 OCR 识别「领取奖励 / 继续观看 / 跳过广告 / 关闭」等按钮并自动点击，误入直播间自动退出。全程在手机本地完成，不需要电脑，也不需要数据线。

目前支持：汽水音乐、QQ 音乐、酷狗音乐、网易云音乐。

iOS 端为配套客户端（预编译未签名 ipa，需自签后安装），运行同样带口令锁屏。

## 基本信息

| 项目 | 说明 |
| --- | --- |
| 包名 | `com.shangyin.auto` |
| 版本 | 4.3.32（versionCode 81） |
| 最低系统 | Android 8.0（API 26），推荐 Android 11 及以上 |
| 安装包 | `dist/ShangYin-v4.3.32-release.apk` |

## 下载

- GitHub Release（推荐）：<https://github.com/niezhenhao/shangyin-auto/releases/latest>
- GitHub 直链：<https://github.com/niezhenhao/shangyin-auto/releases/download/v4.3.32/ShangYin-v4.3.32-release.apk>
- Gitee（国内）：<https://gitee.com/hejncdjd/shangyin-auto/blob/main/dist/ShangYin-v4.3.32-release.apk>（文件较大，需登录 Gitee 后点击下载）

### iOS 端（未签名 ipa）

- GitHub Release：<https://github.com/niezhenhao/shangyin-auto/releases/tag/ios-latest>
- 直链：<https://github.com/niezhenhao/shangyin-auto/releases/download/ios-latest/ShangYinIOS-unsigned.ipa>
- Gitee Release：<https://gitee.com/hejncdjd/shangyin-auto/releases>
- 仓库内副本：`dist/ShangYinIOS-unsigned.ipa`

ipa 未签名，需用自签工具（如 Sideloadly、爱思助手、AltStore 等）配合自己的证书签名后安装。

## 说明

- 首次启动需输入访问口令，校验通过后本机长期免输。老版本覆盖升级后需按提示重新输入一次口令。
- 升级覆盖安装即可，无需卸载（1.0.0 的 Abug 签名包除外，需先卸载）。
- 本仓库仅提供安装包，不再提供源码。
- iOS 端自 v4.3.17 起不再维护源码，仓库只保留已编译的未签名 ipa；后续 iOS 版本如需更新，请自行基于既有源码构建。
- PC 端同类工具：<https://github.com/niezhenhao/qishuiNZH-auto>
- 交流群：QQ 1138450954

## 许可

- 仅限个人学习与技术交流免费使用。
- 严禁任何形式的商业化（售卖、付费分发、捆绑销售、付费代下载、植入广告或引流变现等）。
- 严禁倒卖、转售、二次打包收费，严禁以本软件或其衍生包牟利；违反即终止授权并自行承担法律责任。
- 完整条款见 [LICENSE](LICENSE)。

> 仅供个人学习研究使用，请遵守各平台用户协议；盗版必究。