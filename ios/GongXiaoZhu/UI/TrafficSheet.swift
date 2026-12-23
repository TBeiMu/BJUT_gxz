import SwiftUI

struct TrafficSheet: View {
    @Environment(AppState.self) private var app
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var count = 7
    @State private var picked: String?
    @State private var today = Date()
    let owner: String

    private var history: TrafficHistory? {
        guard app.accountError == nil, app.accounts.defaultAccount?.trafficID == owner,
              app.trafficHistory?.owner == owner else { return nil }
        return app.trafficHistory
    }
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    Picker("日期范围", selection: $count) {
                        Text("近 7 天").tag(7)
                        Text("近 30 天").tag(30)
                    }.pickerStyle(.segmented)
                    if let history {
                        let days = TrafficDay.window(history.points, ending: today, count: count)
                        let recorded = days.compactMap { $0.point }
                        if let first = days.first, let last = days.last {
                            Text("\(first.date) 至 \(last.date)   ·   有记录 \(recorded.count) 天").font(.subheadline).foregroundStyle(.secondary)
                        }
                        if let warning = history.warning { Text(warning).foregroundStyle(.red) }
                        if !recorded.isEmpty {
                            let selected = days.firstIndex { $0.id == picked } ?? days.lastIndex { $0.point != nil } ?? 0
                            selection(days, selected)
                            ForEach(Array(Set(recorded.map(\.unit))).sorted(), id: \.self) { unit in
                                TrafficPlot(days: days, selected: selected, unit: unit) { picked = days[$0].id }
                            }
                            Text("仅记录成功查询的数据，空白日期无记录。变化按两次查询的读数计算。")
                                .font(.footnote).foregroundStyle(.secondary)
                        } else if history.warning == nil {
                            let older = TrafficDay.window(history.points, ending: today, count: 30).contains { $0.point != nil }
                            Text(older ? "近 7 天无记录，可切换到近 30 天查看" : "成功查询资费后，这里会记录流量变化")
                                .foregroundStyle(.secondary).padding(.vertical, 28)
                        }
                    } else { ProgressView("正在读取本机记录…") }
                }.padding(20).frame(maxWidth: 680)
            }
            .navigationTitle("流量趋势").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("关闭") { dismiss() } } }
        }
        .onChange(of: count) { _, _ in picked = nil; today = Date() }
        .onChange(of: phase) { _, value in if value == .active { updateDay() } }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in updateDay() }
        .onReceive(NotificationCenter.default.publisher(for: .NSCalendarDayChanged)) { _ in updateDay() }
        .task(id: phase == .active ? ShanghaiClock.day(today) : "") {
            guard phase == .active else { return }
            await app.loadTraffic()
            // Only a foreground date boundary, never a refresh of school data.
            let calendar = ShanghaiClock.calendar
            guard let midnight = calendar.date(byAdding: .day, value: 1, to: calendar.startOfDay(for: today)) else { return }
            do { try await Task.sleep(for: .seconds(max(0, midnight.timeIntervalSinceNow))) } catch { return }
            if phase == .active { updateDay() }
        }
    }
    private func updateDay() {
        let now = Date()
        if ShanghaiClock.day(now) != ShanghaiClock.day(today) { picked = nil }
        today = now
    }
    private func selection(_ days: [TrafficDay], _ index: Int) -> some View {
        let day = days[index]
        return VStack(spacing: 8) {
            HStack {
                Button { picked = days[index - 1].id } label: { Image(systemName: "chevron.left").frame(width: 48, height: 48) }
                    .accessibilityLabel("前一天").disabled(index == 0)
                Text(day.point?.time ?? day.date).font(.headline).monospacedDigit().frame(maxWidth: .infinity)
                Button { picked = days[index + 1].id } label: { Image(systemName: "chevron.right").frame(width: 48, height: 48) }
                    .accessibilityLabel("后一天").disabled(index == days.count - 1)
            }
            VStack(spacing: 6) {
                if let point = day.point {
                    Text("已用流量 \(point.value) \(point.unit)").font(.title2.bold()).monospacedDigit()
                    if let change = day.change { Text(change).font(.subheadline) }
                    if let from = day.from { Text("上次记录 " + from).font(.footnote).foregroundStyle(.secondary) }
                } else { Text("当天无记录").font(.title3.bold()) }
            }.accessibilityElement(children: .ignore).accessibilityLabel(day.spoken)
                .accessibilityAdjustableAction { direction in
                    if direction == .increment && index + 1 < days.count { picked = days[index + 1].id }
                    if direction == .decrement && index > 0 { picked = days[index - 1].id }
                }
        }.multilineTextAlignment(.center).padding(12).background(.thinMaterial, in: RoundedRectangle(cornerRadius: 18))
    }
}

