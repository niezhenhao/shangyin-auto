//
//  MusicStore.swift
//  ShangYinIOS
//
//  iOS 版本地数据存储 —— 对应 Android `MusicStore.kt`
//  用 UserDefaults + JSONEncoder 替代 SharedPreferences
//

import Foundation
import SwiftUI

/// 音乐本地数据存储（单例）
/// 收藏 / 历史 / 自建歌单 / 设置 / 下载记录 / 歌词样式
final class MusicStore {

    static let shared = MusicStore()

    private let defaults: UserDefaults
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    private init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    // MARK: - Keys（与 Android 保持同名）

    private enum Key {
        static let favorites       = "favorites"
        static let favBig          = "fav_big"
        static let history         = "history"
        static let theme           = "theme"
        static let lang            = "lang"
        static let quality         = "quality"
        static let speed           = "speed"
        static let defaultTab      = "default_tab"
        static let downloads       = "downloads"
        static let dlTasks         = "dl_tasks"
        static let playlists       = "playlists"
        static let sleepAtWall     = "sleep_at_wall"
        static let sleepMinutes    = "sleep_total_minutes"
        static let sleepAfterTrack = "sleep_after_track"
        static let searchKeys      = "search_keys"
        static let sourceEnabled   = "source_enabled"
        static let autoPlay        = "auto_play"
        static let dlEnabled       = "dl_enabled"

        // 主题自定义
        static let bgGradientOn    = "bg_gradient_on"
        static let bgGradientStart = "bg_gradient_start"
        static let bgGradientEnd   = "bg_gradient_end"
        static let bgImage         = "bg_image"

        // 歌词样式（竖屏）
        static let lyricPortraitColor        = "lyric_portrait_color"
        static let lyricPortraitGradientOn   = "lyric_portrait_gradient_on"
        static let lyricPortraitGradientStart = "lyric_portrait_gradient_start"
        static let lyricPortraitGradientEnd  = "lyric_portrait_gradient_end"
        static let lyricPortraitImage        = "lyric_portrait_image"
        static let lyricPortraitBgGradientOn = "lyric_portrait_bg_gradient_on"
        static let lyricPortraitBgGradientStart = "lyric_portrait_bg_gradient_start"
        static let lyricPortraitBgGradientEnd   = "lyric_portrait_bg_gradient_end"
        static let lyricPortraitVideo        = "lyric_portrait_video"
        static let lyricPortraitCarousel    = "lyric_portrait_carousel"
        static let lyricPortraitCarouselInterval = "lyric_portrait_carousel_interval"

        // 歌词样式（横屏）
        static let lyricLandscapeColor        = "lyric_landscape_color"
        static let lyricLandscapeGradientOn   = "lyric_landscape_gradient_on"
        static let lyricLandscapeGradientStart = "lyric_landscape_gradient_start"
        static let lyricLandscapeGradientEnd = "lyric_landscape_gradient_end"
        static let lyricLandscapeImage        = "lyric_landscape_image"
        static let lyricLandscapeBgGradientOn = "lyric_landscape_bg_gradient_on"
        static let lyricLandscapeBgGradientStart = "lyric_landscape_bg_gradient_start"
        static let lyricLandscapeBgGradientEnd   = "lyric_landscape_bg_gradient_end"
        static let lyricLandscapeVideo        = "lyric_landscape_video"
        static let lyricLandscapeCarousel    = "lyric_landscape_carousel"
        static let lyricLandscapeCarouselInterval = "lyric_landscape_carousel_interval"
    }

    // MARK: - 通用 JSON 读写

    private func saveJSON<T: Encodable>(_ value: T, key: String) {
        if let data = try? encoder.encode(value) {
            defaults.set(data, forKey: key)
        }
    }

    private func loadJSON<T: Decodable>(_ type: T.Type, key: String) -> T? {
        guard let data = defaults.data(forKey: key) else { return nil }
        return try? decoder.decode(type, from: data)
    }

    // MARK: - 收藏

    /// 收藏歌曲列表（最新在前）
    var favorites: [Song] {
        get { loadJSON([Song].self, key: Key.favorites) ?? [] }
        set { saveJSON(newValue, key: Key.favorites) }
    }

    func isFavorited(_ song: Song) -> Bool {
        favorites.contains { $0.id == song.id && $0.sourceId == song.sourceId }
    }

