import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W5 (spec 11.4, CK (a); design r3 finding 4): the Cloud Library's real `play`
/// and its real main-queue completion, with only the resolve call and the gate faked. The first
/// test fails if the completion stops checking before it assigns `playback`.
@MainActor
final class CloudPlayHandoffTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 3)
    private var pending: ((CloudLibraryPlaybackResult?, (any Error)?) -> Void)?
    private var resolves = 0

    private let item = CloudLibraryItem(
        providerId: "torbox", providerName: "TorBox", id: "item-1", type: .file, name: "Item",
        status: nil, sizeBytes: nil, progressFraction: nil,
        files: [CloudLibraryFile(id: "file-1", name: "Movie.mkv", sizeBytes: nil, mimeType: nil, playable: true, playbackUrl: nil)])

    private func model(_ fake: FakeHandoffGate, currentToken: IdentityToken?) -> CloudLibraryViewModel {
        let handoff = CloudPlayHandoff(
            currentToken: { currentToken },
            resolve: { _, _, completion in
                self.resolves += 1
                self.pending = completion
            },
            gate: fake.gate())
        return CloudLibraryViewModel(isFixture: false, configuredProviders: { [] }, handoff: handoff)
    }

    /// Calls the resolve's completion (from another queue, as SharedCore does) and waits until the
    /// model's own `DispatchQueue.main.async` hop has run.
    private func complete(_ result: CloudLibraryPlaybackResult?) async {
        let completion = pending
        pending = nil
        let hopped = expectation(description: "completion hop")
        DispatchQueue.global().async {
            completion?(result, nil)
            // FIFO: queued after the model's hop.
            DispatchQueue.main.async { hopped.fulfill() }
        }
        await fulfillment(of: [hopped], timeout: 5)
    }

    private var success: CloudLibraryPlaybackResultSuccess {
        CloudLibraryPlaybackResultSuccess(url: "https://cdn.example/movie.mkv", filename: "Movie.mkv", videoSizeBytes: nil)
    }

    func testACompletionAfterTheGateMovedSetsNoPlayback() async {
        let fake = FakeHandoffGate(openToken: t)
        let model = model(fake, currentToken: t)
        model.play(item: item, file: item.files[0])
        XCTAssertEqual(model.resolvingFileKey, item.files[0].stableKey)
        fake.move(to: .writesClosed) // a lost session closed the gate while the link resolved
        await complete(success)
        XCTAssertNil(model.playback, "the refused completion assigns nothing")
        XCTAssertNil(model.errorMessage, "and says nothing")
        XCTAssertNil(model.resolvingFileKey, "the row's spinner is cleared")
        XCTAssertEqual(fake.asked.count, 1)
        XCTAssertTrue(fake.asked.first?.token.isEqual(t) == true, "checked on the press token")
    }

    func testACompletionWhileOpenPlaysWithThePressToken() async {
        let fake = FakeHandoffGate(openToken: t)
        let model = model(fake, currentToken: t)
        model.play(item: item, file: item.files[0])
        await complete(success)
        XCTAssertEqual(model.playback?.url.absoluteString, "https://cdn.example/movie.mkv")
        XCTAssertTrue(HandoffFixtures.same(model.playback?.pressToken, t))
        XCTAssertEqual(fake.asked.count, 1)
        XCTAssertEqual(fake.askedKinds, [.start], "the Cloud completion asks with Start (review r3 #2)")
    }

    func testAPressWhileTheGateIsHeldResolvesButPlaysNothing() async {
        let fake = FakeHandoffGate(openToken: t)
        let model = model(fake, currentToken: nil)
        model.play(item: item, file: item.files[0])
        XCTAssertEqual(resolves, 1)
        await complete(success)
        XCTAssertNil(model.playback)
        XCTAssertTrue(fake.asked.isEmpty, "a nil press token is refused without asking")
    }
}
