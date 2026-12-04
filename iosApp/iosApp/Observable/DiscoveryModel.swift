import SwiftUI
import Observation
import UserNotifications
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif
import presentation

// ---------------------------------------------------------------------------
// DiscoveryAppModel — iOS 17 @Observable wrapper over DiscoveryController.
//
// Replaces the Phase 1B-1 ObservableObject/@Published DiscoveryModel.
//
// Ownership rule: the single DiscoveryController is created ONCE here via
// bootstrap.discoveryController() and held for the process lifetime.
// Never call discoveryController() more than once — each call constructs a
// fresh (and divergent) instance with its own coroutine scope.
//
// StateFlow bridging (swift-export): each stored property is seeded synchronously
// in init() from flow.value (prevents the empty-flash on first render), then start()
// opens a Task that iterates `for await v in flow.asAsyncSequence()`. Because this
// class is @MainActor, all assignments are on the main thread.
// stop() cancels the Tasks which tears down the Kotlin flow collectors.
//
// Callers drive lifecycle with `.task { model.start() }` (auto-cancels on
// disappear) plus an explicit stop() / onDisappear for onDispose.
// ---------------------------------------------------------------------------

@Observable @MainActor
final class DiscoveryAppModel {

    // MARK: - Kotlin-side handles (singletons)

    /// Stored so KlardropNav can create ChatModel instances (deviceChatViewModel).
    /// Used ONLY for that purpose; discoveryController / updateBannerController
    /// are each called exactly once below.
    let bootstrap: KlardropBootstrap
    let controller: DiscoveryController
    let updateController: UpdateBannerController

    // MARK: - Observable state (seeded from StateFlow.value in init)

    private(set) var state: DiscoveryScreenState
    private(set) var permissionsState: PermissionsState
    private(set) var backgroundDiscoveryEnabled: Bool
    private(set) var updateStatus: UpdateStatus
    private(set) var updateInstallProgress: InstallProgress

    // MARK: - Navigation state

    /// Phone stack and iPad selection, updated together on a size-class change.
    /// See KlardropLayoutPolicy.
    var chatNavigation = KlardropChatNavigation()

    /// Compact (iPhone / folded Duo / narrow iPad) push stack.
    var path: [ChatRoute] {
        get { chatNavigation.path }
        set {
            var navigation = chatNavigation
            navigation.path = newValue
            chatNavigation = navigation
        }
    }

    /// Regular (iPad / unfolded Duo) sidebar selection.
    var selectedChat: ChatRoute? {
        get { chatNavigation.selectedChat }
        set {
            var navigation = chatNavigation
            navigation.selectedChat = newValue
            chatNavigation = navigation
        }
    }

    /// Chat models keyed by device. Not observed: creating one during a view
    /// update must not schedule another render. A fold swaps the container but
    /// reuses the model, so the draft and the Kotlin view-model stay alive.
    @ObservationIgnored
    private var chatSessions: [String: ChatModel] = [:]

    // MARK: - Tasks

    private var stateTasks: [Task<Void, Never>] = []
    /// Set only for a debug launch with -KlardropScreenshotFixture. While set,
    /// live discovery must not replace the demo device list.
    #if DEBUG
    private var screenshotFixtureActive = false
    #endif

    // MARK: - Init

    init(bootstrap: KlardropBootstrap) {
        self.bootstrap = bootstrap
        let ctrl = bootstrap.discoveryController()
        let updateCtrl = bootstrap.updateBannerController()
        self.controller = ctrl
        self.updateController = updateCtrl

        // Seed synchronously — no empty-flash on first render.
        // swift-export exposes .value with Swift-native types (Bool, not NSNumber).
        self.state = ctrl.screenStateFlow.value
        self.permissionsState = ctrl.permissionsState.value
        self.backgroundDiscoveryEnabled = ctrl.backgroundDiscoveryEnabled.value
        self.updateStatus = updateCtrl.status.value
        self.updateInstallProgress = updateCtrl.installProgress.value
    }

    // MARK: - Lifecycle

