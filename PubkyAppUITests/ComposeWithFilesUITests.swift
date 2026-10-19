import XCTest

/// Video, audio and file attachments over the `restored` fixture. The system pickers cannot be driven from here: the
/// Add image menu is checked up to its two items, and `-uiAttachSampleFiles` puts a video (as if from Photos), a WAV and
/// a PDF (as if from Files) in every composer, all drawn at launch.
@MainActor
final class ComposeWithFilesUITests: XCTestCase {
    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    @discardableResult
    private func openComposer(_ app: XCUIApplication) -> XCUIElement {
        let compose = app.buttons["home.compose"]
        XCTAssertTrue(compose.waitForExistence(timeout: 15), "the Home compose button")
        compose.tap()
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10), "the composer")
        return field
    }

    func testTheImageButtonOffersPhotoLibraryAndChooseFile() {
        let app = launch()
        openComposer(app)

        let button = app.buttons["composer.photoButton"]
        XCTAssertTrue(button.waitForExistence(timeout: 5), "the Add image button")
        XCTAssertEqual(button.label, "Add image")
        button.tap()

        let photos = element(app, "composer.pickPhotos")
        XCTAssertTrue(photos.waitForExistence(timeout: 5), "the menu offers the photo library")
        XCTAssertEqual(photos.label, "Photo Library")
        let files = element(app, "composer.pickFiles")
        XCTAssertTrue(files.exists, "and the file chooser")
        XCTAssertEqual(files.label, "Choose File")
    }

    func testTheSampleFilesAreInTheDraftWithTheirNames() {
        let app = launch(["-uiAttachSampleFiles"])
        openComposer(app)

        let expected = [
            "Video 1 of 3, Sample video.mp4",
            "Audio 2 of 3, Sample audio.wav",
            "File 3 of 3, Sample document.pdf",
        ]
        for (index, label) in expected.enumerated() {
            let tile = element(app, "composer.attachment.\(index)")
            XCTAssertTrue(tile.waitForExistence(timeout: 10), "tile \(index + 1) is in the draft")
            expectation(for: NSPredicate(format: "label == %@", label), evaluatedWith: tile)
        }
        // The movie is drawn, then converted to an MP4, so the first tile is the last to settle.
        waitForExpectations(timeout: 30)

        for index in 0..<3 {
            XCTAssertTrue(app.buttons["composer.removeAttachment.\(index)"].exists, "tile \(index + 1) has its trash button")
        }
        XCTAssertFalse(element(app, "composer.error").exists, "nothing was refused")
        XCTAssertTrue(app.buttons["composer.post"].isEnabled, "files alone can be posted")
    }
}
