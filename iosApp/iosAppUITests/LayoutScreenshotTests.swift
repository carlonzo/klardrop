import XCTest
import UIKit

// Layout screenshots for review. Xcode 27.0 does not ship an iPhone Duo
// simulator (that runtime arrives with Xcode 27.1), so a large iPhone in
// landscape stands in for the unfolded inner display: those phones are
// regular-width in landscape, which is the same size class the Duo's inner
// display reports. An iPad simulator covers the full-screen split.
//
// The demo devices come from -KlardropScreenshotFixture, which a release
// build ignores.
final class LayoutScreenshotTests: XCTestCase {

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    func testIPhonePortraitAndLandscapeRegular() throws {
        guard UIDevice.current.userInterfaceIdiom == .phone else {
            throw XCTSkip("iPhone screenshots run on an iPhone simulator")
        }

        let app = launchFixture()
        XCUIDevice.shared.orientation = .portrait

        // Xcode 27's element subscript matches identifiers, not labels, and the
        // section title is drawn in small caps ("YOUR DEVICES").
        let discovery = app.staticTexts["section-Your devices"]
        XCTAssertTrue(discovery.waitForExistence(timeout: 20), "compact discovery did not appear")
        dismissNotifications(in: app)
        settle()
        attach("01-iphone-portrait-discovery")

        openStudioMac(in: app)
        settle()
        attach("02-iphone-portrait-chat")

        XCUIDevice.shared.orientation = .landscapeLeft
        let sidebar = app.staticTexts["section-My devices"]
        let device = ProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"] ?? "unknown"
        XCTAssertTrue(
            sidebar.waitForExistence(timeout: 15),
            "landscape on \(device) stayed compact. A Pro Max or Plus is regular-width in landscape, which is the unfolded-Duo stand-in. Xcode 27.0 has no iPhone Duo simulator."
        )
        XCTAssertTrue(labeled("Connected to Studio Mac", in: app).waitForExistence(timeout: 10))
        settle()
        attach("03-iphone-landscape-regular-chat")
    }

    func testIPadFullScreen() throws {
        guard UIDevice.current.userInterfaceIdiom == .pad else {
            throw XCTSkip("iPad screenshots run on an iPad simulator")
        }

        let app = launchFixture()
        XCUIDevice.shared.orientation = .portrait

        XCTAssertTrue(app.staticTexts["section-My devices"].waitForExistence(timeout: 20))
        dismissNotifications(in: app)
        XCTAssertTrue(labeled("Pick a device to start", in: app).waitForExistence(timeout: 10))
        settle()
        attach("04-ipad-fullscreen-discovery")

        openStudioMac(in: app)
        settle()
        attach("05-ipad-fullscreen-chat")
    }

    /// The iPad shows a system notification prompt over the first screen.
    private func dismissNotifications(in app: XCUIApplication) {
        let deny = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Don'")).firstMatch
        if deny.waitForExistence(timeout: 5) {
            deny.tap()
        }
    }

    private func launchFixture() -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = [ScreenshotFixtureArgument]
        app.launch()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30))
        return app
    }

    private func openStudioMac(in app: XCUIApplication) {
        let row = app.buttons["device-row-Studio Mac"]
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        row.tap()
        XCTAssertTrue(labeled("Connected to Studio Mac", in: app).waitForExistence(timeout: 10))
    }

    /// Subscript queries match accessibility identifiers. Visible copy is a label.
    private func labeled(_ text: String, in app: XCUIApplication) -> XCUIElement {
        app.staticTexts.matching(NSPredicate(format: "label == %@", text)).firstMatch
    }

    private func settle() {
        let exp = expectation(description: "layout settle")
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { exp.fulfill() }
        wait(for: [exp], timeout: 3)
    }

    private func attach(_ name: String) {
        // Landscape captures stay in a portrait pixel buffer. CI turns
        // 03-iphone-landscape-regular-chat.png with sips after export.
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}

/// Mirrors ScreenshotFixture.argument. The UI test target does not link the app.
private let ScreenshotFixtureArgument = "-KlardropScreenshotFixture"
