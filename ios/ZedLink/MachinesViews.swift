import SwiftUI
import Charts

/// A value from 0 to 100 as a bar; amber and red as the resource runs out.
private struct UsageBar: View {
    let percent: Double?
    var warning: Double = 80
    var danger: Double = 92
    var height: CGFloat = 5

    static func tint(_ percent: Double, warning: Double, danger: Double) -> Color {
        if percent >= danger { return ZLTheme.danger }
        if percent >= warning { return ZLTheme.warning }
        return ZLTheme.healthy
    }

    var body: some View {
        GeometryReader { geometry in
            ZStack(alignment: .leading) {
                Capsule().fill(ZLTheme.line)
                if let percent {
                    Capsule().fill(Self.tint(percent, warning: warning, danger: danger))
                        .frame(width: max(percent > 0 ? height : 0, geometry.size.width * min(100, percent) / 100))
                }
            }
        }
        .frame(height: height)
        .accessibilityHidden(true)
    }
}

/// One machine on the Summary dashboard: CPU, memory, swap and disk side by side.
struct MachineCard: View {
    let machine: Machine
    let showsConnection: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 6) {
                Image(systemName: machine.isLocal ? "desktopcomputer" : "server.rack")
                    .font(.caption).foregroundStyle(ZLTheme.muted)
                Text(showsConnection ? "\(machine.label) · \(machine.connectionName)" : machine.label)
                    .font(.caption.weight(.semibold)).foregroundStyle(ZLTheme.ink).lineLimit(1)
                Spacer(minLength: 4)
                if let note {
                    Text(note).font(.caption2).foregroundStyle(ZLTheme.warning).lineLimit(1)
                }
                Image(systemName: "chevron.right").font(.caption2).foregroundStyle(ZLTheme.muted)
            }
            if machine.sampledAt == nil {
                Text("Замеров пока нет").font(.caption2).foregroundStyle(ZLTheme.muted)
            } else {
                HStack(alignment: .top, spacing: 10) {
                    metric("CPU", machine.cpuPercent, text: machine.cpuPercent.map { ExtrasFormat.percent($0) })
                    metric("Память", machine.memPercent, text: machine.memPercent.map { ExtrasFormat.percent($0) })
                    metric("Swap", machine.swapPercent,
                           text: machine.swapPercent.map { ExtrasFormat.percent($0) } ?? "нет", warning: 50, danger: 80)
                    metric(diskTitle, machine.mainDisk?.usedPercent,
                           text: machine.mainDisk.map { MachineFormat.bytes($0.available) }, warning: 85, danger: 95)
                }
                .opacity(machine.isStale() ? 0.55 : 1)
            }
        }
        .padding(12)
        .background(ZLTheme.surface, in: RoundedRectangle(cornerRadius: 12))
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }

    private var diskTitle: String {
        guard let mount = machine.mainDisk?.mount, mount != "/" else { return "Свободно" }
        return mount
    }

    private var note: String? {
        if let error = machine.errorLabel { return error }
        if let sampledAt = machine.sampledAt, machine.isStale() { return "данные от " + ExtrasFormat.time(sampledAt) }
        return nil
    }

    private func metric(_ title: String, _ percent: Double?, text: String?, warning: Double = 80,
                        danger: Double = 92) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(text ?? "—").font(.subheadline.weight(.semibold).monospacedDigit())
                .foregroundStyle(ZLTheme.ink).lineLimit(1).minimumScaleFactor(0.7)
            UsageBar(percent: percent, warning: warning, danger: danger)
            Text(title).font(.caption2).foregroundStyle(ZLTheme.muted).lineLimit(1)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// One machine over time (`metrics.history`, up to 30 days).
