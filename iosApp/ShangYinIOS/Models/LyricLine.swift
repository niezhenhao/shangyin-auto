//
//  LyricLine.swift
//  ShangYinIOS
//
//  歌词行模型 + 歌词样式
//

import Foundation

/// 单行歌词（带时间戳，毫秒）
struct LyricLine: Identifiable, Equatable {
    var id: Int64       // 行号
    var timeMs: Int64   // 该行起始时间
    var text: String    // 歌词文本
    var translation: String?  // 翻译（可选）
}

/// 歌词样式（对应 Android `MusicStore.LyricStyle`）
/// 竖屏/横屏各存一份
struct LyricStyle: Codable, Equatable {
    /// 单色歌词色（0 = 默认配色），ARGB 整数
    var color: Int

    /// 字体渐变开关
    var gradientOn: Bool
    var gradStart: Int
    var gradEnd: Int

    /// 本地背景图（文件路径 / URL）
    var imageUri: String

    /// 背景渐变
    var bgGradOn: Bool
    var bgGradStart: Int
    var bgGradEnd: Int

    /// v4.3.17：视频背景
    var videoUri: String

    /// v4.3.17：轮播图片（逗号分隔多 URI）
    var carouselUris: String

    /// v4.3.17：轮播间隔（毫秒）
    var carouselIntervalMs: Int

    init(
        color: Int = 0,
        gradientOn: Bool = false,
        gradStart: Int = 0,
        gradEnd: Int = 0,
        imageUri: String = "",
        bgGradOn: Bool = false,
        bgGradStart: Int = 0,
        bgGradEnd: Int = 0,
        videoUri: String = "",
        carouselUris: String = "",
        carouselIntervalMs: Int = 3000
    ) {
        self.color = color
        self.gradientOn = gradientOn
        self.gradStart = gradStart
        self.gradEnd = gradEnd
        self.imageUri = imageUri
        self.bgGradOn = bgGradOn
        self.bgGradStart = bgGradStart
        self.bgGradEnd = bgGradEnd
        self.videoUri = videoUri
        self.carouselUris = carouselUris
        self.carouselIntervalMs = carouselIntervalMs
    }

    /// 是否有任何自定义
    var hasCustom: Bool {
        color != 0 || gradientOn || !imageUri.isEmpty || bgGradOn ||
        !videoUri.isEmpty || !carouselUris.isEmpty
    }
}
