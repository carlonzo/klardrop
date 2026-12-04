import Foundation
#if DEBUG && os(iOS)
import presentation
#endif

// ---------------------------------------------------------------------------
// ScreenshotFixture — debug-only discovery list for layout screenshots.
//
// Active only when a debug build is launched with -KlardropScreenshotFixture
// (the UI test does this). Release builds compile `isEnabled` to false, so
// the fixture cannot run in TestFlight or the App Store. It does not start a
// peer, send anything, or change discovery for a normal launch.
// ---------------------------------------------------------------------------

#if DEBUG && os(iOS)
enum ScreenshotFixture {
    static let argument = "-KlardropScreenshotFixture"

    static var isEnabled: Bool {
        ProcessInfo.processInfo.arguments.contains(argument)
    }

    static let studioMacName = "Studio Mac"

    static func makeScreenState() -> DiscoveryScreenState {
        let mac = device(
            id: "screenshot-studio-mac",
            name: studioMacName,
            type: DeviceType.DESKTOP,
            trust: presentation._ExportedKotlinPackages_com_carlom_klardrop_TrustStatus_Trusted.shared
        )
        let pixel = device(
            id: "screenshot-pixel",
            name: "Pixel",
            type: DeviceType.MOBILE,
            trust: presentation._ExportedKotlinPackages_com_carlom_klardrop_TrustStatus_Untrusted.shared
        )
        return DiscoveryScreenState(
            devices: [mac, pixel],
            receivingMessages: [:],
            pairingDialogState: nil,
            currentDeviceName: "Carlo's iPhone",
            systemDeviceName: "iPhone",
            notifications: []
        )
    }

    static func makePermissions() -> PermissionsState {
        PermissionsState(
            capabilities: [
                CapabilityGrant(capability: Capability.LOCAL_NETWORK, status: CapabilityStatus.Granted),
                CapabilityGrant(capability: Capability.BLUETOOTH, status: CapabilityStatus.Granted),
                CapabilityGrant(capability: Capability.NOTIFICATIONS, status: CapabilityStatus.Granted),
            ],
            educationalNotes: []
        )
    }

    private static func device(
        id: String,
        name: String,
        type: DeviceType,
        trust: TrustStatus
    ) -> DeviceUi {
        DeviceUi(
            deviceId: id,
            deviceName: name,
            deviceType: type,
            activityState: presentation._ExportedKotlinPackages_com_carlom_klardrop_ActivityState_Idle.shared,
            connectionTypes: [
                DeviceConnectionKind(type: DeviceConnectionType.KLARDROP),
            ],
            hasUnreadMessages: false,
            trustStatus: trust,
            reachability: Reachability.Reachable.shared,
            pairingError: nil,
            hasPendingIncoming: false
        )
    }
}
#else
enum ScreenshotFixture {
    static var isEnabled: Bool { false }
}
#endif
