//
//  LockView.swift
//  ShangYinIOS
//
//  口令锁屏，与 Android LockActivity 一致的失败冷却策略
//

import SwiftUI

struct LockView: View {

    var onUnlocked: () -> Void

    @State private var input: String = ""
    @State private var errorText: String = ""
    @State private var cooling: Bool = false
    @State private var remain: Int = 0
    @State private var failCount: Int = 0
    @State private var timer: Timer?

    @FocusState private var focused: Bool

    var body: some View {
        ZStack {
            LinearGradient(
                colors: [Color(.systemBackground), Color(.secondarySystemBackground)],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()

            VStack(spacing: 20) {
                Image(systemName: "lock.shield.fill")
                    .font(.system(size: 48, weight: .regular))
                    .foregroundStyle(Color.accentColor)

                VStack(spacing: 6) {
                    Text("上音")
                        .font(.title2.bold())
                    Text("请输入运行口令")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }

                SecureField("运行口令", text: $input)
                    .textFieldStyle(.roundedBorder)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled(true)
                    .submitLabel(.go)
                    .focused($focused)
                    .disabled(cooling)
                    .onSubmit { attempt() }

                if !errorText.isEmpty {
                    Text(errorText)
                        .font(.caption)
                        .foregroundStyle(.red)
                        .multilineTextAlignment(.center)
                }

                Button(action: attempt) {
                    Text(cooling ? "请等待 \(remain) 秒" : "解锁")
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 4)
                }
                .buttonStyle(.borderedProminent)
                .disabled(cooling || input.isEmpty)
            }
            .padding(.horizontal, 32)
            .padding(.vertical, 28)
        }
        .onAppear { focused = true }
        .onDisappear { stopTimer() }
    }

    private func attempt() {
        guard !cooling else { return }
        guard SyGuard.isAvailable else {
            errorText = "校验组件不可用，无法解锁"
            return
        }

        let pwd = input
        guard !pwd.isEmpty else {
            errorText = "请输入口令"
            return
        }

        if SyGuard.verify(pwd) {
            failCount = 0
            errorText = ""
            input = ""
            focused = false
            stopTimer()
            onUnlocked()
            return
        }

        failCount += 1
        input = ""
        let sec = cooldownSeconds(failCount)
        errorText = "口令错误，请 \(sec) 秒后重试"
        startCooldown(sec)
    }

    // 与 Android 一致：1 次 1 秒 / 2 次 2 秒 / 3 次 5 秒 / 4 次 10 秒 / 5 次 30 秒 / 其后 60 秒
    private func cooldownSeconds(_ n: Int) -> Int {
        switch n {
        case 0, 1: return 1
        case 2: return 2
        case 3: return 5
        case 4: return 10
        case 5: return 30
        default: return 60
        }
    }

    private func startCooldown(_ sec: Int) {
        stopTimer()
        cooling = true
        remain = sec
        timer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { _ in
            if remain <= 1 {
                stopTimer()
                cooling = false
                remain = 0
                errorText = ""
                focused = true
            } else {
                remain -= 1
            }
        }
    }

    private func stopTimer() {
        timer?.invalidate()
        timer = nil
    }
}

#Preview {
    LockView(onUnlocked: {})
}
