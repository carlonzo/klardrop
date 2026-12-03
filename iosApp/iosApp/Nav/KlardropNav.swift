import SwiftUI
import presentation

// ---------------------------------------------------------------------------
// KlardropNav — Size-class router.
//
// Which shell is showing comes from KlardropLayoutPolicy (horizontal size
// class), not from UIDevice.userInterfaceIdiom:
//
// COMPACT — folded iPhone Duo, regular iPhone, narrow iPad / Stage Manager:
//   NavigationStack(path:) with DiscoveryScreen as root.
//   .navigationDestination(for: ChatRoute.self) -> DeviceChatScreen.
//   onNavigateToChat appends the route and mirrors it into the sidebar selection.
//   A pop updates the path binding, which clears the selection and the session.
//
// REGULAR — unfolded iPhone Duo, regular-width iPad, wide Stage Manager, Mac:
//   NavigationSplitView { sidebar } detail: { chat or WideEmptyPaneView }.
//   The sidebar content is built inline (iPadSidebar) using DeviceRowView.
//   Selecting a row sets the selection and the phone stack to that one chat.
//
// A fold, unfold, or iPad resize reconciles the two representations so the
// open chat stays open, and the ChatModel is reused instead of disposed.
//
// GLOBAL OVERLAYS:
//   PairingApprovalSheet is attached here (survives push/pop/selection changes).
//
// Mirrors: KlardropNavigator.kt + WideLayout.kt structure.
// ---------------------------------------------------------------------------

struct KlardropNav: View {

    let model: DiscoveryAppModel

    #if os(iOS)
    @Environment(\.horizontalSizeClass) private var sizeClass
    #endif
    @Environment(\.kdColors) private var kd
    #if os(macOS)
    @Environment(\.openSettings) private var openSettings
    #endif

    /// Drives the rename sheet presented from the iPad sidebar footer button.
    @State private var showRenameSheet = false

    /// Add-device flow (mirrors DiscoveryScreen / Compose WideLayout): the picker lists
    /// nearby untrusted candidates; picking one opens the link-confirm dialog, which on
    /// confirm calls model.addToTrusted to start the pairing/trust flow.
    @State private var showAddDevicePicker = false
    @State private var pendingLinkDevice: DeviceUi? = nil
    /// Trusted device awaiting forget confirmation (long-press / context menu on a sidebar row).
    @State private var pendingForgetDevice: DeviceUi? = nil
    /// Problem report. Presented from here (not the screen) so it survives push/pop and the
    /// compact/regular layout switch, same as the rename sheet below.
    @State private var showReportProblem = false
    @Namespace private var chatZoom

    private var trustedDevices: [DeviceUi] {
        model.state.devices.filter { isTrusted($0) }
    }

    private var nearbyDevices: [DeviceUi] {
        model.state.devices.filter { !isTrusted($0) }
    }

