//
//  RootTabView.swift
//  ShangYinIOS
//
//  根 Tab 视图 —— 首页 / 音乐 / 我的
//

import SwiftUI

struct RootTabView: View {
    @State private var selectedTab = 0

    var body: some View {
        TabView(selection: $selectedTab) {
            HomeView()
                .tabItem {
                    Image(systemName: "house.fill")
                    Text("首页")
                }
                .tag(0)

            MusicHubView()
                .tabItem {
                    Image(systemName: "music.note")
                    Text("音乐")
                }
                .tag(1)

            SettingsView()
                .tabItem {
                    Image(systemName: "gearshape.fill")
                    Text("设置")
                }
                .tag(2)
        }
        .tint(.accentColor)
    }
}

#Preview {
    RootTabView()
        .environmentObject(PlayerManager.shared)
}
