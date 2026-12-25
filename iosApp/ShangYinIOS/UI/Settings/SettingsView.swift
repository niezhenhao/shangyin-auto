//
//  SettingsView.swift
//  ShangYinIOS
//
//  设置页 —— 主题 / 语言 / 歌词界面自定义入口
//

import SwiftUI

struct SettingsView: View {
    @AppStorage("theme") private var theme: String = "dark"
    @AppStorage("autoPlay") private var autoPlay: Bool = false
    @AppStorage("downloadEnabled") private var downloadEnabled: Bool = true
    @State private var showLyricStyle = false

    var body: some View {
        NavigationStack {
            Form {
                Section("基础设置") {
                    Toggle("自动播放", isOn: $autoPlay)
                    Toggle("下载开关", isOn: $downloadEnabled)
                    Picker("主题", selection: $theme) {
                        Text("深色").tag("dark")
                        Text("浅色").tag("light")
                    }
                }

                Section("歌词界面自定义") {
                    NavigationLink(destination: LyricStylePage()) {
                        HStack {
                            Image(systemName: "textformat")
                            VStack(alignment: .leading) {
                                Text("歌词颜色 / 渐变 / 背景图")
                                Text("竖屏与横屏分别设置").font(.caption).foregroundColor(.secondary)
                            }
                        }
                    }
                }

                Section("关于") {
                    LabeledContent("版本", value: "v4.3.17 (iOS)")
                    LabeledContent("包名", value: "com.shangyin.auto.ios")
                }
            }
            .navigationTitle("设置")
        }
    }
}

#Preview {
    SettingsView()
}
