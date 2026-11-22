import Foundation

/// Per-app notification authorization on an iOS simulator.
///
/// `simctl privacy` has no notifications service: notification settings are not stored in TCC but
/// in BulletinBoard's `Library/BulletinBoard/VersionedSectionInfo.plist`, which maps each bundle id
/// to a keyed archive of a `BBSectionInfo`. This writes such an entry; SpringBoard reads the file
/// when it starts, so the caller restarts it afterwards.
public enum NotificationSettings {
    public enum Action: String {
        case grant, deny, reset
    }

    public enum Failure: Error, CustomStringConvertible {
        case unreadableStore(String)

        public var description: String {
            switch self {
            case .unreadableStore(let reason): return "Cannot read the notification settings store: \(reason)"
            }
        }
    }

    /// The store path inside a simulator's data directory (`simctl getenv <udid> HOME`).
    public static func storePath(dataDirectory: String) -> String {
        (dataDirectory as NSString).appendingPathComponent("Library/BulletinBoard/VersionedSectionInfo.plist")
    }

    /// Returns the store with [bundleId]'s entry granted, denied or removed.
    public static func updated(store: Data?, bundleId: String, displayName: String, action: Action) throws -> Data {
        var root: [String: Any] = ["sectionInfoVersionNumber": 3, "sectionInfo": [String: Any]()]
        if let store, !store.isEmpty {
            do {
                guard let parsed = try PropertyListSerialization.propertyList(from: store, format: nil) as? [String: Any] else {
                    throw Failure.unreadableStore("not a dictionary")
                }
                root = parsed
            } catch let failure as Failure {
                throw failure
            } catch {
                throw Failure.unreadableStore(error.localizedDescription)
            }
        }
        var sections = root["sectionInfo"] as? [String: Any] ?? [:]
        switch action {
        case .reset:
            sections.removeValue(forKey: bundleId)
        case .grant, .deny:
            sections[bundleId] = try archive(bundleId: bundleId, displayName: displayName, allowed: action == .grant)
        }
        root["sectionInfo"] = sections
        return try PropertyListSerialization.data(fromPropertyList: root, format: .binary, options: 0)
    }

    /// The authorization stored for [bundleId]: 2 allowed, 1 denied, nil when not determined.
    public static func authorizationStatus(store: Data, bundleId: String) -> Int? {
        guard let root = try? PropertyListSerialization.propertyList(from: store, format: nil) as? [String: Any],
              let blob = (root["sectionInfo"] as? [String: Any])?[bundleId] as? Data,
              let archive = try? PropertyListSerialization.propertyList(from: blob, format: nil) as? [String: Any],
              let objects = archive["$objects"] as? [Any] else { return nil }
        for case let object as [String: Any] in objects {
            if let status = object["authorizationStatus"] as? Int { return status }
        }
        return nil
    }

    static func archive(bundleId: String, displayName: String, allowed: Bool) throws -> Data {
        let archiver = NSKeyedArchiver(requiringSecureCoding: false)
        archiver.setClassName("BBSectionInfo", for: SectionInfo.self)
        archiver.setClassName("BBSectionInfoSettings", for: SectionInfoSettings.self)
        archiver.encode(SectionInfo(sectionID: bundleId, name: displayName, settings: SectionInfoSettings(allowed: allowed)),
                        forKey: NSKeyedArchiveRootObjectKey)
        archiver.finishEncoding()
        return archiver.encodedData
    }
}

/// Mirrors the fields of BulletinBoard's `BBSectionInfoSettings`.
final class SectionInfoSettings: NSObject, NSCoding {
    let allowed: Bool

    init(allowed: Bool) {
        self.allowed = allowed
    }

    required init?(coder: NSCoder) {
        allowed = coder.decodeInteger(forKey: "authorizationStatus") == 2
    }

    func encode(with coder: NSCoder) {
        let on = allowed ? 2 : 1 // BBSettingEnabled / BBSettingDisabled
        coder.encode(allowed ? 2 : 1, forKey: "authorizationStatus") // authorized / denied
        coder.encode(allowed ? 1 : 0, forKey: "alertType") // banners / none
        coder.encode(allowed ? 63 : 0, forKey: "pushSettings") // badge, sound, alert...
        for key in ["lockScreenSetting", "notificationCenterSetting", "remoteNotificationsSetting", "prioritizationSetting", "summarizationSetting"] {
            coder.encode(on, forKey: key)
        }
        for key in ["announceSetting", "carPlaySetting", "criticalAlertSetting", "directMessagesSettingKey", "timeSensitiveSetting",
                    "announcePriority", "bulletinGroupingSetting", "contentPreviewSetting"] {
            coder.encode(0, forKey: key)
        }
        coder.encode(1, forKey: "scheduledDeliverySetting")
        coder.encode(allowed, forKey: "showsInLockScreen")
        coder.encode(allowed, forKey: "showsInNotificationCenter")
        coder.encode(allowed, forKey: "showsOnExternalDevices")
        coder.encode(false, forKey: "showsCustomSettingsLink")
        coder.encode(false, forKey: "userConfiguredDirectMessagesSetting")
        coder.encode(false, forKey: "userConfiguredTimeSensitiveSetting")
        if allowed { coder.encode(Date(), forKey: "lastUserGrantedAuthorizationDate") }
    }
}

/// Mirrors the fields of BulletinBoard's `BBSectionInfo` for an app's notification section.
final class SectionInfo: NSObject, NSCoding {
    let sectionID: String
    let name: String
    let settings: SectionInfoSettings

    init(sectionID: String, name: String, settings: SectionInfoSettings) {
        self.sectionID = sectionID
        self.name = name
        self.settings = settings
    }

    required init?(coder: NSCoder) {
        guard let id = coder.decodeObject(forKey: "sectionID") as? String,
              let settings = coder.decodeObject(forKey: "sectionInfoSettings") as? SectionInfoSettings else { return nil }
        sectionID = id
        name = coder.decodeObject(forKey: "displayName") as? String ?? id
        self.settings = settings
    }

    func encode(with coder: NSCoder) {
        coder.encode(sectionID, forKey: "sectionID")
        coder.encode(name, forKey: "appName")
        coder.encode(name, forKey: "displayName")
        coder.encode(settings, forKey: "sectionInfoSettings")
        coder.encode(NSNumber(value: 0), forKey: "version")
        for key in ["sectionType", "sectionCategory", "subsectionPriority", "suppressedSettings", "lastSettingSource"] {
            coder.encode(0, forKey: key)
        }
        for key in ["hasEverBeenUserChanged", "hideWeeApp", "isAppClip", "isLocked", "isModificationAllowed", "isRestricted", "suppressFromSettings"] {
            coder.encode(false, forKey: key)
        }
    }
}
