//
//  MusicHubView.swift
//  ShangYinIOS
//
//  音乐 Tab —— 播放队列 / 当前播放 / 底部迷你播放器
//

import SwiftUI

struct MusicHubView: View {
    @EnvironmentObject private var player: PlayerManager
    @State private var showPlayer = false

    var body: some View {
        NavigationStack {
            VStack {
                // 队列列表
                if player.queue.isEmpty {
                    ContentUnavailableView(
                        "还没有播放",
                        systemImage: "music.note.list",
                        description: Text("去首页搜索或每日推荐挑一首歌吧")
                    )
                } else {
                    List {
                        ForEach(player.queue) { song in
                            SongRow(song: song)
                        }
                    }
                }

                // 底部迷你播放器（有当前歌曲时显示）
                if let current = player.currentSong {
                    MiniPlayerBar(song: current)
                        .onTapGesture { showPlayer = true }
                }
            }
            .navigationTitle("音乐")
            .sheet(isPresented: $showPlayer) {
                PlayerPage()
            }
        }
    }
}

/// 底部迷你播放条
struct MiniPlayerBar: View {
    @EnvironmentObject private var player: PlayerManager
    let song: Song

    var body: some View {
        HStack(spacing: 12) {
            // 封面占位
            RoundedRectangle(cornerRadius: 6)
                .fill(Color.secondary.opacity(0.3))
                .frame(width: 44, height: 44)
                .overlay(Image(systemName: "music.note").foregroundColor(.white))

            VStack(alignment: .leading) {
                Text(song.title).font(.subheadline).lineLimit(1)
                Text(song.artist).font(.caption).foregroundColor(.secondary).lineLimit(1)
            }

            Spacer()

            Button(action: { player.togglePlay() }) {
                Image(systemName: player.state == .playing ? "pause.fill" : "play.fill")
                    .font(.title2)
            }
            Button(action: { player.next() }) {
                Image(systemName: "forward.fill")
                    .font(.title2)
            }
        }
        .padding()
        .background(.ultraThinMaterial)
    }
}

#Preview {
    MusicHubView()
        .environmentObject(PlayerManager.shared)
}
