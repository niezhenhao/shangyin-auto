//
//  PlayerManager.swift
//  ShangYinIOS
//
//  播放器管理器 —— 对应 Android MusicPlayer
//  用 AVPlayer 实现播放/暂停/进度
//

import Foundation
import AVFoundation
import Combine

/// 播放器状态
enum PlayerState: Equatable {
    case idle
    case loading
    case playing
    case paused
    case error(String)
}

/// 播放器管理器（ObservableObject，供 SwiftUI 观察）
final class PlayerManager: ObservableObject {

    static let shared = PlayerManager()

    @Published private(set) var state: PlayerState = .idle
    @Published private(set) var currentSong: Song?
    @Published private(set) var queue: [Song] = []
    @Published var positionMs: Double = 0
    @Published var durationMs: Double = 0

    private var player: AVPlayer?
    private var timeObserver: Any?
    private var cancellables = Set<AnyCancellable>()

    private init() {
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .default)
        try? AVAudioSession.sharedInstance().setActive(true)
    }

    // MARK: - 播放控制

    /// 播放指定歌曲队列
    func playQueue(_ songs: [Song], startAt index: Int = 0) {
        guard songs.indices.contains(index) else { return }
        queue = songs
        play(songs[index])
    }

    /// 播放单首
    func play(_ song: Song) {
        currentSong = song
        state = .loading

        guard let urlStr = song.playUrl ?? song.localUri,
              let url = URL(string: urlStr) else {
            state = .error("无法获取播放地址")
            return
        }

        // 拆掉旧 observer
        if let obs = timeObserver {
            player?.removeTimeObserver(obs)
            timeObserver = nil
        }

        let item = AVPlayerItem(url: url)
        player = AVPlayer(playerItem: item)
        player?.play()
        state = .playing

        // 监听进度（每 0.5s）
        let interval = CMTime(seconds: 0.5, preferredTimescale: CMTimeScale(NSEC_PER_SEC))
        timeObserver = player?.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            self?.positionMs = time.seconds * 1000
            if let dur = self?.player?.currentItem?.duration.seconds {
                self?.durationMs = dur * 1000
            }
        }

        // 播放历史
        MusicStore.shared.pushHistory(song)
    }

    func togglePlay() {
        guard let player = player else { return }
        if state == .playing {
            player.pause()
            state = .paused
        } else {
            player.play()
            state = .playing
        }
    }

    func next() {
        guard let song = currentSong,
              let idx = queue.firstIndex(where: { $0.id == song.id }),
              idx + 1 < queue.count else { return }
        play(queue[idx + 1])
    }

    func previous() {
        guard let song = currentSong,
              let idx = queue.firstIndex(where: { $0.id == song.id }),
              idx - 1 >= 0 else { return }
        play(queue[idx - 1])
    }

    func seek(to ms: Double) {
        let cmTime = CMTime(seconds: ms / 1000, preferredTimescale: CMTimeScale(NSEC_PER_SEC))
        player?.seek(to: cmTime)
    }
}
