//
//  PlayerPage.swift
//  ShangYinIOS
//
//  全屏播放页 —— 封面 / 歌词入口 / 三键控制
//

import SwiftUI

struct PlayerPage: View {
    @EnvironmentObject private var player: PlayerManager
    @Environment(\.dismiss) private var dismiss
    @State private var showLyrics = false

    var body: some View {
        ZStack {
            // 背景渐变
            LinearGradient(
                colors: [Color.purple.opacity(0.6), Color.black],
                startPoint: .top, endPoint: .bottom
            )
            .ignoresSafeArea()

            VStack(spacing: 24) {
                // 顶部栏
                HStack {
                    Button(action: { dismiss() }) {
                        Image(systemName: "chevron.down")
                            .font(.title2)
                            .foregroundColor(.white)
                    }
                    Spacer()
                    Text("正在播放")
                        .foregroundColor(.white)
                    Spacer()
                    Button(action: { showLyrics = true }) {
                        Image(systemName: "text.alignleft")
                            .foregroundColor(.white)
                    }
                }
                .padding()

                Spacer()

                // 封面（占位）
                RoundedRectangle(cornerRadius: 16)
                    .fill(Color.secondary.opacity(0.4))
                    .frame(width: 260, height: 260)
                    .overlay(
                        Image(systemName: "disc.fill")
                            .font(.system(size: 80))
                            .foregroundColor(.white.opacity(0.6))
                    )
                    .shadow(radius: 20)

                // 歌曲信息
                VStack(spacing: 8) {
                    Text(player.currentSong?.title ?? "未知歌曲")
                        .font(.title2.bold())
                        .foregroundColor(.white)
                    Text(player.currentSong?.artist ?? "")
                        .foregroundColor(.white.opacity(0.7))
                }

                Spacer()

                // 进度条
                VStack {
                    Slider(
                        value: Binding(
                            get: { player.positionMs },
                            set: { player.seek(to: $0) }
                        ),
                        in: 0...max(player.durationMs, 1)
                    )
                    .tint(.white)
                    HStack {
                        Text(formatTime(player.positionMs))
                        Spacer()
                        Text(formatTime(player.durationMs))
                    }
                    .font(.caption)
                    .foregroundColor(.white.opacity(0.7))
                }
                .padding(.horizontal)

                // 三键控制
                HStack(spacing: 40) {
                    Button(action: { player.previous() }) {
                        Image(systemName: "backward.fill")
                            .font(.title)
                    }
                    Button(action: { player.togglePlay() }) {
                        Image(systemName: player.state == .playing ? "pause.circle.fill" : "play.circle.fill")
                            .font(.system(size: 64))
                    }
                    Button(action: { player.next() }) {
                        Image(systemName: "forward.fill")
                            .font(.title)
                    }
                }
                .foregroundColor(.white)
                .padding(.bottom, 40)
            }
        }
        .foregroundColor(.white)
        .sheet(isPresented: $showLyrics) {
            LyricsView()
        }
    }

    private func formatTime(_ ms: Double) -> String {
        let total = Int(ms / 1000)
        return String(format: "%d:%02d", total / 60, total % 60)
    }
}

#Preview {
    PlayerPage()
        .environmentObject(PlayerManager.shared)
}
