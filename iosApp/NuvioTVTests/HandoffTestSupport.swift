import Foundation
import SharedCore
@testable import NuvioTV

/// Scope identity W5 (spec 11.4): shared fixtures for the hand-off tests. A fake identity gate that
/// answers `Start` checks like `CommitDecision` would for one current token and phase, and records
/// every question.
@MainActor
final class FakeHandoffGate {
    /// The token a check commits for (the gate is Open on it); nil = no Open token.
    var openToken: IdentityToken?
    /// What any other question (or every question, when set) answers.
    var forced: GateVerdict?
    private(set) var asked: [(token: IdentityToken, site: String)] = []
    /// The commit kind of every question, as `HandoffGate.covering` asked it (W5 review r3 #2).
    private(set) var askedKinds: [CommitKind] = []

    init(openToken: IdentityToken?) { self.openToken = openToken }

    /// The gate moved: every check now answers `verdict` and no token is current.
    func move(to verdict: GateVerdict) {
        forced = verdict
        openToken = nil
    }

    func answer(_ token: IdentityToken, _ site: String) -> GateVerdict {
        asked.append((token, site))
        if let forced { return forced }
        guard let openToken, token.isEqual(openToken) else { return .staleEpoch }
        return .commit
    }

    /// Built by the app's own constructor, so the kind recorded is the one the app asks with.
    func gate(rejectPoint: HandoffPoint? = nil) -> HandoffGate {
        HandoffGate.covering({ token, kind, site in
            self.askedKinds.append(kind)
            guard let token else { return VerdictReject(reason: .staleepoch) }
            return Self.verdict(self.answer(token, site))
        }, rejectPoint: rejectPoint)
    }

    static func verdict(_ v: GateVerdict) -> any Verdict {
        switch v {
        case .commit: return VerdictCommit.shared
        case .staleEpoch: return VerdictReject(reason: .staleepoch)
        case .accountChanged: return VerdictReject(reason: .accountchanged)
        case .barrierInProgress: return VerdictReject(reason: .barrierinprogress)
        case .writesClosed: return VerdictReject(reason: .writesclosed)
        case .impossible: return VerdictReject(reason: .impossible)
        }
    }
}

enum HandoffFixtures {
    static func token(epoch: Int64, slot: Int32 = 1) -> IdentityToken {
        IdentityToken(scope: IdentityScope(account: AccountKeyNone.shared, slot: slot),
                      epoch: IdentityEpoch(value: epoch), authSerial: 0)
    }

    static func stamp(_ token: IdentityToken?) -> StreamRequestStamp<IdentityToken?> {
        StreamRequestStamp(requestId: UUID(), token: token, generation: 1, revision: 0)
    }

    static func stream(_ name: String = "row") -> StreamItem {
        StreamItem(
            name: name, title: nil, description: nil, url: "https://a.example/\(name).mkv", infoHash: nil, fileIdx: nil,
            externalUrl: nil, ytId: nil, sources: [], sourceName: nil, addonName: "Add-on", addonId: "addon:a",
            addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false
        )
    }

    /// The test stream's context as the picker builds it (no listed stream, no stamp).
    @MainActor
    static func testStreamContext() -> PlaybackContext {
        PlaybackContext(
            url: URL(string: "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_ts/master.m3u8")!,
            title: "Title", contentType: "movie", parentMetaId: "tt1", videoId: "tt1", season: nil, episode: nil,
            poster: nil, background: nil, providerName: nil, providerAddonId: nil, streamTitle: nil,
            streamSubtitle: nil, externalSubtitles: [])
    }

    /// A listed context (a picker row), with `stamp` as its request stamp.
    @MainActor
    static func listedContext(stamp: StreamRequestStamp<IdentityToken?>?) -> PlaybackContext {
        let listed = stream()
        return PlaybackContext(
            url: URL(string: "https://a.example/row.mkv")!, title: "Title", contentType: "movie", parentMetaId: "tt1",
            videoId: "tt1", season: nil, episode: nil, poster: nil, background: nil, providerName: "Add-on",
            providerAddonId: "addon:a", streamTitle: "row", streamSubtitle: nil, externalSubtitles: [],
            streamKey: listed.playbackStreamKey, listedStream: listed, requestStamp: stamp)
    }

    static func same(_ a: IdentityToken?, _ b: IdentityToken?) -> Bool {
        switch (a, b) {
        case (nil, nil): return true
        case let (a?, b?): return a.isEqual(b)
        default: return false
        }
    }
}