    var body: some View {
        Group {
            if windowLayout == .compact {
                compactLayout
            } else {
                regularLayout
            }
        }
        // Global pairing sheet — survives push/selection changes.
        .sheet(item: Binding(
            get: { model.state.pairingDialogState.map(PairingDialogStateWrapper.init) },
            set: { _ in model.dismissPairing() }
        )) { wrapper in
            PairingApprovalSheet(
                state: wrapper.state,
                onDismiss: { model.dismissPairing() }
            )
        }
        // Global rename sheet — presented from the iPad sidebar footer or any
        // other entry point that sets showRenameSheet = true.
        .sheet(isPresented: $showRenameSheet) {
            let currentName = {
                if let n = model.state.currentDeviceName, !n.isEmpty { return n }
                return model.state.systemDeviceName ?? ""
            }()
            RenameSheet(
                currentName: currentName,
                onDismiss: { showRenameSheet = false },
                onSave: { newName in
                    model.saveCustomDeviceName(newName.isEmpty ? nil : newName)
                    showRenameSheet = false
                }
            )
        }
        // Problem report — sends the recent log breadcrumbs to Sentry as user feedback.
        .sheet(isPresented: $showReportProblem) {
            ReportProblemSheet(onDismiss: { showReportProblem = false })
        }
        // Add-device picker: list of nearby untrusted candidates.
        .sheet(isPresented: $showAddDevicePicker) {
            AddDevicePickerSheet(
                candidates: nearbyDevices,
                onDismiss: { showAddDevicePicker = false },
                onPick: { device in
                    showAddDevicePicker = false
                    pendingLinkDevice = device
                },
                manualAddInfo: { await model.manualAddInfo() },
                onAddManually: { await model.addDeviceManually($0) }
            )
        }
        // Confirm dialog → starts the trust/pairing flow (same as Compose desktop).
        .sheet(item: $pendingLinkDevice, onDismiss: { pendingLinkDevice = nil }) { device in
            LinkDeviceConfirmDialog(
                device: device,
                onConfirm: {
                    model.addToTrusted(device)
                    pendingLinkDevice = nil
                },
                onDismiss: { pendingLinkDevice = nil }
            )
        }
        // Forget-device confirmation (from a trusted sidebar row's context menu).
        .sheet(item: $pendingForgetDevice, onDismiss: { pendingForgetDevice = nil }) { device in
            ForgetDeviceConfirmDialog(
                device: device,
                onConfirm: {
                    model.forgetDevice(device)
                    pendingForgetDevice = nil
                },
                onDismiss: { pendingForgetDevice = nil }
            )
        }
        // Auto-dismiss the picker once a device becomes trusted.
        .onChange(of: trustedDevices.count) { _, count in
            if count > 0 { showAddDevicePicker = false }
        }
        // Fold / unfold / iPad resize. Writes the chat that was visible into
        // the container that is about to appear. Sheets above stay mounted.
        .onChange(of: windowLayout) { previous, layout in
            model.applyWindowLayout(from: previous, to: layout)
        }
        // Pop, push, and sidebar selection. Disposes a chat only once neither
        // representation still names it, so a layout swap (which keeps both
        // for a frame) does not tear the session down.
        .onChange(of: model.chatNavigation) { _, navigation in
            model.syncChatSession(to: navigation, layout: windowLayout)
        }
    }

    /// Horizontal size class mapped onto the layout policy. Nil (and macOS,
    /// which has no phone size class) stays on the wide layout.
    private var windowLayout: KlardropWindowLayout {
        KlardropLayoutPolicy.windowLayout(for: horizontalSizeClass)
    }

    private var horizontalSizeClass: KlardropHorizontalSizeClass {
        #if os(iOS)
        switch sizeClass {
        case .compact:
            return .compact
        case .regular:
            return .regular
        case nil:
            return .unspecified
        @unknown default:
            return .unspecified
        }
        #else
        return .unspecified
        #endif
    }

    // MARK: - Compact (iPhone) — NavigationStack

    private var compactLayout: some View {
        NavigationStack(path: Binding(
            get: { model.path },
            set: { newPath in
                var navigation = model.chatNavigation
                navigation.path = newPath
                // The stack is what is on screen. Mirror it so an unfold in the
                // same turn does not resurrect a chat the person just closed,
                // and does not drop the one they just opened.
                if windowLayout == .compact {
                    navigation.selectedChat = newPath.last
                }
                model.chatNavigation = navigation
            }
        )) {
            DiscoveryScreen(
                model: model,
                onNavigateToChat: { deviceId, deviceName in
                    let route = ChatRoute(deviceId: deviceId, deviceName: deviceName)
                    model.navigateToChat(route)
                },
                chatZoomNamespace: chatZoom,
                onReportProblem: { showReportProblem = true }
            )
            .navigationDestination(for: ChatRoute.self) { route in
                deviceChatScreen(route: route)
                #if os(iOS)
                // System zoom: the chat grows out of its row and, on back (button, edge
                // swipe or drag down), collapses back into it.
                .navigationTransition(.zoom(sourceID: route.deviceId, in: chatZoom))
                #endif
            }
        }
    }

    // MARK: - Regular (iPad) — NavigationSplitView

    private var regularLayout: some View {
        NavigationSplitView(
            columnVisibility: .constant(.all)
        ) {
            iPadSidebar
                .navigationTitle("Klardrop")
                .navigationSplitViewColumnWidth(min: 200, ideal: 260)
                #if os(iOS)
                .navigationBarTitleDisplayMode(.inline)
                #endif
        } detail: {
            if let route = model.selectedChat {
                deviceChatScreen(route: route)
            } else {
                WideEmptyPaneView()
            }
        }
        .navigationSplitViewStyle(.balanced)
    }

