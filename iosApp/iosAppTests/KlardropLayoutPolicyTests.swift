import XCTest
@testable import Klardrop

final class KlardropLayoutPolicyTests: XCTestCase {

    private let phone = ChatRoute(deviceId: "phone-peer", deviceName: "Carlo's Phone")
    private let tablet = ChatRoute(deviceId: "tablet-peer", deviceName: "Studio iPad")

    // MARK: - Size class, not idiom

    func testCompactWidthUsesPhoneStack() {
        XCTAssertEqual(KlardropLayoutPolicy.windowLayout(for: .compact), .compact)
    }

    func testRegularWidthUsesIPadSplit() {
        // Unfolded iPhone Duo inner display, full-screen iPad, and a wide
        // Stage Manager window. Also a large iPhone in landscape, which has
        // always been regular-width; that stays on the wide layout.
        XCTAssertEqual(KlardropLayoutPolicy.windowLayout(for: .regular), .regular)
    }

    func testUnspecifiedSizeClassKeepsWideLayout() {
        // macOS, and a nil trait. Same as the old `sizeClass == .compact` else-branch.
        XCTAssertEqual(KlardropLayoutPolicy.windowLayout(for: .unspecified), .regular)
    }

    // MARK: - Fold / unfold keeps the open chat

    func testUnfoldingCopiesThePhoneStackIntoTheSidebarSelection() {
        let folded = KlardropChatNavigation(path: [phone, tablet], selectedChat: nil)

        let unfolded = KlardropLayoutPolicy.reconcile(folded, from: .compact, to: .regular)

        XCTAssertEqual(unfolded.path, [phone, tablet])
        XCTAssertEqual(unfolded.selectedChat, tablet)
        XCTAssertEqual(KlardropLayoutPolicy.activeDeviceId(unfolded, layout: .regular), tablet.deviceId)
    }

    func testFoldingPushesTheSidebarSelectionWhenTheStackDoesNotShowIt() {
        let unfolded = KlardropChatNavigation(path: [], selectedChat: tablet)

        let folded = KlardropLayoutPolicy.reconcile(unfolded, from: .regular, to: .compact)

        XCTAssertEqual(folded.path, [tablet])
        XCTAssertEqual(folded.selectedChat, tablet)
        XCTAssertEqual(KlardropLayoutPolicy.activeDeviceId(folded, layout: .compact), tablet.deviceId)
    }

    func testRoundTripKeepsADeepPhoneStack() {
        let start = KlardropChatNavigation(path: [phone, tablet], selectedChat: phone)
        let unfolded = KlardropLayoutPolicy.reconcile(start, from: .compact, to: .regular)
        let folded = KlardropLayoutPolicy.reconcile(unfolded, from: .regular, to: .compact)

        XCTAssertEqual(folded, KlardropChatNavigation(path: [phone, tablet], selectedChat: tablet))
    }

    func testRoundTripKeepsAnIPadSelection() {
        let start = KlardropChatNavigation(path: [], selectedChat: phone)
        let narrow = KlardropLayoutPolicy.reconcile(start, from: .regular, to: .compact)
        let wide = KlardropLayoutPolicy.reconcile(narrow, from: .compact, to: .regular)

        XCTAssertEqual(wide.selectedChat, phone)
        XCTAssertEqual(wide.path, [phone])
    }

    func testClosingAChatStaysClosedAcrossAResize() {
        let discovery = KlardropChatNavigation()

        let unfolded = KlardropLayoutPolicy.reconcile(discovery, from: .compact, to: .regular)
        let folded = KlardropLayoutPolicy.reconcile(discovery, from: .regular, to: .compact)

        XCTAssertEqual(unfolded, discovery)
        XCTAssertEqual(folded, discovery)
        XCTAssertNil(KlardropLayoutPolicy.activeDeviceId(unfolded, layout: .regular))
        XCTAssertNil(KlardropLayoutPolicy.activeDeviceId(folded, layout: .compact))
    }

