import Foundation
import SharedCore
@testable import NuvioTV

/// Scope identity W3a: a test double of the add-on list owner for the Swift request check
/// (spec 9.2.6). It models `checkSettled` exactly: a token that is not the current one →
/// `identityChanged`; a different generation or content revision → `changed`; otherwise `ready`.
/// Settle waits suspend until the test resolves them, in order.
@MainActor
final class AddonRequestTestOwner {
    var generation: Int64 = 1
    var revision: Int64 = 0
    /// The identity now (the gate's `currentToken()`).
    var currentToken: IdentityToken? = AddonRequestTestOwner.token(epoch: 1)
    /// Test-double break only (spec 9.2.10, "check the generation only"): compare the generation alone.
    var compareRevision = true

    private(set) var settleTokens: [IdentityToken?] = []
    private(set) var checks: [(token: IdentityToken?, generation: Int64, revision: Int64)] = []
    private var waiting: [CheckedContinuation<AddonSettleResult, Never>] = []
    private var scripted: [AddonSettleResult] = []

    static func token(epoch: Int64, slot: Int32 = 1) -> IdentityToken {
        IdentityToken(scope: IdentityScope(account: AccountKeyNone.shared, slot: slot),
                      epoch: IdentityEpoch(value: epoch), authSerial: 0)
    }

    var seams: AddonRequestSeams {
        AddonRequestSeams(
            currentToken: { self.currentToken },
            awaitSettle: { token in
                self.settleTokens.append(token)
                if !self.scripted.isEmpty { return self.scripted.removeFirst() }
                return await withCheckedContinuation { self.waiting.append($0) }
            },
            check: { token, generation, revision in
                self.checks.append((token, generation, revision))
                guard Self.same(token, self.currentToken) else { return .identityChanged }
                if generation != self.generation { return .changed }
                if self.compareRevision, revision != self.revision { return .changed }
                return .ready
            }
        )
    }

    /// Resolves the oldest waiting settle (or the next one to start) with `result`.
    func resolve(_ result: AddonSettleResult) {
        if waiting.isEmpty { scripted.append(result) } else { waiting.removeFirst().resume(returning: result) }
    }

    /// Resolves with the owner's current generation and revision.
    func settle() { resolve(.settled(generation: generation, revision: revision)) }

    var pendingSettles: Int { waiting.count }

    static func same(_ a: IdentityToken?, _ b: IdentityToken?) -> Bool {
        switch (a, b) {
        case (nil, nil): return true
        case let (a?, b?): return a.isEqual(b)
        default: return false
        }
    }
}

/// Lets the main actor run the continuations a resolve woke (the request tasks hop to it).
@MainActor
func drainMainActor(_ rounds: Int = 8) async {
    for _ in 0..<rounds { await Task.yield() }
}

/// Shared fixtures for the W3a engine request tests.
@MainActor
enum NextEpisodeRequestFixtures {
    static func context() -> PlaybackContext {
        PlaybackContext(
            url: URL(string: "https://cdn.example.com/s1e1.mkv")!, title: "S1E1", contentType: "series",
            parentMetaId: "tt1", videoId: "tt1:1:1",
            season: 1, episode: 1, poster: nil, background: nil, providerName: nil, providerAddonId: nil,
            streamTitle: nil, streamSubtitle: nil, externalSubtitles: []
        )
    }

    static func episode(_ season: Int32, _ episode: Int32) -> MetaVideo {
        MetaVideo(
            id: "tt1:\(season):\(episode)", title: "Episode \(episode)", released: nil, available: true,
            thumbnail: nil, seasonPoster: nil,
            season: KotlinInt(int: season), episode: KotlinInt(int: episode),
            overview: nil, runtime: nil, rating: nil, streams: []
        )
    }

    static let trigger = NextEpisodeEngine.TriggerSettings(
        percentageMode: true, thresholdPercent: 99, thresholdMinutesBeforeEnd: 2,
        autoPlayTimeoutSeconds: 3, preloadEnabled: true)
}
