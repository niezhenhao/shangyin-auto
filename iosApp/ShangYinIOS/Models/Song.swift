//
//  Song.swift
//  ShangYinIOS
//
//  iOS 版歌曲模型 —— 与 Android 端 Song.kt 字段对齐
//

import Foundation

/// 统一歌曲模型（对应 Android `com.shangyin.auto.music.Song`）
struct Song: Identifiable, Codable, Equatable, Hashable {
    /// 歌曲在本音源内的唯一标识
    var id: String

    var title: String
    var artist: String

    /// 来源音源 id / 展示名
    var sourceId: String
    var sourceName: String

    /// 已由搜索阶段拿到的可直接播放地址（在线预览地址）
    var playUrl: String?

    /// 本机音乐的 file:// / asset URL
    var localUri: String?

    var album: String

    /// 时长（毫秒），未知为 0
    var durationMs: Int64

    /// 附加标识，供音源解析使用
    /// 常见键：source(kw/kg/tx/wy/mg)、songmid、hash、rid、songId、duration
    var extra: [String: String]

    init(
        id: String,
        title: String,
        artist: String,
        sourceId: String,
        sourceName: String,
        playUrl: String? = nil,
        localUri: String? = nil,
        album: String = "",
        durationMs: Int64 = 0,
        extra: [String: String] = [:]
    ) {
        self.id = id
        self.title = title
        self.artist = artist
        self.sourceId = sourceId
        self.sourceName = sourceName
        self.playUrl = playUrl
        self.localUri = localUri
        self.album = album
        self.durationMs = durationMs
        self.extra = extra
    }

    /// 播放列表展示用的一行摘要
    var subtitle: String {
        artist.isEmpty ? sourceName : "\(artist) · \(sourceName)"
    }

    /// 平台标识（kw/kg/tx/wy/mg），本机结果为空
    var platform: String {
        extra["source"] ?? ""
    }
}

// MARK: - JSON 便捷构造

extension Song {
    /// 从网易云 JSON（`artists` / `ar` 数组）构造
    static func fromNeteaseJSON(_ obj: [String: Any]) -> Song? {
        guard let id = obj["id"] as? Int64 ?? (obj["id"] as? NSNumber)?.int64Value else { return nil }
        let name = (obj["name"] as? String) ?? (obj["title"] as? String) ?? ""
        guard !name.isEmpty else { return nil }

        var artists = ""
        if let ar = obj["artists"] as? [[String: Any]] ?? obj["ar"] as? [[String: Any]] {
            let names = ar.compactMap { $0["name"] as? String }
            artists = names.joined(separator: "/")
        }

        let albumName = (obj["album"] as? [String: Any])?["name"] as? String ?? ""
        let duration = (obj["duration"] as? Int64) ?? (obj["dt"] as? Int64) ?? 0

        return Song(
            id: String(id),
            title: name,
            artist: artists,
            sourceId: "catalog_wy",
            sourceName: "网易云",
            album: albumName,
            durationMs: duration,
            extra: ["source": "wy"]
        )
    }
}