    @discardableResult
    func toggleFavorite(_ song: Song) -> Bool {
        var list = favorites
        if let idx = list.firstIndex(where: { $0.id == song.id && $0.sourceId == song.sourceId }) {
            list.remove(at: idx)
            favorites = list
            return false
        } else {
            list.insert(song, at: 0)
            favorites = list
            return true
        }
    }

    // MARK: - 播放历史

    var history: [Song] {
        get { loadJSON([Song].self, key: Key.history) ?? [] }
        set { saveJSON(newValue, key: Key.history) }
    }

    func pushHistory(_ song: Song) {
        var list = history
        list.removeAll { $0.id == song.id && $0.sourceId == song.sourceId }
        list.insert(song, at: 0)
        if list.count > 200 { list = Array(list.prefix(200)) }
        history = list
    }

    func clearHistory() {
        history = []
    }

    // MARK: - 自建歌单

    var playlists: [Playlist] {
        get { loadJSON([Playlist].self, key: Key.playlists) ?? [] }
        set { saveJSON(newValue, key: Key.playlists) }
    }

    func addPlaylist(_ playlist: Playlist) {
        var list = playlists
        list.insert(playlist, at: 0)
        playlists = list
    }

    func deletePlaylist(id: String) {
        playlists.removeAll { $0.id == id }
    }

    // MARK: - 下载任务

    var downloadTasks: [DownloadTask] {
        get { loadJSON([DownloadTask].self, key: Key.dlTasks) ?? [] }
        set { saveJSON(newValue, key: Key.dlTasks) }
    }

    // MARK: - 搜索关键词

    var searchKeys: [String] {
        get { defaults.stringArray(forKey: Key.searchKeys) ?? [] }
        set {
            var arr = newValue
            if arr.count > 20 { arr = Array(arr.prefix(20)) }
            defaults.set(arr, forKey: Key.searchKeys)
        }
    }

    func pushSearchKey(_ key: String) {
        var list = searchKeys
        list.removeAll { $0 == key }
        list.insert(key, at: 0)
        searchKeys = list
    }

    // MARK: - 主题 / 语言 / 设置

    var theme: String {
        get { defaults.string(forKey: Key.theme) ?? "dark" }
        set { defaults.set(newValue, forKey: Key.theme) }
    }

    var language: String {
        get { defaults.string(forKey: Key.lang) ?? "zh" }
        set { defaults.set(newValue, forKey: Key.lang) }
    }

    var quality: String {
        get { defaults.string(forKey: Key.quality) ?? "flac" }
        set { defaults.set(newValue, forKey: Key.quality) }
    }

    var defaultTab: String {
        get { defaults.string(forKey: Key.defaultTab) ?? "home" }
        set { defaults.set(newValue, forKey: Key.defaultTab) }
    }

    var sourceEnabled: Bool {
        get { defaults.bool(forKey: Key.sourceEnabled) }
        set { defaults.set(newValue, forKey: Key.sourceEnabled) }
    }

    var autoPlay: Bool {
        get { defaults.bool(forKey: Key.autoPlay) }
        set { defaults.set(newValue, forKey: Key.autoPlay) }
    }

    var downloadEnabled: Bool {
        get { defaults.bool(forKey: Key.dlEnabled) }
        set { defaults.set(newValue, forKey: Key.dlEnabled) }
    }

    // MARK: - 歌词样式（竖屏/横屏各一套）