    func testStaleSelectionIsDroppedWhenThePhoneStackIsOnDiscovery() {
        let discovery = KlardropChatNavigation(path: [], selectedChat: phone)

        let unfolded = KlardropLayoutPolicy.reconcile(discovery, from: .compact, to: .regular)

        XCTAssertNil(unfolded.selectedChat)
        XCTAssertTrue(unfolded.path.isEmpty)
    }

    func testEmptyIPadPaneDropsAStaleStackWhenNarrowed() {
        let emptyPane = KlardropChatNavigation(path: [phone], selectedChat: nil)

        let narrow = KlardropLayoutPolicy.reconcile(emptyPane, from: .regular, to: .compact)

        XCTAssertTrue(narrow.path.isEmpty)
        XCTAssertNil(narrow.selectedChat)
    }

    func testVisibleIPadSelectionReplacesAStaleStack() {
        let showingTablet = KlardropChatNavigation(path: [phone], selectedChat: tablet)

        let narrow = KlardropLayoutPolicy.reconcile(showingTablet, from: .regular, to: .compact)

        XCTAssertEqual(narrow.path, [tablet])
        XCTAssertEqual(narrow.selectedChat, tablet)
    }

    func testReconcileIsANoOpWhenTheLayoutDidNotChange() {
        // An iPad (or the Mac window) can have an empty stack and a live
        // selection. Re-applying the layout it is already in must not clear it.
        let wide = KlardropChatNavigation(path: [], selectedChat: tablet)

        XCTAssertEqual(
            KlardropLayoutPolicy.reconcile(wide, from: .regular, to: .regular),
            wide
        )
    }

    func testRetainedSessionsIncludeBothRepresentationsDuringTheSwap() {
        let midSwap = KlardropChatNavigation(path: [phone], selectedChat: tablet)

        XCTAssertEqual(
            KlardropLayoutPolicy.retainedChatDeviceIds(midSwap),
            [phone.deviceId, tablet.deviceId]
        )
    }

    // MARK: - Info.plist

    func testHostAllowsResizeAndLandscapeOnTheOuterDisplay() throws {
        let info = try XCTUnwrap(hostAppInfoDictionary(), "Klardrop.app Info.plist")

        let phoneOrientations = try XCTUnwrap(info["UISupportedInterfaceOrientations"] as? [String])
        XCTAssertEqual(
            phoneOrientations,
            [
                "UIInterfaceOrientationPortrait",
                "UIInterfaceOrientationLandscapeLeft",
                "UIInterfaceOrientationLandscapeRight",
            ]
        )
        // Upside down stays iPad-only, so a normal iPhone does not gain it.
        XCTAssertFalse(phoneOrientations.contains("UIInterfaceOrientationPortraitUpsideDown"))

        let padOrientations = try XCTUnwrap(info["UISupportedInterfaceOrientations~ipad"] as? [String])
        XCTAssertEqual(
            Set(padOrientations),
            [
                "UIInterfaceOrientationPortrait",
                "UIInterfaceOrientationPortraitUpsideDown",
                "UIInterfaceOrientationLandscapeLeft",
                "UIInterfaceOrientationLandscapeRight",
            ]
        )

        // Absent or YES would opt out of the live resize Duo and iPad multitasking use.
        XCTAssertEqual(info["UIRequiresFullScreen"] as? Bool, false)
    }

    /// The on-disk Info.plist, not `Bundle.infoDictionary`. On an iPhone the
    /// runtime dictionary drops `~ipad` keys, which would hide the iPad mask.
    private func hostAppInfoDictionary() -> [String: Any]? {
        var candidates: [URL] = []
        if let app = Bundle(identifier: "com.carlom.Klardrop") {
            candidates.append(app.bundleURL.appendingPathComponent("Info.plist"))
        }
        var url = Bundle(for: KlardropLayoutPolicyTests.self).bundleURL
        for _ in 0..<4 {
            url.deleteLastPathComponent()
            candidates.append(url.appendingPathComponent("Info.plist"))
        }
        for plist in candidates {
            guard
                let data = try? Data(contentsOf: plist),
                let info = try? PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any],
                info["CFBundleIdentifier"] as? String == "com.carlom.Klardrop"
            else { continue }
            return info
        }
        return nil
    }
}
