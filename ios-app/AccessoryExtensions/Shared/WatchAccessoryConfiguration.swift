import Foundation

enum WatchAccessoryConfiguration {
    static let group = "group.com.wearos.ancsbridge.companion"
    static let service = "33197A10-2D77-49D6-96C4-B722515F30A1"
    static let key = "33197A11-2D77-49D6-96C4-B722515F30A1"
    static let input = "33197A12-2D77-49D6-96C4-B722515F30A1"
    static let output = "33197A13-2D77-49D6-96C4-B722515F30A1"

    static var identifier: UUID? {
        get {
            UserDefaults(suiteName: group)?.string(forKey: "watchIdentifier").flatMap(UUID.init(uuidString:))
        }
        set {
            UserDefaults(suiteName: group)?.set(newValue?.uuidString, forKey: "watchIdentifier")
        }
    }
}
