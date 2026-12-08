#if WEARBRIDGE_ACCESSORY && canImport(AccessoryNotifications)
import AccessoryNotifications
import AccessorySetupKit
import CoreBluetooth
import SwiftUI
import UIKit

@available(iOS 26.5, *)
@MainActor
struct AppReplySetupView: View {
    @StateObject private var model = AppReplySetupModel()

    var body: some View {
        List {
            Text("On the watch, open iPhone features → App replies and enable app replies.")
            Button("Select watch", action: model.showPicker).disabled(!model.active)
            Button("Allow notification replies", action: model.authorize).disabled(model.accessory == nil || model.working)
            Text(model.status).font(.footnote)
        }
        .navigationTitle("App replies")
        .onAppear { model.start() }
    }
}

@available(iOS 26.5, *)
@MainActor
private final class AppReplySetupModel: ObservableObject {
    @Published var active = false
    @Published var working = false
    @Published var accessory: ASAccessory?
    @Published var status = "Starting accessory setup…"
    private let session = ASAccessorySession()
    private var started = false

    func start() {
        guard !started else { return }
        guard FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: WatchAccessoryConfiguration.group) != nil else {
            status = "The signed app needs the WearBridge App Group."
            return
        }
        started = true
        session.activate(on: .main) { [weak self] event in
            guard let self else { return }
            switch event.eventType {
            case .activated:
                active = true
                accessory = session.accessories.first { $0.bluetoothIdentifier == WatchAccessoryConfiguration.identifier }
                status = accessory == nil ? "Select your watch." : "Watch selected. Allow notification replies to continue."
            case .accessoryAdded:
                guard let watch = event.accessory, let identifier = watch.bluetoothIdentifier else { return }
                WatchAccessoryConfiguration.identifier = identifier
                accessory = watch
                status = "Watch selected. Allow notification replies to continue."
            case .accessoryRemoved:
                if let removed = event.accessory?.bluetoothIdentifier, removed == WatchAccessoryConfiguration.identifier {
                    WatchAccessoryConfiguration.identifier = nil
                    accessory = nil
                    status = "Select your watch."
                }
            default: break
            }
        }
    }

    func showPicker() {
        let descriptor = ASDiscoveryDescriptor()
        descriptor.bluetoothServiceUUID = CBUUID(string: WatchAccessoryConfiguration.service)
        descriptor.bluetoothNameSubstring = "Galaxy Watch"
        guard let image = UIImage(systemName: "applewatch") else { return }
        let item = ASPickerDisplayItem(name: "WearBridge watch", productImage: image, descriptor: descriptor)
        session.showPicker(for: [item]) { [weak self] error in
            if let error { DispatchQueue.main.async { self?.status = error.localizedDescription } }
        }
    }

    func authorize() {
        guard let accessory else { return }
        working = true
        Task {
            defer { working = false }
            do {
                let decision = try await AccessoryNotificationCenter().requestForwarding(for: accessory)
                switch decision {
                case .allow, .limited: status = "Forwarding allowed. Open App replies on your watch."
                default: status = "Notification forwarding permission was not granted."
                }
            } catch {
                status = error.localizedDescription
            }
        }
    }
}
#endif
