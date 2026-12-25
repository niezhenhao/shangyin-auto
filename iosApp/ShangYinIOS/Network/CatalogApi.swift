//
//  CatalogApi.swift
//  ShangYinIOS
//
//  iOS 版在线目录接口层 —— 对应 Android `CatalogApi.kt`
//
//  只负责元数据：搜索 / 专辑 / 歌单 / MV / 排行榜 / bilibili 信息
//  音频直链的获取交给音源解析（lx 脚本 / bilibili 接口）
//

import Foundation

/// 在线目录接口
final class CatalogApi {

    static let shared = CatalogApi()

    private init() {}

    private let uaPC = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"

    // MARK: - 数据模型

    struct AlbumRef {
        let id: Int64
        let name: String
        let cover: String
        let artist: String
        let count: Int
    }

    struct PlaylistRef {
        let id: Int64
        let name: String
        let cover: String
        let creator: String
        let count: Int
    }

    struct MvRef {
        let id: Int64
        let name: String
        let cover: String
        let artist: String
        let playCount: Int64
    }

    struct BiliRef {
        let bvid: String
        let title: String
        let author: String
        let cover: String
        let durationSec: Int
    }

    // MARK: - HTTP 基础

    private func get(_ url: String, headers: [String: String], timeout: TimeInterval = 15) async -> [String: Any]? {
        guard let url = URL(string: url) else { return nil }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.timeoutInterval = timeout
        headers.forEach { request.setValue($1, forHTTPHeaderField: $0) }

        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            guard let http = response as? HTTPURLResponse,
                  (200...299).contains(http.statusCode) else { return nil }
            return try JSONSerialization.jsonObject(with: data) as? [String: Any]
        } catch {
            return nil
        }
    }

    private var neteaseHeaders: [String: String] {
        [
            "User-Agent": uaPC,
            "Referer": "https://music.163.com/",
            "Accept": "application/json, text/plain, */*"
        ]
    }

    // MARK: - 搜索（网易云）

    /// 搜索网易云歌曲
    func searchNetease(keyword: String, limit: Int = 30) async -> [Song] {
        guard let encoded = keyword.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) else { return [] }
        let url = "https://music.163.com/api/search/get/web?s=\(encoded)&type=1&limit=\(limit)"
        guard let json = await get(url, headers: neteaseHeaders) else { return [] }
        guard let result = json["result"] as? [String: Any],
              let songs = result["songs"] as? [[String: Any]] else { return [] }
        return songs.compactMap { Song.fromNeteaseJSON($0) }
    }

    // MARK: - 每日推荐（网易云榜单）

    /// 热门歌曲榜（模拟每日推荐）
    func dailyRecommendations() async -> [Song] {
        // 网易云热歌榜 id=3778678
        let url = "https://music.163.com/api/playlist/detail?id=3778678"
        guard let json = await get(url, headers: neteaseHeaders),
              let result = json["result"] as? [String: Any],
              let tracks = result["tracks"] as? [[String: Any]] else { return [] }
        return tracks.compactMap { Song.fromNeteaseJSON($0) }
    }

    // MARK: - 导入歌单（PlaylistOut 开源 API）

    /// 通过 PlaylistOut API 解析外部歌单链接
    func importPlaylist(url: String) async -> [Song]? {
        guard let encoded = url.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) else { return nil }
        let api = "https://playlistout-api.lengxiqwq.com/api/v1/resolve?q=\(encoded)"
        guard let json = await get(api, headers: ["User-Agent": uaPC]) else { return nil }
        // 返回格式由 API 决定，这里先返回空，后续按实际格式解析
        // TODO: 根据 PlaylistOut 实际返回结构解析
        return nil
    }
}
