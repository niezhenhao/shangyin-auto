//
//  SyGuard.swift
//  ShangYinIOS
//
//  运行口令校验，与 Android 端 native 库 libsyg.so 同算法
//  digest = SHA256(salt || UTF8(输入))，salt 与期望摘要由混淆数组运行时还原
//

import Foundation
import CryptoKit

enum SyGuard {

    // 盐值混淆数组，与 Android guard.cpp 的 kS 逐字节一致
    private static let kS: [UInt8] = [
        37, 77, 45, 23, 100, 137, 173, 196, 167, 79,
        108, 15, 99, 159, 172, 219, 233, 0, 102
    ]

    // 期望摘要混淆数组，与 Android guard.cpp 的 kH 逐字节一致
    private static let kH: [UInt8] = [
        206, 173, 105, 255, 155, 211, 69, 193, 149, 9,
        20, 200, 52, 179, 17, 153, 37, 146, 136, 40,
        127, 144, 224, 148, 193, 32, 161, 120, 174, 49,
        169, 121
    ]

    private static let kK: UInt8 = 0x6B

    // 还原公式 out[i] = d[i] ^ 0x6B ^ ((i * 31) & 0xFF)
    private static func unx(_ d: [UInt8]) -> [UInt8] {
        var out = [UInt8](repeating: 0, count: d.count)
        for i in 0..<d.count {
            out[i] = d[i] ^ kK ^ UInt8(truncatingIfNeeded: i &* 31)
        }
        return out
    }

    private static let saltBytes: [UInt8] = unx(kS)
    private static let expectBytes: [UInt8] = unx(kH)

    // 密钥材料完整才允许走校验流程
    static var isAvailable: Bool {
        return expectBytes.count == 32 && saltBytes.count == 19
    }

    // 校验口令，与 Android SyGuard.a() 行为一致：空输入、超过 128 字节直接拒绝
    static func verify(_ input: String) -> Bool {
        guard isAvailable else { return false }
        let raw = Array(input.utf8)
        guard !raw.isEmpty, raw.count <= 128 else { return false }

        var buf = saltBytes
        buf.append(contentsOf: raw)
        let digest = Array(SHA256.hash(data: buf))
        return constantTimeEquals(digest, expectBytes)
    }

    // 常量时间比较，避免计时侧信道
    private static func constantTimeEquals(_ a: [UInt8], _ b: [UInt8]) -> Bool {
        guard a.count == b.count else { return false }
        var diff: UInt8 = 0
        for i in 0..<a.count {
            diff |= a[i] ^ b[i]
        }
        return diff == 0
    }
}
