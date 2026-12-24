// Portions of this file are derived from facebook/idb (FBSimulatorControl), MIT License,
// Copyright (c) Meta Platforms, Inc. and affiliates. See sim-helper/THIRD_PARTY_NOTICES.

import Foundation
import IOKit
import SimBridge
import XPC

/// The `dtuhidd` services inside a simulator (CoreSimulator 1155.4+, Xcode 27).
public enum DTUHIDService {
    public static let digitizer = "com.apple.coredevice.feature.remote.hid.digitizer"
    public static let vendorDefined = "com.apple.coredevice.feature.remote.hid.vendordefined"
}

/// Builds the plain-XPC messages `dtuhidd` decodes. All integers ride as uint64.
public enum DTUHIDMessages {
    public enum DigitizerPhase: UInt64 {
        case start = 0
        case position = 1
        case end = 2
    }

    public enum ButtonState: UInt64 {
        case down = 1
        case up = 2
    }

    public static func envelope(type: String, service: String, payload: xpc_object_t, barrier: Bool = false) -> xpc_object_t {
        let message = xpc_dictionary_create(nil, nil, 0)
        xpc_dictionary_set_string(message, "messageType", type)
        xpc_dictionary_set_bool(message, "isBarrier", barrier)
        xpc_dictionary_set_string(message, "featureIdentifier", service)
        xpc_dictionary_set_value(message, "payload", payload)
        return message
    }

    static func point(_ p: (Double, Double)) -> xpc_object_t {
        let d = xpc_dictionary_create(nil, nil, 0)
        xpc_dictionary_set_double(d, "x", p.0)
        xpc_dictionary_set_double(d, "y", p.1)
        return d
    }

    /// One or two contacts, as normalized top-left coordinates in 0...1 of the unrotated display. [target] is the
    /// screen ID of a panel, 0 for the only one.
    public static func digitizer(_ first: (Double, Double), _ second: (Double, Double)?, phase: DigitizerPhase, target: UInt64 = 0) -> xpc_object_t {
        let payload = xpc_dictionary_create(nil, nil, 0)
        xpc_dictionary_set_value(payload, "pointOne", point(first))
        if let second {
            xpc_dictionary_set_value(payload, "pointTwo", point(second))
        }
        xpc_dictionary_set_uint64(payload, "eventType", phase.rawValue)
        xpc_dictionary_set_uint64(payload, "edge", 0)
        xpc_dictionary_set_uint64(payload, "target", target)
        return envelope(type: "IndigoDigitizerEvent", service: DTUHIDService.digitizer, payload: payload)
    }

    /// A USB HID keyboard usage (page 0x07).
    public static func keyboard(usage: UInt64, state: ButtonState, barrier: Bool = false) -> xpc_object_t {
        let payload = xpc_dictionary_create(nil, nil, 0)
        xpc_dictionary_set_uint64(payload, "usageCode", usage)
        xpc_dictionary_set_uint64(payload, "state", state.rawValue)
        return envelope(type: "IndigoKeyboardButtonEvent", service: DTUHIDService.digitizer, payload: payload, barrier: barrier)
    }

    /// A hardware button, identified by its HID Consumer-page usage.
    public static func button(page: UInt64, usage: UInt64, state: ButtonState) -> xpc_object_t {
        let payload = xpc_dictionary_create(nil, nil, 0)
        xpc_dictionary_set_uint64(payload, "usagePage", page)
        xpc_dictionary_set_uint64(payload, "usageCode", usage)
        xpc_dictionary_set_uint64(payload, "state", state.rawValue)
        return envelope(type: "IndigoButtonEvent", service: DTUHIDService.digitizer, payload: payload)
    }

    /// The virtual machine's orientation picker: `portrait`, `pud`, `landscape-left`, `landscape-right`.
    public static func orientation(_ value: String) -> xpc_object_t? {
        control("orientation-picker-control", type: "enum", value: value)
    }

    /// The hinge of a foldable, in degrees: 0 is closed, 180 flat open.
    public static func hinge(_ degrees: Double) -> xpc_object_t? {
        control("hinge-slider-control", type: "range", value: min(max(degrees, 0), 180))
    }