    func start() {
        guard stateTasks.isEmpty else { return }

        #if DEBUG && os(iOS)
        if ScreenshotFixture.isEnabled {
            screenshotFixtureActive = true
            state = ScreenshotFixture.makeScreenState()
            permissionsState = ScreenshotFixture.makePermissions()
        }
        #endif

        stateTasks = [
            Task { [weak self] in
                guard let self else { return }
                do {
                    for try await next in self.controller.screenStateFlow.asAsyncSequence() {
                        #if DEBUG
                        if self.screenshotFixtureActive { continue }
                        #endif
                        self.state = next
                    }
                } catch {}
            },
            Task { [weak self] in
                guard let self else { return }
                do {
                    for try await next in self.controller.permissionsState.asAsyncSequence() {
                        #if DEBUG
                        if self.screenshotFixtureActive { continue }
                        #endif
                        self.permissionsState = next
                    }
                } catch {}
            },
            Task { [weak self] in
                guard let self else { return }
                do {
                    for try await next in self.controller.backgroundDiscoveryEnabled.asAsyncSequence() {
                        self.backgroundDiscoveryEnabled = next
                    }
                } catch {}
            },
            Task { [weak self] in
                guard let self else { return }
                do {
                    for try await next in self.updateController.status.asAsyncSequence() {
                        self.updateStatus = next
                    }
                } catch {}
            },
            Task { [weak self] in
                guard let self else { return }
                do {
                    for try await next in self.updateController.installProgress.asAsyncSequence() {
                        self.updateInstallProgress = next
                    }
                } catch {}
            },
        ]
    }

    func stop() {
        stateTasks.forEach { $0.cancel() }
        stateTasks = []
    }

    // MARK: - Navigation helpers

    func navigateToChat(_ route: ChatRoute) {
        var navigation = chatNavigation
        navigation.path.append(route)
        navigation.selectedChat = route
        chatNavigation = navigation
        setActiveChatDeviceId(route.deviceId)
    }

    /// Sidebar and Mac menu selection. One chat is showing, so the phone stack
    /// matches it and a later fold opens that chat instead of an older push.
    func selectChat(_ route: ChatRoute) {
        var navigation = chatNavigation
        navigation.path = [route]
        navigation.selectedChat = route
        chatNavigation = navigation
        setActiveChatDeviceId(route.deviceId)
    }

    func popChat() {
        var navigation = chatNavigation
        if !navigation.path.isEmpty { navigation.path.removeLast() }
        navigation.selectedChat = navigation.path.last
        chatNavigation = navigation
        setActiveChatDeviceId(navigation.selectedChat?.deviceId)
    }

    /// Copy the chat that was on screen into the layout that is about to appear.
    func applyWindowLayout(from source: KlardropWindowLayout, to destination: KlardropWindowLayout) {
        let reconciled = KlardropLayoutPolicy.reconcile(chatNavigation, from: source, to: destination)
        if reconciled != chatNavigation {
            chatNavigation = reconciled
        }
        syncChatSession(to: reconciled, layout: destination)
    }

    func syncChatSession(to navigation: KlardropChatNavigation, layout: KlardropWindowLayout) {
        setActiveChatDeviceId(KlardropLayoutPolicy.activeDeviceId(navigation, layout: layout))
        releaseChatSessions(keeping: KlardropLayoutPolicy.retainedChatDeviceIds(navigation))
    }

    func chatSession(deviceId: String) -> ChatModel {
        if let existing = chatSessions[deviceId] {
            return existing
        }
        let created = ChatModel(deviceId: deviceId, bootstrap: bootstrap)
        chatSessions[deviceId] = created
        return created
    }

    func releaseChatSession(deviceId: String) {
        chatSessions.removeValue(forKey: deviceId)?.stop()
    }

    func releaseChatSessions(keeping deviceIds: Set<String>) {
        // Copy first: releasing removes entries, and mutating a dictionary while
        // iterating its keys traps.
        let stale = chatSessions.keys.filter { !deviceIds.contains($0) }
        for id in stale {
            releaseChatSession(deviceId: id)
        }
    }

    // MARK: - Pass-through intents (synchronous controller calls on main)

    func onDeviceTap(_ device: DeviceUi) {
        controller.onDeviceClick(deviceUi: device)
    }

    func addToTrusted(_ device: DeviceUi) {
        controller.onAddToTrusted(deviceUi: device)
    }

    func forgetDevice(_ device: DeviceUi) {
        controller.onForgetDevice(deviceUi: device)
    }

    func onSendData(_ device: DeviceUi, _ data: OnDataToSend) {
        controller.onSendData(deviceUi: device, onDataToSend: data)
    }

