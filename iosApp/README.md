# ShangYinIOS —— iOS 版上音音乐 App

这是「上音」Android 音乐 App 的 iOS 移植版本。

## 目录结构

```
ShangYINIOS/
├── (Android 源码，作为参考)         ← 复制自 ../ShangYin/
│   ├── app/src/main/java/com/shangyin/auto/music/
│   └── ...
│
└── iosApp/                          ← iOS 工程（SwiftUI）
    ├── ShangYinIOS/
    │   ├── ShangYinIOSApp.swift    ← App 入口
    │   ├── Models/                  ← Song / Playlist / LyricLine
    │   ├── Store/
    │   │   └── MusicStore.swift     ← UserDefaults 存储（对齐 Android Key）
    │   ├── Network/
    │   │   └── CatalogApi.swift     ← 网易云/QQ/bilibili 目录接口
    │   ├── Player/
    │   │   └── PlayerManager.swift  ← AVPlayer 封装
    │   └── UI/
    │       ├── RootTabView.swift   ← Tab 容器
    │       ├── Home/HomeView.swift  ← 首页 + 每日推荐 + 搜索
    │       ├── Player/
    │       │   ├── MusicHubView.swift  ← 音乐 Tab + 迷你播放条
    │       │   └── PlayerPage.swift    ← 全屏播放页
    │       ├── Lyrics/LyricsView.swift    ← 歌词页
    │       └── Settings/
    │           ├── SettingsView.swift      ← 设置页
    │           └── LyricStylePage.swift    ← 歌词界面自定义（竖屏/横屏折叠）
    ├── project.yml                  ← XcodeGen 配置
    ├── project.json                 ← 项目元数据（说明用）
    └── Scripts/
        └── create_xcodeproj.sh      ← 云 Mac 一键建项目脚本
```

## 与 Android 端字段对齐

| Android (Kotlin)            | iOS (Swift)                  | 说明                |
|-----------------------------|------------------------------|---------------------|
| `data class Song`           | `struct Song: Codable`       | 歌曲模型             |
| `data class Playlist`       | `struct Playlist: Codable`   | 自建歌单             |
| `data class LyricStyle`     | `struct LyricStyle: Codable` | 歌词样式（含视频/轮播）|
| `object MusicStore`         | `final class MusicStore`     | UserDefaults 单例    |
| `SharedPreferences`          | `UserDefaults`               | 键名保持一致          |
| `object CatalogApi`          | `final class CatalogApi`     | async/await 网络层   |
| `MusicPlayer`                | `PlayerManager`              | AVPlayer             |

## 在云 Mac 上构建（GitHub Actions / MacStadium）

```bash
cd iosApp

# 1. 安装 XcodeGen（如果没装）
brew install xcodegen

# 2. 生成 Xcode 项目
xcodegen generate

# 3. 编译
xcodebuild -project ShangYinIOS.xcodeproj \
           -scheme ShangYinIOS \
           -destination 'platform=iOS Simulator,name=iPhone 15' \
           build

# 4. 跑模拟器
open ShangYinIOS.xcodeproj   # 用 Xcode 打开运行
```

## GitHub Actions 自动构建（已落地）

仓库 `.github/workflows/ios-build.yml` 已在**免费 macos-latest runner** 上跑通：
推送到 `ios` 分支（或手动 workflow_dispatch）即自动执行
`xcodegen generate` → 模拟器编译校验 → 真机编译（不签名）→ 打包未签名 ipa → 上传 artifact。

安装方式：下载 artifact 中的 `ShangYinIOS-unsigned.ipa`，用 Sideloadly / AltStore 自签后装到 iPhone。

最低系统版本：iOS 17.0（源码使用了 NavigationStack / LabeledContent / ContentUnavailableView / #Preview）。

在 `.github/workflows/ios-build.yml` 里：

```yaml
jobs:
  build:
    runs-on: macos-latest
    steps:
      - uses: actions/checkout@v4
      - name: Install XcodeGen
        run: brew install xcodegen
      - name: Generate project
        working-directory: iosApp
        run: xcodegen generate
      - name: Build
        working-directory: iosApp
        run: xcodebuild -project ShangYinIOS.xcodeproj -scheme ShangYinIOS -sdk iphonesimulator build
```

## 当前进度

### ✅ 已完成（iOS 版骨架）
- 模型层：Song / Playlist / DownloadTask / LyricLine / LyricStyle
- 存储层：MusicStore（收藏 / 历史 / 歌单 / 歌词样式竖屏横屏 / 主题语言）
- 网络层：网易云搜索 / 每日推荐 / PlaylistOut 导入（占位）
- 播放器：AVPlayer 封装、播放/暂停/上下曲/seek
- UI 骨架：TabView、首页、音乐 Tab、全屏播放页、歌词页、设置页、歌词自定义页（折叠）

### 🚧 待接入（后续迭代）
- [ ] 真实歌词解析（LRC 格式、逐字滚动）
- [ ] PHPicker 选图（本地图片 / 视频 / 轮播多图）
- [ ] VideoPlayer 视频背景
- [ ] 轮播定时器（已在 LyricsView 留好 Timer 占位）
- [ ] lx 脚本音源解析（Swift 无法直接跑 JS，需要重写为 Swift）
- [ ] bilibili / QQ 音乐目录接口完整解析
- [ ] 蓝牙控制（AVAudioSession + MPRemoteCommandCenter）
- [ ] 上架 App Store 签名 / 证书
