//
//  ShangYinIOSApp.swift
//  ShangYinIOS
//
//  App 入口
//

import SwiftUI

@main
struct ShangYinIOSApp: App {
    @StateObject private var player = PlayerManager.shared
    @AppStorage("defaultTab") private var defaultTab: String = "home"

    var body: some Scene {
        WindowGroup {
            RootTabView()
                .environmentObject(player)
                .preferredColorScheme(MusicStore.shared.theme == "light" ? .light : .dark)
        }
    }
}
