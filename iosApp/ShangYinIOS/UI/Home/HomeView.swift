//
//  HomeView.swift
//  ShangYinIOS
//
//  首页 —— 每日推荐 / 排行榜 / 搜索入口
//

import SwiftUI

struct HomeView: View {
    @State private var recommendations: [Song] = []
    @State private var searchText = ""
    @State private var searchResults: [Song] = []
    @State private var isSearching = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    // 搜索框
                    HStack {
                        Image(systemName: "magnifyingglass")
                            .foregroundColor(.secondary)
                        TextField("搜索歌曲 / 歌手", text: $searchText, onCommit: doSearch)
                            .textFieldStyle(.plain)
                        if !searchText.isEmpty {
                            Button(action: { searchText = ""; searchResults = [] }) {
                                Image(systemName: "xmark.circle.fill")
                                    .foregroundColor(.secondary)
                            }
                        }
                    }
                    .padding()
                    .background(.ultraThinMaterial)
                    .cornerRadius(12)

                    if isSearching {
                        ProgressView()
                    } else if !searchResults.isEmpty {
                        // 搜索结果
                        VStack(alignment: .leading) {
                            Text("搜索结果").font(.headline)
                            ForEach(searchResults) { song in
                                SongRow(song: song)
                            }
                        }
                    } else {
                        // 每日推荐
                        Text("每日推荐").font(.headline)
                        if recommendations.isEmpty {
                            ProgressView("加载推荐中…")
                        } else {
                            ForEach(recommendations.prefix(15)) { song in
                                SongRow(song: song)
                            }
                        }

                        // 排行榜入口
                        NavigationLink(destination: ChartView()) {
                            HStack {
                                Image(systemName: "chart.bar.fill")
                                Text("排行榜")
                                Spacer()
                                Image(systemName: "chevron.right")
                                    .foregroundColor(.secondary)
                            }
                            .padding()
                            .background(.ultraThinMaterial)
                            .cornerRadius(12)
                        }
                    }
                }
                .padding()
            }
            .navigationTitle("上音")
            .onAppear {
                if recommendations.isEmpty { loadRecommendations() }
            }
        }
    }

    private func loadRecommendations() {
        Task {
            let list = await CatalogApi.shared.dailyRecommendations()
            await MainActor.run { recommendations = list }
        }
    }

    private func doSearch() {
        guard !searchText.isEmpty else { return }
        isSearching = true
        let key = searchText
        Task {
            let results = await CatalogApi.shared.searchNetease(keyword: key)
            await MainActor.run {
                searchResults = results
                isSearching = false
                MusicStore.shared.pushSearchKey(key)
            }
        }
    }
}

/// 单曲行
struct SongRow: View {
    @EnvironmentObject private var player: PlayerManager
    @State private var favorited = false
    let song: Song

    var body: some View {
        HStack {
            VStack(alignment: .leading) {
                Text(song.title).font(.body).lineLimit(1)
                Text(song.subtitle).font(.caption).foregroundColor(.secondary).lineLimit(1)
            }
            Spacer()
            Button(action: {
                favorited = MusicStore.shared.toggleFavorite(song)
            }) {
                Image(systemName: favorited ? "heart.fill" : "heart")
                    .foregroundColor(favorited ? .red : .secondary)
            }
            Button(action: { player.play(song) }) {
                Image(systemName: "play.circle.fill")
                    .font(.title2)
            }
        }
        .padding(.vertical, 4)
        .onAppear { favorited = MusicStore.shared.isFavorited(song) }
        .onTapGesture { player.play(song) }
    }
}

/// 排行榜页（占位）
struct ChartView: View {
    var body: some View {
        List {
            Text("网易云热歌榜")
            Text("QQ 音乐飙升榜")
            Text("酷狗排行榜")
        }
        .navigationTitle("排行榜")
    }
}

#Preview {
    HomeView()
        .environmentObject(PlayerManager.shared)
}
