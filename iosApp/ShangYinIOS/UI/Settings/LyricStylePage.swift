//
//  LyricStylePage.swift
//  ShangYinIOS
//
//  歌词界面自定义页（iOS 版）—— 对应 Android LyricsStylePage.kt
//  竖屏/横屏各一组，折叠面板，底部总恢复按钮
//

import SwiftUI

struct LyricStylePage: View {
    @Environment(\.dismiss) private var dismiss
    @State private var portraitStyle = MusicStore.shared.lyricStyle(landscape: false)
    @State private var landscapeStyle = MusicStore.shared.lyricStyle(landscape: true)
    @State private var portraitExpanded = true
    @State private var landscapeExpanded = false
    @State private var showResetAll = false

    var body: some View {
        List {
            Section {
                Text("竖屏与横屏分别保存；文字颜色与背景图可同时生效")
                    .font(.caption)
                    .foregroundColor(.secondary)
            }

            // 竖屏折叠面板
            Section {
                if portraitExpanded {
                    lyricStyleRows(style: $portraitStyle, landscape: false)
                }
            } header: {
                collapseHeader("竖屏", expanded: $portraitExpanded)
            }

            // 横屏折叠面板
            Section {
                if landscapeExpanded {
                    lyricStyleRows(style: $landscapeStyle, landscape: true)
                }
            } header: {
                collapseHeader("横屏", expanded: $landscapeExpanded)
            }

            // 总恢复按钮
            Section {
                Button(role: .destructive) {
                    showResetAll = true
                } label: {
                    Text("恢复默认（竖屏+横屏全部）")
                }
            }
        }
        .navigationTitle("歌词界面自定义")
        .navigationBarTitleDisplayMode(.inline)
        .alert("恢复默认", isPresented: $showResetAll) {
            Button("取消", role: .cancel) {}
            Button("恢复", role: .destructive) {
                MusicStore.shared.resetAllLyricStyles()
                portraitStyle = MusicStore.shared.lyricStyle(landscape: false)
                landscapeStyle = MusicStore.shared.lyricStyle(landscape: true)
            }
        } message: {
            Text("将清空竖屏和横屏的所有自定义（颜色/渐变/图片/视频/轮播），确定？")
        }
    }

    // MARK: - 折叠标题

    private func collapseHeader(_ title: String, expanded: Binding<Bool>) -> some View {
        HStack {
            Text(title).bold()
            Spacer()
            Image(systemName: expanded.wrappedValue ? "chevron.up" : "chevron.down")
                .foregroundColor(.secondary)
        }
        .contentShape(Rectangle())
        .onTapGesture {
            withAnimation { expanded.wrappedValue.toggle() }
        }
    }

    // MARK: - 样式行

    @ViewBuilder
    private func lyricStyleRows(style: Binding<LyricStyle>, landscape: Bool) -> some View {
        // 歌词颜色
        NavigationLink("歌词颜色") {
            ColorPickerView(color: style.wrappedValue.color) { newColor in
                style.wrappedValue.color = newColor
                style.wrappedValue.gradientOn = false
                save(landscape: landscape)
            }
        }
        // 字体渐变
        NavigationLink("字体渐变色") {
            GradientPickerView(
                start: style.wrappedValue.gradStart,
                end: style.wrappedValue.gradEnd
            ) { s, e in
                style.wrappedValue.gradientOn = true
                style.wrappedValue.gradStart = s
                style.wrappedValue.gradEnd = e
                save(landscape: landscape)
            }
        }
        // 背景渐变
        NavigationLink("背景渐变色") {
            GradientPickerView(
                start: style.wrappedValue.bgGradStart,
                end: style.wrappedValue.bgGradEnd
            ) { s, e in
                style.wrappedValue.bgGradOn = true
                style.wrappedValue.bgGradStart = s
                style.wrappedValue.bgGradEnd = e
                style.wrappedValue.imageUri = ""
                save(landscape: landscape)
            }
        }
        // 本地图片（占位：PHPicker 后续接入）
        LabeledContent("本地图片", value: style.wrappedValue.imageUri.isEmpty ? "未设置" : "已设置")
        // 视频
        LabeledContent("视频", value: style.wrappedValue.videoUri.isEmpty ? "未设置" : "已设置")
        // 轮播 + 间隔
        LabeledContent("轮播", value: carouselText(style.wrappedValue))

        // 单组恢复
        Button(role: .destructive) {
            MusicStore.shared.resetLyricStyle(landscape: landscape)
            if landscape {
                landscapeStyle = MusicStore.shared.lyricStyle(landscape: true)
            } else {
                portraitStyle = MusicStore.shared.lyricStyle(landscape: false)
            }
        } label: {
            Text("恢复默认（仅清\(landscape ? "横屏" : "竖屏")）")
        }
    }

    private func carouselText(_ s: LyricStyle) -> String {
        let count = s.carouselUris.split(separator: ",").filter { !$0.isEmpty }.count
        let sec = s.carouselIntervalMs / 1000
        return count > 0 ? "已设置(\(count)张/\(sec)秒)" : "未设置"
    }

    private func save(landscape: Bool) {
        if landscape {
            MusicStore.shared.saveLyricStyle(landscape: true, landscapeStyle)
        } else {
            MusicStore.shared.saveLyricStyle(landscape: false, portraitStyle)
        }
    }
}

// MARK: - 颜色选择器（占位）

struct ColorPickerView: View {
    let initial: Int
    let onPick: (Int) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var pickerColor: Color

    init(color: Int, onPick: @escaping (Int) -> Void) {
        self.initial = color
        self.onPick = onPick
        // ARGB int -> Color（忽略 alpha，默认不透明）
        let r = Double((color >> 16) & 0xFF) / 255.0
        let g = Double((color >> 8) & 0xFF) / 255.0
        let b = Double(color & 0xFF) / 255.0
        _pickerColor = State(initialValue: Color(red: r, green: g, blue: b))
    }

    var body: some View {
        Form {
            ColorPicker("选择颜色", selection: $pickerColor, supportsOpacity: false)
            Button("确定") {
                onPick(pickerColor.toARGB())
                dismiss()
            }
        }
        .navigationTitle("歌词颜色")
    }
}

// MARK: - 渐变选择器（占位）

struct GradientPickerView: View {
    let start: Int
    let end: Int
    let onSave: (Int, Int) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var startColor = Color.red
    @State private var endColor = Color.blue

    var body: some View {
        Form {
            ColorPicker("起始色", selection: $startColor)
            ColorPicker("结束色", selection: $endColor)
            Button("确定") {
                onSave(startColor.toARGB(), endColor.toARGB())
                dismiss()
            }
        }
        .navigationTitle("渐变色")
    }
}

// MARK: - Color <-> ARGB 转换

extension Color {
    func toARGB() -> Int {
        let uiColor = UIColor(self)
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        uiColor.getRed(&r, green: &g, blue: &b, alpha: &a)
        return (Int(a * 255) << 24) | (Int(r * 255) << 16) | (Int(g * 255) << 8) | Int(b * 255)
    }
}