struct MachineDetailView: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var session: SessionManager
    let machineID: String
    @State private var hours = 24
    @State private var history: MachineHistory?
    @State private var loadedHours = 0
    @State private var loading = false
    @State private var issue = ""

    private var machine: Machine? { extras.machines.first { $0.id == machineID } }

    var body: some View {
        List {
            if let machine {
                Section {
                    MachineCard(machine: machine, showsConnection: false)
                        .listRowInsets(EdgeInsets())
                }
                Section {
                    Picker("Период", selection: $hours) {
                        Text("1 ч").tag(1)
                        Text("24 ч").tag(24)
                        Text("7 дней").tag(168)
                        Text("30 дней").tag(720)
                    }
                    .pickerStyle(.segmented)
                    if loading { HStack(spacing: 8) { ProgressView().controlSize(.small); Text("Загружаю историю…") }.font(.footnote) }
                    if !issue.isEmpty { Text(issue).font(.caption).foregroundStyle(ZLTheme.warning) }
                }
                if let history, loadedHours == hours {
                    if history.points.isEmpty {
                        Text("За этот период замеров нет.").font(.footnote).foregroundStyle(ZLTheme.muted)
                    } else {
                        charts(machine, history)
                    }
                }
                details(machine)
            } else {
                Text("Данных об этой машине больше нет.").foregroundStyle(ZLTheme.muted)
            }
        }
        .listStyle(.insetGrouped).scrollContentBackground(.hidden).background(ZLTheme.background)
        .navigationTitle(machine?.label ?? "Машина").navigationBarTitleDisplayMode(.inline)
        .refreshable { await reload() }
        .task(id: hours) {
            while !Task.isCancelled {
                await reload()
                try? await Task.sleep(for: .seconds(60))
            }
        }
    }

    @ViewBuilder private func charts(_ machine: Machine, _ history: MachineHistory) -> some View {
        percentChart("Процессор", history, value: \.cpu, peak: \.cpuMax)
        percentChart("Память", history, value: \.mem, peak: \.memMax)
        if machine.swapTotal > 0 {
            percentChart("Swap", history, value: \.swap, peak: \.swapMax)
        }
        let total: Double = history.points.compactMap(\.diskTotal).max() ?? 0
        if total > 0 {
            let gigabyte: Double = 1_073_741_824
            Section {
                MachineChart(values: MachineChartValue.series(history.points, bucket: history.bucket,
                                                              value: { $0.diskAvailable.map { $0 / gigabyte } }),
                             domain: 0...(total / gigabyte), hours: hours,
                             format: { MachineFormat.bytes($0 * gigabyte) })
            } header: { SectionLabel("Свободно на системном диске") }
        }
    }

    private func percentChart(_ title: String, _ history: MachineHistory, value: KeyPath<MachinePoint, Double?>,
                              peak: KeyPath<MachinePoint, Double?>) -> some View {
        let highest: Double? = history.points.compactMap { $0[keyPath: peak] }.max()
        return Section {
            MachineChart(values: MachineChartValue.series(history.points, bucket: history.bucket,
                                                          value: { $0[keyPath: value] }),
                         domain: 0...100, hours: hours, format: { ExtrasFormat.percent($0) })
        } header: {
            SectionLabel(highest.map { "\(title) · пик \(ExtrasFormat.percent($0))" } ?? title)
        }
    }

    @ViewBuilder private func details(_ machine: Machine) -> some View {
        Section {
            if machine.memTotal > 0 {
                LabeledContent("Память", value: "\(MachineFormat.bytes(machine.memUsed)) из \(MachineFormat.bytes(machine.memTotal))")
            }
            LabeledContent("Swap", value: machine.swapTotal > 0
                           ? "\(MachineFormat.bytes(machine.swapUsed)) из \(MachineFormat.bytes(machine.swapTotal))" : "нет")
            if let load = machine.load1 {
                LabeledContent("Load average", value: String(format: "%.2f · ядер %d", load, machine.cpus))
            }
            ForEach(machine.disks) { disk in
                VStack(alignment: .leading, spacing: 4) {
                    LabeledContent(disk.mount, value: "свободно \(MachineFormat.bytes(disk.available)) из \(MachineFormat.bytes(disk.total))")
                    UsageBar(percent: disk.usedPercent, warning: 85, danger: 95)
                }
            }
            if let sampledAt = machine.sampledAt {
                LabeledContent("Замер", value: ExtrasFormat.time(sampledAt))
            }
        } header: { SectionLabel("Сейчас") } footer: {
            Text("Замеры делает gateway раз в минуту и хранит 30 дней.")
        }
        .font(.footnote)
    }

    private func reload() async {
        guard let machine,
              let profile = GatewayExtrasStore.route(gatewayID: machine.gatewayID, in: profiles.profiles,
                                                     preferring: session.profile) else { return }
        let wanted = hours
        loading = loadedHours != wanted
        defer { loading = false }
        await extras.refreshMachines(profile)
        do {
            let result = try await extras.machineHistory(profile: profile, hostID: machine.hostID, hours: wanted)
            guard wanted == hours else { return }
            history = result
            loadedHours = wanted
            issue = ""
        } catch {
            if !Task.isCancelled { issue = "История не загрузилась: " + error.localizedDescription }
        }
    }
}

/// A single measure over time; touch and drag to read a value.
private struct MachineChart: View {
    let values: [MachineChartValue]
    let domain: ClosedRange<Double>
    let hours: Int
    let format: (Double) -> String
    @State private var selected: Date?

    private var picked: MachineChartValue? {
        guard let selected else { return values.last }
        return values.min { abs($0.at.timeIntervalSince(selected)) < abs($1.at.timeIntervalSince(selected)) }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let picked {
                HStack(spacing: 6) {
                    Text(format(picked.value)).font(.headline.monospacedDigit()).foregroundStyle(ZLTheme.ink)
                    Text(ExtrasFormat.time(picked.at)).font(.caption).foregroundStyle(ZLTheme.muted)
                }
            }
            Chart {
                ForEach(values) { item in
                    LineMark(x: .value("Время", item.at), y: .value("Значение", item.value),
                             series: .value("Отрезок", item.segment))
                        .lineStyle(StrokeStyle(lineWidth: 2))
                        .foregroundStyle(ZLTheme.focus)
                }
                if selected != nil, let picked {
                    RuleMark(x: .value("Время", picked.at)).foregroundStyle(ZLTheme.muted)
                    PointMark(x: .value("Время", picked.at), y: .value("Значение", picked.value))
                        .symbolSize(64).foregroundStyle(ZLTheme.focus)
                }
            }
            .chartYScale(domain: domain)
            .chartXScale(domain: Date().addingTimeInterval(-Double(hours) * 3600)...Date())
            .chartXSelection(value: $selected)
            .chartYAxis { AxisMarks(values: .automatic(desiredCount: 3)) }
            .frame(height: 120)
        }
        .padding(.vertical, 4)
        .accessibilityElement(children: .combine)
    }
}
