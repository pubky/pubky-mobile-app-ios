import CoreGraphics
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

private let viewer = SDKFixtures.pubky

@MainActor
private struct Rig {
    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let localPosts: LocalPostsModel
    let collections: LocalCollectionsModel
    let directory = FileManager.default.temporaryDirectory.appending(path: "NewCollectionModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    init() {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let writes = SocialWriteService(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.wellFormedSessionSecret)), pubky: viewer)
        let localPosts = LocalPostsModel(viewer: viewer, repository: repository)
        let deletedPosts = DeletedPostsModel(service: writes, repository: repository, localPosts: localPosts)
        let ownList = HomeTimelineModel(repository: repository, viewer: viewer)
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: viewer)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        let media = MediaWriteService(writes: writes, transport: transport, preparer: ImagePreparer(outputDirectory: directory.appending(path: "out", directoryHint: .isDirectory)), sleep: { _ in })
        self.localPosts = localPosts
        collections = LocalCollectionsModel(viewer: viewer, ownList: ownList, writes: CollectionWriteService(service: writes, media: media), repository: repository, localPosts: localPosts, deletedPosts: deletedPosts)
    }

    func model(needsIntro: Bool = false) -> NewCollectionModel {
        NewCollectionModel(needsIntro: needsIntro, collections: collections)
    }

    /// A form with a title, ready to save.
    func filledModel() -> NewCollectionModel {
        let model = model()
        model.name = "Reading list"
        return model
    }

    /// A picked JPEG; `padding` extra bytes after the image data, which a decoder ignores.
    func pickedJPEG(padding: Int = 0) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let context = CGContext(data: nil, width: 64, height: 48, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(red: 0, green: 0.5, blue: 1, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 64, height: 48))
        let data = NSMutableData()
        let destination = CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        _ = CGImageDestinationFinalize(destination)
        let url = directory.appending(path: "picked-\(UUID().uuidString).jpg")
        try (data as Data + Data(count: padding)).write(to: url)
        return url
    }

    func notAnImage() throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appending(path: "notes-\(UUID().uuidString).txt")
        try Data("not a picture".utf8).write(to: url)
        return url
    }
}

private func exists(_ url: URL) -> Bool { FileManager.default.fileExists(atPath: url.path) }

@MainActor
struct NewCollectionModelTests {
    @Test func theIntroComesFirstOnlyWithoutCollections() {
        let rig = Rig()
        let first = rig.model(needsIntro: true)
        #expect(first.step == .intro, "somebody with no collections of their own")
        first.continueToForm()
        #expect(first.step == .form)
        #expect(rig.model(needsIntro: false).step == .form, "everybody else goes straight to the form")
    }

    @Test func saveNeedsATitle() async {
        let rig = Rig()
        let model = rig.model()
        #expect(!model.canSave)
        #expect(model.submitTitle == "Save collection")
        model.name = "   "
        #expect(!model.canSave, "blank after trimming")
        #expect(await model.save() == nil)
        #expect(rig.sdk.writeCalls.isEmpty)

        model.name = " Books "
        #expect(model.canSave)
        rig.sdk.holdWrites()
        let saving = Task { await model.save() }
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(model.isSaving && model.submitTitle == "Saving...")
        #expect(!model.canSave, "no second save while one runs")
        rig.sdk.releaseWrites()
        #expect(await saving.value != nil)
        #expect(!model.isSaving && model.submitTitle == "Save collection")
    }

    @Test func erasingTheTitleShowsTheWebMessage() {
        let model = Rig().model()
        #expect(model.titleError == nil, "an untouched title is not an error")
        model.name = ""
        #expect(model.titleError == nil, "and nothing was typed")
        model.name = "A"
        #expect(model.titleError == nil)
        model.name = ""
        #expect(model.titleError == "Collection title is required.")
        model.name = "   "
        #expect(model.titleError == "Collection title is required.", "blank counts as empty")
        model.name = "B"
        #expect(model.titleError == nil)
    }

    @Test func theTitleAndDescriptionAreCappedAtTheirLimits() {
        let model = Rig().model()
        model.name = String(repeating: "n", count: 120)
        model.description = String(repeating: "d", count: 600)
        model.capFields()
        #expect(model.name.unicodeScalars.count == CollectionRules.nameMaxLength)
        #expect(model.description.unicodeScalars.count == CollectionRules.descriptionMaxLength)

        model.name = "Short"
        model.capFields()
        #expect(model.name == "Short", "a title under the limit is left alone")
    }

    @Test func aCoverMustBeAnImageUnder20MB() async throws {
        let rig = Rig()
        let model = rig.filledModel()

        let text = try rig.notAnImage()
        await model.pickCover { text }
        #expect(model.coverError == "Cover image must be an image file.")
        #expect(model.cover == nil)
        #expect(!model.canSave, "the refusal blocks Save while it shows")
        #expect(!exists(text), "a refused file is deleted")

        let good = try rig.pickedJPEG()
        await model.pickCover { good }
        #expect(model.coverError == nil)
        #expect(model.cover == good)
        #expect(model.canSave)

        let huge = try rig.pickedJPEG(padding: 20 * 1024 * 1024)
        await model.pickCover { huge }
        #expect(model.coverError == "Cover image is too large. Maximum size is 20MB.")
        #expect(model.cover == good, "the picture picked before stays")
        #expect(!model.canSave)
        #expect(!exists(huge))
        #expect(exists(good))

        model.removeCover()
        #expect(model.coverError == nil && model.cover == nil)
        #expect(!exists(good), "Remove image deletes the file")
        #expect(model.canSave)

        await model.pickCover { nil }
        #expect(model.coverError == nil && model.cover == nil, "a pick that could not be loaded changes nothing")
        #expect(!model.isPreparingCover)
    }