    private static func control(_ source: String, type: String, value: Any) -> xpc_object_t? {
        let report: [String: Any] = [
            "provider": "com.apple.Virtualization.VirtualMachines",
            "source": source,
            "type": type,
            "value": value,
        ]
        // The guest decodes this with IOKit's unserializer, so serialize it the same way
        // (option 1 = kIOCFSerializeToBinary).
        guard let serialized = IOCFSerialize(report as CFDictionary, 1) else { return nil }
        let data = serialized as Data
        let payload = xpc_dictionary_create(nil, nil, 0)
        xpc_dictionary_set_uint64(payload, "usagePage", 0xFF61)
        xpc_dictionary_set_uint64(payload, "usage", 0x5B)
        xpc_dictionary_set_uint64(payload, "version", 0)
        data.withUnsafeBytes { buffer in
            xpc_dictionary_set_data(payload, "data", buffer.baseAddress!, buffer.count)
        }
        return envelope(type: "IndigoVendorDefinedEvent", service: DTUHIDService.vendorDefined, payload: payload)
    }

    /// The Purple orientation number for a device orientation. Purple uses interface-style landscape
    /// numbers, which swap left and right relative to the physical device convention.
    public static func purpleOrientation(_ value: String) -> UInt32? {
        switch value {
        case "portrait": return 1
        case "pud": return 2
        case "landscape-left": return 3
        case "landscape-right": return 4
        default: return nil
        }
    }

    /// Consumer-page usages for hardware buttons.
    public static func buttonUsage(_ name: String) -> (page: UInt64, usage: UInt64)? {
        switch name {
        case "home": return (0x0C, 0x40)
        case "lock", "side": return (0x0C, 0x30)
        case "siri": return (0x0C, 0xCF)
        case "volumeUp": return (0x0C, 0xE9)
        case "volumeDown": return (0x0C, 0xEA)
        default: return nil
        }
    }
}

/// One host XPC connection to a `dtuhidd` service.
public final class DTUHIDConnection {
    public let service: String
    private let connection: xpc_connection_t
    private let queue: DispatchQueue

    private init(connection: xpc_connection_t, service: String) {
        self.connection = connection
        self.service = service
        self.queue = DispatchQueue(label: "dev.dockside.dtuhid.\(service)")
        xpc_connection_set_target_queue(connection, queue)
        xpc_connection_set_event_handler(connection) { event in
            if xpc_get_type(event) == XPC_TYPE_ERROR {
                Log.info("dtuhidd connection event for \(service): \(event === XPC_ERROR_CONNECTION_INTERRUPTED ? "interrupted" : "invalidated")")
            }
        }
        xpc_connection_resume(connection)
    }

    /// Connects and confirms a live `dtuhidd` answers. Retried because the daemon may still be
    /// starting (launchd throttles respawns of one that aborted early in boot).
    public static func connect(simulator: TNDSimulator, service: String, attempts: Int = 5) throws -> DTUHIDConnection {
        var lastError: Error?
        for attempt in 1...attempts {
            do {
                let raw = try simulator.connect(toService: service)
                let connection = DTUHIDConnection(connection: raw, service: service)
                if connection.confirmLiveness(timeout: .seconds(4)) {
                    // Give the device time to open after activation.
                    Thread.sleep(forTimeInterval: 0.2)
                    return connection
                }
                connection.cancel()
                lastError = HelperError("dtuhidd did not answer (attempt \(attempt) of \(attempts))")
            } catch {
                lastError = error
            }
            if attempt < attempts { Thread.sleep(forTimeInterval: 4) }
        }
        throw lastError ?? HelperError("dtuhidd unreachable")
    }

    /// Round-trips a barrier carrying keyboard usage 0 ("no event"), invisible to the guest.
    func confirmLiveness(timeout: DispatchTimeInterval) -> Bool {
        let semaphore = DispatchSemaphore(value: 0)
        var answered = false
        let message = DTUHIDMessages.keyboard(usage: 0, state: .up, barrier: true)
        xpc_connection_send_message_with_reply(connection, message, queue) { reply in
            answered = xpc_get_type(reply) != XPC_TYPE_ERROR
            semaphore.signal()
        }
        return semaphore.wait(timeout: .now() + timeout) == .success && answered
    }

    public func send(_ message: xpc_object_t) {
        xpc_connection_send_message(connection, message)
    }

    public func cancel() {
        xpc_connection_cancel(connection)
    }
}
