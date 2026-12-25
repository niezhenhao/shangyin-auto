//
//  Playlist.swift
//  ShangYinIOS
//
//  iOS 版自建歌单模型 —— 与 Android Playlist data class 对齐
//

import Foundation

/// 自建歌单（对应 Android `com.shangyin.auto.music.Playlist`）
struct Playlist: Identifiable, Codable, Equatable, Hashable {
    var id: String
    var title: String
    /// 封面 URL（空则取首曲封面）
    var cover: String
    var songs: [Song]

    /// 创建时间（毫秒）
    var createdAt: Int64

    /// 最近更新时间（毫秒）
    var updatedAt: Int64

    /// 元数据模式下直接携带曲目数（songs 未加载），-1 表示以 songs.count 为准
    var songCount: Int

    init(
        id: String,
        title: String,
        cover: String = "",
        songs: [Song] = [],
        createdAt: Int64 = 0,
        updatedAt: Int64 = 0,
        songCount: Int = -1
    ) {
        self.id = id
        self.title = title
        self.cover = cover
        self.songs = songs
        self.createdAt = createdAt
        self.updatedAt = updatedAt
        self.songCount = songCount
    }

    /// 歌单内歌曲数
    var count: Int {
        songCount >= 0 ? songCount : songs.count
    }
}

/// 下载任务镜像（对应 Android `DownloadTask`）
struct DownloadTask: Identifiable, Codable, Equatable {
    var id: Int64
    var name: String
    var title: String
    var url: String
    var path: String

    init(id: Int64, name: String, title: String, url: String, path: String = "") {
        self.id = id
        self.name = name
        self.title = title
        self.url = url
        self.path = path
    }
}
