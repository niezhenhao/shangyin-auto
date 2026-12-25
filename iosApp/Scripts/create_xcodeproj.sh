#!/bin/bash
# 在云 Mac 上一键创建 Xcode 项目的脚本
# 用法（在 Mac 上）：
#   cd ShangYINIOS/iosApp
#   bash Scripts/create_xcodeproj.sh

set -e

APP_NAME="ShangYinIOS"
DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$DIR"

echo "==> 创建 Xcode 项目骨架"
mkdir -p "$APP_NAME.xcodeproj"

# 用 XcodeGen 或 tuist 会更方便；这里给一个最朴素的方案：
# 1. 安装 XcodeGen: brew install xcodegen
# 2. 在 iosApp/ 下放 project.yml（已附带示例）
# 3. 运行 xcodegen generate

if command -v xcodegen &> /dev/null; then
    echo "==> 检测到 XcodeGen，正在生成项目"
    xcodegen generate
    echo "==> 完成！打开 $APP_NAME.xcodeproj"
    open "$APP_NAME.xcodeproj"
else
    echo "未安装 xcodegen。请先执行："
    echo "  brew install xcodegen"
    echo "然后重新运行本脚本。"
    echo ""
    echo "或者手动方案："
    echo "  1. 打开 Xcode -> New Project -> iOS -> App"
    echo "  2. 产品名填 $APP_NAME，Interface 选 SwiftUI"
    echo "  3. 把 ShangYinIOS/ 文件夹拖进项目 navigator（选 'Create groups'）"
fi
