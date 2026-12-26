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

    @Environment(\.scenePhase) private var scenePhase

    // 口令通过后才进入主界面；冷启动必锁
    @State private var unlocked: Bool = false
    // 进入后台的时刻，用于判断回前台是否需要重新上锁
    @State private var backgroundAt: Date?

    private var scheme: ColorScheme {
        MusicStore.shared.theme == "light" ? .light : .dark
    }

    var body: some Scene {
        WindowGroup {
            Group {
                if unlocked {
                    RootTabView()
                        .environmentObject(player)
                } else {
                    LockView {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            unlocked = true
                        }
                    }
                }
            }
            .preferredColorScheme(scheme)
            .onChange(of: scenePhase) { _, phase in
                switch phase {
                case .background:
                    backgroundAt = Date()
                case .active:
                    if let t = backgroundAt,
                       Date().timeIntervalSince(t) >= 60 {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            unlocked = false
                        }
                    }
                    backgroundAt = nil
                default:
                    break
                }
            }
        }
    }
}