private struct TrafficPlot: View {
    let days: [TrafficDay]
    let selected: Int
    let unit: String
    let pick: (Int) -> Void
    var body: some View {
        let values: [Decimal?] = days.map { $0.point?.unit == unit ? $0.point?.amount : nil }
        let data = values.compactMap { $0 }
        let low = data.min() ?? 0
        let high = data.max() ?? 0
        let range = NSDecimalNumber(decimal: low).stringValue + (low == high ? "" : " – " + NSDecimalNumber(decimal: high).stringValue)
        VStack(alignment: .leading, spacing: 6) {
            Text("读数范围  " + range + " " + unit).font(.footnote).foregroundStyle(.secondary)
            GeometryReader { proxy in
                Canvas { context, size in
                    let width = max(1, size.width - 20)
                    func x(_ i: Int) -> CGFloat { 10 + width * CGFloat(i) / CGFloat(days.count - 1) }
                    func center(_ i: Int, _ value: Decimal) -> CGPoint {
                        let ratio = high == low ? 0.5 : NSDecimalNumber(decimal: (value - low) / (high - low)).doubleValue
                        return CGPoint(x: x(i), y: 10 + (size.height - 20) * CGFloat(1 - ratio))
                    }
                    for y in [10, size.height / 2, size.height - 10] {
                        var grid = Path(); grid.move(to: CGPoint(x: 10, y: y)); grid.addLine(to: CGPoint(x: size.width - 10, y: y))
                        context.stroke(grid, with: .color(.secondary.opacity(0.25)), lineWidth: 1)
                    }
                    var marker = Path(); marker.move(to: CGPoint(x: x(selected), y: 0)); marker.addLine(to: CGPoint(x: x(selected), y: size.height))
                    context.stroke(marker, with: .color(.secondary), lineWidth: 1)
                    for i in values.indices {
                        guard let value = values[i] else { continue }
                        let p = center(i, value)
                        if days[i].connected, i > 0, let last = values[i - 1] {
                            var line = Path(); line.move(to: center(i - 1, last)); line.addLine(to: p)
                            context.stroke(line, with: .color(.primary), lineWidth: 2)
                        }
                        context.fill(Path(ellipseIn: CGRect(x: p.x - 3.5, y: p.y - 3.5, width: 7, height: 7)), with: .color(.primary))
                        if selected == i {
                            context.stroke(Path(ellipseIn: CGRect(x: p.x - 7, y: p.y - 7, width: 14, height: 14)), with: .color(.primary), lineWidth: 2)
                        }
                    }
                }.contentShape(Rectangle()).onTapGesture { location in
                    let ratio = min(1, max(0, (location.x - 10) / max(1, proxy.size.width - 20)))
                    pick(Int((ratio * CGFloat(days.count - 1)).rounded()))
                }
            }.frame(height: 148).accessibilityHidden(true)
            HStack { Text(days[0].date); Spacer(); Text(days[days.count / 2].date); Spacer(); Text(days[days.count - 1].date) }
                .font(.footnote).foregroundStyle(.secondary)
        }
    }
}