    // MARK: - iPad sidebar content
    //
    // Built inline: the system NavigationSplitView provides the column chrome,
    // and this view supplies the scrollable My-devices / Nearby sections (via
    // DeviceRowView) plus the local-device footer. (The standalone SidebarView
    // component is unused here — candidate for removal.)

    @ViewBuilder
    private var iPadSidebar: some View {
        let state = model.state
        let trusted = state.devices.filter { isTrusted($0) }
        let nearby = state.devices.filter { !isTrusted($0) }
        let localName: String = {
            if let n = state.currentDeviceName, !n.isEmpty { return n }
            return state.systemDeviceName ?? "This Device"
        }()

        VStack(spacing: 0) {
            // Scrollable device sections
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    // "My devices" section — the header carries a "+" to add a device.
                    SectionHeadView(label: "My devices") {
                        Button { showAddDevicePicker = true } label: {
                            Image(systemName: "plus")
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundColor(kd.text2)
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, KdSpacing.s3)
                    .padding(.top, KdSpacing.s3)

                    if trusted.isEmpty {
                        addDevicePromptRow
                    } else {
                        ForEach(trusted, id: \.deviceId) { device in
                            sidebarRow(device: device)
                        }
                    }

                    Spacer().frame(height: KdSpacing.s4)

                    // "Nearby" section
                    SectionHeadView(label: "Nearby")
                        .padding(.horizontal, KdSpacing.s3)

                    if nearby.isEmpty {
                        Text("Scanning\u{2026}")
                            .kdStyle(.caption, color: kd.text3)
                            .padding(.horizontal, KdSpacing.s5)
                            .padding(.vertical, KdSpacing.s2)
                    } else {
                        ForEach(nearby, id: \.deviceId) { device in
                            sidebarRow(device: device)
                        }
                    }

                    Spacer().frame(height: KdSpacing.s2)
                }
            }

            Divider().background(kd.border)

            // Local device footer (tap to rename) + the app-level overflow menu. The menu is a
            // sibling of the Button, not inside it: nested inside, the Button would swallow its tap.
            HStack(spacing: 0) {
                Button {
                    showRenameSheet = true
                } label: {
                    HStack(spacing: KdSpacing.s3) {
                        DeviceAvatarView(kind: currentDeviceKind, style: .tinted, status: .ok, size: 40)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(localName.isEmpty ? "This device" : localName)
                                .font(.subheadline)
                                .fontWeight(.semibold)
                                .foregroundColor(kd.text)
                                .lineLimit(1)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        Image(systemName: "pencil")
                            .font(.system(size: 14, weight: .regular))
                            .foregroundColor(kd.text3)
                    }
                    .padding(.leading, KdSpacing.s3)
                    .padding(.vertical, KdSpacing.s3)
                }
                .buttonStyle(.plain)

                AppMenuButton(
                    onOpenSettings: openSettingsAction,
                    onReportProblem: { showReportProblem = true }
                )
                    .padding(.trailing, KdSpacing.s2)
            }
        }
        .scrollContentBackground(.hidden)
    }

    /// Settings only exists as a window on macOS; nil hides the menu item elsewhere.
    /// (`#if` can't wrap a single call argument, so it lives here.)
    private var openSettingsAction: (() -> Void)? {
        #if os(macOS)
        return {
            NSApp.activate(ignoringOtherApps: true)
            openSettings()
        }
        #else
        return nil
        #endif
    }

    // MARK: - Add-device prompt row (empty "My devices")

    /// Orange "+ Add a device" row shown when there are no trusted devices yet.
    /// Mirrors Compose WideLayout's AddDevicePromptRow.
    private var addDevicePromptRow: some View {
        Button { showAddDevicePicker = true } label: {
            HStack(spacing: KdSpacing.s2) {
                Image(systemName: "plus")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundColor(kd.accent)
                Text("Add a device")
                    .kdStyle(.caption, color: kd.accent)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, KdSpacing.s5)
            .padding(.vertical, KdSpacing.s2)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    // MARK: - Sidebar device row helper

    @ViewBuilder
    private func sidebarRow(device: DeviceUi) -> some View {
        let isSelected = model.selectedChat?.deviceId == device.deviceId
        let trusted = isTrusted(device)

        DeviceRowView(
            name: device.deviceName,
            subText: device.subText,
            kind: device.deviceKind,
            avatarStyle: trusted ? .tinted : .neutral,
            rowState: isSelected ? .active : device.rowState,
            status: device.kdStatus,
            onTap: {
                let route = ChatRoute(deviceId: device.deviceId, deviceName: device.deviceName)
                model.selectChat(route)
                model.onDeviceTap(device)
            }
        )
        .padding(.horizontal, KdSpacing.s2)
        // Trusted devices can be un-trusted via a right-click / long-press menu.
        .contextMenu {
            if trusted {
                Button(role: .destructive) {
                    pendingForgetDevice = device
                } label: {
                    Label("Forget device", systemImage: "trash")
                }
            }
        }
    }

    // MARK: - Helpers

    private func isTrusted(_ device: DeviceUi) -> Bool {
        switch device.trustStatus.sealedType() {
        case .trusted: return true
        default: return false
        }
    }

    private func isDeviceTrusted(deviceId: String) -> Bool {
        guard let device = model.state.devices.first(where: { $0.deviceId == deviceId }) else {
            return false
        }
        return isTrusted(device)
    }

    /// One chat screen for both containers. The model is cached on
    /// DiscoveryAppModel so the fold that removes this view and the unfold
    /// that inserts the other one share the draft and the Kotlin view-model.
    private func deviceChatScreen(route: ChatRoute) -> some View {
        DeviceChatScreen(
            model: model.chatSession(deviceId: route.deviceId),
            deviceName: route.deviceName,
            isOwned: isDeviceTrusted(deviceId: route.deviceId),
            deviceKind: deviceKind(for: route.deviceId),
            shouldDisposeSession: {
                let open = KlardropLayoutPolicy.retainedChatDeviceIds(model.chatNavigation)
                if open.contains(route.deviceId) {
                    return false
                }
                model.releaseChatSession(deviceId: route.deviceId)
                return true
            }
        )
        .id(route.deviceId)
    }

    /// Glyph for *this* device in the sidebar footer. This is identity, not
    /// layout: an unfolded Duo is still a phone, and a narrow iPad window is
    /// still an iPad. The shell above does not read idiom.
    private var currentDeviceKind: KdDeviceKind {
        #if os(macOS)
        return .mac
        #elseif os(iOS)
        return UIDevice.current.userInterfaceIdiom == .pad ? .tablet : .iphone
        #endif
    }

    /// Avatar kind for the chat header — the discovered device's kind, or unknown
    /// if it's no longer in the list (never assume a phone).
    private func deviceKind(for deviceId: String) -> KdDeviceKind {
        model.state.devices.first(where: { $0.deviceId == deviceId })?.deviceKind ?? .unknown
    }
}

// MARK: - PairingDialogStateWrapper

/// Identifiable wrapper over PairingDialogState so .sheet(item:) can be used.
private struct PairingDialogStateWrapper: Identifiable {
    let state: PairingDialogState
    var id: String { state.deviceId }

    init(_ state: PairingDialogState) {
        self.state = state
    }
}

// MARK: - WideEmptyPaneView

/// Placeholder shown in the iPad split-view detail column when no device is selected.
/// Mirrors WideLayout.kt WideEmptyPane.
struct WideEmptyPaneView: View {

    @Environment(\.kdColors) private var kd

    var body: some View {
        ZStack {
            kd.bg0.ignoresSafeArea()

            VStack(spacing: KdSpacing.s5) {
                // 72pt icon in a trustBg circle (matches WideLayout.kt sizing)
                ZStack {
                    Circle()
                        .fill(kd.trustBg)
                        .frame(width: 72, height: 72)
                    Image(systemName: "laptopcomputer.and.iphone")
                        .resizable()
                        .scaledToFit()
                        .frame(width: 36, height: 36)
                        .foregroundColor(kd.trust)
                }

                VStack(spacing: KdSpacing.s2) {
                    Text("Pick a device to start")
                        .kdStyle(.title, color: kd.text)
                        .multilineTextAlignment(.center)

                    Text("Select any device from the sidebar to open its chat and share text or files.")
                        .kdStyle(.body, color: kd.text2, multiline: true)
                        .multilineTextAlignment(.center)
                        .frame(maxWidth: 520)
                }
            }
            .padding(KdSpacing.s7)
        }
    }
}
