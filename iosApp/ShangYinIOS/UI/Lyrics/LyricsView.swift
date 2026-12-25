//
//  LyricsView.swift
//  ShangYinIOS
//
//  歌词页 —— 滚动歌词 + 背景图/视频/轮播
//

import SwiftUI

struct LyricsView: View {
    @EnvironmentObject private var player: PlayerManager
    /// 竖屏/横屏样式（简化：读当前方向的样式）
    @State private var style = MusicStore.shared.lyricStyle(landscape: false)
    /// 轮播当前索引
    @State private var carouselIndex = 0

    private var carouselImages: [String] {
        style.carouselUris.split(separator: ",").map(String.init)
    }

    var body: some View {
        ZStack {
            // 背景层：本地图片 > 渐变 > 纯色
            backgroundLayer

            // 歌词层（占位，实际歌词由解析器填充）
            ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: 20) {
                        Text("歌词加载中…")
                            .foregroundColor(.white.opacity(0.8))
                        Text("（歌词解析器将在后续接入）")
                            .font(.caption)
                            .foregroundColor(.white.opacity(0.5))
                    }
                    .padding(.vertical, 120)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 32)
                }
            }
        }
        .navigationTitle("歌词")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            style = MusicStore.shared.lyricStyle(landscape: false)
            startCarouselIfNeeded()
        }
    }

    @ViewBuilder
    private var backgroundLayer: some View {
        if !style.videoUri.isEmpty {
            // TODO: VideoPlayer 集成视频背景
            Color.black.ignoresSafeArea()
        } else if carouselImages.count > 1 {
            // 轮播背景
            if let first = carouselImages.first {
                AsyncImage(url: URL(string: first)) { image in
                    image.resizable().aspectRatio(contentMode: .fill)
                } placeholder: {
                    Color.black
                }
                .ignoresSafeArea()
                .id(carouselIndex)
                .transition(.opacity)
            }
        } else if !style.imageUri.isEmpty {
            if let url = URL(string: style.imageUri) {
                AsyncImage(url: url) { image in
                    image.resizable().aspectRatio(contentMode: .fill)
                } placeholder: {
                    Color.black
                }
                .ignoresSafeArea()
            }
        } else if style.bgGradOn {
            LinearGradient(
                colors: [Color(argb: style.bgGradStart), Color(argb: style.bgGradEnd)],
                startPoint: .topLeading, endPoint: .bottomTrailing
            )
            .ignoresSafeArea()
        } else {
            Color.black.ignoresSafeArea()
        }
    }

    private func startCarouselIfNeeded() {
        guard carouselImages.count > 1 else { return }
        let interval = Double(style.carouselIntervalMs) / 1000.0
        Timer.scheduledTimer(withTimeInterval: interval, repeats: true) { _ in
            carouselIndex = (carouselIndex + 1) % carouselImages.count
        }
    }
}

#Preview {
    LyricsView()
        .environmentObject(PlayerManager.shared)
}
