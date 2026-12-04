import SwiftUI

/// Quick choices for a scheduled time: as soon as possible, hours from now, or a later 5-hour limit cycle.
enum SchedulePreset {
    static let hours: [Int] = [1, 2, 3, 5]
    static let cycleLength: TimeInterval = 5 * 60 * 60
    /// Sent a little after the reset, so the message does not land in the old window.
    static let resetMargin: TimeInterval = 2 * 60
    /// The shortest wait the time sheets accept.
    static let minimumLead: TimeInterval = 60
    /// "Soon": just over the minimum, so the picker does not move it at once.
    static let soonLead: TimeInterval = 75

    static func soon(now: Date) -> Date { now.addingTimeInterval(soonLead) }

    /// A time that came too close while the sheet stayed open is moved just far enough to be accepted.
    static func sendable(_ date: Date, now: Date) -> Date { max(date, now.addingTimeInterval(minimumLead + 5)) }

    static func after(hours: Int, now: Date) -> Date { now.addingTimeInterval(TimeInterval(hours) * 3600) }

    /// `cycles` 1: right after the running window resets; 2: one window later. The later one is an
    /// estimate, a window really starts with its first message. nil when no window is running.
    static func cycle(_ cycles: Int, reset: Date?, now: Date) -> Date? {
        guard let reset, reset > now, cycles >= 1 else { return nil }
        return reset.addingTimeInterval(TimeInterval(cycles - 1) * cycleLength + resetMargin)
    }

    /// The running 5-hour window of the thread's agent, matched by name as the gateway does.
    /// Without a name the answer is given only when a single agent has such a window.
    static func fiveHourReset(_ agents: [AgentLimits], agent: String?, now: Date) -> Date? {
        let name: String = (agent ?? "").lowercased()
        var candidates: [AgentLimits] = agents
        if !name.isEmpty {
            guard let key = ["claude", "codex"].first(where: { name.contains($0) }) else { return nil }
            candidates = agents.filter { $0.agent == key }
        }
        let resets: [Date] = candidates.compactMap { limits in
            limits.windows.first { $0.kind == "five_hour" && !$0.reset }?.resetsAt
        }.filter { $0 > now }
        return resets.count == 1 ? resets[0] : nil
    }
}

/// The preset buttons under a time picker.
struct SchedulePresetRows: View {
    @Binding var date: Date
    /// Reset of the running 5-hour window; nil closure hides the cycle buttons.
    let fiveHourReset: (() async -> Date?)?
    @State private var reset: Date?
    @State private var loaded = false

    var body: some View {
        HStack(spacing: 6) {
            Button {
                date = SchedulePreset.soon(now: Date())
            } label: {
                Text("Soon").lineLimit(1).minimumScaleFactor(0.7).frame(maxWidth: .infinity)
            }
            .accessibilityIdentifier("schedule-preset-soon")
            ForEach(SchedulePreset.hours, id: \.self) { hours in
                Button {
                    date = SchedulePreset.after(hours: hours, now: Date())
                } label: {
                    Text("+\(hours) ч").lineLimit(1).minimumScaleFactor(0.7).frame(maxWidth: .infinity)
                }
                .accessibilityIdentifier("schedule-preset-\(hours)h")
            }
        }
        // Bordered buttons keep their own taps inside a Form row.
        .buttonStyle(.bordered)
        if let fiveHourReset {
            VStack(alignment: .leading) {
                if !loaded {
                    Text("Узнаю время сброса лимита…").font(.footnote).foregroundStyle(ZLTheme.muted)
                } else if SchedulePreset.cycle(1, reset: reset, now: Date()) == nil {
                    Text("Время сброса 5-часового лимита неизвестно.").font(.footnote).foregroundStyle(ZLTheme.muted)
                } else {
                    HStack(spacing: 8) {
                        cycleButton("Следующий цикл", cycles: 1)
                        cycleButton("Через 2 цикла", cycles: 2)
                    }
                    .buttonStyle(.bordered)
                }
            }
            .task {
                reset = await fiveHourReset()
                loaded = true
            }
        }
    }

    @ViewBuilder private func cycleButton(_ title: String, cycles: Int) -> some View {
        if let time = SchedulePreset.cycle(cycles, reset: reset, now: Date()) {
            Button {
                date = time
            } label: {
                VStack(spacing: 2) {
                    Text(title).font(.subheadline)
                    Text(ExtrasFormat.time(time)).font(.caption).foregroundStyle(ZLTheme.muted)
                }
                .frame(maxWidth: .infinity)
            }
            .accessibilityIdentifier("schedule-preset-cycle-\(cycles)")
        }
    }
}