    @Test func savingReturnsTheNewCollection() async throws {
        let rig = Rig()
        let model = rig.filledModel()
        model.description = "Things to read"
        model.layout = .list
        let cover = try rig.pickedJPEG()
        await model.pickCover { cover }

        let created = try #require(await model.save())

        #expect(created.details.kind == "collection" && created.details.author == viewer)
        let envelope = try #require(CollectionRules.parse(created.details.content))
        #expect(envelope.name == "Reading list" && envelope.description == "Things to read" && envelope.layout == .list)
        #expect(envelope.items.isEmpty)
        let coverURI = try #require(envelope.coverImage)
        #expect(rig.localPosts.localFileURL(for: coverURI) != nil, "the new collection shows its cover from the uploaded file")
        #expect(model.cover == nil)
        #expect(!exists(cover), "the picked original can carry GPS: it is deleted after a successful save")
        #expect(model.errorMessage == nil && !model.isSaving)
    }

    @Test func aFailedSaveKeepsTheForm() async throws {
        let rig = Rig()
        let model = rig.filledModel()
        model.description = "About"
        let cover = try rig.pickedJPEG()
        await model.pickCover { cover }
        rig.transport.scriptPuts([.failure(.http(status: 500, contentType: nil, bodyPrefix: ""))])
        rig.sdk.setWriteFailure("Request failed: 500")

        #expect(await model.save() == nil)
        #expect(model.errorMessage == "Failed to upload collection cover image", "the cover is the first write")
        #expect(model.name == "Reading list" && model.description == "About")
        #expect(model.cover == cover && exists(cover), "the picked file stays for the next try")
        #expect(!model.isSaving)

        model.removeCover()
        #expect(await model.save() == nil)
        #expect(model.errorMessage == "Failed to create collection.", "without a cover the post itself is refused")

        rig.sdk.setWriteFailure(nil)
        #expect(await model.save() != nil, "Save tried again works")
        #expect(model.errorMessage == nil)
    }

    @Test func discardDeletesThePickedFile() async throws {
        let rig = Rig()
        let model = rig.filledModel()
        let cover = try rig.pickedJPEG()
        await model.pickCover { cover }
        #expect(exists(cover))
        model.discard()
        #expect(!exists(cover))
        #expect(model.cover == nil)
    }

    @Test(.timeLimit(.minutes(1))) func saveWaitsForACoverStillLoading() async throws {
        let rig = Rig()
        let model = rig.filledModel()
        let (stream, delivery) = AsyncStream.makeStream(of: URL?.self)
        let picking = Task { await model.pickCover { await stream.first { _ in true } ?? nil } }
        while !model.isPreparingCover { await Task.yield() }
        #expect(!model.canSave)
        #expect(await model.save() == nil, "Save waits for the picture (it can take seconds from iCloud)")
        #expect(rig.sdk.writeCalls.isEmpty)

        let cover = try rig.pickedJPEG()
        delivery.yield(cover)
        delivery.finish()
        await picking.value
        #expect(!model.isPreparingCover)
        #expect(model.cover == cover)
        #expect(model.canSave)
    }

    @Test(.timeLimit(.minutes(1))) func aLatePickIsDroppedAndItsFileDeleted() async throws {
        let rig = Rig()
        let model = rig.filledModel()

        // After a newer pick.
        let (stream, delivery) = AsyncStream.makeStream(of: URL?.self)
        let older = Task { await model.pickCover { await stream.first { _ in true } ?? nil } }
        while !model.isPreparingCover { await Task.yield() }
        let newer = try rig.pickedJPEG()
        await model.pickCover { newer }
        let late = try rig.pickedJPEG()
        delivery.yield(late)
        delivery.finish()
        await older.value
        #expect(model.cover == newer, "the newer pick stays")
        #expect(!exists(late), "the late one's file is gone")
        #expect(!model.isPreparingCover)

        // After Remove image.
        let (secondStream, secondDelivery) = AsyncStream.makeStream(of: URL?.self)
        let beforeRemoval = Task { await model.pickCover { await secondStream.first { _ in true } ?? nil } }
        while !model.isPreparingCover { await Task.yield() }
        model.removeCover()
        let afterRemoval = try rig.pickedJPEG()
        secondDelivery.yield(afterRemoval)
        secondDelivery.finish()
        await beforeRemoval.value
        #expect(model.cover == nil, "Remove image won")
        #expect(!exists(afterRemoval))

        // After a discard.
        let (thirdStream, thirdDelivery) = AsyncStream.makeStream(of: URL?.self)
        let beforeDiscard = Task { await model.pickCover { await thirdStream.first { _ in true } ?? nil } }
        while !model.isPreparingCover { await Task.yield() }
        model.discard()
        let afterDiscard = try rig.pickedJPEG()
        thirdDelivery.yield(afterDiscard)
        thirdDelivery.finish()
        await beforeDiscard.value
        #expect(model.cover == nil)
        #expect(!exists(afterDiscard))
    }
}