    /// Share-inbox send with live progress. Same path as [DiscoveryController.sendFiles];
    /// the callback is hopped to the main actor for SwiftUI.
    func sendShareFiles(
        _ device: DeviceUi,
        files: [PlatformFile],
        onProgress: @escaping (MessengerSendProgress) -> Void
    ) {
        controller.sendFiles(deviceId: device.deviceId, files: files) { progress in
            Task { @MainActor in
                onProgress(progress)
            }
        }
    }

    func saveCustomDeviceName(_ name: String?) {
        controller.saveCustomDeviceName(customName: name)
    }

    func setBackgroundDiscoveryEnabled(_ enabled: Bool) {
        controller.setBackgroundDiscoveryEnabled(enabled: enabled)
    }

    func setActiveChatDeviceId(_ deviceId: String?) {
        controller.setActiveChatDeviceId(deviceId: deviceId)
    }

    func manualAddInfo() async -> ManualAddInfo? { try? await controller.manualAddInfo() }

    func addDeviceManually(_ input: String) async -> ManualAddResult? {
        try? await controller.addDeviceManually(input: input)
    }

    func dismissPairing() {
        controller.dismissPairingDialog()
    }

    func onReceivedCardClicked(_ update: ReceiveMessageUpdate) {
        controller.onReceivedCardClicked(receiveUpdate: update)
    }

    func onCardDismissed(_ id: Int32) {
        controller.onCardDismissed(id: id)
    }

    func onNotificationDismissed(_ id: Int32) {
        controller.onNotificationDismissed(notificationId: id)
    }

    func onNotificationPair(_ id: Int32) {
        controller.onNotificationPair(notificationId: id)
    }

    func onConnectionInfoAccepted(_ msg: ConnectionInfoMessage) {
        controller.onConnectionInfoAccepted(message: msg)
    }

    func onRequestCapability(_ capability: Capability) {
        // On iOS/macOS the KMP layer already handles permission prompts at init
        // (Bonjour starts the Local Network prompt; CoreBluetooth triggers the
        // Bluetooth prompt on first use). The "Allow >" button is therefore a
        // Settings deep-link for capabilities where re-requesting via API is not
        // possible (or already done by KMP), so the user can manually re-enable
        // them after a denial.
        //
        // Capability mapping:
        //   .bluetooth       → iOS: open Settings (CBCentralManager init triggers the
        //                            first-time prompt; Settings is the only recourse
        //                            after denial)
        //                      macOS: open System Settings (same rationale)
        //   .localNetwork    → iOS: open Settings (system triggers the prompt when
        //                            NWBrowser / Bonjour first runs; no direct API)
        //   .notifications   → iOS: request via UNUserNotificationCenter (first-time)
        //                            or open Settings if already denied
        //   .nearbyWifiDevices / .location → Android-only; NotApplicable on Apple;
        //                            open Settings as a safe fallback
        switch capability {
        case .notifications:
            // For notifications on iOS we can request authorization once. After
            // denial the only path is Settings.
            #if os(iOS)
            let center = UNUserNotificationCenter.current()
            center.getNotificationSettings { settings in
                DispatchQueue.main.async {
                    if settings.authorizationStatus == .notDetermined {
                        center.requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
                    } else {
                        // Already denied or restricted — send user to Settings.
                        if let url = URL(string: UIApplication.openSettingsURLString) {
                            UIApplication.shared.open(url)
                        }
                    }
                }
            }
            #else
            openSystemSettings()
            #endif

        case .bluetooth, .localNetwork, .nearbyWifiDevices, .location:
            // No direct request API on Apple for these; open the settings page so
            // the user can grant access manually.
            #if os(iOS)
            if let url = URL(string: UIApplication.openSettingsURLString) {
                UIApplication.shared.open(url)
            }
            #else
            openSystemSettings()
            #endif

        default:
            // Unknown future capabilities — best-effort settings deep-link.
            #if os(iOS)
            if let url = URL(string: UIApplication.openSettingsURLString) {
                UIApplication.shared.open(url)
            }
            #else
            openSystemSettings()
            #endif
        }
    }

    #if os(macOS)
    private func openSystemSettings() {
        if let url = URL(string: "x-apple.systempreferences:") {
            NSWorkspace.shared.open(url)
        }
    }
    #endif

    func updateAction(_ action: UpdateAction) -> Bool {
        return updateController.onAction(action: action)
    }

    func updateRestart() {
        updateController.onRestart()
    }
}