    /// 取指定方向的歌词样式
    func lyricStyle(landscape: Bool) -> LyricStyle {
        if landscape {
            return LyricStyle(
                color: defaults.object(forKey: Key.lyricLandscapeColor) as? Int ?? 0,
                gradientOn: defaults.bool(forKey: Key.lyricLandscapeGradientOn),
                gradStart: defaults.object(forKey: Key.lyricLandscapeGradientStart) as? Int ?? 0,
                gradEnd: defaults.object(forKey: Key.lyricLandscapeGradientEnd) as? Int ?? 0,
                imageUri: defaults.string(forKey: Key.lyricLandscapeImage) ?? "",
                bgGradOn: defaults.bool(forKey: Key.lyricLandscapeBgGradientOn),
                bgGradStart: defaults.object(forKey: Key.lyricLandscapeBgGradientStart) as? Int ?? 0,
                bgGradEnd: defaults.object(forKey: Key.lyricLandscapeBgGradientEnd) as? Int ?? 0,
                videoUri: defaults.string(forKey: Key.lyricLandscapeVideo) ?? "",
                carouselUris: defaults.string(forKey: Key.lyricLandscapeCarousel) ?? "",
                carouselIntervalMs: defaults.object(forKey: Key.lyricLandscapeCarouselInterval) as? Int ?? 3000
            )
        } else {
            return LyricStyle(
                color: defaults.object(forKey: Key.lyricPortraitColor) as? Int ?? 0,
                gradientOn: defaults.bool(forKey: Key.lyricPortraitGradientOn),
                gradStart: defaults.object(forKey: Key.lyricPortraitGradientStart) as? Int ?? 0,
                gradEnd: defaults.object(forKey: Key.lyricPortraitGradientEnd) as? Int ?? 0,
                imageUri: defaults.string(forKey: Key.lyricPortraitImage) ?? "",
                bgGradOn: defaults.bool(forKey: Key.lyricPortraitBgGradientOn),
                bgGradStart: defaults.object(forKey: Key.lyricPortraitBgGradientStart) as? Int ?? 0,
                bgGradEnd: defaults.object(forKey: Key.lyricPortraitBgGradientEnd) as? Int ?? 0,
                videoUri: defaults.string(forKey: Key.lyricPortraitVideo) ?? "",
                carouselUris: defaults.string(forKey: Key.lyricPortraitCarousel) ?? "",
                carouselIntervalMs: defaults.object(forKey: Key.lyricPortraitCarouselInterval) as? Int ?? 3000
            )
        }
    }

    /// 整体保存指定方向的歌词样式
    func saveLyricStyle(landscape: Bool, _ style: LyricStyle) {
        if landscape {
            defaults.set(style.color, forKey: Key.lyricLandscapeColor)
            defaults.set(style.gradientOn, forKey: Key.lyricLandscapeGradientOn)
            defaults.set(style.gradStart, forKey: Key.lyricLandscapeGradientStart)
            defaults.set(style.gradEnd, forKey: Key.lyricLandscapeGradientEnd)
            defaults.set(style.imageUri, forKey: Key.lyricLandscapeImage)
            defaults.set(style.bgGradOn, forKey: Key.lyricLandscapeBgGradientOn)
            defaults.set(style.bgGradStart, forKey: Key.lyricLandscapeBgGradientStart)
            defaults.set(style.bgGradEnd, forKey: Key.lyricLandscapeBgGradientEnd)
            defaults.set(style.videoUri, forKey: Key.lyricLandscapeVideo)
            defaults.set(style.carouselUris, forKey: Key.lyricLandscapeCarousel)
            defaults.set(style.carouselIntervalMs, forKey: Key.lyricLandscapeCarouselInterval)
        } else {
            defaults.set(style.color, forKey: Key.lyricPortraitColor)
            defaults.set(style.gradientOn, forKey: Key.lyricPortraitGradientOn)
            defaults.set(style.gradStart, forKey: Key.lyricPortraitGradientStart)
            defaults.set(style.gradEnd, forKey: Key.lyricPortraitGradientEnd)
            defaults.set(style.imageUri, forKey: Key.lyricPortraitImage)
            defaults.set(style.bgGradOn, forKey: Key.lyricPortraitBgGradientOn)
            defaults.set(style.bgGradStart, forKey: Key.lyricPortraitBgGradientStart)
            defaults.set(style.bgGradEnd, forKey: Key.lyricPortraitBgGradientEnd)
            defaults.set(style.videoUri, forKey: Key.lyricPortraitVideo)
            defaults.set(style.carouselUris, forKey: Key.lyricPortraitCarousel)
            defaults.set(style.carouselIntervalMs, forKey: Key.lyricPortraitCarouselInterval)
        }
    }

    /// 恢复指定方向为默认
    func resetLyricStyle(landscape: Bool) {
        saveLyricStyle(landscape: landscape, LyricStyle())
    }

    /// 一键恢复所有（竖屏+横屏）
    func resetAllLyricStyles() {
        resetLyricStyle(landscape: false)
        resetLyricStyle(landscape: true)
    }
}
