import SwiftUI

#if canImport(UIKit)
import UIKit
#endif

extension Color {
    /// 从 Android 侧使用的 ARGB / RGB 整型颜色值构造 Color
    /// 支持 0xAARRGGBB、0xRRGGBB 两种形式
    init(argb value: Int) {
        let v = UInt32(truncatingIfNeeded: value)
        let hasAlpha = v > 0x00FF_FFFF
        let a = hasAlpha ? Double((v >> 24) & 0xFF) / 255.0 : 1.0
        let r = Double((v >> 16) & 0xFF) / 255.0
        let g = Double((v >> 8) & 0xFF) / 255.0
        let b = Double(v & 0xFF) / 255.0
        self = Color(.sRGB, red: r, green: g, blue: b, opacity: a)
    }
}
