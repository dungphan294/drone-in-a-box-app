import SwiftUI
import DockKit

/// Diagnostic control screen for the dock.
///
/// The key field may be left blank: the firmware's auth check is compiled out
/// at the moment (DOCK_REQUIRE_AUTH 0), so the dock ignores the signature
/// headers and signing buys nothing. Fill it in and requests are signed again,
/// which is what the dock will want once that flag goes back to 1.
///
/// The key is typed in rather than paired over BLE: DockBle has no iOS
/// implementation yet (task T24). Get it from the dock's serial console with
/// the 'K' command.
struct ContentView: View {
    @State private var host = "192.168.4.1"
    @State private var key = ""
    @State private var client: DockClient?
    @State private var status: DockStatus?
    @State private var message = "Enter the dock address and press Connect. "
        + "The key is only needed once the dock's auth check is switched back on."
    @State private var poller: Task<Void, Never>?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("Dock").font(.largeTitle.bold())
                Text("signed control · diagnostic build")
                    .font(.caption).foregroundStyle(.secondary)

                TextField("192.168.4.1 or dock.local", text: $host)
                    .textFieldStyle(.roundedBorder)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)

                SecureField("device key — blank while the dock's auth is off", text: $key)
                    .textFieldStyle(.roundedBorder)

                Button("Connect") { connect() }
                    .buttonStyle(.borderedProminent)

                Text(roofText)
                    .font(.system(size: 44, weight: .semibold, design: .rounded))
                    .foregroundStyle(roofColour)
                    .frame(maxWidth: .infinity, alignment: .center)

                if let s = status {
                    Text("dir \(s.dir)   speed \(s.speed)%   duty \(s.dutyA)/\(s.dutyB)")
                        .font(.caption.monospaced()).foregroundStyle(.secondary)
                    Text("current \(s.currentMa) mA (IS \(s.isMv) mV)"
                         + (s.upStopInMs > 0 ? "   auto-stop in \((s.upStopInMs + 999) / 1000) s" : ""))
                        .font(.caption.monospaced()).foregroundStyle(.secondary)
                    Text("limits  up \(end(false, s.blockedUp))  down \(end(s.limitActuator, s.blockedActuator))"
                         + "  ccw \(end(s.limitCcw, s.blockedCcw))  cw \(end(s.limitCw, s.blockedCw))")
                        .font(.caption.monospaced()).foregroundStyle(.secondary)
                    Text(s.stepper
                         ? "stepper \(s.stepperDir == "ccw" ? "↺ ccw" : "↻ cw") · \(s.stepperRpm) rpm · \(s.stepperSteps) steps"
                         : "stepper off")
                        .font(.caption.monospaced()).foregroundStyle(.secondary)
                }

                // No position control: the firmware stops at its limit
                // switches and, going up, at the current drop.
                section("MANUAL", [("↓ Retract", "r"), ("STOP", "s"), ("↑ Extend", "e")])
                section("STEPPER", [("↺ Counter", "w"), ("Off", "f"), ("↻ Clockwise", "c")])
                section("SPEED", [("50%", "5"), ("70%", "7"), ("90%", "9"), ("100%", "0")])

                Text(message).font(.footnote).foregroundStyle(.secondary)
            }
            .padding()
        }
        .onDisappear { stopPolling() }
    }

    /// Same order as roofState() in DockControls.kt: motion, fault, down, up, unknown.
    private var roofText: String {
        guard let s = status else { return "—" }
        if s.dir == "e" || (s.dutyA > s.dutyB) { return "going up" }
        if s.dir == "r" || (s.dutyB > s.dutyA) { return "going down" }
        if s.event.hasPrefix("Driver fault") { return "fault" }
        if s.limitActuator || s.blockedActuator { return "roof down" }
        if s.blockedUp { return "roof up" }
        return "between ends"
    }

    private var roofColour: Color {
        switch roofText {
        case "roof up", "roof down": return .green
        case "fault": return .red
        default: return .orange
        }
    }

    private func end(_ pressed: Bool, _ blocked: Bool) -> String {
        blocked ? "blocked" : (pressed ? "pressed" : "clear")
    }

    private func section(_ title: String, _ buttons: [(String, String)]) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title).font(.caption2.bold()).foregroundStyle(.secondary)
            HStack {
                ForEach(buttons, id: \.0) { label, command in
                    Button(label) { send(Character(command)) }
                        .buttonStyle(.bordered)
                        .frame(maxWidth: .infinity)
                }
            }
        }
    }

    private func connect() {
        do {
            let c = try DockClient.companion.fromHexKey(hexKey: key, host: host)
            client = c
            startPolling(c)
            message = key.trimmingCharacters(in: .whitespaces).isEmpty
                ? "Connecting unsigned — the dock's auth check is off."
                : "Connecting with a signed key."
        } catch {
            message = "\(error.localizedDescription)"
        }
    }

    /// The poll IS the dead-man switch: if it stops while the motor runs, the
    /// dock stops the actuator itself after about 1.5 s.
    private func startPolling(_ c: DockClient) {
        stopPolling()
        poller = Task {
            while !Task.isCancelled {
                do {
                    status = try await c.status()
                    message = status?.event ?? ""
                } catch {
                    message = "No contact: \(error.localizedDescription)"
                }
                try? await Task.sleep(for: .milliseconds(400))
            }
        }
    }

    private func stopPolling() {
        poller?.cancel()
        poller = nil
    }

    private func send(_ command: Character) {
        guard let c = client else { message = "Connect first."; return }
        Task {
            do {
                status = try await c.send(command: command.utf16.first.map { unichar($0) } ?? 0)
                message = status?.event ?? ""
            } catch {
                message = "Failed: \(error.localizedDescription)"
            }
        }
    }
}
