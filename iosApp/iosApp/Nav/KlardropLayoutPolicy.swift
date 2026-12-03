import Foundation

// ---------------------------------------------------------------------------
// KlardropLayoutPolicy — phone stack vs iPad split, from the window only.
//
// The iOS shell used to read this off horizontalSizeClass directly inside
// KlardropNav (`sizeClass == .compact` → NavigationStack, otherwise
// NavigationSplitView). That already ignored UIDevice.userInterfaceIdiom for
// the container choice. It did not survive a live resize: the compact stack
// (`path`) and the regular selection (`selectedChat`) were updated separately,
// and disappearing the phone chat cleared the active session. Folding or
// unfolding iPhone Duo, or dragging an iPad Split View / Stage Manager window
// across the regular/compact boundary, therefore dropped the open chat.
//
// iPhone Duo (iOS 27) reports the same traits iPad already uses:
//   - outer display, portrait: compact width, regular height (phone stack)
//   - outer display, landscape: compact width and height (phone stack)
//   - inner display, fully open: regular width and height (iPad split)
// A regular iPhone stays compact in both orientations, except the large phones
// that have always been regular-width in landscape; those keep today's wide
// layout. A narrow iPad window stays compact. Idiom is the wrong signal for
// all of these: an unfolded Duo is still `.phone`, and a slim iPad is still `.pad`.
//
// Hinge angle (`UIHingeInteraction` / SwiftUI `onHingeChange`) and
// `ArrangementView` are iOS 27.1 pose APIs. Apple's guidance is to not drive
// layout from hinge updates — those fire while the hinge is moving — and a
// division region is active only while the device is partly folded. Fully open
// versus closed is the size-class change this policy keys off. NavigationSplitView
// already avoids reserved regions, and ArrangementView must not wrap a split
// view. This target builds with the iOS 27.0 SDK, which does not ship those
// symbols. A raw point breakpoint is also the wrong second input: it would
// disagree with the compact size class iPad publishes for a narrow window.
// ---------------------------------------------------------------------------

enum KlardropHorizontalSizeClass: Equatable {
    case compact
    case regular
    /// No trait yet (macOS window, some previews). Treated as the wide layout,
    /// matching the previous `sizeClass == .compact` else-branch.
    case unspecified
}

enum KlardropWindowLayout: Equatable {
    /// NavigationStack. Folded Duo, regular iPhone, narrow iPad window.
    case compact
    /// NavigationSplitView. Unfolded Duo, regular-width iPad, wide Stage Manager window.
    case regular
}

/// The compact push stack and the regular sidebar selection, kept together so
/// a size-class change can show the chat the person was already looking at.
struct KlardropChatNavigation: Equatable {
    var path: [ChatRoute] = []
    var selectedChat: ChatRoute? = nil
}

enum KlardropLayoutPolicy {

    static func windowLayout(for horizontalSizeClass: KlardropHorizontalSizeClass) -> KlardropWindowLayout {
        switch horizontalSizeClass {
        case .compact:
            return .compact
        case .regular, .unspecified:
            return .regular
        }
    }

    /// Carry the open chat into `destination`.
    ///
    /// Call this only for a real size-class change. `source` is the layout that
    /// was on screen, so its representation wins:
    /// - leaving the phone stack: `path` is what was visible (including a deep
    ///   stack). An empty path stays on discovery; a stale selection is cleared.
    /// - leaving the split view: `selectedChat` is what was visible. No selection
    ///   stays on discovery and drops a stale stack; a selection the stack does
    ///   not already end with is pushed.
    ///
    /// Passing `source == destination` is a no-op, so an iPad that is already
    /// wide (empty stack, live selection) is not rewritten.
    static func reconcile(
        _ navigation: KlardropChatNavigation,
        from source: KlardropWindowLayout,
        to destination: KlardropWindowLayout
    ) -> KlardropChatNavigation {
        if source == destination { return navigation }

        switch destination {
        case .regular:
            var next = navigation
            next.selectedChat = navigation.path.last
            return next
        case .compact:
            var next = navigation
            if let selected = navigation.selectedChat {
                if navigation.path.last?.deviceId != selected.deviceId {
                    next.path = [selected]
                }
            } else {
                next.path = []
            }
            return next
        }
    }

    /// Device whose chat is on screen, or nil on discovery / the empty pane.
    static func activeDeviceId(
        _ navigation: KlardropChatNavigation,
        layout: KlardropWindowLayout
    ) -> String? {
        switch layout {
        case .compact:
            return navigation.path.last?.deviceId
        case .regular:
            return navigation.selectedChat?.deviceId
        }
    }

    /// Sessions that must keep running across the swap. Both representations are
    /// included so a disappear that lands a frame before reconcile does not
    /// dispose the chat that is about to be shown again.
    static func retainedChatDeviceIds(_ navigation: KlardropChatNavigation) -> Set<String> {
        var ids = Set(navigation.path.map(\.deviceId))
        if let id = navigation.selectedChat?.deviceId {
            ids.insert(id)
        }
        return ids
    }
}
